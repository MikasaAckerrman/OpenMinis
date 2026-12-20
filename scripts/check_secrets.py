#!/usr/bin/env python3
"""[P-39] High-confidence secret scan for tracked repository text files.

Runs in CI (push / pull_request / weekly schedule) and locally with no external
service. Scans git-tracked text files (or the directory tree outside git) for
high-confidence credential shapes only: provider API keys, GitHub/Slack/GitLab
tokens, AWS access key IDs, Google OAuth client secrets and Minis debug tokens.
Deliberately not a generic entropy/key=value scanner: false positives on
diagnostic text and test fixtures are worse than a narrow, reviewed rule set.
"""
from __future__ import annotations

import argparse
import hashlib
import re
import subprocess
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
SKIP_DIRS = {".git", "build", ".gradle", "target", "node_modules", "__pycache__"}
MAX_BYTES = 5 * 1024 * 1024

PATTERNS = {
    "private-key": re.compile(r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----"),
    "openai-anthropic-key": re.compile(
        r"(?<![A-Za-z0-9])sk-[A-Za-z0-9_-]{20,}"
    ),
    "github-token": re.compile(
        r"(?<![A-Za-z0-9])(?:gh[pousr]|github_pat)_[A-Za-z0-9_]{20,}"
    ),
    "aws-access-key": re.compile(r"(?<![A-Z0-9])AKIA[0-9A-Z]{16}(?![A-Z0-9])"),
    "google-api-key": re.compile(
        r"(?<![A-Za-z0-9])AIza[0-9A-Za-z_-]{35}(?![A-Za-z0-9])"
    ),
    "google-oauth-secret": re.compile(
        r"(?<![A-Za-z0-9])GOCSPX-[A-Za-z0-9_-]{20,}"
    ),
    "slack-token": re.compile(r"(?<![A-Za-z0-9])xox[baprs]-[A-Za-z0-9-]{10,}"),
    "gitlab-token": re.compile(r"(?<![A-Za-z0-9])glpat-[A-Za-z0-9_-]{20,}"),
    "huggingface-token": re.compile(r"(?<![A-Za-z0-9])hf_[A-Za-z0-9]{20,}"),
    "stripe-secret": re.compile(
        r"(?<![A-Za-z0-9])sk_(?:live|test)_[A-Za-z0-9]{16,}"
    ),
    "minis-debug-token": re.compile(
        r"(?i)x-minis-token[\"']?\s*[:=]\s*([A-Za-z0-9._-]{8,})"
    ),
}

# Exact-fingerprint allowlist. Entries are path + SHA-256 of the matched value
# (never a whole-file exclusion, and raw test/real values are not duplicated
# here), so a changed or newly added credential is still reported.
# Test fixtures intentionally exercise redaction/scanner behavior; the three
# Google OAuth entries are pre-existing shared client secrets with "placeholder"
# comments, kept unchanged under the P-39 "do not touch real tokens" rule.
# Rotation/removal of those OAuth values is an owner action.
ALLOWLIST_SHA256 = {
    (
        "src/android/app/src/test/java/com/openminis/app/data/EnvVarRedactorTest.kt",
        "5d2ff8fc3334da752bb148c0c0322e8b7a0707d119d6e860a51504438a401a2b",
    ),
    (
        "src/android/app/src/test/java/com/openminis/app/logging/SecretRedactionTest.kt",
        "e861b2eab679927cfa36fe256e9deb1969b0468ad0744d61064f9d188333aec6",
    ),
    (
        "src/android/app/src/test/java/com/openminis/app/logging/SecretRedactionTest.kt",
        "06160e9707c7d786d868a9e9fe4475b9e6019df9357acd7a96f8e33b4e13be0b",
    ),
    (
        "src/android/app/src/test/java/com/openminis/app/logging/SecretRedactionTest.kt",
        "5d2224982d2c24b415287664983eef3710274f6771c7333256a52fff32f5d625",
    ),
    (
        "src/android/app/src/test/java/com/openminis/app/logging/SecretRedactionTest.kt",
        "2626751f82c87592e557daece149fe0487f14bc5237e416f66efae85643b1dad",
    ),
    (
        "src/android/app/src/test/java/com/openminis/app/logging/SecretRedactionTest.kt",
        "47f69ea8ffd376323290e4159b74f0f38bd8dfb881df870b782594f3c8642176",
    ),
    (
        "src/android/app/src/test/java/com/openminis/app/logging/SecretRedactionTest.kt",
        "4fd0ad92b37391f9620c6a4409ee390bc2112886faf22279dbc603841f143e18",
    ),
    (
        "src/android/app/src/test/java/com/openminis/app/tools/ToolResultCapIntegrationTest.kt",
        "f8663fa904cc13e6c2b5636e7b5a1f37c7165db570700c5d7cfa04804ceed621",
    ),
    (
        "src/android/app/src/main/java/com/openminis/app/auth/GeminiOAuthManager.kt",
        "4fefcc20f3fd6c3524115846271c2ae7b46bd4af5847b81f7cd8c1777132fd74",
    ),
    (
        "src/ios/Providers/Antigravity/OAuth/AntigravityOAuthManager.swift",
        "4fefcc20f3fd6c3524115846271c2ae7b46bd4af5847b81f7cd8c1777132fd74",
    ),
    (
        "src/ios/Providers/Gemini/OAuth/GeminiOAuthManager.swift",
        "4fefcc20f3fd6c3524115846271c2ae7b46bd4af5847b81f7cd8c1777132fd74",
    ),
}


def tracked_files(root: Path) -> list[Path]:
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
            ["git", "-C", str(root), "ls-files", "-z"],
            capture_output=True,
            check=False,
        )
        if listed.returncode == 0:
            files = []
            for rel in listed.stdout.decode("utf-8", "replace").split("\0"):
                if not rel:
                    continue
                path = root / rel
                if path.is_file():
                    files.append(path)
            return sorted(files)
    files = []
    for path in root.rglob("*"):
        if not path.is_file():
            continue
        if any(part in SKIP_DIRS for part in path.relative_to(root).parts):
            continue
        files.append(path)
    return sorted(files)


