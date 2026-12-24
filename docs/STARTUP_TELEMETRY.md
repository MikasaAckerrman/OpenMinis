# Startup staging, cold-start trace and release telemetry (P-38, P-44)

Code-side startup work for P-38 (staged init / ColdStartTrace / dev gates) and
P-44 (remaining main-thread cold-start work). UI integration (first-frame UX,
lazy screens/dynamic features, AppNavigation force-home) remains with the UI
session.

## 1. Staged initialization and P-44 off-main work

`MinisApp.onCreate` keeps the critical path only:

- `:acra` reporter early return, safe-mode short-circuit, `AppLogger.init`,
  crash-frequency detection, `LaunchCycleBeacon.recordLaunch`;
- `HangDetector`, `JankMonitor`, `ThreadWatch`;
- feature-flag init (`ContextLiveDiet`, `ImageCountDiet`, `ContextNative`,
  `SseNative`, `BodyNative`, `EngineSwapPrefs`, `MemorySearchPrefs`, FTS
  context bind only — the engine is lazy);
- `AppDatabase` + core repositories/config (provider/chat/env/skill/MCP/
  memory/telegram/shortcut), config registry and `ModelsDevApi.init`;
- session stores, activity tracker, lifecycle/notification wiring.

P-44 moved the remaining blocking main-thread work off the critical path
without changing safe-mode/crash-loop order:

- `CrashFrequencyDetector.checkAtLaunch` and `AppLogger.init` stay **before**
  the safe-mode gate. `AppLogger.init` no longer mkdirs `logs/` (lazy at the
  first actual write); `LaunchCycleBeacon.appendLine` creates the parent at
  first write so the beacon is never lost.
- `SubagentStartup.markProcessStart()` (one timestamp assignment, no I/O)
  stays after the `:acra` early return and before the orphan sweep. The
  blocking permission/BG/background-run restore
  (`SubagentStartup.restore`) runs on `Dispatchers.IO` **after** the safe-mode
  gate; safe-mode never touches those stores and the main thread never pays
  the `commit()`s.
- `FtsMemoryIndex.init(context)` only stores the app context. The
  platform → bundled → supermemory cascade runs lazily on the first memory
  operation or in the deferred `fts` stage via `warmUp()`; the first-use
  binding is guarded by `initLock` so concurrent callers bind once.
- `SkillRepository` construction is I/O-free: the initial catalog load runs
  on its IO scope and `ensureLoaded()` / `isLoaded()` is the readiness
  contract. The deferred `skillRepo` stage awaits it; `reloadFromDisk()`
  never blocks screen entry before the initial load and keeps its stat-gate.
- `DeviceGuard.start` registers the thermal listener and reads the initial
  thermal/low-RAM state on a dedicated daemon thread; `awaitInitialized()` is
  called by `DynamicGate` and `SubagentExecutor` before admitting workers, so
  the clamp is applied before the first worker without blocking startup.
- `SoulStore` seeding happens lazily in `load()` (first real read);
  `refreshCache` runs in the deferred `soul` stage off-main.
- `PRootKernel.registerGlobalBindMounts` only fills the path map;
  `ensureGlobalBindMountDirs` materializes the four global dirs in the
  deferred `mounts` stage (and in `PRootKernel.boot` before shells).
- `MutationJournal`/`NetworkJournal` init no longer mkdirs `logs/`; `write()`
  creates the parent lazily. A write after init is never dropped because the
  directory did not exist.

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
| `installHistory` | `InstallHistory.recordIfChanged(app)` off-main; appends one record per installed `versionCode` (P-48) |
| `fts` | `FtsMemoryIndex.warmUp()` (lazy engine first-use cascade) |
| `skillRepo` | `SkillRepository.ensureLoaded()` (awaits background catalog load) |
| `soul` | `SoulStore.ensureExists` + `refreshCache` off-main |
| `sandbox` | `RootfsManager.getInstance`, supermemory boot when FTS is off |
| `hookConfig` | [P-52] `ToolHooks.configure(app)`: resolve the rootfs `hooks.json` path, app-private executable trust store and PRoot tmp dir off-main |
| `mounts` | `PRootKernel.ensureGlobalBindMountDirs`, `applyMountedFoldersSnapshot`, live mount `onChange` wiring |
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
- P-44 boundary marks: `preSafeMode`, `logsInit`, `launchBeacon`, `ftsInit`,
  `skillRepo`, `soul`, `bindMounts`, `deviceGuard`;
- background completion marks: `subagentRestore` (post-safe-mode IO restore),
  `deviceGuard.initial` (thermal/low-RAM applied off-main);
- `activityCreated` — `MainActivity` activity setup;
- `firstFrame` — first Choreographer frame; also opens the first-frame gate;
- `deferred.<stage>` / `deferred.<stage>.failed` — per-stage completion or
  failure, with `stageMs=...` in the log detail (includes `deferred.fts`,
  `deferred.skillRepo`, `deferred.soul`);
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

Clone builds set `BuildConfig.DEBUG` in `build.gradle.kts` so local
harnesses keep working; release builds evaluate false.

## 5. Decisions and not-run items

