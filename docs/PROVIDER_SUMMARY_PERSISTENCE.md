# Provider summary index and coalesced config persistence — P-43c

Status: 23.12.2026 — **code-only** change. No device/G2 measurement was made,
no APK was built or installed (G3), and `ui/**`, `browser/**`, `src/ios/**`,
`AndroidManifest.xml` and the protected provider/catalogue clients were not
changed. No speed or memory claim is made.

## 1. What changed

All changes are in `src/android/app/src/main/java/com/openminis/app/`:

1. **`ProviderDisplaySummaryIndex.kt` (new)** — non-secret per-instance
   credential metadata index for `ProviderRepository.displaySummaries`.
   It stores only masked key, presence flag, SHA-256 change fingerprint,
   `isConfigured`, a **per-instance credential generation** and the
   **OAuth auth version** (never the raw key). A config-only change (model
   refresh, rename) reuses cached metadata and decrypts 0 keys;
   saving/deleting one key bumps only that instance's generation, so the next
   off-main pass refreshes only that row. OAuth rows re-check
   `isAuthenticated()` when their generation is dirty **or** when the
   process-wide OAuth auth version changed, reusing the key-derived fields
   without re-reading the API-key mirror (F1). All key/OAuth reads run in
   `metadataFor()` inside the `Dispatchers.IO` summary pass.
2. **`ProviderRepository.computeDisplaySummaries`** — one entry pass builds
   per-instance visible counts (`O(M)`), then one lookup per instance
   (`O(N)`), replacing the previous per-instance `modelEntries.count{}`
   (`O(N*M)`) and per-instance decrypt/OAuth checks on every config revision.
   `credentialGeneration` remains the public global signal for provider
   rebuild consumers; the new generations are per instance.
   `saveApiKey`/`deleteApiKey` use the warm index for change detection, so a
   no-op rewrite still does not churn sessions and a warm save/delete does not
   decrypt on the caller thread; only a cold instance falls back to one read.
3. **`ProviderPersistenceQueue.kt` (new)** — coalescing persistence queue for
   `saveConfig`. Submissions happen under `configLock` (queue order == revision
   order); while one full JSON + Room `replaceAll` + prefs `commit()` is in
   flight, newer snapshots overwrite the single pending slot and only the
   latest is written afterwards. N rapid saves/refreshes no longer mean N full
   rewrites; the DB + mirror hash invariant is unchanged.
4. **`OAuthManager.kt`** — F1 fix: process-wide `AtomicLong authVersion`
   bumped after every write/remove of `oauth_prefs` (`logout`, `saveTokens`,
   `saveOAuthString` — also used by subclasses for `"tokens"` and
   `saveManualBearerToken`/`importOAuthString`, `deleteManualBearerToken`,
   `importStoredTokensJson`). `ProviderRepository` passes
   `OAuthManager.authVersion()` into `ProviderDisplaySummaryIndex`; the index
   only re-checks OAuth auth on the next pass when the version changed, so
   manual bearer, token import, token refresh/save and logout invalidate the
   cache without `recordSave`. `saveTokens` is `protected` (was private) and
   `prefsFactoryForTest` is an internal test seam; production still routes
   through fail-closed `EncryptedPrefsFactory.safeCreate`.

`ProviderRepository.kt` stays at its architecture ledger ceiling of 2756 lines.
Protected files (`OpenAIProvider`, `AnthropicProvider`, `GeminiProvider`,
`ProviderHttpClients.catalog`) and parked UI/browser paths are untouched.

## 2. Before → after (`[СТР]`)

| Aspect | Before | After |
|---|---|---|
| Summary entry count | `modelEntries.count{}` once per instance = O(N*M) | one pass O(M) + O(N) instance map |
| Config-only revision | N key decrypts + N OAuth checks + N scans | 0 decrypts (cache hit), O(N+M) |
| One key change/delete | next pass decrypts all N rows | only that instance generation changes; warm save/delete itself does 0 reads |
| OAuth row dirty check | recreated manager + re-read tokens for every row on every pass | only dirty OAuth row checks auth; key facts reused |
| OAuth store change outside `saveApiKey`/`deleteApiKey` (F1) | next pass served stale cached `isConfigured` | OAuth auth version bump invalidates; next pass re-checks auth only, key fields reused |
| `saveConfig` burst | one full DB/mirror write per mutation (N refreshes → N rewrites) | first in-flight write + latest pending snapshot coalesced |

