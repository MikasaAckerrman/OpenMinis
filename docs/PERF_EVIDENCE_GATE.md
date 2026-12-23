# Performance baseline and Evidence Gate (P-42)

Status: 23.12.2026 — **code-only harness/static part**. No device was touched
(G2), no APK was assembled/installed (G3), and no UI/browser file was changed.
The executable device scenarios are prepared and refuse to run without an
explicit sanction flag; S1–S6 and the APK part of S7 remain `[НП]`.

## 1. What P-42 adds

| Artifact | Role |
|---|---|
| [config/perf/scenarios.json](../config/perf/scenarios.json) | Executable S1–S7 definitions: gates, minimum runs, metrics, fixtures, logcat tags, prepare/per-run/collect/cleanup argv, manual action notes |
| [scripts/perf_evidence.py](../scripts/perf_evidence.py) | Stdlib-only Evidence Gate CLI: scenario plans, git baseline manifest, static S7 inventory, raw-sample verification and stats, sanctioned scenario runner |
| [config/perf/baseline-manifest.json](../config/perf/baseline-manifest.json) | Static baseline manifest for the unchanged app slice (`e334c73e`), `[НП]` device block and `[НП]` scenarios |
| [config/perf/static-inventory.json](../config/perf/static-inventory.json) | Static S7 inventory of tracked assets and `jniLibs` with per-file sha256; APK inventory is `[НП]` until G3 |
| [src/android/app/src/test/java/com/openminis/app/data/PerfFixtureFactory.kt](../src/android/app/src/test/java/com/openminis/app/data/PerfFixtureFactory.kt) | Test-only synthetic fixtures: `providers-200` and `session-100/400/1000` |
| [src/android/app/src/test/java/com/openminis/app/data/PerfFixtureContractTest.kt](../src/android/app/src/test/java/com/openminis/app/data/PerfFixtureContractTest.kt) | JVM/Robolectric contract tests for fixtures (5 tests) |
| [scripts/tests/test_perf_evidence.py](../scripts/tests/test_perf_evidence.py) | Python regression tests for the harness (29 tests) |

The harness does not change app behaviour and does not add any release path:
`PerfFixtureFactory` lives under `src/test`, fake keys are generated at test
time, and no production source imports it.

## 2. Evidence Gate rules

Rules stay exactly as in `34-PERF-STABILITY-PLAN-PROPOSAL.md §0.1–0.3`:

- performance acceptance requires `[ИЗМ]` before/after on the same device,
  build and scenario, with raw logs saved (path + sha256) and reproducible
  commands;
- minimum runs: **10** for cold start (S1), **10 per session-size variant**
  (`session-100` / `session-400` / `session-1000`; 30 total) for S2, **5** for
  S3/S4, **10** for S5 (N=200), **5** for S6 (each run includes a 600 s idle
  wait), 1 for S7;
- report all runs via `min / median / p90 / p95 / max` plus spread;
- manifest records branch, `base_commit`, `candidate_commit`, merge-base and
  sha256 of the `git diff` patch; device metadata (build type/version, device,
  Android, thermal status, battery, screen, runs) is required for a measured
  run;
- `[НП]` **never** closes performance acceptance; without G2/G3 the scenario
  remains `[НП]` and the particle cannot be declared faster;
- UI scenarios S2–S4 and S3–S4 must be measured on one UI line (baseline commit
  and after commit on that line); comparing the code branch with the UI branch
  is forbidden. Actual UI branch/SHA refs are `[НП]` until the UI session
  supplies them;
- no unmeasured speed claims for static cleanups; no real keys or real chats
  in fixtures.

