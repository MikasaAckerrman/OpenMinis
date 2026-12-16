#!/usr/bin/env python3
"""[P-03] Regression tests for scripts/check_kotlin_warnings.py.

Covers: pass on fixture, fail on new warning, line/column shift tolerance,
count growth, androidTest coverage, duplicate variant compile de-duplication,
and fail-closed behavior on empty/truncated logs.
"""
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / "scripts" / "check_kotlin_warnings.py"

BASE_LOG = """\
> Task :app:compileCloneKotlin
w: file:///repo/src/android/app/src/main/java/com/openminis/app/Foo.kt:10:5 legacy message A
> Task :app:compileCloneUnitTestKotlin
> Task :app:compileDebugAndroidTestKotlin
> Task :app:testCloneUnitTest
"""


class TestKotlinWarningsGate(unittest.TestCase):
    def run_script(self, *args):
        return subprocess.run(
            [sys.executable, str(SCRIPT), *map(str, args)],
            capture_output=True,
            text=True,
        )

    def write_log(self, tmp: Path, text: str) -> Path:
        log = tmp / "gradle.log"
        log.write_text(text, encoding="utf-8")
        return log

    def test_fixture_passes_and_line_shift_is_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            log = self.write_log(tmp_path, BASE_LOG)
            baseline = tmp_path / "baseline.json"
            write = self.run_script("--log", log, "--write-baseline", baseline)
            self.assertEqual(write.returncode, 0, write.stderr)
            passed = self.run_script("--log", log, "--baseline", baseline)
            self.assertEqual(passed.returncode, 0, passed.stderr)
            self.assertIn("warning ledger OK: 1/1 warnings", passed.stdout)

            shifted_log = self.write_log(
                tmp_path,
                BASE_LOG.replace("Foo.kt:10:5", "Foo.kt:99:42"),
            )
            shifted = self.run_script("--log", shifted_log, "--baseline", baseline)
            self.assertEqual(shifted.returncode, 0, shifted.stderr)
            self.assertIn("warning ledger OK: 1/1 warnings", shifted.stdout)

    def test_new_warning_fails_and_count_growth_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            log = self.write_log(tmp_path, BASE_LOG)
            baseline = tmp_path / "baseline.json"
            self.assertEqual(
                self.run_script("--log", log, "--write-baseline", baseline).returncode,
                0,
            )

            new_message_log = self.write_log(
                tmp_path,
                BASE_LOG + "w: /repo/src/android/app/src/main/java/com/openminis/app/Foo.kt:12:1 new warning\n",
            )
            new_message = self.run_script("--log", new_message_log, "--baseline", baseline)
            self.assertEqual(new_message.returncode, 1)
            self.assertIn("WARNING LEDGER FAILED", new_message.stderr)

            duplicate_log = self.write_log(
                tmp_path,
                BASE_LOG + "w: /repo/src/android/app/src/main/java/com/openminis/app/Foo.kt:88:3 legacy message A\n",
            )
            duplicate = self.run_script("--log", duplicate_log, "--baseline", baseline)
            self.assertEqual(duplicate.returncode, 1)
            self.assertIn("WARNING LEDGER FAILED", duplicate.stderr)

    def test_android_test_warning_is_covered(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            log = self.write_log(tmp_path, BASE_LOG)
            baseline = tmp_path / "baseline.json"
            self.assertEqual(
                self.run_script("--log", log, "--write-baseline", baseline).returncode,
                0,
            )
            android_log = self.write_log(
                tmp_path,
                BASE_LOG
                + "w: /repo/src/android/app/src/androidTest/java/com/openminis/app/AT.kt:7:1 instrumented warning\n",
            )
            result = self.run_script("--log", android_log, "--baseline", baseline)
            self.assertEqual(result.returncode, 1)
            self.assertIn("WARNING LEDGER FAILED", result.stderr)

    def test_variant_duplicate_warning_is_deduplicated(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            duplicated = BASE_LOG + (
                "> Task :app:compileDebugKotlin\n"
                "w: file:///repo/src/android/app/src/main/java/com/openminis/app/Foo.kt:10:5 legacy message A\n"
            )
            log = self.write_log(tmp_path, duplicated)
            baseline = tmp_path / "baseline.json"
            self.assertEqual(
                self.run_script("--log", log, "--write-baseline", baseline).returncode,
                0,
            )
            result = self.run_script("--log", log, "--baseline", baseline)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("warning ledger OK: 1/1 warnings", result.stdout)

    def test_empty_or_taskless_log_is_fail_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            baseline = tmp_path / "baseline.json"
            for name, content in (
                ("empty.log", ""),
                ("no_tasks.log", "w: /repo/src/android/app/src/main/java/com/openminis/app/Foo.kt:1:1 message\n"),
            ):
                log = tmp_path / name
                log.write_text(content, encoding="utf-8")
                plain = self.run_script("--log", log, "--baseline", baseline)
                self.assertEqual(plain.returncode, 1, name)
                self.assertIn("no Gradle '> Task' lines", plain.stderr, name)

                allowed = self.run_script(
                    "--log", log, "--allow-skipped-compile", "--baseline", baseline
                )
                self.assertEqual(allowed.returncode, 1, name)
                self.assertIn("no Gradle '> Task' lines", allowed.stderr, name)

                write = self.run_script("--log", log, "--write-baseline", baseline)
                self.assertEqual(write.returncode, 1, name)
                self.assertFalse(baseline.exists(), name)

    def test_missing_required_task_fails_unless_explicitly_allowed(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            log = self.write_log(
                tmp_path,
                "> Task :app:compileCloneKotlin\n> Task :app:testCloneUnitTest\n",
            )
            failed = self.run_script("--log", log)
            self.assertEqual(failed.returncode, 1)
            self.assertIn("required compile task", failed.stderr)
            allowed = self.run_script("--log", log, "--allow-skipped-compile")
            self.assertEqual(allowed.returncode, 0, allowed.stderr)


if __name__ == "__main__":
    unittest.main()
