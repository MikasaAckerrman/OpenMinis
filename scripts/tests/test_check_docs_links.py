#!/usr/bin/env python3
"""[P-08] Regression tests for scripts/check_docs_links.py."""
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / "scripts" / "check_docs_links.py"


class TestDocsLinks(unittest.TestCase):
    def run_check(self, root: Path):
        return subprocess.run(
            [sys.executable, str(SCRIPT), "--root", str(root)],
            capture_output=True,
            text=True,
        )

    def test_clean_fixture_ignores_external_anchor_and_code_blocks(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            docs = root / "docs"
            docs.mkdir()
            (docs / "b.md").write_text("# B\n", encoding="utf-8")
            (docs / "a.md").write_text(
                "# A\n\n"
                "[ok](b.md) [ext](https://example.com/x) [anchor](#a)\n"
                "[dir](.)\n"
                "`[inline](missing-inline.md)`\n\n"
                "```markdown\n[fenced](missing-fenced.md)\n```\n",
                encoding="utf-8",
            )
            result = self.run_check(root)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("docs link check OK: 2 markdown files", result.stdout)

    def test_broken_relative_link_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "README.md").write_text("[bad](missing.md)\n", encoding="utf-8")
            result = self.run_check(root)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("broken link 'missing.md'", result.stderr)
            self.assertIn("missing missing.md", result.stderr)

    def test_broken_image_and_reference_definition_fail(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "docs").mkdir()
            (root / "docs" / "a.md").write_text(
                "![shot](../assets/nope.png)\n\n[ref]: ../nowhere.md\n",
                encoding="utf-8",
            )
            result = self.run_check(root)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("nope.png", result.stderr)
            self.assertIn("nowhere.md", result.stderr)
            self.assertIn("2 broken link(s)", result.stderr)

    def test_repository_docs_pass(self):
        result = self.run_check(REPO_ROOT)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("docs link check OK", result.stdout)

    def test_git_repo_scans_only_tracked_markdown(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "README.md").write_text("[ok](b.md)\n", encoding="utf-8")
            (root / "b.md").write_text("# B\n", encoding="utf-8")
            for args in (
                ["init", "-q"],
                ["config", "user.email", "test@example.com"],
                ["config", "user.name", "Test"],
                ["add", "README.md", "b.md"],
                ["commit", "-q", "-m", "init"],
            ):
                subprocess.run(["git", "-C", str(root), *args], check=True,
                               capture_output=True, text=True)
            third_party = root / "third_party"
            third_party.mkdir()
            (third_party / "broken.md").write_text(
                "[bad](missing.md)\n", encoding="utf-8"
            )
            result = self.run_check(root)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("docs link check OK: 2 markdown files", result.stdout)


if __name__ == "__main__":
    unittest.main()