- **P-44 scope:** code-only JVM/static work; device S1 before/after and the
  ≥25% main-thread contribution threshold remain `[НП]` until G2 is
  sanctioned. No runtime, speed, battery or memory claim is made.
- **Not moved in P-44:** `CrashFrequencyDetector.checkAtLaunch` and
  `AppLogger.init` stay before safe-mode by design (crash-loop protection);
  `LaunchCycleBeacon.recordLaunch` remains on main (it feeds the UI
  launch resolver synchronously) and now has a trace mark — candidate for
  measurement/a later move after S1 if it shows above noise.
- **FTS fallback policy:** if the lazy cascade fails on first use,
  `MemorySearchPrefs.useFts` flips to false and memory search uses the
  supermemory server; `warmUp()` returns false without throwing.
- **Skill catalog:** the background load is awaited by the deferred stage and
  by synchronous callers via `ensureLoaded()`; `reloadFromDisk()` preserves
  the stat-gate and mid-session discovery contract.
- **DeviceGuard order:** `DynamicGate.tryAcquire()` and
  `SubagentExecutor.runSingle()/runGraph()` await the initial thermal/RAM
  read before a worker is admitted; `DeviceGuard.start` never blocks the
  main thread on Binder reads.
- **`worker` line ceilings:** `SubagentExecutor.kt` remains ≤2050,
  `PRootKernel.kt` ≤1126, `SkillRepository.kt` ≤1660, `MinisApp.kt` ≤1287.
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
- **`deps`/supply-chain/room:** unchanged by P-44.

## 6. Tests and commands

- `StartupStagesTest` — deferred stages wait for first frame, order,
  failure isolation, timeout fallback, idempotence, safe-mode/ACRA policy.
- `ColdStartTraceTest` — bounded stage map, first-frame gate, reset.
- `StartupTelemetryTest` — TTFT/memory aggregates, statm parser, snapshot,
  initial sample.
- `DevGatesTest` — release/debug gate decisions and clone port separation.
- `StartupSourceGuardTest` — safe-mode order (crash check → AppLogger →
  safe-mode), P-44 trace marks, new deferred stages, constructor I/O guard.
- P-44 regression suites: `SubagentStartupGateTest` (ACRA/safe-mode/IO
  order), `SubagentStartupRestoreTest` (Android prefs restore after process
  death), `FtsLazyInitTest` (context-only init + concurrent first-use),
  `FtsCapabilityFallbackTest`/`FtsMemoryIndexTest` (cascade/JDBC),
  `SkillRepositoryLazyInitTest` (I/O-free constructor, readiness, reload),
  `DeviceGuardStartupTest` (off-main initial read, gate ordering),
  `SoulStoreLazyTest` (lazy ensure, cache refresh), `PRootBindMountsTest`
  (map-only register, deferred mkdirs, file_read resolution),
  `StartupLazyLogsTest` (lazy mkdirs for journals/AppLogger).

```bash
cd src/android && ./gradlew :app:testCloneUnitTest --tests 'com.openminis.app.StartupStagesTest' \
  --tests 'com.openminis.app.StartupSourceGuardTest' \
  --tests 'com.openminis.app.diagnostics.ColdStartTraceTest' \
  --tests 'com.openminis.app.diagnostics.StartupTelemetryTest' \
  --tests 'com.openminis.app.diagnostics.DevGatesTest' --no-daemon
```

## 7. P-44 measured run (23.12.2026, `[ИЗМ]`)

Host JVM/static only; no device/APK work was done (G2/G3 not sanctioned):

- Fresh full JVM (`:app:testCloneUnitTest :app:jacocoCloneUnitTestReport
  --rerun-tasks --offline --no-daemon`, JDK17): **420 suites / 3081 tests /
  0 failures / 0 errors / 1 skipped**, BUILD SUCCESSFUL in 3m15s, 33 tasks
  executed.
- Fresh `:app:detekt :app:compileDebugAndroidTestKotlin --rerun-tasks`:
  BUILD SUCCESSFUL in 2m10s, 31 tasks executed; warning ledger **53/53**,
  0 regressions (35 files; required compile tasks executed).
- JVM coverage floor OK: **19692/107367 lines = 18.34%**, branches
  **10241/83998 = 12.19%**, 754 source files (data 45.57%, engine 93.02%,
  provider 51.40%).
- Python `unittest discover`: **120** tests OK.
- Static gates: dangerous patterns 803/813 (0 regressions, reduced by 10);
  architecture `--baseline config/architecture/baseline.json
  --changed-from 456cdc7b9b2936d2199f57ea056a944a0797548b`: 0 new / 80
  legacy matched, changed_files=15, closure=208; docs links 62/82; secrets
  2613 text files / 0 findings; test manifest 9 suites / 493 files / 3734
  tests (`android-jvm` 412/3081); license 39/41/9/4/6/1; release boundary,
  room ratchet v19/v7, supply-chain 33/8.11.1/7/1, redaction 20, rootfs MCP
  13+13 ×2 and push guard OK (push guard after commit).
- **`[НП]`:** device S1 before/after and the ≥25% main-thread contribution
  target; APK size/composition; runtime/speed/battery/memory; CI after push;
  `check_workspace_freshness` (shallow clone).
