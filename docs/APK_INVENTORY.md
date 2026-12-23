# Android APK inventory (static, P-39)

Status: 20.12.2026. **No APK was assembled, installed or inspected** — G3 is
not sanctioned. This is a source-tree inventory `[ИЗМ]` (files and bytes on
disk), not an APK/ZIP analysis; APK composition, compression, R8/shrink
results and exact entry sizes remain `[НП]` until G3. It addresses
ZC-UP-017/019/021/034 and the APK-inventory step of P-39.

## 1. Tracked Android main tree (`src/android/app/src/main`)

| Area | Files | Bytes | Notes |
|---|---:|---:|---|
| Kotlin/Java sources (`java/`) | 731 | 10,469,738 | UI and app code; not further split here |
| Bundled assets (`assets/`) | 142 | 10,298,232 | see breakdown below |
| Resources (`res/`) | 70 | 3,571,875 | icons, strings, fonts, raw sounds |
| Native libs (`jniLibs/`) | 1 | 4,697,232 | tracked `arm64-v8a/librg.so` only; others are build-time |
| C/C++ (`cpp/`) | 23 | 115,243 | jieba JNI glue |
| `AndroidManifest.xml` | 1 | 32,661 | `largeHeap` unchanged (P-38 decision) |
| `baseline-prof.txt` | 1 | 4,143 | profileinstaller baseline |
| `resources/` | 1 | 47 | build-time helper |
| **Total tracked** | **970** | **29,189,171** | `[ИЗМ]` `git ls-files` + `stat` |

`assets/` is the Android app asset directory; the repository-root `assets/`
badges/screenshots (~228 KB) are documentation-only and are not part of the
app source set.

## 2. Bundled assets (`src/android/app/src/main/assets`)

| Asset root | Files | Bytes | Role | Decision |
|---|---:|---:|---|---|
| `jieba/` | 2 | 5,590,946 | Chinese segmentation dictionary + HMM model (MIT, cppjieba) | **keep bundled**; dictionary required offline, removing breaks zh tokenization |
| `models-dev-api.json` | 1 | 3,020,986 | models.dev provider/model capability fallback snapshot (MIT) | **keep bundled**; cache fallback when offline/API unavailable; refresh is a separate data update |
| `katex/` | 24 | 848,143 | KaTeX math renderer + fonts + CSS (MIT) | **keep bundled**; math rendering works offline (B23) |
| `default_mount/` | 108 | 811,593 | rootfs overlay scripts: `minis-avito`, `minis-mcp-cli`, `minis-uicopy`, wrappers, profiles | **keep bundled** (first-party); opt-in/bundled sandbox contract preserved |
| `bashism/` | 2 | 13,291 | shared bashism rules and test vectors | **keep bundled**; single source with iOS/shared tree |
| `skills/` | 5 | 13,273 | bundled agent skill markdown | **keep bundled**; used by prompt/feature paths |
| **Total** | **142** | **10,298,232** | | no deletion in P-39 |

Build-time generated (not tracked, excluded from the counts above):

- `alpine-minirootfs.tar.gz` (Alpine 3.21.3) and `proot-aarch64` from
  `scripts/prepare_android_sandbox.sh` — checksum-pinned (P-39), placed in
  `assets/` before APK merge; `noCompress` keeps `.tar.gz` and
  `proot-aarch64` uncompressed.
- `src/debug/assets/debug-skill/` (generated debug server skill/reference
  client) belongs to the `debug`/`clone` source sets only, not release.
- `libproot.so` (`arm64-v8a`), `libminisd.so` (`arm64-v8a`),
  `libminiscore.so` (`arm64-v8a`, `x86_64`) are built by `build.yml` into
  `jniLibs/` at build time; `libproot.so` is synced from the same PRoot build
  as `proot-aarch64`.

## 3. Native libraries and ABIs

| Library | ABI | State | Notes |
|---|---|---|---|
| `librg.so` (ripgrep 15.0.0) | `arm64-v8a` | **tracked**, 4,697,232 B | SHA-256 pinned in `config/supply-chain/pins.json` and `NativeSearch.RG_EXPECTED_SHA256`; digest checked once before first fork; `--max-columns 2000`; 30 s timeout |
| `libproot.so` | `arm64-v8a` | build-time | PRoot `5.1.107.105`-based fork; checksummed Alpine/PRoot inputs |
| `libminisd.so` | `arm64-v8a` | build-time | Rust daemon, 16 KB page aligned, no x86_64 target per spec |
| `libminiscore.so` | `arm64-v8a`, `x86_64` | build-time | Rust JNI cdylib; 16 KB alignment + 3 exports + no debug panic hook checked in `build.yml` |

Only `arm64-v8a` and `x86_64` ABIs are kept by the Android ABI splits
(`check_release_boundary.py`); there are no other tracked `.so` files.

## 4. Resources and icons

- 70 tracked files, 3,571,875 bytes: `mipmap-*` launcher assets (multiple
  densities + night variants), 15 values/string files across locales,
  2 JetBrains Mono fonts (OFL-1.1, 551,728 B), 5 raw completion sounds
  (86,144 B), 5 XML + 4 drawable + 6 adaptive-icon XML files.
- **`material-icons-extended`** is declared in
  `src/android/app/build.gradle.kts`; the local Gradle cache resolves
  Compose BOM 2025.09.00 to `material-icons-extended-android:1.7.8`, whose
  cached AAR is 35,720,998 bytes `[ИЗМ]` (not an APK entry measurement).
  Kotlin source references 603 icon usages across 246 unique
  `Icons.{Default,Outlined,Filled,Rounded,Sharp,TwoTone}.*` icons `[ИЗМ]`.
- **Decision (UP-017): keep for now, do not remove blindly.** Removing or
  replacing the dependency needs a UI-session usage audit (246 unique icons),
  a G3 APK/R8/shrink measurement and verification of release resources; no
  APK was built here, so the size win is `[НП]`. No icons/resources were
  removed, and bundled/opt-in behavior is unchanged.
- `largeHeap=true` (`AndroidManifest.xml`) is unchanged from P-38; a future
  change requires a start/memory measurement (G2), not this inventory.

## 5. Dependencies (declared, static)

`[ИЗМ]` the license inventory gate counts 41 direct Gradle coordinates,
9 direct Cargo dependencies (`miniscore`: `jni`; `minisd`: `tokio`, `serde`,
`serde_json`, 3× `grammers*`, `rusqlite`, `memchr`) and 4 direct Swift packages.
License mapping and NOTICE coverage live in
[THIRD_PARTY_LICENSES.md](../THIRD_PARTY_LICENSES.md) and
[config/licenses/inventory.json](../config/licenses/inventory.json); see
[docs/SUPPLY_CHAIN.md](SUPPLY_CHAIN.md) for pins and gates.

## 6. Not measured / [НП]

- APK file size, per-entry sizes, compressed/uncompressed breakdown,
  `material-icons-extended` contribution after R8/shrinkResources, and final
  ABI split sizes — `[НП]` until G3.
- Device install / startup / memory impact of bundled assets and icons — `[НП]`
  until G2.
- The `models-dev-api.json` size is reduced only by an explicit data-refresh
  policy decision; no silent pruning was done.
