#!/usr/bin/env python3
"""[P-06] Regression tests for scripts/check_release_boundary.py.

Every test starts from a copy of the real repository configuration, mutates
one boundary condition, and asserts the gate fails; the unmodified repository
must pass.
"""
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / "scripts" / "check_release_boundary.py"
FILES = [
    "src/android/app/src/main/java/com/openminis/app/util/EncryptedPrefsFactory.kt",
    "src/android/app/build.gradle.kts",
    "src/android/app/src/main/AndroidManifest.xml",
    "src/android/app/src/main/res/xml/network_security_config.xml",
]


class TestReleaseBoundary(unittest.TestCase):
    def run_script(self, *args):
        return subprocess.run(
            [sys.executable, str(SCRIPT), *map(str, args)],
            capture_output=True,
            text=True,
        )

    def make_fixture(self, tmp: Path) -> Path:
        root = tmp / "repo"
        for relative in FILES:
            source = REPO_ROOT / relative
            target = root / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, target)
        return root

    def assert_fails_after(self, relative: str, old: str, new: str, needle: str):
        with tempfile.TemporaryDirectory() as tmp:
            root = self.make_fixture(Path(tmp))
            path = root / relative
            text = path.read_text(encoding="utf-8")
            self.assertIn(old, text)
            path.write_text(text.replace(old, new, 1), encoding="utf-8")
            result = self.run_script("--root", root)
            self.assertNotEqual(result.returncode, 0, result.stdout)
            self.assertIn(needle, result.stdout + result.stderr)

    def test_clean_repository_passes(self):
        result = self.run_script("--root", REPO_ROOT)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("release boundary OK", result.stdout)

    def test_factory_plaintext_fallback_fails(self):
        self.assert_fails_after(
            FILES[0],
            "throw EncryptedPrefsUnavailableException(fileName, first.error)",
            'return context.getSharedPreferences("legacy_plain", Context.MODE_PRIVATE)',
            "EncryptedPrefsFactory must not",
        )

    def test_release_debug_signing_fails(self):
        self.assert_fails_after(
            FILES[1],
            'signingConfig = signingConfigs.getByName("release")',
            'signingConfig = signingConfigs.getByName("debug")',
            "debug signingConfig",
        )

    def test_release_debug_keystore_fails(self):
        self.assert_fails_after(
            FILES[1],
            'storeFile = rootProject.file(releaseSigningProperty("MINIS_RELEASE_STORE_FILE")!!)',
            'storeFile = rootProject.file("app/keystore/minis-debug.keystore")',
            "release signing storeFile must come from releaseSigningProperty",
        )

    def test_release_literal_key_alias_fails(self):
        self.assert_fails_after(
            FILES[1],
            'keyAlias = releaseSigningProperty("MINIS_RELEASE_KEY_ALIAS")',
            'keyAlias = "androiddebugkey"',
            "release signing keyAlias must come from releaseSigningProperty",
        )

    def test_release_lint_disabled_fails(self):
        self.assert_fails_after(
            FILES[1],
            "checkReleaseBuilds = true",
            "checkReleaseBuilds = false",
            "release lint must be enabled",
        )

    def test_missing_shrink_resources_fails(self):
        self.assert_fails_after(
            FILES[1],
            "isShrinkResources = true",
            "isShrinkResources = false",
            "isShrinkResources = true",
        )

    def test_universal_abi_apk_fails(self):
        self.assert_fails_after(
            FILES[1],
            "isUniversalApk = false",
            "isUniversalApk = true",
            "universal APK",
        )

    def test_missing_arm64_split_fails(self):
        self.assert_fails_after(
            FILES[1],
            'include("arm64-v8a", "x86_64")',
            'include("x86_64")',
            "arm64-v8a",
        )

    def test_global_cleartext_manifest_fails(self):
        self.assert_fails_after(
            FILES[2],
            'android:networkSecurityConfig="@xml/network_security_config"',
            'android:networkSecurityConfig="@xml/network_security_config"\n        android:usesCleartextTraffic="true"',
            "usesCleartextTraffic",
        )

    def test_global_cleartext_network_config_fails(self):
        self.assert_fails_after(
            FILES[3],
            '<base-config cleartextTrafficPermitted="false">',
            '<base-config cleartextTrafficPermitted="true">',
            "base-config must set cleartextTrafficPermitted",
        )

    def test_non_loopback_cleartext_domain_fails(self):
        self.assert_fails_after(
            FILES[3],
            '<domain includeSubdomains="false">127.0.0.1</domain>',
            '<domain includeSubdomains="false">127.0.0.1</domain>\n'
            '        <domain includeSubdomains="false">192.168.1.10</domain>',
            "192.168.1.10",
        )


if __name__ == "__main__":
    unittest.main()
