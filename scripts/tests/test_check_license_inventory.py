#!/usr/bin/env python3
"""[P-39] Regression tests for scripts/check_license_inventory.py."""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / "scripts" / "check_license_inventory.py"


class TestCheckLicenseInventory(unittest.TestCase):
    def run_check(self, root: Path):
        return subprocess.run(
            [sys.executable, str(SCRIPT), "--root", str(root)],
            capture_output=True,
            text=True,
        )

    def make_fixture(self, root: Path, *, gradle_dep: str = "androidx.core:core-ktx:1.15.0",
                     cargo_dep: str = "serde", swift_name: str = "SwiftMath",
                     asset: str = "katex", notice: str = "KaTeX demo notice"):
        build = root / "src/android/app/build.gradle.kts"
        build.parent.mkdir(parents=True)
        build.write_text(
            f'plugins {{}}\ndependencies {{\n    implementation("{gradle_dep}")\n}}\n',
            encoding="utf-8",
        )
        cargo = root / "src/native/demo/Cargo.toml"
        cargo.parent.mkdir(parents=True)
        cargo.write_text(
            f'[package]\nname = "demo"\nversion = "0.1.0"\n\n[dependencies]\n{cargo_dep} = "1"\n',
            encoding="utf-8",
        )
        pbx = root / "src/ios/Minis.xcodeproj/project.pbxproj"
        pbx.parent.mkdir(parents=True)
        pbx.write_text(
            f'XCRemoteSwiftPackageReference "{swift_name}" /* demo */ = {{}};\n',
            encoding="utf-8",
        )
        asset_file = root / f"src/android/app/src/main/assets/{asset}/demo.js"
        asset_file.parent.mkdir(parents=True)
        asset_file.write_text("// demo\n", encoding="utf-8")
        jni = root / "src/android/app/src/main/jniLibs/arm64-v8a/demo.so"
        jni.parent.mkdir(parents=True)
        jni.write_bytes(b"demo")
        (root / "THIRD_PARTY_LICENSES.md").write_text(
            f"# Notices\n\n- {notice}\n- demo crate notice\n- demo swift notice\n- demo binary notice\n",
            encoding="utf-8",
        )
        inventory = {
            "schema": 1,
            "notices_file": "THIRD_PARTY_LICENSES.md",
            "components": [
                {
                    "id": "androidx", "kind": "gradle", "name": "AndroidX",
                    "license": "Apache-2.0", "match": ["androidx."],
                    "notice": notice,
                },
                {
                    "id": "cargo", "kind": "cargo", "name": "serde",
                    "license": "MIT OR Apache-2.0", "match": ["serde"],
                    "notice": "demo crate notice",
                },
                {
                    "id": "swift", "kind": "swift", "name": "SwiftMath",
                    "license": "MIT", "match": ["SwiftMath"],
                    "notice": "demo swift notice",
                },
                {
                    "id": "asset", "kind": "asset", "name": "KaTeX",
                    "license": "MIT",
                    "paths": [f"src/android/app/src/main/assets/{asset}"],
                    "notice": notice,
                },
                {
                    "id": "native", "kind": "native", "name": "demo binary",
                    "license": "MIT",
                    "paths": ["src/android/app/src/main/jniLibs/arm64-v8a/demo.so"],
                    "notice": "demo binary notice",
                },
            ],
        }
        inv = root / "config/licenses/inventory.json"
        inv.parent.mkdir(parents=True)
        inv.write_text(json.dumps(inventory), encoding="utf-8")

    def test_clean_fixture_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.make_fixture(root)
            result = self.run_check(root)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("license inventory check OK", result.stdout)

    def test_uncovered_gradle_dependency_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.make_fixture(root, gradle_dep="com.vendor:unknown-lib:1.0.0")
            result = self.run_check(root)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("Gradle dependency has no license inventory entry", result.stderr)

    def test_uncovered_cargo_and_swift_dependencies_fail(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.make_fixture(root, cargo_dep="unknown_crate", swift_name="UnknownPackage")
            result = self.run_check(root)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("Cargo dependency unknown_crate", result.stderr)
            self.assertIn("Swift package UnknownPackage", result.stderr)

    def test_uncovered_asset_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.make_fixture(root)
            surprise = root / "src/android/app/src/main/assets/surprise-asset/x.js"
            surprise.parent.mkdir(parents=True)
            surprise.write_text("// unbudgeted asset\n", encoding="utf-8")
            result = self.run_check(root)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("bundled asset has no license inventory entry", result.stderr)
            self.assertIn("surprise-asset", result.stderr)

    def test_missing_notice_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.make_fixture(root)
            (root / "THIRD_PARTY_LICENSES.md").write_text("# empty\n", encoding="utf-8")
            result = self.run_check(root)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("no notice entry for component", result.stderr)

    def test_repository_passes(self):
        result = self.run_check(REPO_ROOT)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("license inventory check OK", result.stdout)


if __name__ == "__main__":
    unittest.main()
