# Release boundary (P-06)

Credential storage and release packaging boundary for the Android app. The
policy is enforced statically by `scripts/check_release_boundary.py` (with
regression tests in `scripts/tests/test_check_release_boundary.py`) in the CI
`lint` job. No APK is built by this gate (G3).

## 1. Encrypted preferences are fail-closed

`app/util/EncryptedPrefsFactory.kt` wraps `EncryptedSharedPreferences.create`:

1. Try the AndroidKeystore-backed create.
2. Only when the failure is corrupt key material (`AEADBadTagException` /
   `BadPaddingException`, including wrapped causes), wipe the encrypted XML,
   the Tink keyset prefs file and the keystore alias, then retry once. This
   keeps the pre-existing Samsung One UI / Android 16 self-heal path.
3. Any other failure (for example an unavailable keystore) logs a
   secret-free error and throws `EncryptedPrefsUnavailableException`. There is
   no plaintext `SharedPreferences` fallback and no automatic read of a legacy
   plaintext file; the user re-enters credentials after the keystore recovers.

Unit tests: `EncryptedPrefsFactoryTest` (unavailable-keystore fail-closed,
legacy plaintext file ignored, corrupt-cause detection) and
`EnvVarRepositoryRevisionTest` (revision contract with an injected test
backend).

## 2. Release signing is external or explicitly unsigned

- The debug keystore (`src/android/app/keystore/minis-debug.keystore`) signs
  `debug` and `clone` only.
- Release signing material comes from Gradle properties or environment
  variables, never from the repository:
  `MINIS_RELEASE_STORE_FILE`, `MINIS_RELEASE_STORE_PASSWORD`,
  `MINIS_RELEASE_KEY_ALIAS`, `MINIS_RELEASE_KEY_PASSWORD`.
- When all four are present, the `release` signing config is created and used.
  When any is missing, configuration logs that the release APK will be
  unsigned and no `signingConfig` is assigned — the debug key is never
  substituted silently. The static gate requires `releaseSigningProperty(...)`
  for all four fields and rejects the debug keystore/alias in the release block.

## 3. Cleartext traffic is loopback-only

- `src/android/app/src/main/AndroidManifest.xml` no longer sets
  `android:usesCleartextTraffic="true"`; it references
  `@xml/network_security_config`.
- `src/android/app/src/main/res/xml/network_security_config.xml` has
  `base-config cleartextTrafficPermitted="false"` and a single cleartext
  `domain-config` for `localhost` and `127.0.0.1` (local daemon RPC and OAuth
  callback server) with `includeSubdomains="false"`.
- User-configured provider endpoints must use HTTPS; the previous global
  cleartext allow for arbitrary LAN HTTP endpoints is removed.

## 4. Release lint, shrinking and ABI splits

- `lint { checkReleaseBuilds = true; abortOnError = true }` with no detector
  disables (the former `NonNullableMutableLiveData` disable is removed).
- Release has `isMinifyEnabled = true` and `isShrinkResources = true`.
- `splits.abi` is enabled with `arm64-v8a` (phone) and `x86_64` (Waydroid PC
  stand, preserving the existing `[И8]` debug requirement) and
  `isUniversalApk = false`. `armeabi-v7a` is omitted because the prebuilt
  `librg.so` is arm64-only and miniscore builds only arm64-v8a/x86_64.
  `splits` is the single ABI list (AGP rejects `ndk.abiFilters` together with
  splits).

## 5. Verification and not-run items

- `python3 scripts/check_release_boundary.py` — checks the four files above.
- `python3 -m unittest discover -s scripts/tests -v` — includes 12 release
  boundary regression tests (debug signing, debug keystore storeFile, literal
  keyAlias, lint off, shrink off, universal APK, missing arm64 split, global
  cleartext, non-loopback cleartext, factory plaintext fallback, clean
  repository).
- CI: `.github/workflows/tests.yml` lint job runs the gate; JVM job runs the
  fail-closed credential tests.
- `[НП]` by G3: no APK was assembled, installed or launched; on-device
  keystore failure and release-signing workflows remain unverified until an
  explicitly sanctioned build/device run.
