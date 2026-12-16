#!/usr/bin/env python3
"""[P-05] Test manifest checker, orphan detector and doc renderer.

Reads `config/tests/manifest.json`, verifies every registered suite's file and
test counts against the current tree, checks that no tracked/live test file
lives outside a registered suite (orphans), verifies critical-path links, and
can render `docs/TEST_MANIFEST.md` from the manifest.

The manifest is the single registry of test suites: every test file must have a
declared runner, including explicitly non-executed suites (device/G2 and
iOS/macOS) that must be reported as [НП], never as green.
"""
import argparse
import json
import os
import re
import sys
import xml.etree.ElementTree as ET
from datetime import date
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_MANIFEST = "config/tests/manifest.json"
DOC_PATH = "docs/TEST_MANIFEST.md"

IGNORE_DIRS = {
    ".git",
    ".gradle",
    "build",
    "target",
    "node_modules",
    "deps",
    ".idea",
}

COUNT_PATTERNS = {
    "kotlin-junit": re.compile(r"@Test\b"),
    "python-unittest": re.compile(r"(?m)^\s*def\s+test_\w+\s*\("),
    "rust-cargo": re.compile(r"#\[(?:tokio::)?test\]"),
    "swift-xctest": re.compile(r"\bfunc\s+test\w*\s*\("),
}


def load_manifest(path: Path) -> dict:
    try:
        doc = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise ValueError(f"cannot read manifest {path}: {exc}")
    if not isinstance(doc, dict) or not isinstance(doc.get("suites"), list):
        raise ValueError(f"{path}: manifest must be an object with a suites list")
    return doc


def suite_files(root: Path, suite: dict) -> list:
    base = root / suite["root"]
    if not base.is_dir():
        raise ValueError(f"suite {suite['id']}: root does not exist: {suite['root']}")
    pattern = suite.get("glob", "**/*.kt")
    return sorted(path for path in base.glob(pattern) if path.is_file())


def count_suite(root: Path, suite: dict) -> dict:
    kind = suite.get("kind")
    pattern = COUNT_PATTERNS.get(kind)
    if pattern is None:
        raise ValueError(f"suite {suite['id']}: unknown kind {kind!r}")
    files = suite_files(root, suite)
    tests = 0
    for path in files:
        tests += len(pattern.findall(path.read_text(encoding="utf-8", errors="replace")))
    return {"files": len(files), "tests": tests}


def is_under(rel: str, suite_root: str) -> bool:
    root = suite_root.rstrip("/")
    return rel == root or rel.startswith(root + "/")


def iter_tree_files(root: Path):
    root = root.resolve()
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = sorted(d for d in dirnames if d not in IGNORE_DIRS)
        for filename in sorted(filenames):
            path = Path(dirpath) / filename
            yield path.relative_to(root).as_posix(), path


def find_orphans(root: Path, suites: list) -> list:
    suite_roots = [suite["root"].rstrip("/") for suite in suites]
    orphans = []
    for rel, path in iter_tree_files(root):
        if any(is_under(rel, suite_root) for suite_root in suite_roots):
            continue
        reason = None
        if rel.endswith(".kt") and (
            "/src/test/" in f"/{rel}" or "/src/androidTest/" in f"/{rel}"
        ):
            reason = "Kotlin test outside registered suite roots"
        elif rel.endswith(".swift") and (
            "/Tests/" in f"/{rel}" or rel.rsplit("/", 1)[-1].endswith("Tests.swift")
        ):
            reason = "Swift test outside registered suite roots"
        elif rel.endswith(".py") and (
            rel.rsplit("/", 1)[-1].startswith("test_")
            or rel.rsplit("/", 1)[-1].endswith("_test.py")
        ):
            reason = "Python test outside registered suite roots"
        elif rel.endswith(".rs"):
            try:
                text = path.read_text(encoding="utf-8", errors="replace")
            except OSError:
                text = ""
            if re.search(r"#\[(?:tokio::)?test\]", text):
                reason = "Rust test outside registered suite roots"
        if reason:
            orphans.append(f"{rel}: {reason}")
    return orphans


