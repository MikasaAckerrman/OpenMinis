# Test manifest (P-05)

<!-- generated from config/tests/manifest.json by scripts/check_test_manifest.py --write-doc -->

Single registry of Minis test suites. Counts below are verified against the
tree by `scripts/check_test_manifest.py`; CI also prints the actual counts from
the JUnit XML report and lists every suite that is not executed.

Manifest snapshot: `2026-12-23`.

## Policy

- `manifest_update_policy`: When adding/removing tests, run --update and --write-doc in the same reviewed commit; CI fails on count drift or stale docs/TEST_MANIFEST.md.
- `new_test_policy`: Every new test is registered in this manifest and either run by a CI job or explicitly listed as not-run/compile-only with [НП] and a reason.
- `orphan_policy`: Every test file must belong to a registered suite root; scripts/check_test_manifest.py fails on any tracked/live test file outside the manifest.
- `test_retirement_policy`: Tests are never retired or deleted by age (ZCode retirement policy rejected). Deletion requires an explicit reviewed change with replacement coverage or a documented reason.
- `unrun_policy`: Suites that are not executed are printed as NOT RUN by CI and never reported as green.

## Suites

| Suite | Paths | Files | Tests | Execution | CI job | Status | Local command |
|---|---|---:|---:|---|---|---|---|
| `android-jvm` — Android JVM unit tests (Robolectric-compatible, clone variant) | `src/android/app/src/test/**/*.kt` | 405 | 3065 | full | JVM unit tests (no APK) | run (full JVM clone unit suite; actual JUnit XML counts are printed by CI and check_test_manifest.py) | `cd src/android && ./gradlew :app:testCloneUnitTest :app:jacocoCloneUnitTestReport --no-daemon -Dorg.gradle.jvmargs="-Xmx4g"` |
| `android-instrumented` — Android instrumented tests (androidTest) | `src/android/app/src/androidTest/**/*.kt` | 8 | 91 | compile-only | JVM unit tests (no APK) — :app:compileDebugAndroidTestKotlin | compile-only; execution not-run [НП] | `cd src/android && ./gradlew :app:compileDebugAndroidTestKotlin --no-daemon -Dorg.gradle.jvmargs="-Xmx4g"` |
| `gate-python` — Gate/script regression tests (Python unittest) | `scripts/tests/test_*.py` | 14 | 120 | full | Lint / dangerous-pattern / detekt gates (no APK) | run (CI + local) | `python3 -m unittest discover -s scripts/tests -v` |
| `rootfs-mcp-cli-android` — Rootfs minis-mcp-cli startup-timeout + P-31 pool/OAuth tests (Android asset copy) | `src/android/app/src/main/assets/default_mount/usr/local/lib/minis-mcp-cli/test_*.py` | 2 | 26 | full | Lint / dangerous-pattern / detekt gates (no APK) | run (26 tests, stdlib unittest; asset copy) | `cd src/android/app/src/main/assets/default_mount/usr/local/lib/minis-mcp-cli && python3 test_startup_timeout.py && python3 test_mcp_pool.py` |
| `rootfs-mcp-cli-ios` — Rootfs minis-mcp-cli startup-timeout + P-31 pool/OAuth tests (iOS asset copy) | `src/ios/default_mount/usr/local/lib/minis-mcp-cli/test_*.py` | 2 | 26 | full | Lint / dangerous-pattern / detekt gates (no APK) | run (26 tests, stdlib unittest; asset copy) | `cd src/ios/default_mount/usr/local/lib/minis-mcp-cli && python3 test_startup_timeout.py && python3 test_mcp_pool.py` |
| `rust-miniscore` — Rust miniscore unit/integration tests | `src/native/miniscore/src/**/*.rs` | 15 | 61 | full | Rust core tests (miniscore) | run (59 pass + 2 ignored; --features jni bridge tests also run) | `cd src/native/miniscore && cargo test` |
| `rust-minisd` — Rust minisd daemon unit/integration tests | `src/native/minisd/src/**/*.rs` | 24 | 126 | full | Rust daemon tests (minisd) | run (125 pass + 1 ignored; ignored holds the release grep/glob benchmark) | `cd src/native/minisd && cargo test` |
| `ios-xctest` — iOS XCTest unit tests (MinisTests) | `src/ios/MinisTests/**/*.swift` | 15 | 196 | not-run | iOS XCTest + Swift gate [НП] (requires macOS/Xcode; skipped) | not-run [НП] | `xcodebuild test -project src/ios/Minis.xcodeproj -scheme Minis -destination 'platform=iOS Simulator,name=iPhone 15'` |
| `ios-uitests` — iOS XCUITest UI tests (MinisUITests) | `src/ios/MinisUITests/**/*.swift` | 1 | 7 | not-run | iOS XCTest + Swift gate [НП] (requires macOS/Xcode; skipped) | not-run [НП] | `xcodebuild test -project src/ios/Minis.xcodeproj -scheme Minis -destination 'platform=iOS Simulator,name=iPhone 15'` |

