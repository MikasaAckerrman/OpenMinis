#!/usr/bin/env python3
"""[P-08] Shared Git policy helpers for gate scripts (DQ-016/DQ-017).

One source of truth for:
  * sanitized Git environment: hook/test GIT_DIR, GIT_WORK_TREE and related
    variables must not redirect a guard to another repository;
  * default branch resolution: explicit MINIS_DEFAULT_BRANCH override, then
    the remote HEAD symbolic ref (origin, then mirror), then main/master
    remote-tracking refs.
"""
from __future__ import annotations

import os
import subprocess
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
REMOTE_PRIORITY = ("origin", "mirror")
BRANCH_FALLBACKS = ("main", "master")
GIT_ENV_TO_CLEAR = (
    "GIT_DIR",
    "GIT_WORK_TREE",
    "GIT_INDEX_FILE",
    "GIT_OBJECT_DIRECTORY",
    "GIT_ALTERNATE_OBJECT_DIRECTORIES",
    "GIT_COMMON_DIR",
    "GIT_NAMESPACE",
    "GIT_PREFIX",
    "GIT_SUPER_PREFIX",
)


def clean_git_env(env=None):
    """Return a copy of the environment without repository-location overrides."""
    result = dict(os.environ if env is None else env)
    for key in GIT_ENV_TO_CLEAR:
        result.pop(key, None)
    return result


def run_git(root, *args, check=True, env=None, input_text=None):
    """Run git in `root` with repository-location env variables removed."""
    result = subprocess.run(
        ["git", "-C", str(root), *args],
        input=input_text,
        capture_output=True,
        text=True,
        env=clean_git_env(env),
    )
    if check and result.returncode != 0:
        detail = result.stderr.strip() or result.stdout.strip() or f"exit {result.returncode}"
        raise RuntimeError(f"git {' '.join(args)} failed: {detail}")
    return result


def resolve_default_branch(root, env=None, remotes=REMOTE_PRIORITY):
    """Resolve the default branch name from one documented priority list."""
    source_env = os.environ if env is None else env
    override = source_env.get("MINIS_DEFAULT_BRANCH", "").strip()
    if override:
        return override

    for remote in remotes:
        ref = run_git(
            root,
            "symbolic-ref",
            "--quiet",
            f"refs/remotes/{remote}/HEAD",
            check=False,
            env=source_env,
        )
        if ref.returncode == 0:
            value = ref.stdout.strip()
            prefix = f"refs/remotes/{remote}/"
            if value.startswith(prefix):
                branch = value[len(prefix):]
                if branch:
                    return branch

    for remote in remotes:
        for branch in BRANCH_FALLBACKS:
            probe = run_git(
                root,
                "show-ref",
                "--verify",
                "--quiet",
                f"refs/remotes/{remote}/{branch}",
                check=False,
                env=source_env,
            )
            if probe.returncode == 0:
                return branch

    return BRANCH_FALLBACKS[0]


def default_ref(root, env=None, remotes=REMOTE_PRIORITY):
    """Return the remote-tracking ref for the resolved default branch."""
    branch = resolve_default_branch(root, env=env, remotes=remotes)
    for remote in remotes:
        probe = run_git(
            root,
            "show-ref",
            "--verify",
            "--quiet",
            f"refs/remotes/{remote}/{branch}",
            check=False,
            env=env,
        )
        if probe.returncode == 0:
            return f"{remote}/{branch}"
    # Explicit override may name a local branch or a full ref.
    return branch
