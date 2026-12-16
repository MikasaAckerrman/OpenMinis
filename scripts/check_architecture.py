#!/usr/bin/env python3
"""[P-03] Architecture policy + import graph + legacy-exception ratchet.

Small, stdlib-only checker for the single `:app` Kotlin module. It parses
packages/imports and top-level declarations from real `.kt` files, then applies
the policy in config/architecture/policy.json:

  1. unmanaged-package — every source package must be mapped to a policy layer;
  2. layer-direction   — a layer may depend only on itself or lower layers
                         (common < data < core < entry/ui);
  3. deep-import       — cross-domain imports may enter at most the first
                         subpackage of another domain, never deeper internals;
  4. cycles            — the symbol-resolved file import graph must stay free
                         of new strongly connected components;
  5. max-file-lines    — files above the limit are legacy debt in the ledger;
                         a new oversized file or growth of a legacy one fails.

Legacy debt is frozen in config/architecture/baseline.json as explicit
exceptions with id/rule/paths/reason/expires. The gate fails on any new
violation, on growth, or on an expired exception; reductions are welcome and
make the ledger shrink. No code is rewritten by this script.

Changed closure:
  --changed-from REV  computes changed files via git diff against REV plus
                      reverse import dependents (files that import a changed
                      file). With --write-baseline it performs a scoped update:
                      exceptions intersecting the closure are recomputed and
                      entries outside the closure are preserved verbatim.
"""
import argparse
import json
import re
import subprocess
import sys
from collections import defaultdict
from datetime import date
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_POLICY = REPO_ROOT / "config" / "architecture" / "policy.json"
DEFAULT_BASELINE = REPO_ROOT / "config" / "architecture" / "baseline.json"

COUNT_RULES = ("layer-direction", "deep-import", "unmanaged-package")
ALL_RULES = COUNT_RULES + ("cycles", "max-file-lines")
RULE_SHORT = {
    "layer-direction": "LAYER",
    "deep-import": "DEEP",
    "cycles": "CYCLE",
    "max-file-lines": "SIZE",
    "unmanaged-package": "PKG",
}
RULE_REASONS = {
    "layer-direction": (
        "Legacy cross-layer import frozen in P-03; the exception may shrink, "
        "never grow. Refactor in a separate particle."
    ),
    "deep-import": (
        "Legacy cross-domain deep import frozen in P-03; the exception may "
        "shrink, never grow. Refactor in a separate particle."
    ),
    "cycles": (
        "Legacy import cycle frozen in P-03; the exception may shrink, never "
        "grow. Refactor in a separate particle."
    ),
    "max-file-lines": (
        "Legacy oversized Kotlin file frozen in P-03; line count is a ratchet "
        "ceiling and may shrink, never grow."
    ),
    "unmanaged-package": (
        "Legacy unmanaged package frozen in P-03; add new packages to "
        "config/architecture/policy.json instead of growing this exception."
    ),
}

PACKAGE_RE = re.compile(r"^[ \t]*package\s+([A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*)", re.M)
IMPORT_RE = re.compile(
    r"^[ \t]*import\s+([A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*(?:\.\*)?)"
    r"(?:\s+as\s+[A-Za-z_]\w*)?\s*;?\s*$",
    re.M,
)
TYPE_DECL_RE = re.compile(r"\b(?:class|interface|object|typealias)\s+([A-Za-z_]\w*)")
FUN_DECL_RE = re.compile(r"\bfun\s+(?:<[^>]*>\s*)?([^(\n=]*)\(?")
VAL_DECL_RE = re.compile(r"\b(?:val|var)\s+(?:<[^>]*>\s*)?([^:=(\n]+)")


def display_path(path: Path) -> str:
    try:
        return path.resolve().relative_to(REPO_ROOT).as_posix()
    except ValueError:
        return path.as_posix()


def load_json(path: Path, what: str) -> dict:
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except OSError as exc:
        raise SystemExit(f"{what} ERROR: cannot read {path}: {exc}")
    except json.JSONDecodeError as exc:
        raise SystemExit(f"{what} ERROR: invalid JSON in {path}: {exc}")


