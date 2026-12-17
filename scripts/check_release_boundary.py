#!/usr/bin/env python3
"""[P-06] Release-boundary static checks (no APK, no device).

Verifies the credential/release boundary that P-06 establishes:

  * EncryptedPrefsFactory is fail-closed: no plaintext SharedPreferences
    fallback and no automatic read of legacy unencrypted files.
  * Release signing never reuses the debug key; release signing material comes
    from MINIS_RELEASE_* properties/environment and is absent by default
    (explicitly unsigned release, not silently debug-signed).
  * Cleartext traffic is disabled globally in the manifest and in the network
    security config; only loopback (localhost / 127.0.0.1) may use cleartext.
  * Release lint is enabled (checkReleaseBuilds=true, abortOnError=true) with
    no rule disables.
  * Release shrinking (isShrinkResources=true with minify) and ABI splits
    (arm64-v8a present, no universal APK) are configured.
"""
import argparse
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
FACTORY = "src/android/app/src/main/java/com/openminis/app/util/EncryptedPrefsFactory.kt"
BUILD_GRADLE = "src/android/app/build.gradle.kts"
MANIFEST = "src/android/app/src/main/AndroidManifest.xml"
NETWORK_CONFIG = "src/android/app/src/main/res/xml/network_security_config.xml"

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"
LOOPBACK_DOMAINS = {"localhost", "127.0.0.1"}
RELEASE_PROPS = (
    "MINIS_RELEASE_STORE_FILE",
    "MINIS_RELEASE_STORE_PASSWORD",
    "MINIS_RELEASE_KEY_ALIAS",
    "MINIS_RELEASE_KEY_PASSWORD",
)


def mask_kotlin(source: str, mask_strings: bool) -> str:
    """Replace comments (and optionally string contents) with spaces.

    Newlines and code characters keep their positions so brace matching on the
    masked text maps 1:1 to the original source.
    """
    out = list(source)
    i = 0
    n = len(source)

    def blank(start: int, end: int) -> None:
        for j in range(start, min(end, n)):
            if out[j] != "\n":
                out[j] = " "

    while i < n:
        ch = source[i]
        if source.startswith("//", i):
            end = source.find("\n", i)
            end = n if end == -1 else end
            blank(i, end)
            i = end
            continue
        if source.startswith("/*", i):
            end = source.find("*/", i + 2)
            end = n if end == -1 else end + 2
            blank(i, end)
            i = end
            continue
        if source.startswith('"""', i):
            end = source.find('"""', i + 3)
            end = n if end == -1 else end + 3
            if mask_strings:
                blank(i, end)
            i = end
            continue
        if ch == '"':
            j = i + 1
            while j < n:
                if source[j] == "\\":
                    j += 2
                    continue
                if source[j] == '"':
                    j += 1
                    break
                j += 1
            if mask_strings:
                blank(i, j)
            i = j
            continue
        i += 1
    return "".join(out)


def extract_block(source: str, name: str):
    """Return the contents of the first `<name> { ... }` block, or None."""
    strings_masked = mask_kotlin(source, mask_strings=True)
    # Names that contain string literals (e.g. create("release")) must be
    # searched with string contents preserved; brace depth still uses the
    # string-masked copy so braces inside strings cannot confuse matching.
    search_text = (
        mask_kotlin(source, mask_strings=False) if '"' in name else strings_masked
    )
    match = re.search(rf"\b{re.escape(name)}\s*\{{", search_text)
    if not match:
        return None
    open_idx = strings_masked.index("{", match.start())
    depth = 0
    for idx in range(open_idx, len(strings_masked)):
        if strings_masked[idx] == "{":
            depth += 1
        elif strings_masked[idx] == "}":
            depth -= 1
            if depth == 0:
                return source[open_idx + 1:idx]
    return None


