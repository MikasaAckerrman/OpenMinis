#!/usr/bin/env python3
"""[P-08] Workspace freshness guard with one default-branch source (DQ-017).

The default branch comes exclusively from git_policy.resolve_default_branch:
MINIS_DEFAULT_BRANCH override -> remote HEAD symbolic ref -> main/master
remote-tracking ref. Freshness fails when the current HEAD is behind that
default ref. A shallow clone without a merge-base is reported as `[НП]`
(unknown) instead of being mistaken for a stale or fresh workspace.
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import git_policy

REPO_ROOT = Path(__file__).resolve().parent.parent


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=REPO_ROOT)
    args = parser.parse_args()
    root = args.root.resolve()

    try:
        branch = git_policy.resolve_default_branch(root)
        ref = git_policy.default_ref(root)
        git_policy.run_git(root, "rev-parse", "--verify", f"{ref}^{{commit}}")
        head = git_policy.run_git(root, "rev-parse", "HEAD").stdout.strip()
        shallow = (
            git_policy.run_git(root, "rev-parse", "--is-shallow-repository")
            .stdout.strip()
            .lower()
            == "true"
        )
        merge_base = git_policy.run_git(root, "merge-base", ref, "HEAD", check=False)
        if merge_base.returncode != 0:
            if shallow:
                print(
                    f"[P-08] freshness unknown [НП]: default branch '{branch}' "
                    f"({ref}) has no merge-base with HEAD {head[:12]} in a shallow clone"
                )
                return 0
            print(
                f"ERROR: default branch '{branch}' ({ref}) has unrelated history "
                f"with HEAD {head[:12]}",
                file=sys.stderr,
            )
            return 1
        behind = int(
            git_policy.run_git(root, "rev-list", "--count", f"HEAD..{ref}")
            .stdout.strip()
            or "0"
        )
        ahead = int(
            git_policy.run_git(root, "rev-list", "--count", f"{ref}..HEAD")
            .stdout.strip()
            or "0"
        )
    except RuntimeError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    if behind:
        print(
            f"ERROR: workspace is behind default branch '{branch}' ({ref}) by "
            f"{behind} commit(s); merge or rebase before pushing",
            file=sys.stderr,
        )
        return 1

    print(
        f"[P-08] freshness OK: default branch '{branch}' ({ref}); "
        f"HEAD {head[:12]} ahead by {ahead}, behind by 0"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
