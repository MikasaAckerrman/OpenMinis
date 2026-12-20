# Security Policy

## Reporting a vulnerability

Please report suspected vulnerabilities privately through GitHub's **Security**
tab → **Report a vulnerability** (private vulnerability reporting) for this
repository. Do not open a public issue containing credentials, exploit details
or private log excerpts.

Include the affected version/commit, Android/iOS platform, reproduction steps
and impact. Do not include real API keys, OAuth tokens, signing material or
user data; redact secrets before attaching logs.

## Scope

- Android application (`src/android`), iOS application (`src/ios`), native
  Rust crates (`src/native/miniscore`, `src/native/minisd`) and bundled
  sandbox/rootfs scripts (`src/android/app/src/main/assets/default_mount`,
  `src/ios/default_mount`).
- Credential handling, local debug RPC, release signing boundaries and
  dependency/build supply chain. Historical or already-public issues belong in
  normal issues only if they contain no sensitive details.

## Security gates in this repository

- **Release boundary** — `scripts/check_release_boundary.py` (fail-closed
  credential store, no debug signing in release, loopback-only cleartext,
  release lint/shrink/ABI splits).
- **Secret scan** — `.github/workflows/security.yml` runs
  `scripts/check_secrets.py` on push/PR/weekly schedule; log redaction is
  covered by `SecretRedactionTest` and `OAuthLogRedactionTest` (named JVM gate
  in `tests.yml`).
- **Supply chain** — every GitHub Action is pinned to a 40-char commit SHA;
  the Gradle wrapper has `distributionSha256Sum`; dependency downloads verify
  SHA-256 via `scripts/lib/checksum.sh`; bundled native binaries are pinned in
  `config/supply-chain/pins.json`.
- **Dependencies** — Dependabot covers Gradle, Cargo, GitHub Actions and
  submodules; `cargo audit` runs on push/PR and weekly; pull requests get
  dependency review.
- **Licenses/NOTICE** — `scripts/check_license_inventory.py` checks
  `config/licenses/inventory.json` against direct Gradle/Cargo/Swift
  dependencies, bundled assets and `THIRD_PARTY_LICENSES.md`.

See [docs/SUPPLY_CHAIN.md](docs/SUPPLY_CHAIN.md) for pins, update steps and
known limitations. No APK/device security test is claimed by these gates; device
and release measurements remain gated by G2/G3.
