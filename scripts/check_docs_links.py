#!/usr/bin/env python3
"""[P-08] Documentation link checker (DQ-025).

Scans Markdown files under --root (excluding generated directories and
fixtures), ignores links in fenced/inline code and external schemes, and fails
if a local Markdown link/image or reference definition points to a missing
file. No network access; no APK/device dependency.
"""
from __future__ import annotations

import argparse
import re
import sys
import urllib.parse
from pathlib import Path

import git_policy

REPO_ROOT = Path(__file__).resolve().parent.parent
SKIP_DIRS = {".git", "build", ".gradle", "target", "node_modules", "__pycache__"}
INLINE_LINK = re.compile(r"!?\[[^\]]*\]\(([^)\n]+)\)")
REFERENCE_DEF = re.compile(r"^[ \t]{0,3}\[[^\]]+\]:[ \t]*(\S+)", re.M)
HTML_LINK = re.compile(r"""(?:href|src)[ \t]*=[ \t]*["']([^"']+)["']""", re.I)
SCHEME = re.compile(r"^[A-Za-z][A-Za-z0-9+.-]*:")
FENCED = re.compile(r"(?ms)^[ \t]*(```|~~~).*?^[ \t]*\1[ \t]*$")
CODE_SPAN = re.compile(r"`+[^`\n]*`+")


def markdown_files(root: Path) -> list:
    # In a git repository the superproject's tracked Markdown is the source of
    # truth: third-party files inside checked-out submodules (deps/ish/...)
    # belong to their own repositories and must not fail this gate.
    top = git_policy.run_git(root, "rev-parse", "--show-toplevel", check=False)
    if top.returncode == 0:
        try:
            top_path = Path(top.stdout.strip()).resolve()
        except OSError:
            top_path = None
        if top_path == root.resolve():
            listed = git_policy.run_git(
                root, "ls-files", "-z", "--", "*.md", check=False
            )
            if listed.returncode == 0:
                files = []
                for rel in listed.stdout.split("\0"):
                    if not rel:
                        continue
                    path = root / rel
                    if path.is_file():
                        files.append(path)
                return sorted(files)

    files = []
    for path in root.rglob("*.md"):
        if any(part in SKIP_DIRS for part in path.relative_to(root).parts):
            continue
        if path.is_file():
            files.append(path)
    return sorted(files)


def strip_code(text: str) -> str:
    text = FENCED.sub("", text)
    return CODE_SPAN.sub("", text)


def extract_targets(text: str) -> list:
    cleaned = strip_code(text)
    targets = []
    for pattern in (INLINE_LINK, REFERENCE_DEF, HTML_LINK):
        for match in pattern.finditer(cleaned):
            targets.append(match.group(1).strip())
    return targets


def normalize_url(raw: str) -> str:
    if raw.startswith("<") and ">" in raw:
        return raw[1:raw.index(">")].strip()
    parts = raw.split()
    return parts[0] if parts else ""


def is_local(url: str) -> bool:
    if not url or url.startswith("#") or url.startswith("//"):
        return False
    if SCHEME.match(url):
        return False
    return True


def check_links(root: Path):
    errors = []
    checked = 0
    files = markdown_files(root)
    for source in files:
        text = source.read_text(encoding="utf-8")
        for raw in extract_targets(text):
            url = normalize_url(raw)
            if not is_local(url):
                continue
            checked += 1
            path_part = urllib.parse.unquote(
                url.split("#", 1)[0].split("?", 1)[0]
            )
            if not path_part:
                continue
            if path_part.startswith("/"):
                target = root / path_part.lstrip("/")
            else:
                target = source.parent / path_part
            if not target.exists():
                errors.append(
                    f"{source.relative_to(root)}: broken link {raw!r} "
                    f"(missing {target.relative_to(root)})"
                )
    return files, checked, errors


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=REPO_ROOT)
    args = parser.parse_args()
    root = args.root.resolve()
    files, checked, errors = check_links(root)
    if errors:
        for error in errors:
            print(f"ERROR: {error}", file=sys.stderr)
        print(f"docs link check FAILED ({len(errors)} broken link(s))", file=sys.stderr)
        return 1
    print(f"docs link check OK: {len(files)} markdown files, {checked} local links checked")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
