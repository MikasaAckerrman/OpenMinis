# Coverage truth and policy (P-05)

Coverage is measured only where it actually runs: the Android JVM unit-test
suite (clone variant, Robolectric-compatible) and the two host Rust crates.
Device/emulator instrumented coverage and iOS coverage remain `[НП]` (see
`docs/TEST_MANIFEST.md`).

## Baseline measured 2026-12-16

Machine-readable baseline — `config/coverage/baseline.json`:

### Android JVM — JaCoCo 0.8.12

Report: `:app:jacocoCloneUnitTestReport` (XML/CSV under
`src/android/app/build/reports/jacoco/jacocoCloneUnitTestReport/`), produced
from the full `:app:testCloneUnitTest` run (329 JUnit suites / 2 547 tests /
0 failures / 0 errors / 1 skipped).

Only source files that exist under `src/android/app/src/main/java` are counted
(678 files). Generated Room `*_Impl.java`, `R`/`BuildConfig` and
compiler-emitted sourcefile entries (`Comparisons.kt`, `Effects.kt`,
`LazyDsl.kt`, …) are ignored because they are not repository sources.

| Scope | Lines covered / total | Line % | Floor | Branches covered / total | Branch % |
|---|---:|---:|---:|---:|---:|
| Overall (678 files) | 14 051 / 100 778 | **13.94%** | 13.0% | 7 725 / 80 523 | 9.59% |
| `engine` critical package | 1 402 / 1 514 | **92.60%** | 90.0% | 914 / 1 121 | 81.53% |
| `data` critical package | 3 759 / 9 588 | **39.21%** | 38.0% | 2 152 / 6 234 | 34.52% |
| `provider` critical package | 1 941 / 4 919 | **39.46%** | 38.0% | 1 032 / 3 800 | 27.16% |

### Rust — `-C instrument-coverage` + `llvm-profdata` / `llvm-cov`

Measured by `scripts/rust_coverage.py` on `cargo test` (miniscore: 59 pass +
2 ignored; minisd: 119 pass). Only files under the crate's `src/` are counted;
test-support files (`*_tests.rs`, `tests.rs`, `*_vectors.rs`, `mock_tests.rs`)
are excluded. Inline `#[cfg(test)]` code inside production files remains in the
denominator — an `llvm-cov` limitation, so Rust percentages are a conservative
signal rather than pure production-line coverage.

| Crate | Lines covered / total | Line % | Floor | Own-source files |
|---|---:|---:|---:|---:|
| `miniscore` | 1 519 / 1 593 | **95.35%** | 93.0% | 8 |
| `minisd` | 3 150 / 4 535 | **69.46%** | 67.0% | 21 |

## Policy

1. **New/changed code must be covered by tests.** Every change to production
   Kotlin or Rust code must add or update a test that exercises it (or a
   reviewed follow-up before merge). Reviewers use the critical-path matrix in
   `docs/TEST_MANIFEST.md` and the CI coverage summary.
2. **Critical package floors are enforced in CI.** `scripts/check_coverage.py`
   fails the JVM job if overall or `engine` / `data` / `provider` line coverage
   drops below the floors above; it fails the Rust jobs if `miniscore` or
   `minisd` line coverage drops below its floor. Missing, empty or malformed
   reports fail closed.
3. **Baseline updates are reviewed, never automatic.** Raise floors as coverage
   improves. Lowering a floor or changing a critical package list requires a
   reviewed `config/coverage/baseline.json` change with a reason; no script
   rewrites the baseline silently.
4. **No fake denominators.** Generated Room `_Impl`/BuildConfig/R/compiler
   sourcefile entries are excluded from JVM metrics; external cargo dependency
   files and Rust test-support files are excluded from Rust metrics. The
   remaining compiler-emitted caveats (Rust inline test modules, JVM synthetic
   classes) are stated above rather than hidden.
5. **Unrun coverage is `[НП]`.** Android instrumented tests (8 files / 91 tests)
   are compile-only in CI and iOS tests (16 files / 203 functions) are not run
   on Linux; neither is counted as covered. Device smoke is described in
   `docs/TEST_MANIFEST.md` and executes only under G2.
6. **Tests are not retired by age.** The ZCode retirement policy is rejected:
   tests are not deleted because they are old; orphan tests are found by the
   manifest scan, not by pruning.

## Commands

```bash
# JVM full tests + JaCoCo XML/CSV (clone variant; no APK)
cd src/android
./gradlew :app:testCloneUnitTest :app:jacocoCloneUnitTestReport \
  --no-daemon -Dorg.gradle.jvmargs="-Xmx4g"

# enforce JVM floors against the committed baseline
python3 scripts/check_coverage.py \
  --jvm-xml src/android/app/build/reports/jacoco/jacocoCloneUnitTestReport/jacocoCloneUnitTestReport.xml \
  --baseline config/coverage/baseline.json

# Rust instrumented tests + own-source summary
python3 scripts/rust_coverage.py --crate miniscore --out /tmp/rust-coverage-miniscore.json
python3 scripts/check_coverage.py --rust-crate miniscore \
  --rust-json /tmp/rust-coverage-miniscore.json \
  --baseline config/coverage/baseline.json

python3 scripts/rust_coverage.py --crate minisd --out /tmp/rust-coverage-minisd.json
python3 scripts/check_coverage.py --rust-crate minisd \
  --rust-json /tmp/rust-coverage-minisd.json \
  --baseline config/coverage/baseline.json
```

CI runs these checks in the JVM job (`tests.yml`, no APK) and the two Rust
jobs. The CI runner installs `llvm-tools-preview` so `rust_coverage.py` uses
the LLVM tools matching the Rust toolchain; locally it falls back to system
`llvm-profdata`/`llvm-cov`.
