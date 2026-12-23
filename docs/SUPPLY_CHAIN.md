# Supply chain, security scans and license inventory (P-39)

Status: 20.12.2026, code-only. No APK was built or installed (G3) and no device
measurement was made; every APK/G2/G3 number below is `[НП]`. Addresses
ZC-DQ-027, ZC-DQ-029, ZC-DQ-030, ZC-DQ-031 and ZC-UP-017/019/021/034.

## 1. CI security gates

| Gate | Where | Trigger | What it proves |
|---|---|---|---|
| Secret scan | `.github/workflows/security.yml` → `scripts/check_secrets.py` | push, PR, weekly schedule | tracked text has no high-confidence credential shapes; exact fingerprint allowlist only |
| Supply-chain pins | `security.yml` → `scripts/check_supply_chain.py` | push, PR, weekly | every workflow `uses:` is a 40-char SHA; Gradle wrapper checksum; every download in `deps/*.sh` / `scripts/prepare_*.sh` is checksum-verified and host-allowlisted; tracked `jniLibs` binaries pinned + runtime constant matches |
| License/NOTICE gate | `security.yml` → `scripts/check_license_inventory.py` | push, PR, weekly | every direct Gradle/Cargo/Swift dependency, top-level bundled asset and `jniLibs` binary is in `config/licenses/inventory.json` and has a notice in `THIRD_PARTY_LICENSES.md` |
| Rust dependency audit | `security.yml` → `rustsec/audit-check` (pinned `69366f33…` v2.0.0), matrix `miniscore`/`minisd` | push, PR, weekly | `cargo audit` against each `Cargo.lock`; scheduled findings open issues |
| Dependency review | `security.yml` → `actions/dependency-review-action` (pinned `2031cfc0…` v4.9.0) | pull requests | high-severity dependency diff review |
| Dependency updates | `.github/dependabot.yml` | weekly (Monday) | Gradle `/src/android`, Cargo `miniscore`/`minisd`, GitHub Actions and git submodules |
| Log redaction | `tests.yml` named step → `scripts/check_redaction_results.py` | push, PR | `SecretRedactionTest` and `OAuthLogRedactionTest` XML exist, ran, and have 0 failures/errors/skips |
| Shell/helper sanity | `security.yml` | push, PR, weekly | `bash -n` on download scripts; shared `verify_sha256` accepts the right digest and rejects a wrong one |

No external service is required for the three Python gates; all are covered by
`scripts/tests/test_check_secrets.py`,
`test_check_supply_chain.py`, `test_check_license_inventory.py` and
`test_check_redaction_results.py` (23 tests, run by the lint job and again in
the security job).

## 2. Pinned supply chain

### Toolchain and actions

- Gradle wrapper `src/android/gradle/wrapper/gradle-wrapper.properties` pins
  `gradle-8.11.1-bin.zip` with
  `distributionSha256Sum=f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6`.
- All GitHub Actions in `.github/workflows/` are pinned to full commit SHAs
  with version comments (`[ИЗМ]`: 33 `uses:` sites checked by the gate). The
  `dtolnay/rust-toolchain` action is pinned to a commit on `master` with an
  explicit `toolchain: stable` input, because that action otherwise derives the
  toolchain from its `@ref`.
- Rust dependencies remain locked by the committed `Cargo.lock` files; submodules
  remain pinned by gitlinks (`deps/ish` `de124dd3…`, `deps/proot` `8cf13e99…`).
  Dependabot proposes updates; it does not auto-merge.

### Downloaded dependency checksums

Every archive/binary downloaded by `deps/*.sh` and `scripts/prepare_*.sh`
goes through `scripts/lib/checksum.sh` (`verify_sha256`, fail-closed) before
extraction/use. Cached files are re-verified; downloads land in `.tmp` and are
moved only after verification.