def load_policy(path: Path) -> dict:
    policy = load_json(path, "POLICY")
    policy.setdefault("schema", 1)
    if not policy.get("package_root"):
        raise SystemExit(f"POLICY ERROR: {path} has no package_root")
    if not policy.get("layers"):
        raise SystemExit(f"POLICY ERROR: {path} has no layers")
    seen = {}
    for layer in policy["layers"]:
        name = layer.get("name")
        rank = layer.get("rank")
        packages = layer.get("packages")
        if not name or not isinstance(rank, int) or not isinstance(packages, list):
            raise SystemExit(f"POLICY ERROR: invalid layer entry in {path}: {layer!r}")
        for pkg in packages:
            if not isinstance(pkg, str):
                raise SystemExit(f"POLICY ERROR: non-string package in layer {name}: {pkg!r}")
            if pkg in seen:
                raise SystemExit(
                    f"POLICY ERROR: package {pkg!r} assigned to both {seen[pkg]} and {name}"
                )
            seen[pkg] = name
    rules = policy.setdefault("rules", {})
    deep = rules.setdefault("deep-import", {})
    if not isinstance(deep, dict):
        raise SystemExit("POLICY ERROR: rules.deep-import must be an object")
    deep.setdefault("max_cross_domain_subpackage_depth", 1)
    size = rules.setdefault("max-file-lines", {})
    if not isinstance(size, dict):
        raise SystemExit("POLICY ERROR: rules.max-file-lines must be an object")
    size.setdefault("limit", 800)
    policy.setdefault("ignore_imports", [])
    return policy


def package_domain(package: str, package_root: str):
    if package == package_root:
        return ""
    prefix = package_root + "."
    if package.startswith(prefix):
        return package[len(prefix):].split(".")[0]
    return None


def package_depth(package: str, package_root: str) -> int:
    if package == package_root:
        return 0
    prefix = package_root + "."
    if not package.startswith(prefix):
        return 0
    remainder = package[len(prefix):]
    return max(0, len(remainder.split(".")) - 1)


def is_ignored_import(import_path: str, ignored) -> bool:
    for entry in ignored:
        if import_path == entry or import_path.startswith(entry + "."):
            return True
    return False


def strip_kotlin_comments(text: str) -> str:
    """Remove // and /* */ comments while respecting string/char literals."""
    out = []
    index = 0
    length = len(text)
    state = "code"
    while index < length:
        char = text[index]
        if state == "block":
            if text.startswith("*/", index):
                state = "code"
                index += 2
            else:
                if char == "\n":
                    out.append("\n")
                index += 1
        elif state == "line":
            if char == "\n":
                state = "code"
                out.append("\n")
            index += 1
        elif state in ("string", "char"):
            out.append(char)
            if char == "\\" and index + 1 < length:
                out.append(text[index + 1])
                index += 2
                continue
            if (state == "string" and char == '"') or (state == "char" and char == "'"):
                state = "code"
            index += 1
        elif state == "raw":
            if text.startswith('"""', index):
                out.append('"""')
                index += 3
                state = "code"
                continue
            out.append(char)
            index += 1
        else:
            if text.startswith("//", index):
                state = "line"
                index += 2
            elif text.startswith("/*", index):
                state = "block"
                index += 2
            elif text.startswith('"""', index):
                state = "raw"
                out.append('"""')
                index += 3
            elif char == '"':
                state = "string"
                out.append(char)
                index += 1
            elif char == "'":
                state = "char"
                out.append(char)
                index += 1
            else:
                out.append(char)
                index += 1
    return "".join(out)


def extract_declaration_names(text: str) -> set:
    """Top-level Kotlin declaration names (column 0, comments stripped).

    Used only to resolve imports to declaring files for the cycle graph.
    Unknown/more exotic declarations fall back to package-level edges.
    """
    stripped = strip_kotlin_comments(text)
    names = set()
    for line in stripped.splitlines():
        if not line or line[0].isspace():
            continue
        for match in TYPE_DECL_RE.finditer(line):
            names.add(match.group(1))
        if "fun " in line or line.startswith("fun"):
            for match in FUN_DECL_RE.finditer(line):
                raw = match.group(1)
                identifiers = re.findall(r"[A-Za-z_]\w*", raw)
                if identifiers:
                    names.add(identifiers[-1])
        if "val " in line or "var " in line or line.startswith(("val ", "var ")):
            for match in VAL_DECL_RE.finditer(line):
                raw = match.group(1).split(" by ", 1)[0].strip()
                if "." in raw:
                    raw = raw.rsplit(".", 1)[1]
                identifiers = re.findall(r"[A-Za-z_]\w*", raw)
                if identifiers:
                    names.add(identifiers[0])
    return names


