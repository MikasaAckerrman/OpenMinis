#!/usr/bin/env python3
"""[P-39] Regression tests for scripts/check_redaction_results.py."""
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / "scripts" / "check_redaction_results.py"
SUITES = (
    "com.openminis.app.logging.SecretRedactionTest",
    "com.openminis.app.auth.OAuthLogRedactionTest",
)


class TestCheckRedactionResults(unittest.TestCase):
    def run_check(self, junit_dir: Path):
        return subprocess.run(
            [sys.executable, str(SCRIPT), "--junit-dir", str(junit_dir)],
            capture_output=True,
            text=True,
        )

    def write_suite(self, junit_dir: Path, name: str, *, tests: int = 5,
                    failures: int = 0, errors: int = 0, skipped: int = 0):
        junit_dir.mkdir(parents=True, exist_ok=True)
        (junit_dir / f"TEST-{name}.xml").write_text(
            f'<testsuite name="{name}" tests="{tests}" failures="{failures}" '
            f'errors="{errors}" skipped="{skipped}"/>\n',
            encoding="utf-8",
        )

    def test_all_redaction_suites_pass(self):
        with tempfile.TemporaryDirectory() as tmp:
            junit = Path(tmp)
            for suite in SUITES:
                self.write_suite(junit, suite)
            result = self.run_check(junit)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("redaction tests gate OK", result.stdout)
            self.assertIn("SecretRedactionTest=5", result.stdout)
            self.assertIn("OAuthLogRedactionTest=5", result.stdout)

    def test_missing_suite_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            junit = Path(tmp)
            self.write_suite(junit, SUITES[0])
            result = self.run_check(junit)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("redaction suite result is missing", result.stderr)

    def test_failure_error_skip_and_zero_tests_fail(self):
        with tempfile.TemporaryDirectory() as tmp:
            junit = Path(tmp)
            self.write_suite(junit, SUITES[0], failures=1)
            self.write_suite(junit, SUITES[1], tests=0, skipped=1)
            result = self.run_check(junit)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("failures=1", result.stderr)
            self.assertIn("no tests were executed", result.stderr)
            self.assertIn("skipped=1", result.stderr)


if __name__ == "__main__":
    unittest.main()