| ID | Source | SHA-256 | Script |
|---|---|---|---|
| Alpine minirootfs 3.21.0 aarch64 | `dl-cdn.alpinelinux.org` | `f31202c4…f1efac1` | `deps/prepare_alpine_rootfs.sh` |
| Alpine minirootfs 3.21.3 aarch64 | `dl-cdn.alpinelinux.org` | `ead8a4b3…ff261ea` | `scripts/prepare_android_sandbox.sh` |
| Alpine virt ISO 3.21.0 aarch64 | `dl-cdn.alpinelinux.org` | `f58ff704…18fad51e` | `scripts/prepare_rootfs.sh` |
| PRoot 5.1.107.105 aarch64 | `packages.termux.dev` | `da329490…a2b1439` | `scripts/prepare_android_sandbox.sh` |
| talloc 2.4.2 | `download.samba.org` | `85ecf9e4…9b1d8a6` | `deps/build_proot.sh` |
| FFmpeg 6.1.2 | `ffmpeg.org` | `3b624649…dca4e38` | `deps/build_ffmpeg.sh` |
| LAME 3.100 | `downloads.sourceforge.net` | `ddfe36ca…b1da1e` | `deps/build_lame.sh` |

Full hashes live in `config/supply-chain/pins.json` and in the scripts; the
gate fails if they diverge. `scripts/prepare_android_sandbox.sh` uses Termux
PRoot `5.1.107.105`: the previous `5.1.107-70` URL had disappeared from the
Termux pool (reason for the version change), and the new package is pinned.
`scripts/update_models_dev.sh` fetches mutable JSON data over HTTPS rather
than a build dependency archive; it is intentionally not checksum-pinned (the
bundled snapshot is reviewed in git and listed in the license inventory).

### Bundled native search binary

- `src/android/app/src/main/jniLibs/arm64-v8a/librg.so` (ripgrep 15.0.0,
  4,697,232 bytes) is pinned to
  `61862df976f6dac563ab3f9be29a23356911672c0c68c750d943e347152f6556` in
  `config/supply-chain/pins.json`.
- `NativeSearch` keeps the same value in `RG_EXPECTED_SHA256`; the gate fails
  if config and source disagree or the file changes. On first search the
  process computes SHA-256 once in `selfCheck` before executing the binary;
  a changed binary is rejected instead of run.
- Local rg argv now includes `--max-columns 2000` (bounds a minified-file
  match line) and the existing 30 s timeout (`RG_DEFAULT_TIMEOUT_SEC`).
- Future ABI binaries must be added to `pins.json` (`native_binaries`) with
  source, version, license, SHA-256 and a runtime timeout before shipping
  (UP-034); the gate rejects any tracked `jniLibs` file without an entry.

## 3. Logging and redaction (ZC-DQ-029)

`SecretRedaction.mask` keeps the conservative marker-prefiltered design and
now additionally masks: Stripe `sk_live_`/`sk_test_`, fine-grained GitHub
`github_pat_`, AWS access key IDs (`AKIA…`), Google API keys (`AIza…`),
Google OAuth client secrets (`GOCSPX-…`), Slack `xox[baprs]-`, GitLab
`glpat-`, Hugging Face `hf_` and PEM private-key BEGIN/END markers (the log
mask is line-based: it masks the markers, not the body of a multi-line PEM
block). Existing
Bearer, `sk-`, `gh[pousr]_` and `x-minis-token` rules are preserved and
covered by `SecretRedactionTest` (now 13 tests) plus `OAuthLogRedactionTest`
(3 tests). The full-JVM job runs both; the named redaction gate verifies their
XML results.

`scripts/check_secrets.py` uses the same high-confidence shapes plus
`x-minis-token` and PEM markers over git-tracked text files. Existing
redaction test fixtures are allowlisted by exact path + SHA-256 of the value
(not by excluding test directories). Three pre-existing Google OAuth client
secret values in `GeminiOAuthManager.kt` (Android), `GeminiOAuthManager.swift`
and `AntigravityOAuthManager.swift` (iOS) are also allowlisted by exact path +
fingerprint: comments call them placeholders, and P-39 forbids touching real
tokens, so they are left unchanged; rotation/removal is an owner action.
Any changed or new value is reported.

## 4. License/NOTICE inventory (ZC-DQ-031)