def check_factory(root: Path, errors: list) -> None:
    path = root / FACTORY
    if not path.is_file():
        errors.append(f"missing {FACTORY}")
        return
    text = mask_kotlin(path.read_text(encoding="utf-8"), mask_strings=False)
    compact = mask_kotlin(text, mask_strings=True)
    if "_plain_fallback" in text or "plain_fallback" in text:
        errors.append(
            "EncryptedPrefsFactory must not reference the legacy plaintext fallback file"
        )
    if "getSharedPreferences" in text:
        errors.append(
            "EncryptedPrefsFactory must not open plaintext SharedPreferences on keystore failure"
        )
    if not re.search(r"throw\s+EncryptedPrefsUnavailableException", compact):
        errors.append("EncryptedPrefsFactory must fail closed by throwing EncryptedPrefsUnavailableException")


def check_build_gradle(root: Path, errors: list) -> None:
    path = root / BUILD_GRADLE
    if not path.is_file():
        errors.append(f"missing {BUILD_GRADLE}")
        return
    source = path.read_text(encoding="utf-8")
    no_comments = mask_kotlin(source, mask_strings=False)
    code = mask_kotlin(source, mask_strings=True)

    release = extract_block(source, "release")
    if release is None:
        errors.append("build.gradle.kts: missing release buildType block")
    else:
        if re.search(r'signingConfig\s*=\s*signingConfigs\.getByName\(\s*"debug"\s*\)', release):
            errors.append("release buildType must not use the debug signingConfig")
        for assignment in re.findall(r"signingConfig\s*=\s*([^\n]+)", release):
            if '"debug"' in assignment or '"release"' not in assignment:
                errors.append(
                    f"release signingConfig must reference the external release key only: {assignment.strip()}"
                )
        if not re.search(r"isShrinkResources\s*=\s*true\b", release):
            errors.append("release buildType must set isShrinkResources = true")
        if not re.search(r"isMinifyEnabled\s*=\s*true\b", release):
            errors.append("release buildType must set isMinifyEnabled = true")

    if not re.search(r'create\(\s*"release"\s*\)\s*\{', no_comments):
        errors.append("build.gradle.kts: missing external release signingConfig")
    for prop in RELEASE_PROPS:
        if prop not in no_comments:
            errors.append(f"build.gradle.kts: release signing property {prop} not referenced")
    release_signing = extract_block(no_comments, 'create("release")')
    if release_signing is None:
        errors.append("build.gradle.kts: missing external release signingConfig block")
    else:
        for field, prop in (
            ("storeFile", "MINIS_RELEASE_STORE_FILE"),
            ("storePassword", "MINIS_RELEASE_STORE_PASSWORD"),
            ("keyAlias", "MINIS_RELEASE_KEY_ALIAS"),
            ("keyPassword", "MINIS_RELEASE_KEY_PASSWORD"),
        ):
            pattern = (
                rf"\b{field}\s*=[^\n]*releaseSigningProperty\(\s*\"{prop}\"\s*\)"
            )
            if not re.search(pattern, release_signing):
                errors.append(
                    f"release signing {field} must come from "
                    f"releaseSigningProperty(\"{prop}\")"
                )
        if re.search(r"minis-debug\.keystore|androiddebugkey", release_signing):
            errors.append(
                "release signingConfig must not reference the debug keystore or debug key alias"
            )

    lint = extract_block(source, "lint")
    if lint is None:
        errors.append("build.gradle.kts: missing lint block")
    else:
        if not re.search(r"checkReleaseBuilds\s*=\s*true\b", lint):
            errors.append("release lint must be enabled: checkReleaseBuilds = true")
        if re.search(r"checkReleaseBuilds\s*=\s*false\b", lint):
            errors.append("release lint must not be disabled")
        if not re.search(r"abortOnError\s*=\s*true\b", lint):
            errors.append("lint must set abortOnError = true")
        if re.search(r"\bdisable\s*(\+=|\.add\()", mask_kotlin(lint, mask_strings=True)):
            errors.append("lint block must not disable detectors")

    splits = extract_block(source, "splits")
    if splits is None:
        errors.append("build.gradle.kts: missing splits block")
    else:
        abi = extract_block(splits, "abi")
        if abi is None:
            errors.append("build.gradle.kts: missing splits.abi block")
        else:
            if not re.search(r"isEnable\s*=\s*true\b", abi):
                errors.append("ABI split must be enabled: splits.abi.isEnable = true")
            include = re.search(r"include\s*\(([^)]*)\)", abi)
            if not include or "arm64-v8a" not in include.group(1):
                errors.append("ABI split include list must contain arm64-v8a")
            if re.search(r"(is)?UniversalApk\s*=\s*true\b", abi):
                errors.append("ABI split must not build a universal APK")
            if not re.search(r"(is)?UniversalApk\s*=\s*false\b", abi):
                errors.append("ABI split must explicitly set isUniversalApk = false")

    if re.search(r'signingConfig\s*=\s*signingConfigs\.getByName\(\s*"debug"\s*\)', no_comments):
        errors.append("build.gradle.kts: some build type assigns the debug signingConfig explicitly")

    if "releaseSigningProperty" not in code:
        errors.append("build.gradle.kts: missing releaseSigningProperty helper")


