#!/usr/bin/env python3
"""[P-08] Push/CI guard: clean worktree and target=HEAD (DQ-016).

The script verifies:
  * the worktree has no tracked changes and no unknown untracked files;
  * the checked target revision is exactly the current HEAD;
  * in `--pre-push` mode every non-deletion ref on stdin points at HEAD
    (the standard pre-push hook protocol supplies
    `<local-ref> <local-sha> <remote-ref> <remote-sha>` lines on stdin).

Git repository-location environment variables are sanitized by git_policy so
a hook or test cannot redirect the check to another repository.
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import git_policy

REPO_ROOT = Path(__file__).resolve().parent.parent
# Known pre-existing untracked generated asset in this workspace (P-00).
# Tracked changes and all other untracked files still fail the guard.
DEFAULT_ALLOWED_UNTRACKED = ("src/android/app/src/debug/",)


def parse_porcelain(output: str, allowed_untracked=()) -> list:
    errors = []
    for line in output.splitlines():
        if not line.strip():
            continue
        status = line[:2]
        path = line[3:] if len(line) > 3 else ""
        if status == "??" and any(
            path == prefix.rstrip("/") or path.startswith(prefix)
            for prefix in allowed_untracked
        ):
            continue
        errors.append(f"dirty worktree: {status} {path}")
    return errors


def worktree_errors(root: Path, allowed_untracked=(), env=None) -> list:
    result = git_policy.run_git(
        root,
        "status",
        "--porcelain=v1",
        "--untracked-files=all",
        env=env,
    )
    return parse_porcelain(result.stdout, allowed_untracked)


def rev_parse(root: Path, revision: str, env=None) -> str:
    result = git_policy.run_git(
        root,
        "rev-parse",
        "--verify",
        f"{revision}^{{commit}}",
        env=env,
    )
    return result.stdout.strip()


def pre_push_errors(lines, head: str) -> list:
    errors = []
    for raw in lines:
        line = raw.strip()
        if not line:
            continue
        parts = line.split()
        if len(parts) != 4:
            errors.append(f"malformed pre-push line: {line}")
            continue
        local_ref, local_sha, _remote_ref, _remote_sha = parts
        if set(local_sha) == {"0"}:
            continue
        if local_sha != head:
            errors.append(
                f"push target {local_ref} ({local_sha[:12]}) is not HEAD ({head[:12]})"
            )
    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=REPO_ROOT)
    parser.add_argument("--target", default="HEAD", help="commit/ref expected to equal HEAD")
    parser.add_argument(
        "--pre-push",
        action="store_true",
        help="read pre-push ref lines from stdin and require every local SHA == HEAD",
    )
    parser.add_argument(
        "--allow-untracked",
        action="append",
        default=[],
        metavar="PREFIX",
        help="additional allowed untracked path prefix",
    )
    parser.add_argument(
        "--strict-untracked",
        action="store_true",
        help="disable the built-in pre-existing debug-skill untracked exception",
    )
    args, _unknown = parser.parse_known_args()
    root = args.root.resolve()

    allowed = list(args.allow_untracked)
    if not args.strict_untracked:
        allowed = list(DEFAULT_ALLOWED_UNTRACKED) + allowed

    errors = []
    try:
        head = rev_parse(root, "HEAD")
        if args.pre_push:
            errors.extend(pre_push_errors(sys.stdin, head))
            target_label = f"pre-push refs == HEAD {head[:12]}"
        else:
            target_sha = rev_parse(root, args.target)
            if target_sha != head:
                errors.append(
                    f"target {args.target} ({target_sha[:12]}) is not HEAD ({head[:12]})"
                )
            target_label = f"target={args.target} == HEAD {head[:12]}"
        errors.extend(worktree_errors(root, allowed))
    except RuntimeError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    if errors:
        for error in errors:
            print(f"ERROR: {error}", file=sys.stderr)
        print(f"push guard FAILED ({len(errors)} error(s))", file=sys.stderr)
        return 1

    print(f"[P-08] push guard OK: worktree clean; {target_label}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
