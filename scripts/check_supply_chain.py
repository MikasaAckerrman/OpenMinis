#!/usr/bin/env python3
"""[P-39] Supply-chain pin gate: SHA-pinned GitHub Actions, Gradle wrapper
checksum, checksum-verified dependency downloads and pinned native binaries.

No network access and no APK/device dependency. Fails closed when a pin is
missing, a download script contains an unpinned host or does not invoke the
shared SHA-256 verification helper, or a tracked jniLibs file is not pinned.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import subprocess
import sys
import urllib.parse
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_PINS = Path("config/supply-chain/pins.json")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
ACTION_USE_RE = re.compile(r"^\s*-?\s*uses:\s*([^\s#]+)")
USE_SHA_RE = re.compile(r"^[^@]+@[0-9a-f]{40}$")
URL_RE = re.compile(r"https?://[^\s\"'<>]+")
URL_ASSIGN_RE = re.compile(r"(?i)\b[^\s=]*url[^\s=]*\s*=")
NATIVE_SEARCH_KT = "src/android/app/src/main/java/com/openminis/app/sandbox/NativeSearch.kt"


def load_pins(root: Path, pins_path: Path | None = None) -> dict:
    path = pins_path or (root / DEFAULT_PINS)
    return json.loads(path.read_text(encoding="utf-8"))


def workflow_files(root: Path) -> list[Path]:
    workflows = root / ".github" / "workflows"
    if not workflows.is_dir():
        return []
    return sorted(
        p for p in workflows.iterdir() if p.is_file() and p.suffix in (".yml", ".yaml")
    )


def check_workflow_pins(root: Path) -> tuple[int, list[str]]:
    errors: list[str] = []
    count = 0
    for path in workflow_files(root):
        for lineno, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            stripped = line.lstrip()
            if stripped.startswith("#"):
                continue
            match = ACTION_USE_RE.match(line)
            if not match:
                continue
            target = match.group(1).strip().strip("\"'")
            if target.startswith("./") or target.startswith("docker://"):
                # Local actions are not referenced here; docker images must be
                # pinned by digest in the image reference itself.
                if target.startswith("docker://") and "@sha256:" not in target:
                    errors.append(
                        f"{path.relative_to(root)}:{lineno}: docker action is not digest-pinned: {target}"
                    )
                continue
            count += 1
            if "@" not in target or not USE_SHA_RE.match(target):
                errors.append(
                    f"{path.relative_to(root)}:{lineno}: GitHub Action is not pinned to a 40-char commit SHA: {target}"
                )
    return count, errors


def parse_properties(path: Path) -> dict[str, str]:
    props: dict[str, str] = {}
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        props[key.strip()] = value.strip().replace("\\:", ":")
    return props


def check_gradle_wrapper(root: Path, pins: dict) -> list[str]:
    errors: list[str] = []
    wrapper = pins.get("gradle_wrapper", {})
    version = wrapper.get("version", "")
    expected = wrapper.get("sha256", "")
    rel = wrapper.get("file", "")
    if not version or not SHA256_RE.match(expected) or not rel:
        return ["pins.json: gradle_wrapper entry is incomplete or has an invalid sha256"]
    path = root / rel
    if not path.is_file():
        return [f"{rel}: Gradle wrapper properties file is missing"]
    props = parse_properties(path)
    url = props.get("distributionUrl", "")
    actual = props.get("distributionSha256Sum", "").lower()
    if f"gradle-{version}-bin.zip" not in url:
        errors.append(
            f"{rel}: distributionUrl does not point at pinned Gradle {version}: {url!r}"
        )
    if not SHA256_RE.match(actual):
        errors.append(
            f"{rel}: distributionSha256Sum is missing or not a 64-char lowercase SHA-256"
        )
    elif actual != expected:
        errors.append(
            f"{rel}: distributionSha256Sum mismatch (expected {expected}, got {actual})"
        )
    return errors


def url_host(url: str) -> str:
    return urllib.parse.urlsplit(url).netloc.lower()


def check_downloads(root: Path, pins: dict) -> tuple[int, list[str]]:
    errors: list[str] = []
    entries = pins.get("downloads", [])
    if not entries:
        return 0, ["pins.json: downloads list is empty"]
    allowed_hosts: dict[str, set[str]] = {}
    for entry in entries:
        ident = entry.get("id", "<unnamed>")
        url = entry.get("url", "")
        sha = entry.get("sha256", "").lower()
        script_rel = entry.get("script", "")
        if not url or not script_rel or not SHA256_RE.match(sha):
            errors.append(f"pins.json: download entry {ident} is incomplete or has an invalid sha256")
            continue
        script = root / script_rel
        if not script.is_file():
            errors.append(f"{script_rel}: script for {ident} is missing")
            continue
        text = script.read_text(encoding="utf-8")
        if sha not in text.lower():
            errors.append(f"{script_rel}: pinned SHA-256 for {ident} is not embedded in the script")
        if "verify_sha256" not in text:
            errors.append(f"{script_rel}: does not call verify_sha256 for {ident}")
        host = url_host(url)
        if host not in text.lower():
            errors.append(f"{script_rel}: download host {host!r} for {ident} is not referenced")
        allowed_hosts.setdefault(script_rel, set()).add(host)

    # Any curl download in deps/*.sh or scripts/prepare_*.sh must be covered by
    # a pin entry; no ad-hoc unpinned host may appear.
    candidates = sorted((root / "deps").glob("*.sh")) if (root / "deps").is_dir() else []
    candidates += sorted((root / "scripts").glob("prepare_*.sh"))
    for script in candidates:
        rel = script.relative_to(root).as_posix()
        text = script.read_text(encoding="utf-8")
        for lineno, line in enumerate(text.splitlines(), 1):
            stripped = line.lstrip()
            if stripped.startswith("#"):
                continue
            if "curl " not in line and "curl\t" not in line and not line.rstrip().endswith("curl"):
                if not URL_ASSIGN_RE.search(line):
                    continue
            for match in URL_RE.finditer(line):
                host = url_host(match.group(0).rstrip("\\"))
                if rel not in allowed_hosts:
                    errors.append(
                        f"{rel}:{lineno}: download URL host {host!r} has no entry in pins.json"
                    )
                elif host not in allowed_hosts[rel]:
                    errors.append(
                        f"{rel}:{lineno}: unapproved download host {host!r} (pinned hosts: {sorted(allowed_hosts[rel])})"
                    )
    return len(entries), errors


def tracked_jnilibs(root: Path) -> list[Path]:
    try:
        top = subprocess.run(
            ["git", "-C", str(root), "rev-parse", "--show-toplevel"],
            capture_output=True,
            text=True,
            check=False,
        )
    except OSError:
        top = None
    if top and top.returncode == 0 and Path(top.stdout.strip()).resolve() == root.resolve():
        listed = subprocess.run(
            ["git", "-C", str(root), "ls-files", "-z", "--", "src/android/app/src/main/jniLibs"],
            capture_output=True,
            check=False,
        )
        if listed.returncode == 0:
            files = []
            for rel in listed.stdout.decode("utf-8", "replace").split("\0"):
                if rel:
                    path = root / rel
                    if path.is_file():
                        files.append(path)
            return sorted(files)
    base = root / "src/android/app/src/main/jniLibs"
    return sorted(p for p in base.rglob("*") if p.is_file()) if base.is_dir() else []


def check_native_binaries(root: Path, pins: dict) -> tuple[int, list[str]]:
    errors: list[str] = []
    entries = pins.get("native_binaries", [])
    by_path = {}
    for entry in entries:
        rel = entry.get("path", "")
        sha = entry.get("sha256", "").lower()
        if not rel or not SHA256_RE.match(sha):
            errors.append(f"pins.json: native binary entry {rel or '<unnamed>'} has an invalid sha256")
            continue
        by_path[rel] = entry
        path = root / rel
        if not path.is_file():
            errors.append(f"{rel}: pinned native binary is missing")
            continue
        actual = hashlib.sha256(path.read_bytes()).hexdigest()
        if actual != sha:
            errors.append(f"{rel}: SHA-256 mismatch (pinned {sha}, actual {actual})")
        const_name = entry.get("runtime_constant")
        if const_name:
            source = root / NATIVE_SEARCH_KT
            pattern = re.compile(rf'const\s+val\s+{re.escape(const_name)}\s*=\s*"([0-9a-f]{{64}})"')
            match = pattern.search(source.read_text(encoding="utf-8")) if source.is_file() else None
            if not match:
                errors.append(f"{NATIVE_SEARCH_KT}: runtime constant {const_name} is missing")
            elif match.group(1) != sha:
                errors.append(
                    f"{NATIVE_SEARCH_KT}: {const_name}={match.group(1)} does not match pinned sha256 {sha}"
                )
    for path in tracked_jnilibs(root):
        rel = path.relative_to(root).as_posix()
        if rel not in by_path:
            errors.append(f"{rel}: native binary has no pin entry in pins.json")
    return len(entries), errors


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=REPO_ROOT)
    parser.add_argument("--pins", type=Path, default=None)
    args = parser.parse_args()
    root = args.root.resolve()
    try:
        pins = load_pins(root, args.pins)
    except (OSError, ValueError) as exc:
        print(f"ERROR: cannot load supply-chain pins: {exc}", file=sys.stderr)
        return 1
    actions, errors = check_workflow_pins(root)
    errors += check_gradle_wrapper(root, pins)
    downloads, download_errors = check_downloads(root, pins)
    errors += download_errors
    binaries, binary_errors = check_native_binaries(root, pins)
    errors += binary_errors
    if errors:
        for error in errors:
            print(f"ERROR: {error}", file=sys.stderr)
        print(f"supply-chain pin check FAILED ({len(errors)} error(s))", file=sys.stderr)
        return 1
    print(
        "supply-chain pin check OK: "
        f"{actions} action uses pinned, wrapper {pins['gradle_wrapper']['version']} checksum, "
        f"{downloads} downloads checksum-verified, {binaries} native binaries pinned"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
