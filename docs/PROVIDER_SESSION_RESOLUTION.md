# Provider session resolution contract and image-token cache — P-45c

Status: 23.12.2026 — **code-only** change (JVM/static). No device/G2
measurement was made, no APK was built or installed (G3), and `ui/**`,
`browser/**`, `src/ios/**`, `AndroidManifest.xml` and protected provider
clients were not changed. No speed, latency or memory claim is made;
`P-45u` (UI wiring in `ChatViewModel`/`ChatScreen`) remains parked.

## 1. What changed

All changes are in `src/android/app/src/main/java/com/openminis/app/`:

1. **`provider/ProviderSessionResolver.kt` (new)** — non-UI suspend/IO
   contract for resolving the provider that opens a session. Every public
   method awaits `ProviderRepository.awaitConfigLoaded()` and executes inside
   `withContext(ioDispatcher)` (default `Dispatchers.IO`), so key reads and
   `ProviderFactory.create` never run on the caller's Main dispatcher:
   - `resolveEntry(entryId)` — explicit entry / `model_id` restore;
   - `resolveGroup(groupId, preferredEntryId)` — enabled group members only;
     `preferredEntryId` is honored only while it is still an enabled member,
     otherwise the first enabled member is chosen (disabled-provider skip
     preserved);
   - `restoreBinding(bindingJson)` — persisted `model_binding` JSON
     (`group` with optional `lastEntryId` / `entry`), invalid payloads return
     `InvalidBinding`;
   - `resolveNewChat(initialGroupId)` — group (passed or default primary)
     first, then last-used visible entry, then newest text entry;
   - `resolveNextFallback(groupId, currentEntryId)` — next usable member in
     declaration order (cyclic), skipping disabled/missing-key/factory-failed
     entries;
   - `resolveFallbackChain(groupId, currentEntryId)` — ordered chain using the
     same `ProviderFallbackIdentity` route rules as the UI: starts after the
     current model+endpoint route, deduplicates identical routes, keeps the
     same model on another endpoint, and skips disabled/missing-key/failed
     candidates.
   Results are typed (`Ready`, `Unavailable(reason)`, `Failed(errorType)`,
   `Stale(attempts)`) and never include the raw credential, failed exception
   message, or provider secret.
2. **`provider/ProviderResolutionBuilder.kt` (new)** — builds the provider and
   returns a `Ready` snapshot (`credentialGeneration`, `oauthVersion`,
   `configRevision`). `ProviderFactory` exceptions are reduced to the
   exception class simple name (`Failed`) so a provider error message cannot
   echo key material.
3. **`provider/ProviderResolutionRules.kt` / `ProviderFallbackRules.kt` (new)**
   — pure selection/binding/fallback rules shared by the resolver. All
   config/key reads happen inside the resolver's IO block.
4. **Staleness protection** — `ProviderSessionResolver` captures
   `credentialGeneration`, `OAuthManager.authVersion()` and config revision
   before each build, then compares them after the build. If any changed
   (e.g. a key swap/delete, OAuth manual-bearer/token change, or a config
   mutation while the provider was being built), it retries once; if the
   snapshot is still unstable it returns `Stale` instead of returning a
   provider built from a stale credential. The chain method returns an empty
   list rather than stale providers.
5. **`data/BPETokenizer.kt`** — `countImageTokens` now caches decoded image
   dimensions + token counts in a bounded 64-entry access-order LRU keyed by
   byte length + SHA-256 of the bytes. Repeated history counts of unchanged
   image payloads avoid `BitmapFactory` bounds-decode. The formula is
   unchanged: empty → 0; long edge capped at 2048 (aspect-preserving scale);
   `ceil(w/32) * ceil(h/32)`; minimum 85; bounds decode failure → 1000. Only
   the cached `ImageMetrics` (width/height/tokens) is stored; the cache key
   holds a SHA-256 string, not image bytes. Test seams
   (`imageBoundsDecoderForTest`, `resetImageCacheForTest`,
   `imageCacheSizeForTest`) are internal.

No UI/ViewModel file was modified; `ChatViewModel` still performs the old
main-thread resolution until `P-45u` adopts this contract.

## 2. Before → after (`[СТР]`)

| Aspect | Before | After |
|---|---|---|
| Provider key read / `ProviderFactory.create` | Called inline from `ChatViewModel` methods on Main | Suspend API executes every key read and provider build on `ioDispatcher` |
| Config readiness | Callers read `providerRepository.config.value` directly | Contract awaits `awaitConfigLoaded()` first |
| Stale provider after key/OAuth/config change | Possible if the change lands while a provider is being built | Snapshot check before/after; retry once, then `Stale` fail-closed |
| Group member selection | Disabled skipped, preferred entry applied inline | Same order/rules centralized in resolver; disabled preferred falls back to first enabled |
| Explicit entry / binding restore | Returns null/false ad hoc | Typed `Ready` / `Unavailable` / `Failed` / `Stale` result |
| Fallback chain ordering | Logic embedded in `ChatViewModel.buildFallbackProviders` | Same route-identity rules in resolver chain API |
| Image token counting | `BitmapFactory` bounds decode on every call | Bounded 64-entry LRU (keyed by length+SHA-256) reuses dimensions/tokens; formula unchanged |

## 3. Tests (`[ИЗМ]`)