`scripts/perf_evidence.py summarize` enforces the run minimum (per variant for
S2), verifies every raw log exists inside the sample directory and matches its
recorded sha256, and rejects missing/extra metrics or variants. Without
`--variant`, S2 returns a per-variant breakdown and requires >= 10 valid samples
for each of `session-100`, `session-400` and `session-1000`; with
`--variant session-400` it returns that single series (still >= 10 samples).
`verify-manifest` enforces commit/merge-base/SHA-256 shapes, requires explicit
branch names, rejects a measured scenario without a sanctioned gate, sufficient
runs (S2: 30 total, 10 per variant) and hashed raw logs, and refuses to mix a
`[НП]` device block with measured scenarios.

## 3. Scenarios S1–S7

| ID | Scenario | Gate | Runs | Metric | Fixture / action |
|---|---|---|---:|---|---|
| S1 | Cold start: force-stop → launch → first frame | G2 | 10 | `coldStartFirstFrameMs` | clean state; `am force-stop` + `am start -W`; tags `Minis.ColdStart`, `Minis.StartupTelemetry`, `Minis.Perf`, `HangDetector` |
| S2 | Open session: tap card → first frame, 100/400/1000 messages | G2 | 10 × 3 (30) | `tapToFirstFrameMs` | `session-100/400/1000` (variant per sample); manual tap; `[Perf][LongCtx]`, `Minis.Jank`, `HangDetector` |
| S3 | Long-history scroll: slow drag + fling, idle and during stream | G2 | 5 | `scrollJankFrames` | `session-400/1000`; manual gesture; `Minis.Jank`, `debug.jankStats` |
| S4 | Streaming: long answer with tables/code/tools | G2 | 5 | `streamTtftMs` | live provider chosen by operator; `Minis.StreamPerf`, `Minis.StartupTelemetry`, `Minis.Jank` |
| S5 | Providers N=200: list, search, collapse/expand, scroll, save key, details | G2 | 10 | `providerListJankFrames` | `providers-200`; manual sequence; `Minis.Jank`, `debug.jankStats` |
| S6 | Idle/background 10 minutes (screen on/off) | G2 | 5 × 600 s | `idleCpuRssDelta` | normal idle state; `duration_s: 600` honored per run; `Minis.StartupTelemetry`, `Minis.Jank`, `HangDetector` |
| S7 | APK/asset inventory | G3 | 1 | `inventoryBytes` | static source inventory via `perf_evidence.py inventory`; APK entries only under G3 |

Common device setup for S1–S6: enable `debug.logs.setEnabled` through the debug
RPC (the same toggle gates `PerfLongCtx`, default OFF), clear logcat before each
run, collect logcat + `debug.jankStats`, then disable logging and remove the
`adb forward`. Clone defaults are `com.openminis.app.clone` and RPC port 5322
(primary 5321). The exact commands are in `config/perf/scenarios.json`; the
runner prints the plan without executing anything:

```bash
python3 scripts/perf_evidence.py scenarios
python3 scripts/perf_evidence.py run-scenario S1 --serial <serial>   # plan only
```

`--execute` requires `--g2-sanctioned` for S1–S6 (and `--serial`), or
`--g3-sanctioned` for S7; without the flag the runner exits with an error before
any `adb`/APK command. S2–S5 include a `manual_action` (gesture/tap/stream)
because UI automation is parked; the harness captures logs and RPC stats around
the operator action.

Wait semantics (`wait_mode` in `config/perf/scenarios.json`):

- **S2–S5 (`wait_mode: manual`)**: `run-scenario --execute` refuses to start
  without `--interactive` (error before any command). With `--interactive`, the
  runner prompts once per run after `per_run` (logcat clear / `debug.jankReset`)
  and before `collect`; pressing Enter confirms the manual action. Closed stdin
  (`EOF`) aborts with an error instead of collecting an empty window. S2
  requires `--runs 30` (10 per variant); the runner assigns contiguous blocks
  and prints the assigned variant in the prompt (runs 1–10 `session-100`,
  11–20 `session-400`, 21–30 `session-1000`), so the operator records the
  matching `variant` in the sample.
