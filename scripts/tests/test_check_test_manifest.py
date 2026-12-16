#!/usr/bin/env python3
"""[P-05] Regression tests for scripts/check_test_manifest.py."""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / "scripts" / "check_test_manifest.py"


def write(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def manifest_fixture(tmp: Path):
    write(
        tmp / "src/android/app/src/test/java/com/example/FooTest.kt",
        "class FooTest {\n    @Test fun one() {}\n    @Test fun two() {}\n}\n",
    )
    write(
        tmp / "src/android/app/src/androidTest/java/com/example/BarTest.kt",
        "class BarTest { @Test fun one() {} }\n",
    )
    write(
        tmp / "scripts/tests/test_dummy.py",
        "import unittest\n\nclass T(unittest.TestCase):\n"
        "    def test_one(self): pass\n    def test_two(self): pass\n",
    )
    write(
        tmp / "src/native/miniscore/src/lib.rs",
        "#[test]\nfn one() {}\n#[tokio::test]\nasync fn two() {}\n",
    )
    write(
        tmp / "src/ios/MinisTests/FooTests.swift",
        "final class FooTests: XCTestCase {\n"
        "    func testA() {}\n    func testB() {}\n}\n",
    )
    write(
        tmp / "src/ios/MinisUITests/FooUITests.swift",
        "final class FooUITests: XCTestCase {\n    func testUI() {}\n}\n",
    )
    manifest = {
        "schema": 1,
        "updated_at": "2026-12-16",
        "policy": {"test_retirement_policy": "no age retirement"},
        "suites": [
            {
                "id": "android-jvm",
                "name": "Android JVM",
                "kind": "kotlin-junit",
                "root": "src/android/app/src/test",
                "glob": "**/*.kt",
                "files": 1,
                "tests": 2,
                "execution": "full",
                "ci_job": "jvm",
                "status": "run",
                "command": "gradle test",
            },
            {
                "id": "android-instrumented",
                "name": "Android androidTest",
                "kind": "kotlin-junit",
                "root": "src/android/app/src/androidTest",
                "glob": "**/*.kt",
                "files": 1,
                "tests": 1,
                "execution": "compile-only",
                "ci_job": "jvm",
                "status": "not-run [НП]",
                "reason": "device",
                "command": "gradle compile",
            },
            {
                "id": "gate-python",
                "name": "Python gates",
                "kind": "python-unittest",
                "root": "scripts/tests",
                "glob": "test_*.py",
                "files": 1,
                "tests": 2,
                "execution": "full",
                "ci_job": "lint",
                "status": "run",
                "command": "unittest",
            },
            {
                "id": "rust-miniscore",
                "name": "Rust",
                "kind": "rust-cargo",
                "root": "src/native/miniscore/src",
                "glob": "**/*.rs",
                "files": 1,
                "tests": 2,
                "execution": "full",
                "ci_job": "rust",
                "status": "run",
                "command": "cargo test",
            },
            {
                "id": "ios-xctest",
                "name": "iOS tests",
                "kind": "swift-xctest",
                "root": "src/ios/MinisTests",
                "glob": "**/*.swift",
                "files": 1,
                "tests": 2,
                "execution": "not-run",
                "ci_job": "ios [НП]",
                "status": "not-run [НП]",
                "reason": "macOS",
                "command": "xcodebuild test",
            },
            {
                "id": "ios-uitests",
                "name": "iOS UI tests",
                "kind": "swift-xctest",
                "root": "src/ios/MinisUITests",
                "glob": "**/*.swift",
                "files": 1,
                "tests": 1,
                "execution": "not-run",
                "ci_job": "ios [НП]",
                "status": "not-run [НП]",
                "reason": "macOS",
                "command": "xcodebuild test",
            },
        ],
        "auxiliary": [],
        "absent": [{"id": "browser-e2e", "name": "E2E", "status": "absent"}],
        "critical_paths": [
            {
                "scenario": "smoke",
                "tests": ["src/android/app/src/test/java/com/example/FooTest.kt"],
                "status": "covered",
                "note": "",
            }
        ],
        "device_smoke": {
            "status": "[НП]",
            "scenario": "smoke",
            "steps": ["launch"],
            "expected": "no crash",
            "reason": "G2",
        },
    }
    write(
        tmp / "config/tests/manifest.json",
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
    )
    return manifest


class TestTestManifest(unittest.TestCase):
    def run_script(self, root: Path, *args):
        return subprocess.run(
            [sys.executable, str(SCRIPT), "--root", str(root), *map(str, args)],
            capture_output=True,
            text=True,
        )

    def test_clean_fixture_passes_and_prints_unrun(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            manifest_fixture(tmp_path)
            result = self.run_script(tmp_path, "--check", "--summary")
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("TEST MANIFEST: suites=6", result.stdout)
            self.assertIn("NOT RUN (explicit): android-instrumented, ios-xctest, ios-uitests", result.stdout)
            self.assertIn("test manifest OK", result.stdout)

    def test_count_drift_fails_until_updated(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            manifest_fixture(tmp_path)
            write(
                tmp_path / "src/android/app/src/test/java/com/example/FooTest.kt",
                "class FooTest {\n    @Test fun one() {}\n    @Test fun two() {}\n"
                "    @Test fun three() {}\n}\n",
            )
            drift = self.run_script(tmp_path, "--check")
            self.assertEqual(drift.returncode, 1)
            self.assertIn("tests=3 != manifest 2", drift.stderr)

            update = self.run_script(tmp_path, "--update")
            self.assertEqual(update.returncode, 0, update.stderr)
            fixed = self.run_script(tmp_path, "--check")
            self.assertEqual(fixed.returncode, 0, fixed.stderr)
            data = json.loads(
                (tmp_path / "config/tests/manifest.json").read_text(encoding="utf-8")
            )
            self.assertEqual(data["suites"][0]["tests"], 3)

    def test_orphan_kotlin_and_rust_tests_fail(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            manifest_fixture(tmp_path)
            write(
                tmp_path / "src/android/other/src/test/java/com/example/OrphanTest.kt",
                "class OrphanTest { @Test fun x() {} }\n",
            )
            write(
                tmp_path / "src/native/other/src/lib.rs",
                "#[test]\nfn hidden() {}\n",
            )
            result = self.run_script(tmp_path, "--check")
            self.assertEqual(result.returncode, 1)
            self.assertIn("orphan:", result.stderr)
            self.assertIn("OrphanTest.kt", result.stderr)
            self.assertIn("src/native/other/src/lib.rs", result.stderr)

    def test_missing_critical_path_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            manifest_fixture(tmp_path)
            manifest_path = tmp_path / "config/tests/manifest.json"
            data = json.loads(manifest_path.read_text(encoding="utf-8"))
            data["critical_paths"][0]["tests"] = [
                "src/android/app/src/test/java/com/example/MissingTest.kt"
            ]
            manifest_path.write_text(json.dumps(data) + "\n", encoding="utf-8")
            result = self.run_script(tmp_path, "--check")
            self.assertEqual(result.returncode, 1)
            self.assertIn("missing test path", result.stderr)

    def test_junit_xml_checks_actual_counts_and_failures(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            manifest_fixture(tmp_path)
            junit_dir = tmp_path / "junit"
            write(
                junit_dir / "TEST-Foo.xml",
                '<testsuite name="Foo" tests="2" failures="0" errors="0" skipped="0"/>\n',
            )
            ok = self.run_script(tmp_path, "--junit-dir", junit_dir)
            self.assertEqual(ok.returncode, 0, ok.stderr)
            self.assertIn(
                "JVM actual JUnit XML: suites=1 tests=2 failures=0 errors=0 skipped=0",
                ok.stdout,
            )

            write(
                junit_dir / "TEST-Foo.xml",
                '<testsuite name="Foo" tests="1" failures="1" errors="0" skipped="0"/>\n',
            )
            bad = self.run_script(tmp_path, "--junit-dir", junit_dir)
            self.assertEqual(bad.returncode, 1)
            self.assertIn("JUnit XML reports 1 tests", bad.stderr)
            self.assertIn("failures=1", bad.stderr)

    def test_doc_write_check_and_stale_detection(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            manifest_fixture(tmp_path)
            written = self.run_script(
                tmp_path, "--write-doc", "docs/TEST_MANIFEST.md"
            )
            self.assertEqual(written.returncode, 0, written.stderr)
            checked = self.run_script(tmp_path, "--check-doc")
            self.assertEqual(checked.returncode, 0, checked.stderr)
            self.assertIn("test manifest OK", checked.stdout)

            doc = tmp_path / "docs/TEST_MANIFEST.md"
            doc.write_text(doc.read_text(encoding="utf-8") + "\nstale\n", encoding="utf-8")
            stale = self.run_script(tmp_path, "--check-doc")
            self.assertEqual(stale.returncode, 1)
            self.assertIn("is out of date", stale.stderr)


if __name__ == "__main__":
    unittest.main()