## Auxiliary checks

| ID | Name | Files | Execution | CI job | Command |
|---|---|---:|---|---|---|
| `jni-smoke` | Host JVM JNI smoke for libminiscore.so (SSE vectors + panic -> null) (`src/native/miniscore/tools/jni_smoke/JniSmoke.java`<br>`src/native/miniscore/tools/jni_smoke/MinisCore.java`) | 2 | full | Rust core tests (miniscore) | `cd src/native/miniscore && cargo build --features jni && cargo build --release --features jni && javac -d target/jni-smoke tools/jni_smoke/MinisCore.java tools/jni_smoke/JniSmoke.java && java -Djava.library.path=target/debug -cp target/jni-smoke JniSmoke ../../android/app/src/test/java/com/openminis/app/provider/openai/SseNativeTest.kt` |

## Not run / absent suites (explicit `[НП]`, not green)

- `android-instrumented` — Android instrumented tests (androidTest): **compile-only; execution not-run [НП]** — Execution requires a device/emulator (G2). CI compiles the Kotlin sources only; no APK is built or installed, and no device test has been run.
- `ios-xctest` — iOS XCTest unit tests (MinisTests): **not-run [НП]** — Requires macOS/Xcode and an iOS simulator; Linux CI has no Swift/Xcode toolchain and the iOS job is intentionally skipped, never green.
- `ios-uitests` — iOS XCUITest UI tests (MinisUITests): **not-run [НП]** — Requires macOS/Xcode and an iOS simulator; Linux CI has no Swift/Xcode toolchain and the iOS job is intentionally skipped, never green.
- `browser-e2e` — Browser/E2E suite (Playwright/Cypress/Detox/Maestro/Espresso): **absent [НП]** — No tracked browser/E2E harness or spec was found. iOS XCUITest is the only UI target and is not run; Android instrumented tests are compile-only until G2.

## Critical-path coverage matrix