def validate_critical_paths(root: Path, manifest: dict) -> list:
    errors = []
    for entry in manifest.get("critical_paths", []):
        scenario = entry.get("scenario", "<unnamed>")
        tests = entry.get("tests") or []
        if not tests:
            errors.append(f"critical path {scenario!r}: no test paths listed")
            continue
        for test_path in tests:
            if any(ch in test_path for ch in "*?["):
                matches = list(root.glob(test_path))
            else:
                matches = [root / test_path] if (root / test_path).is_file() else []
            if not matches:
                errors.append(
                    f"critical path {scenario!r}: missing test path {test_path}"
                )
    for item in manifest.get("auxiliary", []):
        for path in item.get("paths", []):
            if not (root / path).is_file():
                errors.append(
                    f"auxiliary {item.get('id', '<unnamed>')}: missing path {path}"
                )
    return errors


def read_junit(junit_dir: Path) -> dict:
    files = sorted(junit_dir.glob("TEST-*.xml"))
    if not files:
        raise ValueError(f"no TEST-*.xml reports in {junit_dir}")
    suites = tests = failures = errors = skipped = 0
    for path in files:
        root = ET.parse(path).getroot()
        suites += 1
        tests += int(root.attrib.get("tests", 0))
        failures += int(root.attrib.get("failures", 0))
        errors += int(root.attrib.get("errors", 0))
        skipped += int(root.attrib.get("skipped", 0))
    return {
        "suites": suites,
        "tests": tests,
        "failures": failures,
        "errors": errors,
        "skipped": skipped,
    }


def validate_manifest(root: Path, manifest: dict, junit_dir=None) -> tuple:
    errors = []
    computed = {}
    for suite in manifest.get("suites", []):
        suite_id = suite.get("id", "<unnamed>")
        try:
            counts = count_suite(root, suite)
        except ValueError as exc:
            errors.append(str(exc))
            continue
        computed[suite_id] = counts
        if counts["files"] != suite.get("files"):
            errors.append(
                f"suite {suite_id}: files={counts['files']} != manifest {suite.get('files')} "
                "(run scripts/check_test_manifest.py --update)"
            )
        if counts["tests"] != suite.get("tests"):
            errors.append(
                f"suite {suite_id}: tests={counts['tests']} != manifest {suite.get('tests')} "
                "(run scripts/check_test_manifest.py --update)"
            )

    errors.extend(f"orphan: {item}" for item in find_orphans(root, manifest.get("suites", [])))
    errors.extend(validate_critical_paths(root, manifest))

    junit = None
    if junit_dir is not None:
        try:
            junit = read_junit(junit_dir)
        except (OSError, ET.ParseError, ValueError) as exc:
            errors.append(f"JUnit XML summary failed: {exc}")
        else:
            jvm_suite = next(
                (s for s in manifest.get("suites", []) if s.get("id") == "android-jvm"),
                None,
            )
            if jvm_suite is not None and junit["tests"] != jvm_suite.get("tests"):
                errors.append(
                    f"JUnit XML reports {junit['tests']} tests but android-jvm manifest "
                    f"records {jvm_suite.get('tests')}"
                )
            if junit["failures"] or junit["errors"]:
                errors.append(
                    f"JUnit XML reports failures={junit['failures']} errors={junit['errors']}"
                )
    return errors, computed, junit


def not_run_suites(manifest: dict) -> list:
    return [
        suite
        for suite in manifest.get("suites", [])
        if suite.get("execution") != "full"
    ]