- **S6 (`wait_mode: duration`)**: the runner sleeps `duration_s` (600 s) per run
  between `per_run` and `collect`; no interactive prompt is required. Each
  wait event and duration are recorded in the runner output and the per-run raw
  log.
- S1 and S7 have no wait phase; S7 runs only the static inventory under G3.

## 4. Fixtures contract

`PerfFixtureFactory` (test-only, no network, refresh never started):

- **providers-200** — 200 `ProviderInstance`s cycling all 6 provider types,
  all enabled, 20 OAuth credential stubs, 4 named folders + ungrouped, some
  custom base URLs; each instance has 2–5 model entries (>= 400 total).
  `providerApiKeys()` returns 200 fake keys of the form `sk-test-perf-0001`
  (16 chars total, below the `sk-[A-Za-z0-9_-]{20,}` secret rule); keys are
  never embedded in `ProviderConfig` JSON. The config JSON round-trips through
  kotlinx.serialization.
- **session-100 / session-400 / session-1000** — deterministic alternating
  user/assistant histories with markdown tables and fenced Kotlin code,
  paired `toolUse`/`toolResult` parts, `mediaRef` PNG parts and some
  reasoning fields. Every fixture has `>= 1,000,000` bytes of `parts_json`
  (target 1,100,000 characters spread across messages). Insertion into Room is
  provided by `insertSession(db, fixture)`; `writeMediaFiles(context, fixture)`
  writes valid 70-byte 1×1 PNGs for each `mediaRef`.
- Contract tests (`PerfFixtureContractTest`, 5 JVM/Robolectric tests) verify
  counts, mixed shape, key shape/non-secret threshold, config round-trip,
  Room insertion for all three sizes, parts byte minimum, tool pairing,
  media refs, PNG materialization and determinism.

Using a fixture on a real device (S2/S5) is part of the G2 run setup: seed the
clone build from `PerfFixtureFactory` (test helper / DB fixture) or equivalent
debug path; no device seeding was executed in P-42 (`[НП]` until G2).

## 5. Baseline manifest and static inventory (measured)

`config/perf/baseline-manifest.json` (generated with explicit commits because
the branch has moved since `e334c73e`: passing the branch name as `--base` now
resolves to the P-42 harness commits instead of the app slice; verify with
`perf_evidence.py verify-manifest`):

```bash
python3 scripts/perf_evidence.py manifest \
  --base e334c73e86d0781dee21b3c99bd8955716185d89 \
  --candidate e334c73e86d0781dee21b3c99bd8955716185d89 \
  --base-branch feat/message-rewrite-visual \
  --candidate-branch feat/message-rewrite-visual \
  --out config/perf/baseline-manifest.json
```

- branch: `feat/message-rewrite-visual` for both base and candidate;
- base = candidate = `e334c73e86d0781dee21b3c99bd8955716185d89`;
- merge-base: `e334c73e86d0781dee21b3c99bd8955716185d89`;
- diff: 0 bytes, sha256 `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`
  (no app-code change in P-42; only test/config/script/docs);
- gates: G2/G3 not sanctioned; device fields `[НП]`; all S1–S7 `[НП]`.
  Manifest scenario entries carry `runs_required` (S2 = 30, S5 = 10, S6 = 5,
  S7 = 1) and, for S2, `variants` + `min_runs_per_variant: 10`; measured status
  cannot be set below those thresholds.
- For each later perf patch, regenerate a manifest with the patch's base and
  candidate commits (and the UI-line refs for S2–S4/S3–S4).

`config/perf/static-inventory.json` (S7 static part, `[ИЗМ]`; tracked files via
`git ls-files` under the two roots):

| Root | Files | Bytes | Digest (sha256 of `sha256  path` lines) |
|---|---:|---:|---|
| `src/android/app/src/main/assets` | 142 | 10,298,232 | `d487872ca209a6e1e12c4947546ad1ea74ebde79d8c2fd8b3aa8e2b458ae0450` |
| `src/android/app/src/main/jniLibs` | 1 | 4,697,232 | `2e6579fcce024217b6eb5f4d21d3d299f871345f82fc3789f47e0b1ab5f21bfa` |
| **Total** | **143** | **14,995,464** | — |

