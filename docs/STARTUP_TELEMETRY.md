# Startup staging, cold-start trace and release telemetry (P-38)

Code-side startup work for P-38 (staged init / ColdStartTrace / dev gates).
UI integration (first-frame UX, lazy screens/dynamic features, AppNavigation
force-home) remains with the UI session.

## 1. Staged initialization

`MinisApp.onCreate` keeps the critical path only:

- `:acra` reporter early return, safe-mode short-circuit, `AppLogger.init`,
  crash-frequency detection, `LaunchCycleBeacon.recordLaunch`;
- `HangDetector`, `JankMonitor`, `ThreadWatch`;
- feature-flag init (`ContextLiveDiet`, `ImageCountDiet`, `ContextNative`,
  `SseNative`, `BodyNative`, `EngineSwapPrefs`, `MemorySearchPrefs`, FTS);
- `AppDatabase` + core repositories/config (provider/chat/env/skill/MCP/
  memory/telegram/shortcut), config registry and `ModelsDevApi.init`;
- session stores, activity tracker, lifecycle/notification wiring.

All work that is not needed before the first frame is moved to
`AppDeferredStartup.stages(app)` and executed by `StagedStartup` on a
single daemon thread (`minis-deferred-startup`, background priority) after
`ColdStartTrace.awaitFirstFrameSignal` completes (bounded fallback
`StagedStartup.FIRST_FRAME_WAIT_MS = 1500 ms` for headless/service-only
processes). Each stage is isolated: a failure is logged and recorded in the
trace, and later stages still run.

Deferred stages (named for trace attribution):

| Stage | Work |
|---|---|
| `telemetry` | start `StartupTelemetry` (initial sample + 60 s daemon sampler) |
| `sandbox` | `RootfsManager.getInstance`, supermemory boot when FTS is off |
| `mounts` | `PRootKernel.applyMountedFoldersSnapshot`, live mount `onChange` wiring |
| `network` | `NetworkMonitor.start` (DNS write + ConnectivityManager callback) |
| `offloadServer` | `NativeOffloadServer.start` (bounded socket bind), `ShizukuManager.init` |
| `telegramVault` | `TelegramVaultManager.ensureStarted` |
| `builtinGraphs` | preset agent-graph seeding (idempotent, UI screen is not first frame) |
| `ghostAlarms` | legacy internal alarm replay (`runGhostAlarmMigration`) |

Safe-mode and the `:acra` reporter process never reach either path;
`StartupModePolicy.shouldScheduleDeferred` is an additional guard inside
`StartupStages.scheduleDeferred`. Force-home logic in `AppNavigation` is
untouched.

## 2. ColdStartTrace stages

`cold_start_trace`-style marks are kept in a bounded map (32 entries) with
elapsed-realtime milliseconds from process start:

- `appInit` — end of the critical `MinisApp.onCreate` path;
- `monitors`, `coreRepos`, `config` — critical segments;
- `activityCreated` — `MainActivity` activity setup;
- `firstFrame` — first Choreographer frame; also opens the first-frame gate;
- `deferred.<stage>` / `deferred.<stage>.failed` — per-stage completion or
  failure, with `stageMs=...` in the log detail;
- `deferred.fallback` — first-frame wait timed out;
- `deferredDone` — all deferred stages finished.

`ColdStartTrace` still logs to tag `Minis.ColdStart` and `AppLogger`
category `ColdStart`. `appCreateDone()` now means the critical path is
ready; `deferredDone(durationMs)` is the separate end of background
bring-up.

## 3. Release telemetry

`StartupTelemetry` is process-scoped, small and always on:

- one daemon thread (`minis-telemetry`, background priority) samples every
  60 s plus one immediate sample at `start()` and one after deferred startup
  (`StartupTelemetry.sampleNow`);
- only bounded aggregates are stored: count/total/max/last for TTFT and
  min/avg/max/last for Java heap, native heap and RSS;
- RSS comes from `/proc/self/statm` resident pages × page size; no
  `Debug.getMemoryInfo()` full-device `/proc` walk;
- no `Context` is retained; daemon thread dies with the process; there is
  no per-sample list and no disk write from the sampler;
- TTFT is measured on monotonic `System.nanoTime()` from request start to
  the first content event in `ProviderModelGateway.stream`; after the first
  token the hook is one boolean check.

`StartupTelemetry.snapshotJson()` contains `coldStartStages`, `ttft`
(count/avg/max/last + bounded per-provider map, max 8), `memory`,
`samplingIntervalMs` and `uptimeMs`. Logging goes through `AppLogger`
(silent in release unless the user enables logging; debug/clone builds see
it in logcat). Real device cold-start/TTFT/heap numbers remain `[НП]` until
G2.

## 4. Dev-only gates

`DevGates` centralises release gating:

- `DebugServer.start()` refuses to start when `DevGates.debugToolsEnabled()`
  is false;
- `DebugRPCHandler.handle()` rejects every method when `DevGates.rpcAllowed()`
  is false (defence in depth even if constructed);
- `AllocProbe.snapshot()`/`measure()` return `{"error":"debug-only"}` when
  `DevGates.allocProbeEnabled()` is false;
- `MinisApp` keeps `DebugServer` start and `minis-debug` handler registration
  under `if (BuildConfig.DEBUG)`; `LLMRequestLog.add` and
  `DebugMethodRegistry` were already DEBUG-gated.

Clone builds set `BuildConfig.DEBUG=true` in `build.gradle.kts` so local
harnesses keep working; release builds evaluate false.

## 5. Decisions and not-run items

- **UP-012 (lazy heavy screens / dynamic features):** not implemented in
  P-38. The app is a single `:app` module; no measurement yet shows heavy
  screens on the cold-start critical path. Decision: keep static
  composition, measure after G2; only introduce lazy boundaries or dynamic
  features if measurement shows a first-frame win. `[НП]` device
  measurement.
- **UP-032 (APK inventory / chunk count):** APK is not assembled in P-38
  (G3 gated). Static inventory (resources/assets/libs) is recorded in
  `docs/RELEASE_BOUNDARY.md` context; a real APK file/size/entry inventory
  remains `[НП]` until G3.
- **`largeHeap=true`:** still present in `AndroidManifest.xml`; not changed
  in the code part (manifest/UI-adjacent decision, needs measurement with
  StartupTelemetry memory samples).
- **Device numbers:** cold start, TTFT, heap/RSS on real hardware — `[НП]`
  until G2; all JVM tests use Robolectric/pure fixtures.

## 6. Tests and commands

- `StartupStagesTest` — deferred stages wait for first frame, order,
  failure isolation, timeout fallback, idempotence, safe-mode/ACRA policy.
- `ColdStartTraceTest` — bounded stage map, first-frame gate, reset.
- `StartupTelemetryTest` — TTFT/memory aggregates, statm parser, snapshot,
  initial sample.
- `DevGatesTest` — release/debug gate decisions and clone port separation.
- `StartupSourceGuardTest` — source guards: safe-mode returns before
  deferred scheduling, heavy calls are absent from MinisApp and present in
  AppDeferredStartup, debug tools reference DevGates.

```bash
cd src/android && ./gradlew :app:testCloneUnitTest --tests 'com.openminis.app.StartupStagesTest' \
  --tests 'com.openminis.app.StartupSourceGuardTest' \
  --tests 'com.openminis.app.diagnostics.ColdStartTraceTest' \
  --tests 'com.openminis.app.diagnostics.StartupTelemetryTest' \
  --tests 'com.openminis.app.diagnostics.DevGatesTest' --no-daemon
```
