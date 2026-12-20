#!/usr/bin/env python3
"""[P-39] Regression tests for scripts/check_secrets.py."""
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / "scripts" / "check_secrets.py"


class TestCheckSecrets(unittest.TestCase):
    def run_check(self, root: Path):
        return subprocess.run(
            [sys.executable, str(SCRIPT), "--root", str(root)],
            capture_output=True,
            text=True,
        )

    def test_clean_tree_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "src").mkdir()
            (root / "src" / "main.kt").write_text(
                "val message = \"normal diagnostic line 12345\"\n", encoding="utf-8"
            )
            result = self.run_check(root)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("secret scan OK: 1 text files scanned", result.stdout)

    def test_provider_and_cloud_tokens_are_reported_without_full_value(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            secret = "sk-" + "a1B2" * 6
            (root / "config.txt").write_text(f"token={secret}\n", encoding="utf-8")
            result = self.run_check(root)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("openai-anthropic-key", result.stderr)
            self.assertNotIn(secret, result.stderr)
            self.assertIn("secret scan FAILED (1 finding(s))", result.stderr)

    def test_github_google_aws_slack_gitlab_and_stripe_shapes_are_found(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            values = [
                "ghp_" + "A" * 24,
                "AIza" + "B" * 35,
                "AKIA" + "C" * 16,
                "xoxb-" + "D" * 12,
                "glpat-" + "e" * 24,
                "sk_live_" + "f" * 24,
            ]
            (root / "secrets.env").write_text(
                "\n".join(f"VALUE_{i}={value}" for i, value in enumerate(values)) + "\n",
                encoding="utf-8",
            )
            result = self.run_check(root)
            self.assertNotEqual(result.returncode, 0)
            for name in (
                "github-token",
                "google-api-key",
                "aws-access-key",
                "slack-token",
                "gitlab-token",
                "stripe-secret",
            ):
                self.assertIn(name, result.stderr)

    def test_x_minis_token_and_private_key_marker_are_found(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "headers.txt").write_text(
                "x-minis-token: " + "abc" * 4 + "\n" + "-----BEGIN " + "EC PRIVATE KEY-----\n",
                encoding="utf-8",
            )
            result = self.run_check(root)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("minis-debug-token", result.stderr)
            self.assertIn("private-key", result.stderr)

    def test_exact_redaction_fixture_allowlist_is_narrow(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixture_token = "sk-" + "abcdef0123456789abcdef"
            fixture = (
                root
                / "src/android/app/src/test/java/com/openminis/app/logging/SecretRedactionTest.kt"
            )
            fixture.parent.mkdir(parents=True)
            fixture.write_text(f'val x = "{fixture_token}"\n', encoding="utf-8")
            result = self.run_check(root)
            self.assertEqual(result.returncode, 0, result.stderr)
            # Same token in another file is still reported.
            (root / "other.txt").write_text(
                f'val x = "{fixture_token}"\n', encoding="utf-8"
            )
            result = self.run_check(root)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("other.txt", result.stderr)

    def test_repository_passes(self):
        result = self.run_check(REPO_ROOT)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("secret scan OK", result.stdout)


if __name__ == "__main__":
    unittest.main()