def mask_value(value: str) -> str:
    if len(value) <= 8:
        return "***"
    return f"{value[:4]}…{value[-2:]}"


def scan_file(path: Path, rel: str) -> list[tuple[str, int, str]]:
    data = path.read_bytes()
    if not data or len(data) > MAX_BYTES or b"\0" in data[:4096]:
        return []
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError:
        return []
    findings: list[tuple[str, int, str]] = []
    for lineno, line in enumerate(text.splitlines(), 1):
        for name, pattern in PATTERNS.items():
            match = pattern.search(line)
            if not match:
                continue
            value = match.group(1) if match.lastindex else match.group(0)
            value_hash = hashlib.sha256(value.encode("utf-8")).hexdigest()
            if (rel, value_hash) in ALLOWLIST_SHA256:
                continue
            findings.append((name, lineno, value))
    return findings


def scan(root: Path) -> tuple[int, list[str]]:
    files = 0
    findings: list[str] = []
    for path in tracked_files(root):
        rel = path.relative_to(root).as_posix()
        files += 1
        for name, lineno, value in scan_file(path, rel):
            findings.append(f"{rel}:{lineno}: {name} ({mask_value(value)})")
    return files, findings


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=REPO_ROOT)
    args = parser.parse_args()
    root = args.root.resolve()
    files, findings = scan(root)
    if findings:
        for finding in findings:
            print(f"ERROR: possible secret: {finding}", file=sys.stderr)
        print(f"secret scan FAILED ({len(findings)} finding(s))", file=sys.stderr)
        return 1
    print(f"secret scan OK: {files} text files scanned, 0 findings")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