Asset breakdown: `jieba` 2 files / 5,590,946 B; `models-dev-api.json` 1 /
3,020,986 B; `katex` 24 / 848,143 B; `default_mount` 108 / 811,593 B;
`bashism` 2 / 13,291 B; `skills` 5 / 13,273 B. `jniLibs`:
`arm64-v8a/librg.so` 1 / 4,697,232 B. These numbers match the static inventory
in [APK_INVENTORY.md](APK_INVENTORY.md); ignored `__pycache__` files under
`assets/default_mount` are deliberately excluded because the inventory tracks
`git ls-files` only. APK ZIP entries, compression and R8/shrink sizes remain
`[НП]` until G3.

## 6. How to use the harness for a perf particle

```bash
# 1. Baseline manifest for the patch (branch and commit refs must be explicit)
python3 scripts/perf_evidence.py manifest \
  --base <base-ref> --candidate <candidate-ref> \
  --base-branch <branch> --candidate-branch <branch> \
  --out evidence/perf/<particle>/manifest.json
python3 scripts/perf_evidence.py verify-manifest evidence/perf/<particle>/manifest.json

# 2. Raw runs: one run-NN.json + run-NN.log per run, then stats with gate checks
python3 scripts/perf_evidence.py summarize --scenario S1 \
  --samples evidence/perf/<particle>/S1 --out evidence/perf/<particle>/S1/stats.json
python3 scripts/perf_evidence.py summarize --scenario S2 \
  --samples evidence/perf/<particle>/S2 --out evidence/perf/<particle>/S2/stats.json
python3 scripts/perf_evidence.py summarize --scenario S2 --variant session-400 \
  --samples evidence/perf/<particle>/S2 --out evidence/perf/<particle>/S2/session-400.json

# 3. Static S7 inventory (safe without G3)
python3 scripts/perf_evidence.py inventory --out config/perf/static-inventory.json

# 4. Example sanctioned invocation (only after G2 is granted; plan mode omits --execute)
python3 scripts/perf_evidence.py run-scenario S2 --serial <serial> \
  --execute --g2-sanctioned --interactive --runs 30 \
  --raw-log evidence/perf/<particle>/S2/raw.log
python3 scripts/perf_evidence.py run-scenario S6 --serial <serial> \
  --execute --g2-sanctioned --runs 5 \
  --raw-log evidence/perf/<particle>/S6/raw.log
```

A raw run file has the shape
`{"scenario":"S1","metric":"coldStartFirstFrameMs","value_ms":1234,"raw_log":"run-01.log","raw_log_sha256":"<64-hex>"}`.
For S2 the sample must include `"variant":"session-100"` (or `session-400` /
`session-1000`); scenarios without declared variants reject an unexpected
`variant` field. `summarize` refuses to produce `[ИЗМ]` stats unless the minimum
run count (10 per variant for S2) is met and every raw log hash matches;
`run-scenario --execute` requires the gate sanction flag and, for manual
scenarios S2–S5, `--interactive`.

## 7. Not measured / `[НП]`

- S1–S6 baseline runs, device metadata, raw logs and before/after deltas —
  `[НП]` until G2 is sanctioned.
- S7 APK entries/sizes/compression/R8 — `[НП]` until G3.
- Actual UI branch + commit refs for S2–S4/S3–S4 — `[НП]` until supplied by the
  UI session; code-vs-UI branch comparison is forbidden.
- On-device fixture seeding for S2/S5 — `[НП]` until G2; test-only fixture
  helpers and contract tests are in place.
- Any speed claim: none is made by P-42; the harness only establishes the
  measurement contract and static references.
