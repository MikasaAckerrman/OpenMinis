#!/usr/bin/env python3
"""[P-03] Regression tests for scripts/check_dangerous_patterns.py.

Each gate test proves both directions: clean fixture passes, artificial
violation fails; baseline is count-based and line-shift independent.
"""
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / "scripts" / "check_dangerous_patterns.py"


class TestDangerousPatternsGate(unittest.TestCase):
    def run_script(self, *args):
        return subprocess.run(
            [sys.executable, str(SCRIPT), *map(str, args)],
            capture_output=True,
            text=True,
        )

    def test_clean_fixture_passes_then_artificial_violation_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            root = tmp_path / "src"
            root.mkdir()
            (root / "Good.kt").write_text("fun good(): Int = 1\n", encoding="utf-8")
            baseline = tmp_path / "baseline.json"

            write = self.run_script("--root", root, "--write-baseline", baseline)
            self.assertEqual(write.returncode, 0, write.stderr)
            passed = self.run_script("--root", root, "--baseline", baseline)
            self.assertEqual(passed.returncode, 0, passed.stderr)
            self.assertIn("baseline OK: 0/0 hits", passed.stdout)

            (root / "Bad.kt").write_text(
                "fun bad(value: String?) {\n    println(value!!)\n}\n",
                encoding="utf-8",
            )
            failed = self.run_script("--root", root, "--baseline", baseline)
            self.assertEqual(failed.returncode, 1)
            self.assertIn("BASELINE FAILED", failed.stderr)
            self.assertIn("BANGBANG", failed.stderr)

            (root / "Bad.kt").unlink()
            recovered = self.run_script("--root", root, "--baseline", baseline)
            self.assertEqual(recovered.returncode, 0, recovered.stderr)

    def test_line_shift_does_not_trip_the_baseline(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            root = tmp_path / "src"
            root.mkdir()
            good = root / "Good.kt"
            good.write_text("fun good() {\n    runCatching { 1 }\n}\n", encoding="utf-8")
            baseline = tmp_path / "baseline.json"
            self.assertEqual(
                self.run_script("--root", root, "--write-baseline", baseline).returncode,
                0,
            )
            good.write_text(
                "\n\n// shifted lines\nfun good() {\n    runCatching { 1 }\n}\n",
                encoding="utf-8",
            )
            shifted = self.run_script("--root", root, "--baseline", baseline)
            self.assertEqual(shifted.returncode, 0, shifted.stderr)
            self.assertIn("baseline OK: 1/1 hits", shifted.stdout)

    def test_baseline_reduction_is_allowed(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            root = tmp_path / "src"
            root.mkdir()
            first = root / "First.kt"
            second = root / "Second.kt"
            first.write_text("fun first() {\n    runCatching { 1 }\n}\n", encoding="utf-8")
            second.write_text("fun second() {\n    runCatching { 2 }\n}\n", encoding="utf-8")
            baseline = tmp_path / "baseline.json"
            self.assertEqual(
                self.run_script("--root", root, "--write-baseline", baseline).returncode,
                0,
            )
            second.write_text("fun second() = 2\n", encoding="utf-8")
            reduced = self.run_script("--root", root, "--baseline", baseline)
            self.assertEqual(reduced.returncode, 0, reduced.stderr)
            self.assertIn("reduced by 1", reduced.stdout)

    def test_invalid_baseline_is_an_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            root = tmp_path / "src"
            root.mkdir()
            (root / "Good.kt").write_text("fun good() = 1\n", encoding="utf-8")
            broken = tmp_path / "broken.json"
            broken.write_text("{not json", encoding="utf-8")
            result = self.run_script("--root", root, "--baseline", broken)
            self.assertEqual(result.returncode, 1)
            self.assertIn("BASELINE ERROR", result.stderr)


if __name__ == "__main__":
    unittest.main()