`config/licenses/inventory.json` is the checked inventory:
`[ИЗМ]` 38 components covering 41 direct Gradle coordinates, 9 direct Cargo
dependencies (`jni`, `tokio`, `serde`, `serde_json`, 3× `grammers*`,
`rusqlite`, `memchr`), 4 Swift packages, 6 top-level Android asset roots, the tracked
`librg.so` plus native deps/assets/resources. Local `cargo-audit 0.23.0`
(20.12.2026) initially found 4 vulnerabilities in `minisd`: `serde_json
1.0.154` (`RUSTSEC-2026-0649/0650/0659`) and `libsqlite3-sys 0.30.1` via
`rusqlite 0.32.1` (`RUSTSEC-2026-0459`). They were fixed by updating the
minisd lockfile/dependency to `serde_json 1.0.157`, `serde 1.0.230`,
`rusqlite 0.44.0` / bundled `libsqlite3-sys 0.41.0` and
`pin-project-lite 0.2.19`; at that audit `cargo test` in `minisd` passed
119/119 and re-audit reports 0 vulnerabilities for both crates. One allowed
warning remains:
`chrono 0.4.45` is unmaintained (transitive via `grammers-client 0.7.0`, no
fixed upgrade; not a vulnerability). Every third-party entry must
appear in `THIRD_PARTY_LICENSES.md`; first-party bundled assets are marked
`first_party` and stay under the project GPL-3.0 license. `THIRD_PARTY_LICENSES.md`
was extended with requery sqlite-android, Robolectric, androidx.test,
sqlite-jdbc, Rust crates, ripgrep, models.dev snapshot, JetBrains Mono and the
project's bundled rootfs scripts.

Limits: the gate covers direct declarations and tracked bundled assets, not a
full transitive Maven/crates.io license report; a legal release audit and
`reviewRequired`-style strict transitive check remain a future/owner task and
are `[НП]` for actual APK contents until G3.

## 5. APK inventory and decisions (UP-017/019/021/034)

The APK was **not** built (G3). A static source-tree inventory is recorded in
[docs/APK_INVENTORY.md](APK_INVENTORY.md): `[ИЗМ]` 970 tracked files /
29,189,171 bytes under `src/android/app/src/main` (731 Kotlin files
10,469,738 B; 142 assets 10,298,232 B; 70 res files 3,571,875 B; 1 tracked
`librg.so` 4,697,232 B). `material-icons-extended` resolves to 1.7.8
(35,720,998-byte AAR in the local Gradle cache; 246 unique icon references in
source) and is **kept** for now: removal needs an APK-size/R8 measurement on
G3 and a UI-session usage audit. Bundled/opt-in behavior is unchanged:
jieba dictionaries, models.dev fallback snapshot, KaTeX, default_mount and
skills remain bundled; no feature is removed without measurement.

## 6. Updating a pin or adding a dependency

1. Update the version and SHA-256 in the script and in
   `config/supply-chain/pins.json` in the same commit; run
   `python3 scripts/check_supply_chain.py --root .`.
2. For a new direct dependency, add/update the component and notice in
   `config/licenses/inventory.json` and `THIRD_PARTY_LICENSES.md`; run
   `python3 scripts/check_license_inventory.py --root .`.
3. For a new native binary, add the `native_binaries` entry, mirror the hash in
   `NativeSearch` (if it is the rg binary), and keep a bounded timeout.
4. Run `python3 scripts/check_secrets.py --root .`,
   `python3 -m unittest discover -s scripts/tests -v`, the full JVM gate and
   all static gates; update `config/tests/manifest.json` / `docs/TEST_MANIFEST.md`
   when tests are added.

## 7. Not done / [НП]

- No APK build, no device install, no G2/G3 measurements: APK composition and
  size impact of `material-icons-extended` or assets are `[НП]`.
- Local `cargo audit` ran on 20.12.2026 via `cargo-audit 0.23.0` for both
  lockfiles: 0 vulnerabilities after the fixes above; the `chrono` unmaintained
  warning remains. CI execution of the pinned `rustsec/audit-check` action is
  `[НП]` until observed after push.
- GitHub repository secret scanning / push protection and branch protection are
  owner-side settings, not tracked files (`[НП]`).
- CODEOWNERS was not invented here: choosing owner/team handles is an owner-side
  process decision (`[НП]`); `SECURITY.md` covers private vulnerability
  reporting instead.
- iOS XCTest/SPM lockfile verification and macOS build checks are `[НП]` on
  Linux CI; Swift package declarations are checked statically only.
- Pre-existing Google OAuth client secret values are not rotated here (owner
  action; P-39 forbids touching real tokens).