def resolve_target_package(import_path: str, known_packages) -> str:
    if import_path.endswith(".*"):
        parts = import_path[:-2].split(".")
        candidates = [".".join(parts[:i]) for i in range(len(parts), 0, -1)]
    else:
        parts = import_path.split(".")
        candidates = [".".join(parts[:i]) for i in range(len(parts) - 1, 0, -1)]
    for candidate in candidates:
        if candidate in known_packages:
            return candidate
    return None


def scan_sources(root: Path, policy: dict) -> dict:
    package_root = policy["package_root"]
    ignored = policy.get("ignore_imports", [])
    files = []
    package_files = defaultdict(set)
    for path in sorted(root.rglob("*.kt")):
        rel = path.relative_to(root).as_posix()
        text = path.read_text(encoding="utf-8", errors="replace")
        package_match = PACKAGE_RE.search(text)
        package = package_match.group(1) if package_match else None
        imports = IMPORT_RE.findall(text)
        lines = len(text.splitlines())
        files.append({
            "rel": rel,
            "path": path,
            "package": package,
            "imports": imports,
            "lines": lines,
            "text": text,
        })
        if package is not None:
            package_files[package].add(rel)

    declarations = defaultdict(set)
    for item in files:
        if item["package"] is None:
            continue
        for name in extract_declaration_names(item["text"]):
            declarations[(item["package"], name)].add(item["rel"])

    known_packages = set(package_files)
    edges = defaultdict(set)
    unresolved_internal = []
    fallback_imports = []
    for item in files:
        rel = item["rel"]
        for import_path in item["imports"]:
            if not import_path.startswith(package_root + ".") and import_path != package_root:
                continue
            if is_ignored_import(import_path, ignored):
                continue
            if import_path.endswith(".*"):
                target_pkg = resolve_target_package(import_path, known_packages)
                if target_pkg:
                    if import_path[:-2] != target_pkg:
                        unresolved_internal.append({"file": rel, "import": import_path})
                        continue
                    for target in package_files[target_pkg]:
                        if target != rel:
                            edges[rel].add(target)
                else:
                    unresolved_internal.append({"file": rel, "import": import_path})
                continue

            parts = import_path.split(".")
            resolved = False
            for index in range(len(parts), 1, -1):
                candidate_pkg = ".".join(parts[:index - 1])
                symbol = parts[index - 1]
                targets = declarations.get((candidate_pkg, symbol))
                if targets:
                    resolved = True
                    for target in targets:
                        if target != rel:
                            edges[rel].add(target)
                    break
            if resolved:
                continue
            target_pkg = resolve_target_package(import_path, known_packages)
            if target_pkg:
                remainder = import_path[len(target_pkg) + 1:] if import_path != target_pkg else ""
                if "." in remainder:
                    # The longest known package prefix still leaves an unknown
                    # package segment before the symbol: do not silently fall
                    # back to a shorter package (which could hide the target).
                    unresolved_internal.append({"file": rel, "import": import_path})
                    continue
                fallback_imports.append({"file": rel, "import": import_path, "package": target_pkg})
                for target in package_files[target_pkg]:
                    if target != rel:
                        edges[rel].add(target)
            else:
                unresolved_internal.append({"file": rel, "import": import_path})

    return {
        "root": root,
        "files": files,
        "package_files": dict(package_files),
        "known_packages": known_packages,
        "declarations": declarations,
        "edges": {k: sorted(v) for k, v in edges.items()},
        "unresolved_internal": unresolved_internal,
        "fallback_imports": fallback_imports,
    }


def strongly_connected_components(rels, edges) -> list:
    sys.setrecursionlimit(max(10000, len(rels) * 4))
    adjacency = {rel: set(edges.get(rel, ())) for rel in rels}
    index = 0
    stack = []
    on_stack = set()
    indices = {}
    lowlink = {}
    components = []

    def visit(node):
        nonlocal index
        indices[node] = lowlink[node] = index
        index += 1
        stack.append(node)
        on_stack.add(node)
        for neighbour in adjacency.get(node, ()):
            if neighbour not in indices:
                visit(neighbour)
                lowlink[node] = min(lowlink[node], lowlink[neighbour])
            elif neighbour in on_stack:
                lowlink[node] = min(lowlink[node], indices[neighbour])
        if lowlink[node] == indices[node]:
            component = []
            while True:
                member = stack.pop()
                on_stack.remove(member)
                component.append(member)
                if member == node:
                    break
            components.append(component)

    for rel in rels:
        if rel not in indices:
            visit(rel)
    return components