def render_doc(manifest: dict, computed: dict) -> str:
    lines = [
        "# Test manifest (P-05)",
        "",
        "<!-- generated from config/tests/manifest.json by scripts/check_test_manifest.py --write-doc -->",
        "",
        "Single registry of Minis test suites. Counts below are verified against the",
        "tree by `scripts/check_test_manifest.py`; CI also prints the actual counts from",
        "the JUnit XML report and lists every suite that is not executed.",
        "",
    ]
    updated = manifest.get("updated_at")
    if updated:
        lines.extend([f"Manifest snapshot: `{updated}`.", ""])

    policy = manifest.get("policy", {})
    lines.extend(["## Policy", ""])
    for key in sorted(policy):
        value = policy[key]
        if isinstance(value, bool):
            value = "yes" if value else "no"
        lines.append(f"- `{key}`: {value}")
    lines.append("")

    lines.extend(
        [
            "## Suites",
            "",
            "| Suite | Paths | Files | Tests | Execution | CI job | Status | Local command |",
            "|---|---|---:|---:|---|---|---|---|",
        ]
    )
    for suite in manifest.get("suites", []):
        suite_id = suite["id"]
        counts = computed.get(suite_id, {})
        files = counts.get("files", suite.get("files"))
        tests = counts.get("tests", suite.get("tests"))
        paths = f"`{suite['root']}/{suite.get('glob', '**/*')}`"
        execution = suite.get("execution", "full")
        status = suite.get("status", "run")
        command = suite.get("command", "").replace("|", "\\|")
        lines.append(
            f"| `{suite_id}` — {suite.get('name', '')} | {paths} | {files} | {tests} | "
            f"{execution} | {suite.get('ci_job', '')} | {status} | `{command}` |"
        )
    lines.append("")

    auxiliary = manifest.get("auxiliary", [])
    if auxiliary:
        lines.extend(
            [
                "## Auxiliary checks",
                "",
                "| ID | Name | Files | Execution | CI job | Command |",
                "|---|---|---:|---|---|---|",
            ]
        )
        for item in auxiliary:
            paths = "<br>".join(f"`{p}`" for p in item.get("paths", []))
            command = item.get("command", "").replace("|", "\\|")
            lines.append(
                f"| `{item['id']}` | {item.get('name', '')} ({paths}) | "
                f"{len(item.get('paths', []))} | {item.get('execution', 'full')} | "
                f"{item.get('ci_job', '')} | `{command}` |"
            )
        lines.append("")

    lines.extend(["## Not run / absent suites (explicit `[НП]`, not green)", ""])
    for suite in not_run_suites(manifest):
        lines.append(
            f"- `{suite['id']}` — {suite.get('name', '')}: **{suite.get('status', 'not-run')}** — "
            f"{suite.get('reason', '')}"
        )
    for item in manifest.get("absent", []):
        lines.append(
            f"- `{item['id']}` — {item.get('name', '')}: **{item.get('status', 'absent')}** — "
            f"{item.get('reason', '')}"
        )
    lines.append("")

    lines.extend(["## Critical-path coverage matrix", ""])
    lines.extend(
        [
            "| Critical path | Required test files | Status | Note |",
            "|---|---|---|---|",
        ]
    )
    for entry in manifest.get("critical_paths", []):
        tests = "<br>".join(f"`{p}`" for p in entry.get("tests", []))
        lines.append(
            f"| {entry.get('scenario', '')} | {tests} | "
            f"{entry.get('status', '')} | {entry.get('note', '')} |"
        )
    lines.append("")

    smoke = manifest.get("device_smoke", {})
    if smoke:
        lines.extend(
            [
                "## Device smoke (only under G2)",
                "",
                f"- **Status:** {smoke.get('status', '[НП]')}",
                f"- **Scenario:** {smoke.get('scenario', '')}",
                f"- **Expected:** {smoke.get('expected', '')}",
            ]
        )
        for step in smoke.get("steps", []):
            lines.append(f"  1. {step}")
        if smoke.get("reason"):
            lines.append(f"- **Reason:** {smoke['reason']}")
        lines.append("")

    lines.extend(
        [
            "## Commands",
            "",
            "```bash",
            "# verify manifest counts, orphan tests, critical-path links and doc sync",
            "python3 scripts/check_test_manifest.py --check-doc",
            "",
            "# refresh recorded counts after adding/removing tests (reviewed commit)",
            "python3 scripts/check_test_manifest.py --update",
            "python3 scripts/check_test_manifest.py --write-doc docs/TEST_MANIFEST.md",
            "",
            "# local JVM run (clone variant; no APK)",
            "scripts/test_all.sh",
            "```",
            "",
        ]
    )
    return "\n".join(lines)


