# Background work and diagnostics — P-48

Status: 24.12.2026 — **code-only** change (JVM/static). No device/G2
measurement was made, no APK was built or installed (G3), and `ui/**`,
`browser/**`, `src/ios/**`, `AndroidManifest.xml` and protected paths were not
changed. No speed, CPU, thread, wake-lock or memory claim is made; S6 remains
`[НП]` until a sanctioned G2 run.

## 1. What changed

All code changes are in `src/android/app/src/main/java/com/openminis/app/`.

| Area | Before | After |
|---|---|---|
| Orphan sweep (`MinisApp.kt`, `offload/AgentBoardOrphanSweep.kt`, `offload/AgentBoardRecorder.kt`) | `while (orphanSweepJob.isActive) { delay(60s); activeTasks() }` for the whole process lifetime, even on an empty board | Startup one-shot `cancelOrphansBefore(processStartMs)` (retried after the interval if it fails); event-driven sweep after a task reaches terminal (`AgentBoardRecorder.taskFinished`), explicitly under `NonCancellable`; a single fallback tick armed only while a task is active and rescheduled only when active rows remain, a sweep failed, or a task start raced the tick (`startGeneration`). Idle = zero `activeTasks()` queries |
| DynamicGate (`engine/DynamicGate.kt`, `engine/DeviceGuard.kt`, `sandbox/PRootGate.kt`) | `withPermit`/`PRootGate` polled every 50 ms; `tryAcquire` had an unreachable `while (true)` | Lock-protected waiter registry (`CompletableDeferred`): `acquire` parks, `release()` wakes all, `notifyCeilingChanged()` wakes all on a ceiling change; `DeviceGuard.apply` notifies every live gate when thermal status/divider changes. No polling loop, no unreachable loop. Held permits are still never revoked; a ceiling increase admits new work immediately |
| MCP live baselines (`engine/McpLiveRecheck.kt`, `service/SessionPurge.kt`) | Per-session map grew with every session; `clearSession` was not called by purge | Bounded LRU: `MAX_SESSIONS = 64`, `MAX_SERVERS_PER_SESSION = 16`, `TTL_MS = 30 min`. Expired sessions are dropped lazily on read/write; `SessionPurge.purge` clears both `McpLiveRecheck` and `McpToolCatalogCache.DEFAULT` for the deleted session |
| Network journal (`data/NetworkDiagnostics.kt`, `diagnostics/NetworkDiagnosticsRecorder.kt`, `engine/EngineAgentLoop.kt`, `engine/RoundNetworkJournal.kt`, `engine/EngineLoopOptions.kt`, `engine/ModelGateway.kt`, `engine/ProviderModelGateway.kt`, `MinisApp.kt`) | Five `NetworkJournal` record methods had zero callers (`recordAutoResume` was the only live record) | `NetworkDiagnostics` seam is injected through `EngineLoopOptions` (default `NetworkDiagnosticsRecorder`). `RoundNetworkJournal` bridges each engine round and reports `recordFailure` on a scheduled retry, `recordRetry` after the wait, `recordRecovery` when the round completes after retries, and on a terminal transport failure `recordGiveUp` (plus `recordFailure` with context when no retry had been scheduled, e.g. partial output or dispatched tools). Only transport/provider codes are journaled; local `MODEL_REPETITION_LOOP` and `EMPTY_RESPONSE` are excluded. Host is the provider's `throttleKey` (`ModelGateway.diagnosticHost`). The recorder fills `FailureContext` (concurrent streams, screen, connectivity) from `SessionActivityTracker`/`PowerManager`/`NetworkMonitor` and writes `NetworkJournal` |
| Install history (`data/InstallHistory.kt`, `AppDeferredStartup.kt`) | `recordIfChanged` had zero callers; `debug.installHistory` read an empty history | New deferred stage `installHistory` calls `InstallHistory.recordIfChanged(app)` after first frame on the background `minis-deferred-startup` thread (not on `MinisApp.onCreate` main path). Repeat on the same `versionCode` remains a no-op |
| Diagnostics timers (`diagnostics/WatchdogCadence.kt`, `ThreadWatch.kt`, `StartupTelemetry.kt`, `HangDetector.kt`, `JankMonitor.kt`) | — | **Not changed.** Their contribution is an S6 question; without `[ИЗМ]` S6 no timer/cadence was edited |
| `BrowserTabPool` (`browser/BrowserTabPool.kt`, `MinisApp.kt`) | — | **Not changed.** Verified static: `MinisApp.sharedBrowserTabPool` is `by lazy`, `ChatViewModel.browserTabPool` is `by lazy`, `SessionListScreen` creates its pool in `remember` only on that screen; the 60 s eviction loop starts in `BrowserTabPool.init` only after such a lazy construction, so no pool/eviction loop is created during app startup |