| Critical path | Required test files | Status | Note |
|---|---|---|---|
| Context/prompt budget, compaction input and native context seam | `src/android/app/src/test/java/com/openminis/app/data/ContextPolicyBudgetTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/data/ContextWindowBudgetTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/data/ContextPressureTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/data/ContextLiveDietFlagTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/engine/ContextLiveDietTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/engine/ContextNativeWiringTest.kt` | covered (JVM) | Caps and context-window policy; Rust context/Sse vectors overlap via miniscore tests. |
| Engine loop, streaming dispatch, interruption and retry policy | `src/android/app/src/test/java/com/openminis/app/engine/EngineAgentLoopTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/engine/EngineStreamingDispatchTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/engine/EngineQueueInterruptTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/engine/NetworkRetryPolicyTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/engine/ReasoningLoopWatchTest.kt` | covered (JVM) | Critical engine package floor 90% line coverage. |
| Tool scheduling, preflight, permissions and approval hooks | `src/android/app/src/test/java/com/openminis/app/engine/ToolSchedulerTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/engine/ToolPreflightEngineTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/engine/PermissionGateTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/engine/ReadOnlyShellPolicyTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/engine/HookEngineTest.kt` | covered (JVM) | Engine-critical path; new tool policy changes require a test here. |
| Provider request/wire formats (OpenAI, Anthropic, Gemini, gateway) | `src/android/app/src/test/java/com/openminis/app/provider/OpenAIProviderTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/provider/AnthropicProviderTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/provider/GeminiProviderTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/engine/ProviderModelGatewayTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/provider/openai/SseNativeTest.kt` | covered (JVM + JNI smoke) | Critical provider package floor 38% line coverage. |
| Persistence, Room migrations and message durability | `src/android/app/src/test/java/com/openminis/app/data/db/DatabaseMigrationTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/data/db/ChatSearchSessionsQueryTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/data/StreamDurabilityTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/data/MutationJournalTest.kt` | covered (JVM Robolectric) | Migration tests are JVM-only; on-device upgrade smoke remains [НП] until G2. |
| Memory caps, prompt injection, canon and FTS index | `src/android/app/src/test/java/com/openminis/app/data/repository/MemoryRepositoryCapsTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/data/repository/MemoryRepositoryInjectionTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/data/MemoryCanonTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/memory/FtsMemoryIndexTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/memory/SupermemoryBridgeTest.kt` | covered (JVM) | Caps: GLOBAL 8 000 / daily 7 802 / relevant API 4 000 / getMemory <=30KB. |
| Session lifecycle, compaction routes, message surgery and deletion | `src/android/app/src/test/java/com/openminis/app/data/SessionDeletionPolicyTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/data/MessageSurgeryTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/data/CompactionCutPolicyTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/data/CompactRouteTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/data/SessionGCTest.kt` | covered (JVM) | Chat history must stay shown as it was; no auto-compact behavior changes. |
| Multi-agent graphs, task board, subagent spawn/retries | `src/android/app/src/test/java/com/openminis/app/offload/AgentBoardLogicTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/offload/AgentGraphRunnerRetryTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/offload/SubagentSpawnValidationTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/offload/TaskBoardTest.kt` | covered (JVM) | Agent board/task persistence also covered by ProviderDatabase migration chain. |
| Secret redaction, OAuth logs and local debug-server authentication | `src/android/app/src/test/java/com/openminis/app/logging/SecretRedactionTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/auth/OAuthLogRedactionTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/data/model/ProviderConfigDetachTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/debug/DebugServerAuthTest.kt` | covered (JVM) | Credentials are never read/printed by P-05; this checks redaction logic only. |
| Native Rust core SSE/context + host JNI boundary | `src/android/app/src/test/java/com/openminis/app/nativecore/MinisCoreFallbackTest.kt`<br>`src/android/app/src/test/java/com/openminis/app/provider/openai/SseNativeTest.kt`<br>`src/native/miniscore/src/sse.rs`<br>`src/native/miniscore/src/context/protocol.rs` | covered (JVM + cargo test + JNI smoke) | miniscore cargo: 59 pass + 2 ignored; scripts/rust_coverage.py measures line coverage. |
| Rust daemon RPC, workspace files and Telegram tools | `src/native/minisd/src/rpc.rs`<br>`src/native/minisd/src/engine/files.rs`<br>`src/native/minisd/src/telegram/tools/mod.rs` | covered (cargo test) | minisd cargo: 125 pass + 1 ignored (release benchmark); own-source line coverage floor 67%. |
| Gate scripts and CI policy regressions | `scripts/tests/test_check_architecture.py`<br>`scripts/tests/test_check_dangerous_patterns.py`<br>`scripts/tests/test_check_kotlin_warnings.py`<br>`scripts/tests/test_check_room_schema_ratchet.py`<br>`scripts/tests/test_check_test_manifest.py`<br>`scripts/tests/test_check_coverage.py`<br>`scripts/tests/test_check_release_boundary.py`<br>`scripts/tests/test_check_docs_links.py`<br>`scripts/tests/test_git_guard.py` | covered (Python unittest + CI lint job) | Counts are verified by scripts/check_test_manifest.py. |
| Embedded minis-mcp-cli startup/timeout logic (rootfs asset) | `src/android/app/src/main/assets/default_mount/usr/local/lib/minis-mcp-cli/test_startup_timeout.py`<br>`src/ios/default_mount/usr/local/lib/minis-mcp-cli/test_startup_timeout.py` | covered (Python unittest in CI lint job) | Previously orphan test found by the P-05 manifest scan; both asset copies are identical and registered. |
| Android instrumented/device tests | `src/android/app/src/androidTest/**/*.kt` | compile-only [НП] (G2) | 8 files / 91 tests compile in CI but execute only on a device/emulator. |
| iOS XCTest and XCUITest | `src/ios/MinisTests/*.swift`<br>`src/ios/MinisUITests/*.swift` | not-run [НП] (macOS/Xcode) | 16 files / 203 test functions; no macOS runner in this Linux CI; job is skipped. |

## Device smoke (only under G2)

- **Status:** [НП] until G2 — not executed in P-05
- **Scenario:** Upgrade + launch smoke on a physical/emulated Android device for the clone build (after G2 approval)
- **Expected:** App launches, migrations complete, existing rows remain visible, no crash or schema validation error within 5 minutes.
  1. Build the clone variant only under separate G2/APK approval (never in P-05); do not touch a user's real profile.
  1. Install over an older clone build that has pre-existing sessions, messages and providers; launch the app and wait for the home screen.
  1. Verify existing sessions/providers are readable after Room migrations AppDatabase v19 / ProviderDatabase v7; open one session and background/foreground the app.
  1. Check logcat for fatal exceptions or Room schema-validation errors; no credential entry and no provider network call is required.
- **Reason:** G2 (device/emulator execution) and APK builds are forbidden in P-05; no APK/device/state changes were made.

## Commands

```bash
# verify manifest counts, orphan tests, critical-path links and doc sync
python3 scripts/check_test_manifest.py --check-doc

# refresh recorded counts after adding/removing tests (reviewed commit)
python3 scripts/check_test_manifest.py --update
python3 scripts/check_test_manifest.py --write-doc docs/TEST_MANIFEST.md

# local JVM run (clone variant; no APK)
scripts/test_all.sh
```
