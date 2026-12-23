# Shared non-LLM HTTP clients — P-49

Status: 23.12.2026 — **code-only** change. No device/G2 measurement was made,
no APK was built or installed (G3), and no UI/browser/iOS file or the protected
LLM provider/catalogue clients were changed. No speed or memory claim is made.

## 1. What changed

[`com.openminis.app.util.AppHttpClients`](../src/android/app/src/main/java/com/openminis/app/util/AppHttpClients.kt)
owns one process-wide `ConnectionPool` (5 idle connections, 30 s keep-alive)
and one `Dispatcher`. `newBuilder()` returns an `OkHttpClient.Builder`
pre-wired with both; every caller keeps its own timeouts, interceptor and
proxy settings.

The 13 non-UI, non-provider sites now use `AppHttpClients.newBuilder()`
instead of a local `OkHttpClient.Builder()` (site list from `09 §7.3`):

| Site | Preserved client settings (`[СТР]`) |
|---|---|
| `auth/OAuthManager.kt` | connect 15 s, read 15 s |
| `auth/OpenAIOAuthManager.kt` | connect/read 15 s, system `ProxySelector`, route-logging network interceptor |
| `auth/OpenRouterOAuthManager.kt` | connect/read 15 s |
| `mcp/oauth/MCPOAuthController.kt` | connect/read 30 s |
| `data/repository/SkillRepository.kt` | connect 15 s, read 30 s |
| `data/UpdateChecker.kt` | connect 15 s, read 60 s |
| `debug/DebugRPCHandler.kt` (`handleFetch`) | connect/read 10 s |
| `debug/ProviderMutationMethods.kt` (`instancesTest`) | connect/read `timeoutMs` (1–30 s) |
| `offload/WeatherManager.kt` | connect 5 s, read 8 s, call 12 s, `retryOnConnectionFailure(true)`; the per-client `ConnectionPool(5, 30 s)` override was removed so Weather uses the shared pool |
| `provider/ModelsDevApi.kt` | connect/read 15 s |
| `provider/voice/VoiceProvider.kt` | connect 30 s, read/write 120 s |
| `tools/WebFetchTool.kt` | connect 15 s, read 30 s, `followRedirects(true)` |
| `tools/WebSearchTool.kt` | connect 15 s, read 30 s, write 15 s |

All 13 sites now share one `ConnectionPool` and one `Dispatcher`;
`NetworkMonitor.evictConnectionPool()` and the foreground-resume path in
`MinisApp.kt` also call `AppHttpClients.evictIdleConnections()`, so network and
foreground transitions evict idle sockets from this pool as well.

**Protected / untouched:** `OpenAIProvider.kt`, `AnthropicProvider.kt`,
`GeminiProvider.kt`, `ProviderHttpClients.catalog` (all four keep their existing
clients/pools), and the parked UI `MirrorSettingsScreen.kt`.

## 2. Tests

- `src/android/app/src/test/java/com/openminis/app/util/AppHttpClientsTest.kt`
  (5 tests): shared pool/dispatcher identity and per-site timeout preservation;
  two clients reusing the same pooled connection through `MockWebServer`;
  `OAuthManager.httpClient`/`VoiceProvider.httpClient` sharing the resources;
  `VoiceProvider.executeRequest` over `MockWebServer`; idle-connection eviction.
- `src/android/app/src/test/java/com/openminis/app/tools/WebFetchToolSharedClientTest.kt`
  (1 test): `WebFetchTool.execute` fetches a body from `MockWebServer` through
  the shared client.
- Existing `OpenRouterOAuthRedactionTest` (3 tests) continues to pass through
  the shared client (`[ИЗМ]` 3/0/0/0).

**Measured on 23.12.2026 (`[ИЗМ]`):**

- Fresh full JVM (`:app:testCloneUnitTest :app:jacocoCloneUnitTestReport
  --rerun-tasks`): **410 suites / 3050 tests / 0 failures / 0 errors /
  1 skipped** (`AppHttpClientsTest` 5/0/0/0,
  `WebFetchToolSharedClientTest` 1/0/0/0), BUILD SUCCESSFUL in 2m57s,
  33 tasks executed.
- Fresh `:app:detekt :app:compileDebugAndroidTestKotlin --rerun-tasks`:
  BUILD SUCCESSFUL in 2m47s, 31 tasks executed; warning ledger **53/53**,
  0 regressions.
- JVM coverage floor OK: **19517/107014 lines = 18.24%**, branches
  10134/83810 = 12.09%, 752 source files
  (data 45.02%, engine 93.80%, provider 51.40%).
- `rg -n 'OkHttpClient\.Builder\(\)|OkHttpClient\(\)' src/android/app/src/main`
  now finds **6 actual builder sites**: the single shared factory in
  `AppHttpClients.kt`, 3 protected providers, the protected
  `ProviderHttpClients.catalog`, and the parked UI `MirrorSettingsScreen`
  (down from 18); all 13 migrated sites call `AppHttpClients.newBuilder()`.

## 3. Static gates

`[ИЗМ]` on the working tree before commit:

- architecture `--baseline config/architecture/baseline.json --changed-from 03e5da96`:
  0 new violations, 80 legacy exceptions matched, changed_files=16
  (`DebugRPCHandler.kt` stays at its ledger ceiling of 1897 lines via a
  fully-qualified call).
- dangerous patterns: 804/813, 0 regressions; secrets: 2596 files, 0 findings;
  Python gate tests: 120 OK.
- test manifest: 9 suites / 483 files / 3703 tests (`android-jvm` 402 files /
  3050 tests); check-doc OK.
- protected files and `ui/**`, `browser/**`, `src/ios/**` are unchanged.

## 4. Boundaries / `[НП]`

- Device/arm64 and real-workspace behaviour — `[НП]` until G2.
- APK size/composition — `[НП]` until G3.
- No runtime, speed, battery or memory claim is made; the change only proves
  static pool/dispatcher sharing and JVM/`MockWebServer` behavior.