### NetworkJournal FALLBACK boundary

`RoundNetworkJournal.onFailure` calls `recordFallback` when the failure
policy suggests a handover (`decision.fallbackSuggested`) **and** the caller
declared `EngineLoopOptions.fallbackAvailable = true`. The line is marked as
a suggestion (`reason=handover suggested: ...`, `toHost=null`,
`sameModel=false`, `modelId` from `gateway.diagnosticModelId`); no destination
host is invented. The current production `ChatViewModel` does not pass
`fallbackAvailable` (default `false`) and B39/B40 removed automatic provider
switching from the turn driver, so no FALLBACK line is emitted on the current
production path. The seam is ready for the parked UI/manual-fallback path
(`P-45u`) or a future approved fallback feature; the recorder write itself
is covered by tests.

## 2. Orphan sweep ownership and event order

- **Owner:** `offload/AgentBoardOrphanWatch` (process singleton started once
  in `MinisApp` after the `:acra` early return, main process only).
- **Startup:** `AgentBoardOrphanSweeper.start(scope)` launches one
  `cancelOrphansBefore(processStartMs, now)` on `Dispatchers.IO` — the same
  dead-process cutoff as before. A successful pass arms no timer; a failing
  pass schedules the startup retry described below.
- **Task start:** `AgentBoardRecorder.taskStarted` calls
  `AgentBoardOrphanWatch.onTaskStarted()` after `AgentBoardLiveness.markLive`;
  this only arms one fallback tick (`interval = ORPHAN_SWEEP_INTERVAL_MS`),
  no DB query.
- **Task terminal:** `AgentBoardRecorder.taskFinished` (normal completion,
  failed, cancelled, or startup restore of an interrupted run) marks the task
  done and fires `onTaskFinished()` inside an explicit `NonCancellable` block
  (the whole write is already under `NonCancellable + Dispatchers.IO`, so the
  cancel path from `SubagentExecutor` cannot skip the sweep). The sweeper
  itself also runs `onTaskFinished()` under `NonCancellable`, performs the
  orphan check immediately under `AgentBoardLiveness.withExclusive` (same
  fresh-live-set recheck before `cancelOrphans` as before), then arms the
  fallback if active rows remain, a task start raced the sweep, or the sweep
  failed — and disarms it only when a successful sweep saw none.
- **Fallback tick:** after `intervalMs` it runs the same check once; it
  schedules a successor when the sweep observed active rows, the sweep threw
  (state unknown — retry next interval), or `startGeneration` changed while
  the tick was reading (a task started during the sweep and its
  `onTaskStarted()` saw the tick still active). A tick cancelled by a terminal
  event cannot re-arm itself (job identity checked under the state lock). No
  `while (true)` process-lifetime loop remains.
- **Startup failure:** if the startup `cancelOrphansBefore` throws, a
  dedicated startup retry job runs it again after `intervalMs` (repeating on
  further errors); a successful startup pass still arms no timer on an empty
  board.
- **Idle:** on a successful startup pass the one-shot is the only DB query;
  `activeTasks()` is called zero times. Tests use the coroutine test clock to
  prove no query after a 10-minute advance.

## 3. DynamicGate contract

- **Interface:** `tryAcquire()` (non-suspending probe), `acquire()` /
  `withPermit {}` (suspending), `release()`, `notifyCeilingChanged()`,
  `notifyAllCeilingChanged()`, `activeCount()`.
- **No lost wakeup:** the acquire check (`tryAcquireLocked`) and waiter
  registration happen under one lock; `release()` and ceiling notifications
  take the same lock, swap the waiter set, and complete the deferreds outside
  the lock. A waiter that loses the race re-checks and registers again.
- **Ceiling re-evaluation:** the `ceiling: () -> Int` lambda is called on
  every attempt. `DeviceGuard.apply` calls `DynamicGate.notifyAllCeilingChanged()`
  whenever `AgentConcurrency.thermalStatus` or `thermalDivider` changes, so
  both a shrink (stop new admissions) and an increase (admit parked waiters)
  take effect without polling. Held permits are never decremented by a
  ceiling change.
- **Callers:** `SubagentExecutor.parallelLimiter`/`backgroundLimiter` use
  `withPermit`; `PRootGate.beginWorkerSlot` now calls `gate.acquire()` instead
  of its own 50 ms loop.

## 4. Tests (`[ИЗМ]`)