def analyze(scan: dict, policy: dict) -> dict:
    package_root = policy["package_root"]
    layer_map = {}
    for layer in policy["layers"]:
        for top in layer["packages"]:
            layer_map[top] = (layer["name"], layer["rank"])
    rules = policy["rules"]
    deep_limit = int(rules["deep-import"]["max_cross_domain_subpackage_depth"])
    size_limit = int(rules["max-file-lines"]["limit"])
    ignored = policy.get("ignore_imports", [])

    per_file = {rule: defaultdict(list) for rule in COUNT_RULES}
    known_packages = scan["known_packages"]

    for item in scan["files"]:
        rel = item["rel"]
        package = item["package"]
        domain = package_domain(package, package_root) if package else None
        if package is None or domain not in layer_map:
            per_file["unmanaged-package"][rel].append(
                f"package {package!r} is not mapped to a layer in architecture policy"
            )
            continue
        source_layer, source_rank = layer_map[domain]
        for import_path in item["imports"]:
            if is_ignored_import(import_path, ignored):
                continue
            if not import_path.startswith(package_root + "."):
                continue
            target_pkg = resolve_target_package(import_path, known_packages)
            if target_pkg is None:
                continue
            target_domain = package_domain(target_pkg, package_root)
            if target_domain is None or target_domain not in layer_map:
                continue
            if target_domain == domain:
                continue
            target_layer, target_rank = layer_map[target_domain]
            if target_rank > source_rank:
                per_file["layer-direction"][rel].append(
                    f"{domain} ({source_layer}) -> {target_domain} ({target_layer}) via {import_path}"
                )
            depth = package_depth(target_pkg, package_root)
            if depth > deep_limit:
                per_file["deep-import"][rel].append(
                    f"{import_path}: target subpackage depth {depth} > allowed {deep_limit}"
                )

    rels = [item["rel"] for item in scan["files"]]
    components = strongly_connected_components(rels, scan["edges"])
    cycles = sorted(
        (sorted(component) for component in components if len(component) > 1),
        key=lambda members: (len(members), members),
    )
    oversized = {
        item["rel"]: item["lines"]
        for item in scan["files"]
        if item["lines"] > size_limit
    }
    return {
        "per_file": {rule: {k: sorted(v) for k, v in per_file[rule].items()} for rule in COUNT_RULES},
        "cycles": cycles,
        "oversized": oversized,
        "layers": layer_map,
        "deep_limit": deep_limit,
        "size_limit": size_limit,
        "domains": sorted({d for d in (package_domain(item["package"], package_root)
                                       for item in scan["files"] if item["package"]) if d is not None}),
    }


def validate_exceptions(exceptions: list, today: date) -> list:
    errors = []
    seen_ids = set()
    seen_keys = set()
    for index, exc in enumerate(exceptions):
        if not isinstance(exc, dict):
            errors.append(f"exception #{index} is not an object")
            continue
        exc_id = exc.get("id")
        rule = exc.get("rule")
        paths = exc.get("paths")
        reason = exc.get("reason")
        if not isinstance(exc_id, str) or not exc_id:
            errors.append(f"exception #{index}: missing id")
        elif exc_id in seen_ids:
            errors.append(f"exception {exc_id}: duplicate id")
        else:
            seen_ids.add(exc_id)
        if rule not in ALL_RULES:
            errors.append(f"exception {exc_id}: unknown rule {rule!r}")
        if not isinstance(paths, list) or not paths or not all(isinstance(p, str) for p in paths):
            errors.append(f"exception {exc_id}: paths must be a non-empty list of strings")
            paths = []
        if not isinstance(reason, str) or not reason.strip():
            errors.append(f"exception {exc_id}: reason is required")
        if rule in COUNT_RULES:
            if len(paths) != 1:
                errors.append(f"exception {exc_id}: {rule} must target exactly one path")
            max_count = exc.get("max_count")
            if not isinstance(max_count, int) or max_count < 0:
                errors.append(f"exception {exc_id}: {rule} requires non-negative max_count")
        elif rule == "max-file-lines":
            if len(paths) != 1:
                errors.append(f"exception {exc_id}: max-file-lines must target exactly one path")
            max_lines = exc.get("max_lines")
            if not isinstance(max_lines, int) or max_lines < 1:
                errors.append(f"exception {exc_id}: max-file-lines requires positive max_lines")
        elif rule == "cycles":
            if len(paths) < 2:
                errors.append(f"exception {exc_id}: cycles exception needs at least two paths")
        if rule and paths:
            key = (rule, tuple(sorted(paths)))
            if key in seen_keys:
                errors.append(f"exception {exc_id}: duplicate exception for {rule} {paths}")
            seen_keys.add(key)
        expires = exc.get("expires")
        if expires is None:
            errors.append(f"exception {exc_id}: expires is required (ISO date)")
        elif not isinstance(expires, str):
            errors.append(f"exception {exc_id}: expires must be an ISO date")
        else:
            try:
                expiry = date.fromisoformat(expires)
            except ValueError:
                errors.append(f"exception {exc_id}: invalid expires date {expires!r}")
            else:
                if expiry < today:
                    errors.append(
                        f"exception {exc_id}: expired on {expires}; review and remove or renew it"
                    )
    return errors


