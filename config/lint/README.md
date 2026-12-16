# Lint baselines (P-02)

Baselines freeze existing debt so a new violation fails CI without a mass
rewrite of legacy/UI code. Every baseline records why it exists; entries may
only shrink (regenerate + review the diff when fixed), never grow silently.

## `dangerous-patterns-baseline.json`

- Measured 16.12.2026: **678** Kotlin files under `src/android/app/src/main`,
  **813** hits — SWALLOW 530, GETDEFAULT 68, EMPTYCATCH 79, BANGBANG 101,
  CANCELCATCH 35.
- Reason: pre-existing bug-breeding patterns from the initial codebase; P-02
  must not change behavior/UI. The gate fails on any per-file/pattern growth
  or new file with a hit; reductions are allowed and should lower the file.
- Regenerate: `python3 scripts/check_dangerous_patterns.py --write-baseline config/lint/dangerous-patterns-baseline.json`
- Gate: `python3 scripts/check_dangerous_patterns.py --baseline config/lint/dangerous-patterns-baseline.json`

## `detekt-baseline.xml`

- Generated 16.12.2026 with detekt **1.23.8**, `buildUponDefaultConfig = true`,
  sources `src/main/java` + `src/test/java` + `src/androidTest/java`: **6 573**
  legacy findings across 40 distinct default rules (top: MagicNumber 2 417,
  MaxLineLength 1 172, ReturnCount 639, FunctionNaming 395,
  CyclomaticComplexMethod 354, LongMethod 352).
- Reason: legacy style/complexity debt; baseline uses line-independent
  signatures, so edits that only shift lines keep the baseline valid, while
  any new finding fails `:app:detekt`. No mass auto-format/auto-refactor in P-02.
- Regenerate (review diff before commit):
  `cd src/android && ./gradlew :app:detektBaseline --no-daemon`
- Gate: `cd src/android && ./gradlew :app:detekt --no-daemon -Dorg.gradle.jvmargs="-Xmx4g"`

## `kotlin-warnings-baseline.json`

- Measured 16.12.2026 with a clean rerun compile
  (`:app:compileCloneKotlin :app:compileCloneUnitTestKotlin --rerun-tasks`):
  **53** legacy Kotlin compiler warnings (52 main + 1 test) in **35** files.
  [P-03] Coverage now includes all three source sets: CI logs
  `:app:testCloneUnitTest :app:compileDebugAndroidTestKotlin --no-daemon
  -Dorg.gradle.jvmargs="-Xmx4g"` to `/tmp/jvm-unit-tests.log`; the ledger
  requires `:app:compileCloneKotlin`, `:app:compileCloneUnitTestKotlin` and
  `:app:compileDebugAndroidTestKotlin`. `src/androidTest` currently emits **0**
  warnings; identical warnings emitted by clone/debug variant compiles are
  de-duplicated. The gate is fail-closed: empty logs or logs without Gradle
  `> Task` lines fail instead of reporting `0/53 OK`.
- Reason: the warnings include UI/protected legacy files that P-02 must not
  edit, so global `allWarningsAsErrors` is not enabled in this particle.
  Instead the ledger fails CI on any new warning message or an extra instance
  in the same file; line/column shifts are ignored. Reductions are welcome.
- Regenerate after a clean compile log
  (`cd src/android && ./gradlew :app:testCloneUnitTest :app:compileDebugAndroidTestKotlin --no-daemon -Dorg.gradle.jvmargs="-Xmx4g" 2>&1 | tee /tmp/jvm-unit-tests.log`):
  `python3 scripts/check_kotlin_warnings.py --log /tmp/jvm-unit-tests.log --write-baseline config/lint/kotlin-warnings-baseline.json`
- Gate: `python3 scripts/check_kotlin_warnings.py --log /tmp/jvm-unit-tests.log --baseline config/lint/kotlin-warnings-baseline.json`

## Rust

- Measured 16.12.2026 before fixes: `cargo fmt --check` reported 64 diff hunks
  in miniscore and 167 in minisd; `cargo clippy --all-targets -- -D warnings`
  reported 1 error in miniscore and 21 in minisd.
- Resolved in P-02 by a formatting-only commit (`cargo fmt`, 32 files) and a
  behavior-preserving clippy-fix commit (10 files); both crates now pass
  `cargo fmt --check` and `cargo clippy --all-targets -- -D warnings`
  (miniscore also with `--features jni`). No Rust baseline file remains.

## Swift

- **`[НП]`**: 362 `.swift` files under `src/ios` are not gated. The Linux
  runner has no `swiftc`/Xcode; the `swift` CI job is intentionally skipped and
  named `[НП]`, not reported as green. Enable warnings-as-errors/strict
  concurrency when a macOS runner is available.