- `offload/AgentBoardOrphanSweepTest` (10):
  - empty board → startup one-shot only, zero `activeTasks()`, no timer after
    10 virtual minutes;
  - normal completion → event sweep runs immediately and disarms the timer,
    no idle queries afterwards;
  - executor failure (an active row with no live executor) → the terminal
    event closes it as CANCELLED with the expected reason and recheck
    predicate;
  - fallback tick runs only while active rows remain, stops when the board
    empties;
  - fallback tick closes an executor-less row when no terminal event arrived,
    then disarms and stays idle;
  - a task started while a sweep is deciding keeps its fallback armed; the
    tick stops once the board empties;
  - `onTaskFinished()` from an already-cancelled coroutine still runs the
    sweep (R1);
  - a failed fallback sweep keeps the timer armed and retries next interval
    (R2);
  - a failed startup sweep retries its own `cancelOrphansBefore` after the
    interval (R2);
  - a task starting during a fallback tick keeps the fallback armed via the
    generation check (R3).
- `offload/AgentBoardOrphanSweepDaoTest` (3, Robolectric + in-memory Room):
  the startup cutoff closes RUNNING/PENDING rows left by a dead process and
  keeps a fresh row; the event sweep closes a real row whose executor vanished
  (`CANCELLED`, reason `the executor of this run is gone`) and keeps a live
  run untouched; `AgentBoardRecorder.taskFinished(cancelled = true)` called
  from a cancelled coroutine still runs the event sweep and closes an orphan
  row (R1).
- `engine/DynamicGateTest` (7): under/over ceiling, shrink keeps holders,
  wait/release order, ceiling increase wakes blocked waiters with no polling,
  64 concurrent acquire/release with no lost wakeup, cancellation leaves no
  permit, result pass-through.
- `engine/DeviceGuardStartupTest` (2): initial thermal read off-main and
  gate wait preserved without `pollMs`.
- `engine/McpLiveRecheckTest` (11: 7 existing + 4 new): existing baseline/verify tests,
  `clearSession` isolation, TTL expiry + lazy baseline re-creation, 64-session
  LRU eviction, 16-server per-session LRU eviction.
- `service/SessionPurgeMcpTest` (1, Robolectric): purging a session clears its
  `McpLiveRecheck` and `McpToolCatalogCache` entries, leaving another session
  intact.
- `engine/NetworkJournalWiringTest` (7): retry then recovery records
  `FAIL`/`RETRY`/`OK` with host/kind/attempt; exhausted retries record three
  `FAIL`, three `RETRY`, one `GIVEUP`; a fallback suggestion with
  `fallbackAvailable=true` writes `FALLBACK` with the model id and no
  destination host; non-transport content-filter failure writes nothing;
  terminal transient failure after partial output records `FAIL 1/1` +
  `GIVEUP attempts=1` (R4); terminal transient failure after a streamed tool
  dispatch records the same (R4); local `MODEL_REPETITION_LOOP` and
  `EMPTY_RESPONSE` retry decisions write nothing (R5).
- `diagnostics/NetworkDiagnosticsRecorderTest` (1, Robolectric): all five
  record methods reach `network-journal.log` with context fields.
- `data/InstallHistoryTest` (2, Robolectric): `recordIfChanged` appends one
  record for the current build and does not duplicate it on a second call; a
  pre-existing older `versionCode` entry is preserved and the new one is
  appended after it.
- `StartupSourceGuardTest` / `SubagentStartupGateTest` updated: stage
  `installHistory` exists and `InstallHistory.recordIfChanged` is not on the
  `MinisApp` critical path; the old `orphanSweepJob` poll is gone and
  `AgentBoardOrphanWatch.start` is after `markProcessStart`.

## 5. Gates and `[НП]`

Measured commands and results are recorded in the delivery report /
`09-EXECUTION-TRACKER.md §5`. The device part of P-48 remains `[НП]`:

- **G2 S6 `[НП]`:** 10-minute idle foreground/background before/after
  (CPU/RSS/threads/wakeups/DB query trace) was not run; G2 is not sanctioned.
  No statement is made that the whole app has zero idle CPU/wakeups — the
  JVM tests only pin the orphan-sweep zero-query idle behavior and the
  signal-based gate.
- **G3 `[НП]`:** APK was not assembled/installed; no size/startup claim.
- Diagnostics timers were deliberately left untouched because their S6
  contribution is unknown.
- `check_workspace_freshness` remains `[НП]` on the shallow clone.
- `WORKER-ERRORS.md` №9/№10 remain open (pre-existing, outside P-48 scope).