def evaluate(analysis: dict, exceptions: list, today: date) -> dict:
    schema_errors = validate_exceptions(exceptions, today)
    violations = []
    matched = 0
    unused = 0

    def find_count_exception(rule: str, rel: str):
        found = [
            exc for exc in exceptions
            if exc.get("rule") == rule and exc.get("paths") == [rel]
        ]
        return found[0] if found else None

    for rule in COUNT_RULES:
        current = analysis["per_file"].get(rule, {})
        for rel in sorted(current):
            details = current[rel]
            exc = find_count_exception(rule, rel)
            allowed = int(exc.get("max_count", 0)) if exc else 0
            if len(details) > allowed:
                violations.append({
                    "rule": rule,
                    "paths": [rel],
                    "current": len(details),
                    "allowed": allowed,
                    "message": (
                        f"new {rule} violation(s)" if exc is None
                        else f"{rule} baseline count grew from {allowed} to {len(details)}"
                    ),
                    "details": details,
                })
            elif exc is not None and len(details) > 0:
                matched += 1
        for exc in exceptions:
            if exc.get("rule") != rule:
                continue
            paths = exc.get("paths") or []
            if len(paths) != 1:
                continue
            count = len(current.get(paths[0], []))
            if count == 0:
                unused += 1

    current_cycles = {tuple(cycle) for cycle in analysis["cycles"]}
    allowed_cycles = {}
    for exc in exceptions:
        if exc.get("rule") != "cycles":
            continue
        paths = exc.get("paths") or []
        allowed_cycles[tuple(sorted(paths))] = exc
    for cycle in sorted(current_cycles, key=lambda c: (len(c), c)):
        if cycle not in allowed_cycles:
            violations.append({
                "rule": "cycles",
                "paths": list(cycle),
                "current": 1,
                "allowed": 0,
                "message": "new import cycle (strongly connected component not in baseline)",
            })
        else:
            matched += 1
    for cycle, exc in allowed_cycles.items():
        if cycle not in current_cycles:
            unused += 1

    size_exceptions = {
        exc["paths"][0]: exc for exc in exceptions
        if exc.get("rule") == "max-file-lines" and len(exc.get("paths") or []) == 1
    }
    for rel, lines in sorted(analysis["oversized"].items()):
        exc = size_exceptions.get(rel)
        allowed = int(exc.get("max_lines", 0)) if exc else analysis["size_limit"]
        if lines > allowed:
            violations.append({
                "rule": "max-file-lines",
                "paths": [rel],
                "current": lines,
                "allowed": allowed,
                "message": (
                    f"new oversized file: {lines} lines > limit {analysis['size_limit']}"
                    if exc is None
                    else f"oversized file grew from ledger ceiling {allowed} to {lines} lines"
                ),
            })
        else:
            matched += 1
    for rel, exc in size_exceptions.items():
        if rel not in analysis["oversized"]:
            unused += 1

    by_rule = {rule: 0 for rule in ALL_RULES}
    for rule in ALL_RULES:
        by_rule[rule] = sum(1 for exc in exceptions if exc.get("rule") == rule)
    return {
        "violations": violations,
        "schema_errors": schema_errors,
        "matched_exceptions": matched,
        "unused_exceptions": unused,
        "exceptions_by_rule": by_rule,
    }