def print_summary(manifest: dict, computed: dict, junit: dict = None) -> None:
    suites = manifest.get("suites", [])
    total_files = sum(computed.get(s["id"], {}).get("files", 0) for s in suites)
    total_tests = sum(computed.get(s["id"], {}).get("tests", 0) for s in suites)
    lines = [
        f"TEST MANIFEST: suites={len(suites)} files={total_files} tests={total_tests}",
    ]
    for suite in suites:
        suite_id = suite["id"]
        counts = computed.get(suite_id, {})
        lines.append(
            f"  {suite_id}: files={counts.get('files')} tests={counts.get('tests')} "
            f"execution={suite.get('execution')} ci={suite.get('ci_job')} status={suite.get('status')}"
        )
    if junit is not None:
        lines.append(
            "JVM actual JUnit XML: suites={suites} tests={tests} failures={failures} "
            "errors={errors} skipped={skipped}".format(**junit)
        )
    unrun = [s["id"] for s in not_run_suites(manifest)]
    lines.append("NOT RUN (explicit): " + (", ".join(unrun) if unrun else "none"))
    absent = [item["id"] for item in manifest.get("absent", [])]
    if absent:
        lines.append("ABSENT: " + ", ".join(absent))
    text = "\n".join(lines)
    print(text)

    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary_path:
        with open(summary_path, "a", encoding="utf-8") as fh:
            fh.write("### Test manifest (P-05)\n\n```\n")
            fh.write(text)
            fh.write("\n```\n")


def main() -> int:
    parser = argparse.ArgumentParser(description="[P-05] Test manifest checker")
    parser.add_argument("--root", type=Path, default=REPO_ROOT)
    parser.add_argument("--manifest", default=DEFAULT_MANIFEST)
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--update", action="store_true")
    parser.add_argument("--write-doc", type=Path, default=None, metavar="PATH")
    parser.add_argument("--check-doc", action="store_true")
    parser.add_argument("--summary", action="store_true")
    parser.add_argument("--junit-dir", type=Path, default=None)
    args = parser.parse_args()

    root = args.root.resolve()
    manifest_path = args.manifest
    if not Path(manifest_path).is_absolute():
        manifest_path = root / manifest_path
    manifest_path = Path(manifest_path)

    try:
        manifest = load_manifest(manifest_path)
    except ValueError as exc:
        print(f"TEST MANIFEST ERROR: {exc}", file=sys.stderr)
        return 1

    if not any([args.check, args.update, args.write_doc, args.check_doc, args.summary, args.junit_dir]):
        args.check = True

    if args.update:
        try:
            for suite in manifest.get("suites", []):
                counts = count_suite(root, suite)
                suite["files"] = counts["files"]
                suite["tests"] = counts["tests"]
        except ValueError as exc:
            print(f"TEST MANIFEST ERROR: {exc}", file=sys.stderr)
            return 1
        manifest["updated_at"] = date.today().isoformat()
        manifest_path.write_text(
            json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        print(f"updated test manifest counts: {manifest_path}")

    junit_dir = None
    if args.junit_dir is not None:
        junit_dir = args.junit_dir
        if not junit_dir.is_absolute():
            junit_dir = root / junit_dir

    errors, computed, junit = validate_manifest(root, manifest, junit_dir)

    if args.write_doc is not None:
        doc_path = args.write_doc
        if not doc_path.is_absolute():
            doc_path = root / doc_path
        doc_path.parent.mkdir(parents=True, exist_ok=True)
        doc_path.write_text(render_doc(manifest, computed), encoding="utf-8")
        print(f"wrote test manifest doc: {doc_path}")

    if args.check_doc:
        doc_path = root / DOC_PATH
        expected = render_doc(manifest, computed)
        try:
            actual = doc_path.read_text(encoding="utf-8")
        except OSError as exc:
            errors.append(f"cannot read {DOC_PATH}: {exc}")
        else:
            if actual != expected:
                errors.append(
                    f"{DOC_PATH} is out of date; run "
                    "python3 scripts/check_test_manifest.py --write-doc docs/TEST_MANIFEST.md"
                )

    if args.summary or args.check or args.check_doc or args.junit_dir is not None:
        print_summary(manifest, computed, junit)

    if errors:
        print(f"TEST MANIFEST FAILED: {len(errors)} error(s)", file=sys.stderr)
        for error in errors:
            print(f"  {error}", file=sys.stderr)
        return 1

    if args.check or args.check_doc or args.junit_dir is not None:
        print("test manifest OK")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
