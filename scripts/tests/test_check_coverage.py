#!/usr/bin/env python3
"""[P-05] Regression tests for scripts/check_coverage.py."""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / "scripts" / "check_coverage.py"


def jacoco_xml(packages: list) -> str:
    chunks = ['<?xml version="1.0" encoding="UTF-8"?>', '<report name="app">']
    for package, sourcefiles in packages:
        chunks.append(f'<package name="{package}">')
        for name, missed, covered, b_missed, b_covered in sourcefiles:
            chunks.append(f'<sourcefile name="{name}">')
            chunks.append(
                f'<counter type="LINE" missed="{missed}" covered="{covered}"/>'
            )
            chunks.append(
                f'<counter type="BRANCH" missed="{b_missed}" covered="{b_covered}"/>'
            )
            chunks.append("</sourcefile>")
        chunks.append("</package>")
    chunks.append("</report>")
    return "\n".join(chunks) + "\n"


def baseline(floor: float = 50.0, package_floor: float = 50.0) -> dict:
    return {
        "schema": 1,
        "jvm": {
            "floors": {
                "overall_line_percent": floor,
                "packages": {"com/example": package_floor},
            }
        },
        "rust": {"floors": {"miniscore_line_percent": floor}},
    }


class TestCoverageGate(unittest.TestCase):
    def run_script(self, *args):
        return subprocess.run(
            [sys.executable, str(SCRIPT), *map(str, args)],
            capture_output=True,
            text=True,
        )

    def make_fixture(self, tmp: Path):
        source_root = tmp / "src" / "main" / "java"
        target = source_root / "com" / "example" / "Foo.kt"
        target.parent.mkdir(parents=True)
        target.write_text("class Foo\n", encoding="utf-8")
        xml = tmp / "jacoco.xml"
        xml.write_text(
            jacoco_xml([
                ("com/example", [
                    ("Foo.kt", 0, 10, 0, 2),
                    # Generated/compiler-emitted file not present on disk.
                    ("Generated.kt", 10000, 0, 1000, 0),
                ]),
            ]),
            encoding="utf-8",
        )
        baseline_path = tmp / "baseline.json"
        baseline_path.write_text(json.dumps(baseline()), encoding="utf-8")
        return xml, source_root, baseline_path

    def test_jvm_clean_passes_and_ignores_missing_generated_sources(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            xml, source_root, baseline_path = self.make_fixture(tmp_path)
            result = self.run_script(
                "--baseline", baseline_path,
                "--jvm-xml", xml,
                "--source-root", source_root,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("10/10 lines (100.00%)", result.stdout)
            self.assertIn("1 source files", result.stdout)
            self.assertIn("coverage floor gate OK", result.stdout)

    def test_jvm_below_floor_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            xml, source_root, baseline_path = self.make_fixture(tmp_path)
            baseline_path.write_text(
                json.dumps(baseline(floor=60.0, package_floor=60.0)),
                encoding="utf-8",
            )
            # 4 covered / 10 total = 40% < floor.
            xml.write_text(
                jacoco_xml([("com/example", [("Foo.kt", 6, 4, 0, 0)])]),
                encoding="utf-8",
            )
            result = self.run_script(
                "--baseline", baseline_path,
                "--jvm-xml", xml,
                "--source-root", source_root,
            )
            self.assertEqual(result.returncode, 1)
            self.assertIn("JVM overall line coverage 40.00% < floor 60.00%", result.stderr)
            self.assertIn("JVM package com/example line coverage 40.00% < floor 60.00%", result.stderr)

    def test_missing_or_malformed_jvm_report_fails_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            xml, source_root, baseline_path = self.make_fixture(tmp_path)
            missing = self.run_script(
                "--baseline", baseline_path,
                "--jvm-xml", tmp_path / "missing.xml",
                "--source-root", source_root,
            )
            self.assertEqual(missing.returncode, 1)
            self.assertIn("COVERAGE ERROR", missing.stderr)

            xml.write_text("<not-a-report/>", encoding="utf-8")
            malformed = self.run_script(
                "--baseline", baseline_path,
                "--jvm-xml", xml,
                "--source-root", source_root,
            )
            self.assertEqual(malformed.returncode, 1)
            self.assertIn("unexpected root element", malformed.stderr)

    def test_rust_summary_passes_and_fails_floor_or_crate_mismatch(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            report = tmp_path / "rust.json"
            report.write_text(
                json.dumps({
                    "crate": "miniscore",
                    "lines": {"count": 100, "covered": 95, "percent": 95.0},
                    "files": [{"filename": "a.rs", "count": 100, "covered": 95}],
                }),
                encoding="utf-8",
            )
            baseline_path = tmp_path / "baseline.json"
            baseline_path.write_text(json.dumps(baseline(floor=90.0)), encoding="utf-8")
            ok = self.run_script(
                "--baseline", baseline_path,
                "--rust-crate", "miniscore",
                "--rust-json", report,
            )
            self.assertEqual(ok.returncode, 0, ok.stderr)
            self.assertIn("95/100 lines (95.00%, floor 90.00%)", ok.stdout)

            baseline_path.write_text(json.dumps(baseline(floor=97.0)), encoding="utf-8")
            failed = self.run_script(
                "--baseline", baseline_path,
                "--rust-crate", "miniscore",
                "--rust-json", report,
            )
            self.assertEqual(failed.returncode, 1)
            self.assertIn("Rust miniscore line coverage 95.00% < floor 97.00%", failed.stderr)

            mismatch = self.run_script(
                "--baseline", baseline_path,
                "--rust-crate", "minisd",
                "--rust-json", report,
            )
            self.assertEqual(mismatch.returncode, 1)
            self.assertIn("does not match --rust-crate", mismatch.stderr)

    def test_requires_a_report_input(self):
        with tempfile.TemporaryDirectory() as tmp:
            baseline_path = Path(tmp) / "baseline.json"
            baseline_path.write_text(json.dumps(baseline()), encoding="utf-8")
            result = self.run_script("--baseline", baseline_path)
            self.assertEqual(result.returncode, 1)
            self.assertIn("provide --jvm-xml", result.stderr)


if __name__ == "__main__":
    unittest.main()