def changed_closure(scan: dict, root: Path, base_ref: str) -> dict:
    root = root.resolve()
    probe = subprocess.run(
        ["git", "-C", str(root), "rev-parse", "--show-toplevel"],
        capture_output=True, text=True,
    )
    if probe.returncode != 0:
        raise RuntimeError(f"not inside a git repository: {probe.stderr.strip()}")
    git_root = Path(probe.stdout.strip()).resolve()
    try:
        prefix = root.relative_to(git_root).as_posix()
    except ValueError as exc:
        raise RuntimeError(f"source root {root} is outside git root {git_root}: {exc}")
    check = subprocess.run(
        ["git", "-C", str(git_root), "cat-file", "-e", base_ref + "^{commit}"],
        capture_output=True, text=True,
    )
    if check.returncode != 0:
        raise RuntimeError(f"cannot resolve git base ref {base_ref!r}")

    changed = {}
    diff = subprocess.run(
        ["git", "-C", str(git_root), "diff", "--name-status", "--no-renames", base_ref, "--"],
        capture_output=True, text=True,
    )
    if diff.returncode != 0:
        raise RuntimeError(f"git diff failed: {diff.stderr.strip()}")
    for line in diff.stdout.splitlines():
        if not line.strip():
            continue
        parts = line.split("\t")
        status = parts[0]
        path = parts[-1]
        if prefix and not path.startswith(prefix + "/"):
            continue
        rel = path[len(prefix) + 1:] if prefix else path
        if rel.endswith(".kt"):
            changed[rel] = status

    others = subprocess.run(
        ["git", "-C", str(git_root), "ls-files", "--others", "--exclude-standard"],
        capture_output=True, text=True,
    )
    if others.returncode == 0:
        for path in others.stdout.splitlines():
            if prefix and not path.startswith(prefix + "/"):
                continue
            rel = path[len(prefix) + 1:] if prefix else path
            if rel.endswith(".kt"):
                changed.setdefault(rel, "??")

    reverse = defaultdict(set)
    for source, targets in scan["edges"].items():
        for target in targets:
            reverse[target].add(source)
    existing = {item["rel"] for item in scan["files"]}
    queue = [rel for rel in changed if rel in existing]
    closure = set(changed)
    for rel in queue:
        closure.add(rel)
    head = 0
    while head < len(queue):
        current = queue[head]
        head += 1
        for dependent in reverse.get(current, ()):
            if dependent not in closure:
                closure.add(dependent)
                queue.append(dependent)
    return {
        "from": base_ref,
        "changed_files": sorted(changed),
        "changed_status": dict(sorted(changed.items())),
        "closure": sorted(closure),
    }


def make_exceptions(analysis: dict, policy: dict, existing=None, closure=None) -> list:
    expires = policy.get("exception_expires")
    kept = []
    if existing is not None and closure is not None:
        for exc in existing.get("exceptions", []):
            paths = exc.get("paths") or []
            if any(path in closure for path in paths):
                continue
            kept.append(exc)

    def included(paths):
        return closure is None or any(path in closure for path in paths)

    fresh = []
    for rule in COUNT_RULES:
        for rel, details in sorted(analysis["per_file"].get(rule, {}).items()):
            if not details or not included([rel]):
                continue
            fresh.append({
                "rule": rule,
                "paths": [rel],
                "reason": RULE_REASONS[rule],
                "expires": expires,
                "max_count": len(details),
            })
    for cycle in analysis["cycles"]:
        if not included(cycle):
            continue
        fresh.append({
            "rule": "cycles",
            "paths": list(cycle),
            "reason": RULE_REASONS["cycles"],
            "expires": expires,
        })
    for rel, lines in sorted(analysis["oversized"].items()):
        if not included([rel]):
            continue
        fresh.append({
            "rule": "max-file-lines",
            "paths": [rel],
            "reason": RULE_REASONS["max-file-lines"],
            "expires": expires,
            "max_lines": lines,
        })

    used_ids = {exc.get("id") for exc in kept}
    existing_suffix = defaultdict(int)
    for exc_id in used_ids:
        match = re.search(r"-(\d+)$", str(exc_id))
        if match:
            existing_suffix[str(exc_id).rsplit("-", 1)[0]] = max(
                existing_suffix[str(exc_id).rsplit("-", 1)[0]], int(match.group(1))
            )
    fresh.sort(key=lambda e: (ALL_RULES.index(e["rule"]), e["paths"]))
    for exc in fresh:
        prefix = f"ARCH-{RULE_SHORT[exc['rule']]}"
        number = existing_suffix[prefix] + 1
        while f"{prefix}-{number:03d}" in used_ids:
            number += 1
        exc_id = f"{prefix}-{number:03d}"
        existing_suffix[prefix] = number
        used_ids.add(exc_id)
        exc["id"] = exc_id

    merged = kept + fresh
    merged.sort(key=lambda e: (
        ALL_RULES.index(e["rule"]) if e.get("rule") in ALL_RULES else len(ALL_RULES),
        e.get("paths", []),
        e.get("id", ""),
    ))
    return merged