def check_manifest(root: Path, errors: list) -> None:
    path = root / MANIFEST
    if not path.is_file():
        errors.append(f"missing {MANIFEST}")
        return
    try:
        tree = ET.parse(path)
    except ET.ParseError as exc:
        errors.append(f"{MANIFEST}: invalid XML: {exc}")
        return
    app = tree.getroot().find("application")
    if app is None:
        errors.append(f"{MANIFEST}: missing application element")
        return
    cleartext = app.attrib.get(f"{ANDROID_NS}usesCleartextTraffic")
    if cleartext is not None and cleartext.strip().lower() == "true":
        errors.append("AndroidManifest must not set android:usesCleartextTraffic=\"true\"")
    if app.attrib.get(f"{ANDROID_NS}networkSecurityConfig") != "@xml/network_security_config":
        errors.append("application must reference @xml/network_security_config")


def check_network_config(root: Path, errors: list) -> None:
    path = root / NETWORK_CONFIG
    if not path.is_file():
        errors.append(f"missing {NETWORK_CONFIG}")
        return
    try:
        tree = ET.parse(path)
    except ET.ParseError as exc:
        errors.append(f"{NETWORK_CONFIG}: invalid XML: {exc}")
        return
    root_el = tree.getroot()
    if root_el.tag != "network-security-config":
        errors.append(f"{NETWORK_CONFIG}: root element must be network-security-config")
        return
    base = root_el.find("base-config")
    if base is None:
        errors.append(f"{NETWORK_CONFIG}: missing base-config")
    else:
        base_clear = base.attrib.get("cleartextTrafficPermitted", "").strip().lower()
        if base_clear != "false":
            errors.append(
                f"{NETWORK_CONFIG}: base-config must set cleartextTrafficPermitted=\"false\""
            )
    for domain_config in root_el.findall("domain-config"):
        cleartext = domain_config.attrib.get("cleartextTrafficPermitted", "").strip().lower()
        if cleartext != "true":
            continue
        domains = [d.text.strip() for d in domain_config.findall("domain") if d.text]
        if not domains:
            errors.append(
                f"{NETWORK_CONFIG}: cleartext domain-config must list loopback domains explicitly"
            )
        for domain_el in domain_config.findall("domain"):
            domain = (domain_el.text or "").strip()
            if domain not in LOOPBACK_DOMAINS:
                errors.append(
                    f"{NETWORK_CONFIG}: cleartext is allowed only for {sorted(LOOPBACK_DOMAINS)}, "
                    f"found {domain!r}"
                )
            if domain_el.attrib.get("includeSubdomains", "").strip().lower() == "true":
                errors.append(
                    f"{NETWORK_CONFIG}: cleartext domain {domain!r} must not include subdomains"
                )


def check_release_boundary(root: Path) -> list:
    errors = []
    check_factory(root, errors)
    check_build_gradle(root, errors)
    check_manifest(root, errors)
    check_network_config(root, errors)
    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", default=str(REPO_ROOT), help="repository root to check")
    args = parser.parse_args()
    root = Path(args.root).resolve()
    errors = check_release_boundary(root)
    if errors:
        for error in errors:
            print(f"ERROR: {error}")
        print(f"release boundary gate FAILED ({len(errors)} error(s))")
        return 1
    print(
        "release boundary OK: fail-closed EncryptedPrefsFactory (no plaintext fallback); "
        "release signing external/unsigned (no debug key); cleartext loopback-only; "
        "release lint enabled; shrinkResources + ABI splits (arm64-v8a present, no universal APK)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
