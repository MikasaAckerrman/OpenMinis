#!/usr/bin/env python3
"""[P-08] Regression tests for push/HEAD guard, freshness/default branch guard."""
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
PUSH_GUARD = REPO_ROOT / "scripts" / "check_push_guard.py"
FRESHNESS = REPO_ROOT / "scripts" / "check_workspace_freshness.py"


def clean_env(extra=None):
    env = dict(os.environ)
    for key in list(env):
        if key.startswith("GIT_"):
            env.pop(key, None)
    if extra:
        env.update(extra)
    return env


def git(repo: Path, *args, env=None):
    result = subprocess.run(
        ["git", "-C", str(repo), *args],
        capture_output=True,
        text=True,
        env=clean_env(env),
    )
    if result.returncode != 0:
        raise AssertionError(f"git {' '.join(args)} failed: {result.stderr}")
    return result.stdout.strip()


def init_repo(tmp: Path) -> Path:
    repo = tmp / "repo"
    repo.mkdir()
    git(repo, "init", "-q")
    git(repo, "symbolic-ref", "HEAD", "refs/heads/main")
    git(repo, "config", "user.email", "test@example.com")
    git(repo, "config", "user.name", "Test")
    (repo / "README.md").write_text("initial\n", encoding="utf-8")
    git(repo, "add", "README.md")
    git(repo, "commit", "-q", "-m", "initial")
    return repo


def commit_file(repo: Path, name: str, text: str, message: str) -> str:
    (repo / name).write_text(text, encoding="utf-8")
    git(repo, "add", name)
    git(repo, "commit", "-q", "-m", message)
    return git(repo, "rev-parse", "HEAD")


class TestPushGuard(unittest.TestCase):
    def run_guard(self, repo, *args, stdin=None, env=None):
        return subprocess.run(
            [sys.executable, str(PUSH_GUARD), "--root", str(repo), *map(str, args)],
            input=stdin,
            capture_output=True,
            text=True,
            env=clean_env(env),
        )

    def test_clean_repo_target_head_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = init_repo(Path(tmp))
            result = self.run_guard(repo, "--target", "HEAD", "--strict-untracked")
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("push guard OK", result.stdout)

    def test_dirty_tracked_worktree_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = init_repo(Path(tmp))
            (repo / "README.md").write_text("changed\n", encoding="utf-8")
            result = self.run_guard(repo)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("dirty worktree", result.stderr)

    def test_unknown_untracked_fails_but_known_debug_path_is_allowed(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = init_repo(Path(tmp))
            (repo / "notes.txt").write_text("x\n", encoding="utf-8")
            result = self.run_guard(repo)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("notes.txt", result.stderr)
            (repo / "notes.txt").unlink()

            debug_skill = repo / "src/android/app/src/debug/assets/debug-skill/SKILL.md"
            debug_skill.parent.mkdir(parents=True)
            debug_skill.write_text("# debug\n", encoding="utf-8")
            allowed = self.run_guard(repo)
            self.assertEqual(allowed.returncode, 0, allowed.stderr)
            strict = self.run_guard(repo, "--strict-untracked")
            self.assertNotEqual(strict.returncode, 0)
            self.assertIn("SKILL.md", strict.stderr)

    def test_target_not_head_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = init_repo(Path(tmp))
            first = git(repo, "rev-parse", "HEAD")
            commit_file(repo, "next.txt", "next\n", "next")
            result = self.run_guard(repo, "--target", first)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("is not HEAD", result.stderr)

    def test_pre_push_stdin_requires_head_sha(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = init_repo(Path(tmp))
            old_sha = git(repo, "rev-parse", "HEAD")
            commit_file(repo, "next.txt", "next\n", "next")
            new_head = git(repo, "rev-parse", "HEAD")
            self.assertEqual(len(old_sha), 40)
            self.assertEqual(len(new_head), 40)
            ok = self.run_guard(
                repo,
                "--pre-push",
                stdin=f"refs/heads/main {new_head} refs/heads/main {'0' * 40}\n",
            )
            self.assertEqual(ok.returncode, 0, ok.stderr)
            bad = self.run_guard(
                repo,
                "--pre-push",
                stdin=f"refs/heads/main {old_sha} refs/heads/main {'0' * 40}\n",
            )
            self.assertNotEqual(bad.returncode, 0)
            self.assertIn("is not HEAD", bad.stderr)

    def test_hostile_git_env_is_sanitized(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = init_repo(Path(tmp))
            result = self.run_guard(
                repo,
                env={"GIT_DIR": "/nonexistent/git-dir", "GIT_WORK_TREE": "/nonexistent/tree"},
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("push guard OK", result.stdout)


class TestFreshnessGuard(unittest.TestCase):
    def run_freshness(self, repo, env=None):
        return subprocess.run(
            [sys.executable, str(FRESHNESS), "--root", str(repo)],
            capture_output=True,
            text=True,
            env=clean_env(env),
        )

    def test_default_branch_uses_remote_head_and_one_resolver(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = init_repo(Path(tmp))
            head = git(repo, "rev-parse", "HEAD")
            git(repo, "update-ref", "refs/remotes/origin/main", head)
            git(repo, "update-ref", "refs/remotes/origin/staging", head)
            git(repo, "symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/staging")
            result = self.run_freshness(repo)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("default branch 'staging' (origin/staging)", result.stdout)

    def test_override_and_behind_detection(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = init_repo(Path(tmp))
            base = git(repo, "rev-parse", "HEAD")
            git(repo, "update-ref", "refs/remotes/origin/main", base)
            git(repo, "checkout", "-q", "-b", "feature")
            commit_file(repo, "feature.txt", "feature\n", "feature work")
            git(repo, "checkout", "-q", "main")
            newer = commit_file(repo, "main.txt", "main\n", "main work")
            git(repo, "update-ref", "refs/remotes/origin/main", newer)
            git(repo, "checkout", "-q", "feature")
            behind = self.run_freshness(repo)
            self.assertNotEqual(behind.returncode, 0)
            self.assertIn("behind default branch 'main'", behind.stderr)
            self.assertIn("by 1 commit", behind.stderr)

            git(repo, "update-ref", "refs/remotes/origin/release", base)
            override = self.run_freshness(repo, env={"MINIS_DEFAULT_BRANCH": "release"})
            self.assertEqual(override.returncode, 0, override.stderr)
            self.assertIn("default branch 'release' (origin/release)", override.stdout)
            self.assertIn("ahead by 1, behind by 0", override.stdout)


if __name__ == "__main__":
    unittest.main()