def build_baseline_document(analysis: dict, policy: dict, existing, closure,
                            policy_path: Path) -> dict:
    today = date.today().isoformat()
    exceptions = make_exceptions(analysis, policy, existing, closure)
    counts = {rule: 0 for rule in ALL_RULES}
    for exc in exceptions:
        if exc.get("rule") in counts:
            counts[exc["rule"]] += 1
    doc = {
        "schema": 1,
        "created_at": (existing or {}).get("created_at", today),
        "updated_at": today,
        "reason": (
            "P-03 architecture legacy ledger: explicit exceptions for pre-existing "
            "layer/deep-import/cycle/size debt. The gate fails on any violation not "
            "listed here or exceeding its ceiling; entries may shrink, never grow "
            "without a reviewed baseline update. Exceptions expire so debt is revisited."
        ),
        "policy": display_path(policy_path),
        "exceptions": exceptions,
        "summary": {
            "total_exceptions": len(exceptions),
            "by_rule": counts,
        },
    }
    if closure is not None:
        doc["scoped_update"] = {
            "updated_for_changed_closure": sorted(closure),
        }
    return doc


def main() -> int:
    ap = argparse.ArgumentParser(description="[P-03] architecture policy checker")
    ap.add_argument("--root", type=Path, default=None,
                    help="Kotlin source root (default: policy root)")
    ap.add_argument("--policy", type=Path, default=DEFAULT_POLICY)
    ap.add_argument("--baseline", type=Path, default=None,
                    help="legacy exceptions ledger JSON (default: config/architecture/baseline.json)")
    ap.add_argument("--write-baseline", type=Path, default=None, metavar="PATH",
                    help="write/update a baseline JSON (scoped when --changed-from is given)")
    ap.add_argument("--changed-from", default=None, metavar="REV",
                    help="git base revision for changed closure/report or scoped baseline update")
    ap.add_argument("--json", action="store_true", help="machine-readable output")
    args = ap.parse_args()

    policy_path = args.policy
    if not policy_path.is_absolute() and not policy_path.exists():
        candidate = REPO_ROOT / policy_path
        if candidate.exists():
            policy_path = candidate
    policy = load_policy(policy_path)

    if args.root is not None:
        root = args.root.resolve()
    else:
        configured = Path(policy.get("root", "src/android/app/src/main/java"))
        root = configured if configured.is_absolute() else (REPO_ROOT / configured).resolve()

    scan = scan_sources(root, policy)
    analysis = analyze(scan, policy)

    changed = None
    if args.changed_from:
        try:
            changed = changed_closure(scan, root, args.changed_from)
        except RuntimeError as exc:
            message = f"ARCHITECTURE ERROR: changed closure failed: {exc}"
            if args.json:
                print(json.dumps({"status": "failed", "error": message}, ensure_ascii=False, indent=2))
            else:
                print(message, file=sys.stderr)
            return 1

    closure = set(changed["closure"]) if changed else None
    baseline_path = args.baseline
    if baseline_path is not None:
        if not baseline_path.is_absolute() and not baseline_path.exists():
            candidate = REPO_ROOT / baseline_path
            if candidate.exists():
                baseline_path = candidate

    if args.write_baseline is not None:
        existing = None
        if closure is not None and args.write_baseline.exists():
            existing = load_json(args.write_baseline, "BASELINE")
        elif closure is not None and baseline_path is not None and baseline_path.exists():
            existing = load_json(baseline_path, "BASELINE")
        doc = build_baseline_document(analysis, policy, existing, closure, policy_path)
        args.write_baseline.parent.mkdir(parents=True, exist_ok=True)
        args.write_baseline.write_text(
            json.dumps(doc, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        baseline_path = args.write_baseline
        if not args.json:
            print(
                f"wrote architecture baseline: {args.write_baseline} "
                f"({len(doc['exceptions'])} exceptions"
                + (", scoped to changed closure" if closure is not None else "")
                + ")"
            )

    exceptions = []
    if baseline_path is not None:
        if not baseline_path.exists():
            message = f"BASELINE ERROR: cannot read {baseline_path}: file does not exist"
            if args.json:
                print(json.dumps({"status": "failed", "error": message}, ensure_ascii=False, indent=2))
            else:
                print(message, file=sys.stderr)
            return 1
        baseline_doc = load_json(baseline_path, "BASELINE")
        exceptions = baseline_doc.get("exceptions", [])
        if not isinstance(exceptions, list):
            message = f"BASELINE ERROR: {baseline_path}: exceptions must be a list"
            if args.json:
                print(json.dumps({"status": "failed", "error": message}, ensure_ascii=False, indent=2))
            else:
                print(message, file=sys.stderr)
            return 1

    evaluation = evaluate(analysis, exceptions, date.today())
    for item in scan["unresolved_internal"]:
        evaluation["violations"].append({
            "rule": "unresolved-import",
            "paths": [item["file"]],
            "current": 1,
            "allowed": 0,
            "message": (
                "internal import does not resolve to a known scanned package/symbol: "
                f"{item['import']}"
            ),
        })
    failed = bool(evaluation["violations"] or evaluation["schema_errors"])
    report = {
        "status": "failed" if failed else "ok",
        "files_scanned": len(scan["files"]),
        "packages": len(scan["package_files"]),
        "domains": analysis["domains"],
        "rules": {
            "layer-direction": True,
            "deep-import": {"max_cross_domain_subpackage_depth": analysis["deep_limit"]},
            "cycles": True,
            "max-file-lines": {"limit": analysis["size_limit"]},
            "unmanaged-package": True,
        },
        "baseline": baseline_path.as_posix() if baseline_path is not None else None,
        "baseline_exceptions": len(exceptions),
        "exceptions_by_rule": evaluation["exceptions_by_rule"],
        "matched_exceptions": evaluation["matched_exceptions"],
        "unused_exceptions": evaluation["unused_exceptions"],
        "violations": evaluation["violations"],
        "schema_errors": evaluation["schema_errors"],
        "cycles": analysis["cycles"],
        "oversized_files": len(analysis["oversized"]),
        "unresolved_internal_imports": scan["unresolved_internal"],
        "fallback_imports": scan["fallback_imports"],
        "changed": changed,
    }

    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        exception_summary = ", ".join(
            f"{rule}={evaluation['exceptions_by_rule'][rule]}" for rule in ALL_RULES
        )
        print(
            f"architecture policy: 5 rules, {len(scan['files'])} .kt files, "
            f"{len(scan['package_files'])} packages, {len(analysis['domains'])} domains; "
            f"max-file-lines={analysis['size_limit']}"
        )
        if baseline_path is not None:
            print(
                f"baseline: {len(exceptions)} exceptions ({exception_summary}); "
                f"matched={evaluation['matched_exceptions']}, "
                f"unused={evaluation['unused_exceptions']}"
            )
        if changed is not None:
            print(
                f"changed-from {changed['from']}: changed_files={len(changed['changed_files'])}, "
                f"closure={len(changed['closure'])}"
            )
        print(
            f"graph: cycles={len(analysis['cycles'])}, oversized={len(analysis['oversized'])}, "
            f"unresolved_internal_imports={len(scan['unresolved_internal'])}, "
            f"fallback_package_imports={len(scan['fallback_imports'])}"
        )
        if not failed:
            print(
                f"architecture OK: 0 new violations; {evaluation['matched_exceptions']} "
                f"legacy exception(s) matched"
            )

    if failed:
        if not args.json:
            print(
                f"architecture FAILED: {len(evaluation['violations'])} new violation(s), "
                f"{len(evaluation['schema_errors'])} schema error(s)",
                file=sys.stderr,
            )
            for violation in evaluation["violations"]:
                print(
                    f"  [{violation['rule']}] {', '.join(violation['paths'])}: "
                    f"{violation['message']}",
                    file=sys.stderr,
                )
                for detail in violation.get("details", [])[:10]:
                    print(f"      {detail}", file=sys.stderr)
            for error in evaluation["schema_errors"]:
                print(f"  [baseline] {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