## 3. Tests (`[ИЗМ]`)

- `ProviderDisplaySummaryIndexTest` (7, pure JVM): warm cache decrypt counter
  (200 reads once, then 0 across 25 passes); save/delete one of 200 changes
  only that generation without decrypt; cold save compares once and identical
  rewrite does not bump; OAuth dirty refresh rechecks auth without re-reading
  key; **OAuth version bump rechecks auth without re-reading key**; `forget`
  resets; 8-thread concurrent reads/writes finish without errors.
- `ProviderPersistenceQueueTest` (3, pure JVM): 200 rapid submissions with the
  first write gated coalesce to **2** writes (`[1, 200]`); a failed write is
  reported and later saves persist; `awaitIdle` is a no-op when empty.
- `ProviderP43ContractTest` (5, Robolectric, 200 instances + 1000 entries):
  summary pass decrypts each key once (**200** reads), all reads happen off the
  main thread, one entry scan (`iterator` calls = **1**, visited = **1000**),
  25 config-only revisions add **0** reads; warm save/delete changes only the
  edited row with **0** reads and keeps the no-op-rewrite generation contract;
  100-entry save burst persists the final mirror containing the last entry;
  concurrent `replaceEntries` + summary passes raise no exceptions;
  **OAuth storage changes outside `saveApiKey`/`recordSave`** — manual bearer
  save/delete, `importStoredTokensJson`, `logout`, base `saveTokens` and
  subclass `saveOAuthString("tokens", …)` — all flip `isConfigured` on the
  next summary pass.

**Measured on 23.12.2026 (`[ИЗМ]`):**

- Fresh full JVM (`:app:testCloneUnitTest :app:jacocoCloneUnitTestReport
  --rerun-tasks`): **413 suites / 3065 tests / 0 failures / 0 errors /
  1 skipped**, BUILD SUCCESSFUL in 3m7s, 33 tasks executed
  (`ProviderDisplaySummaryIndexTest` 7/0/0/0, `ProviderPersistenceQueueTest`
  3/0/0/0, `ProviderP43ContractTest` 5/0/0/0, `ProviderConfigConcurrentLookupTest`
  5/0/0/0).
- Fresh `:app:detekt :app:compileDebugAndroidTestKotlin --rerun-tasks`:
  BUILD SUCCESSFUL in 2m2s, 31 tasks executed; warning ledger **53/53**,
  0 regressions (35 files).
- JVM coverage floor OK: **19682/107204 lines = 18.36%**, branches
  **10238/83934 = 12.20%**, 754 source files (data 45.75%, engine 93.80%,
  provider 51.40%).
- Python `unittest discover`: **120** tests OK.
- Static gates: dangerous patterns 803/813 (0 regressions, reduced by 10); architecture
  `--baseline config/architecture/baseline.json --changed-from 7709fc73`
  0 new / 80 legacy matched, changed_files=4, closure=81; docs links 62/82;
  secrets 2606/0; test manifest 9 suites / 486 files / 3718 tests
  (`android-jvm` 405/3065); license 39/41/9/4/6/1; release boundary, room
  ratchet v19/v7, supply-chain 33/8.11.1/7/1, redaction 20, rootfs MCP
  13+13 ×2 and push guard OK.

**Noted defect (not fixed here):** `WORKER-ERRORS.md` №9 — several
read-modify-write mutators (`addEntry`, `updateEntry`, `removeEntry`,
`updateInstance`, …) call `mutableConfig()` and `saveConfig()` under separate
`configLock` critical sections, so concurrent calls can lose an update (no CME).
`replaceEntries`/`ensureVoiceTemplateModels` are fully synchronized; fixing the
rest is outside this particle's narrow scope and `ProviderRepository.kt` line
ceiling. Also noted (pre-existing, outside F1 scope): `WORKER-ERRORS.md` №10 —
`OAuthManager.deleteManualBearerToken()` does not call `invalidateTokenMemo()`,
so `validAccessToken()` can keep returning a cached manual bearer after delete.

## 4. Boundaries / `[НП]`

- Device/arm64 and real-workspace behaviour — `[НП]` until G2 (S5 closure also
  needs G2 before/after ≥30% or non-repro).
- APK size/composition — `[НП]` until G3.
- No runtime, speed, battery or memory claim is made; only JVM/static
  behaviour and decrypt/scan/write counters on host tests are measured.