- `ProviderSessionResolverTest` (15, Robolectric): entry resolution reads the
  key and builds the provider on non-Main threads; missing key → typed
  `MissingCredential`, generation 0/1/2 across save/delete; group honors
  preferred enabled member, falls back to first enabled, rejects disabled-only
  group, missing group; binding restore for `group`/`entry` plus invalid/missing
  payloads; new-chat group → last-used → newest-text → `MissingEntry` order;
  credential change during build retries once and never returns the old key
  (then `Stale` after two unstable attempts); OAuth auth-version change during
  build retries with the fresh snapshot; factory exception → `Failed` without
  key material; next-fallback skip/cycle; fallback-chain route ordering,
  same-route dedup, same-model-different-endpoint retention, disabled/missing
  key skip and stale fail-closed; null-current chain order.
- `BPETokenizerImageCacheTest` (4, Robolectric): formula pins (1024×1024 →
  1024, 100×100 → 85 floor, 4096×2048 → 2048, 2048×2048 → 4096, 4096×256 →
  256, failure → 1000, empty → 0); repeated distinct arrays hit the cache and
  failed decode is cached; LRU bound = 64 and oldest eviction; production
  `BitmapFactory` path without test decoder returns a valid count.
- `TokenEstimatorContractTest` (4) remains green (estimator split unchanged).

**Measured on 23.12.2026 (`[ИЗМ]`):**

- Fresh full JVM (`:app:testCloneUnitTest :app:jacocoCloneUnitTestReport
  --rerun-tasks --offline --no-daemon`, JDK17): **422 suites / 3100 tests /
  0 failures / 0 errors / 1 skipped**, BUILD SUCCESSFUL in 3m17s, 33 tasks
  executed (`ProviderSessionResolverTest` 15/0/0/0,
  `BPETokenizerImageCacheTest` 4/0/0/0, `TokenEstimatorContractTest` 4/0/0/0).
- Fresh `:app:detekt --rerun-tasks --offline --no-daemon`: BUILD SUCCESSFUL
  in 57s, 1 task executed, 0 findings. Fresh compile log for the warning
  ledger (`:app:compileCloneKotlin :app:compileCloneUnitTestKotlin
  :app:compileDebugAndroidTestKotlin --rerun-tasks --offline --no-daemon`,
  `-Dorg.gradle.jvmargs=-Xmx4g`): BUILD SUCCESSFUL in 2m27s, 51 tasks
  executed; warning ledger **53/53**, 0 regressions (35 files, 3 required
  compile tasks). A combined detekt+all-compile `--rerun-tasks` invocation
  hit a Kotlin daemon `Not enough memory` error on unrelated files
  (`ScheduledTaskManager.kt`, `ShizukuOffloadHandler.kt`); the split runs
  above are the clean measurements and no source was changed between them.
- JVM coverage floor OK: **19696/107670 lines = 18.29%**, branches
  **10241/84196 = 12.16%**, 758 source files (data 45.49%, engine 93.02%,
  provider 49.06%).
- Python `unittest discover`: **120** tests OK; rootfs MCP CLI tests 13+13
  OK on both Android and iOS asset copies (52 total).
- Static gates: dangerous patterns 803/813 (0 regressions, reduced by 10);
  architecture `--baseline config/architecture/baseline.json
  --changed-from 6b23086b6ef116a819691866a5261dd7bdb6853d`: 0 new / 80
  legacy matched, changed_files=5, closure=13; docs links 63/83; secrets
  2620/0; test manifest **9 suites / 495 files / 3753 tests**
  (`android-jvm` 414/3100); license 39/41/9/4/6/1; release boundary
  OK; room ratchet v19/v7 (AppDatabase tables=6 columns=89 indices=12 fk=3;
  ProviderDatabase tables=10 columns=75 indices=12 fk=3); supply-chain
  33/8.11.1/7/1; redaction 20; push guard run after commit; worktree only
  the pre-existing `?? src/android/app/src/debug/`.

## 4. Decisions and boundaries

- **`P-45c` scope:** code-only non-UI contract + image-token cache. `P-45u`
  (`ChatViewModel.loadSession`/`restoreFromBinding`/`resolveProviderFromGroup`/
  `applyNewChatDefaultModel`/`rebuildProviderForNewCredential`/`selectEntry`)
  is parked with the UI track and must adopt this API later without changing
  UX/priority order.
- **No speed claim:** S2 `tap → firstFrame` before/after and the ≥30% target
  are `[НП]` until G2 is sanctioned on a device; the cache avoids repeated
  bounds-decode work but its real-device latency/frequency is `[НП]`. The
  SHA-256 key computation still walks image bytes on each call; it is a
  bounded correctness-safe key choice, not a measured latency claim.
- **Cache memory:** bounded to 64 entries; each entry stores one SHA-256
  string + three integers; image byte arrays are not retained.
- **Failure semantics:** `ProviderFactory.create` failure is `Failed` with
  exception type only; no raw key or error text is surfaced in the result.
  Missing credential is `MissingCredential`; explicit entry bindings stay
  pinned (no silent cross-provider fallback).
- **Already-open defects:** `WORKER-ERRORS.md` №9 (lost-update mutators) and
  №10 (`deleteManualBearerToken` token memo) remain open and out of scope.
- **Not measured / not touched:** device/G2 S2, APK/G3, runtime/battery/memory;
  `ui/**`, `browser/**`, `src/ios/**`, `AndroidManifest.xml`, protected
  provider clients and G5 are untouched; CI after push is `[НП]`.

## 5. Commands

```bash
cd src/android && JAVA_HOME=/home/levia/jdk17 ./gradlew \
  :app:testCloneUnitTest --tests 'com.openminis.app.provider.ProviderSessionResolverTest' \
  --tests 'com.openminis.app.data.BPETokenizerImageCacheTest' --no-daemon
```
