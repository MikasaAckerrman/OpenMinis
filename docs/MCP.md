# MCP parity — P-57

Status: 29.12.2026 — **code-only** change (JVM/static). No device/G2 run, no
APK built or installed (G3), and `ui/**`, `browser/**`, `src/ios/**`,
`AndroidManifest.xml` and protected paths were not changed. The UI/ChatViewModel
wiring and the guest transport bridge remain handoff; see §7.

P-57 extends the existing P-31 MCP wrapper (`mcp` tool, descriptor cache,
live recheck, approval envelope, session/workspace pool) with ZCode parity:

- per-tool exposure `mcp__<server>__<tool>` with a tool-token budget check;
- deferred MCP tools, `ToolSearch`, `alwaysLoad` and `WaitForMcpServers`;
- safety annotations (`readOnlyHint`, `destructiveHint`, `idempotentHint`)
  and annotation-gated concurrency (no blind parallelism);
- OAuth discovery, Dynamic Client Registration (DCR), two-phase PKCE
  authorization and single-flight proactive/reactive refresh;
- per-server isolation/protocol/timeout/alwaysLoad config and catalog
  staleness helpers.

## 1. Naming and safety annotations

`McpToolNaming` builds the model-visible name:

```text
mcp__<sanitized server>__<sanitized tool>
```

`sanitizePart` replaces anything outside ASCII `[a-zA-Z0-9_-]` with `_`,
collapses repeated underscores and falls back to `unknown`. This mirrors
ZCode `toModelVisibleMcpNamePart`.

`McpToolsCodec` now parses `annotations.idempotentHint` and top-level
`catalogOnly` in addition to the existing `readOnlyHint`, `destructiveHint`,
`alwaysLoad`, `visibility`, `timeoutMs` and `searchHint`. The descriptor
digest includes them, so a live annotation change blocks the old call.

`McpDescriptorSanitizer` derives `concurrentSafe = readOnly || idempotentHint`
(ZCode rule). `McpToolSurfacePlanner.capabilities` maps one exposed tool to
`ToolCapabilities`:

| Annotation state | `readOnly` | `destructive` | `effect` | Parallel? |
|---|---|---|---|---|
| `readOnlyHint=true` (not destructive, not catalogOnly) | true | false | `READ` | reads only |
| `idempotentHint=true`, not read-only | false | false | `WRITE` + unique key | by annotation |
| `destructiveHint=true` | false | true | `GLOBAL` | isolated |
| `catalogOnly=true` | false | **true** | `GLOBAL` | isolated; call blocked |
| no annotations | false | **true** (fail-closed) | `GLOBAL` | isolated |

`catalogOnly` follows the ZCode rule `destructive = catalogOnly || destructiveHint === true`:
the tool is marked destructive (and not concurrent-safe), and both the live recheck
and the per-tool executor refuse to call it (`catalog-only and cannot be called`).
`catalogOnly` is part of the descriptor digest, so a live annotation change blocks
the old call.

Every per-tool MCP capability has `needsApproval=true` and is `io=true`.
`ToolCapabilities.concurrentSafe` is published for consumers; `uniqueKeyPerCall`
lets two annotated concurrent-safe calls share a wave while unknown/destructive
ones stay in their own sealed wave ([ToolScheduler]). This is annotation-gated
parallelism, not blind MCP parallelism.

## 2. Per-tool exposure and token budget

`McpToolSurfacePlanner` projects cached snapshots (`Map<server, McpToolsSnapshot>`)
into `McpExposedTool` rows (`modelName`, `serverName`, `toolName`, schema,
annotations, `shouldDefer=true`, `alwaysLoad`, `searchHint`, `timeoutMs`).

- `visibility == "hidden"` tools are skipped.
- `allowedTools` matches the model name, original tool name, `server/tool` or
  `server:tool`; `*` allows all. `disallowedTools` matches the same forms and
  wins.
- `serverAlwaysLoad` (case-insensitive server map, from server config) pins
  every tool of that server; descriptor `alwaysLoad=true` pins one tool.
- `plan()` splits `resident` (`!shouldDefer || alwaysLoad`) from `deferred`
  (`shouldDefer && !alwaysLoad`).
- Budget: when `toolSearchEnabled=true`, resident schema cost +
  `TOOL_SEARCH_RESIDENT_TOKENS = 120` is compared against `maxResidentTokens`
  (default `4096`, or `wrapperTokens` when supplied). When ToolSearch is off,
  the whole catalog is resident, so the full catalog cost is compared instead.
  If it does not fit or `perToolEnabled=false`, the plan's `mode` is `WRAPPER`
  with a reason and the old single `mcp` wrapper stays.
  `estimatedFullCatalogTokens` and `wrapperTokens` are reported for the
  comparison; no unmeasured speed claims.

`buildDefinition` returns an `AgentToolDefinition` with the normalized raw MCP
JSON schema in `inputSchemaJson`; `parameters`/`required` are a flat preflight
view (top-level properties, types, enum, required). Schemas are normalized on
parse and again on definition build: `type` is always `"object"` and
`properties` is always an object (empty when missing), preserving other keys.
`AgentToolDefinition` serializers use the raw schema for Anthropic `input_schema`
and OpenAI `parameters`, and recursively uppercase `type` values for Gemini.
Without a raw schema the old flat serialization is byte-identical.

`wrapperCallJson` and `McpCallTool.executePerToolCore` route a native
`mcp__server__tool` call into the existing wrapper contract
(`action=call`, `args` as JSON string), carrying the exposed descriptor
`timeoutMs` as the wrapper `timeout` (seconds), so the descriptor timeout is
enforced even without a live timeout hint; live recheck also clamps it. The
call shares the live descriptor recheck, schema validation, approval envelope
and cache invalidation with the wrapper. `catalogOnly` tools are refused
before execution.

## 3. Deferred ToolSearch and WaitForMcpServers

`McpToolSurfacePlan` + `ToolRegistry.registerDeferred` keep deferred tools
out of the resident schema while `ToolRegistry.find` still resolves them.
`schemaFor(gate, loadedDeferred)` adds only the names the caller passes in
`loadedDeferred` (after ToolSearch loads their definitions). The default
overload keeps the pre-P-57 schema unchanged.

`McpToolSearchEngine` searches only deferred candidates:

- `select:name1,name2` matches model names (or original tool names) exactly,
  preserving the requested order and de-duplicating;
- other queries split on whitespace and rank exact/suffix model name (100),
  exact tool name (80), name (40), tool (30), server (20), search hint (15),
  description (10), with deterministic name tie-break;
- results are capped by `max_results` (default 5, max 50).

On a miss the result carries `pendingServers` and `failedServers`; when there
are no MCP diagnostics the generic deferred-tool miss text is returned. On a
miss with pending servers, `ToolSearchTool` waits up to 5 s through
`McpServerStatusRegistry.waitFor` and re-reads the catalog before answering
(the timeout is bounded to 5 s). `ToolSearchTool` (`ToolSearch`, alias
`LocalToolSearch`) is the tool adapter.

`McpServerWaitEngine` classifies `CONNECTED/PENDING/FAILED/NEEDS_AUTH/DISABLED/UNKNOWN`
groups; `ready` is true only when no selected server is failed, pending,
needs auth, disabled or unknown. `McpServerStatusRegistry` publishes status
transitions: `McpCallTool` sets `PENDING` before `action=tools` and before the
live descriptor recheck, then `recordResult` sets `CONNECTED`/`FAILED`/
`NEEDS_AUTH` (disabled servers set `DISABLED`). `waitFor(servers, timeoutMs)`
is bounded to 5 s and does not start or authorize connections.
`WaitForMcpServersTool` (`WaitForMcpServers`) validates an optional string
array `servers` and renders ZCode-shaped groups.

`ToolSurfaceAdapter.buildRegistry` (and `AgentTools.makeAgentTools`) accept
opt-in parameters `mcpSurface`, `toolSearchEnabled`, `mcpWaitEnabled`
(default `null`/`false`). A `PER_TOOL` plan replaces the `mcp` wrapper with
per-tool tools: with `toolSearchEnabled=true` resident tools are registered
normally and deferred ones stay deferred (loaded by `ToolSearch`); with
`toolSearchEnabled=false` every permitted tool is registered as resident, so
nothing becomes unreachable. `ToolSearch`/`WaitForMcpServers` are added only
when their flags are enabled; a `WRAPPER` plan keeps the wrapper only.

## 4. OAuth (discovery, DCR, two-phase, single-flight, refresh)

The pure engine lives in `com.openminis.app.engine`:

- `McpOAuthDiscovery` parses RFC 9728 protected-resource metadata
  (`authorization_servers`, scopes) and RFC 8414/OIDC authorization-server
  metadata (`issuer`, `authorization_endpoint`, `token_endpoint`,
  `registration_endpoint`, `code_challenge_methods_supported`,
  `token_endpoint_auth_methods_supported`). Path-scoped well-known URLs and
  root fallbacks are tried; issuer mismatch and a metadata list without
  `S256` fail closed.
- `McpOAuthDcr` builds RFC 7591 registration JSON (loopback redirect URIs
  only, authorization_code + refresh_token, response type code), parses
  `client_id`/`client_secret` and checks secret expiry.
- `McpOAuthTokenProtocol` builds authorization-code/refresh/client-credentials
  forms, parses token responses (`expires_in`, refresh rotation, scope) and
  maps OAuth error codes.
- `McpOAuthEngine` keeps a 24 h discovery cache (per server URL), 5 min
  pending authorization transactions, and a per-server `Mutex`.
  `startAuthorization` performs discovery + DCR when `mode=dynamic` (or uses
  static endpoints/client), returns the PKCE S256 authorization URL, and
  reuses an in-flight transaction. `completeAuthorization` validates the
  pending transaction id, expiry, non-empty matching `state` and code first;
  a missing/wrong state or code fails closed and leaves the pending
  transaction intact (a later valid callback can still complete it). Only
  after all checks does it consume the transaction once, exchange the code and
  persist tokens. `startAuthorization(force=false)` returns
  `AlreadyAuthorized` for a valid non-expired token; `force=true` re-authorizes.
  `refresh` is single-flight: the observed access token is re-read inside the
  lock, so a waiter reuses the winner's rotated token with no second HTTP
  request. `ensureFreshToken` refreshes only near expiry (5 min skew) when a
  refresh token exists.
- Token endpoint auth: DCR `token_endpoint_auth_method=client_secret_basic`
  sends RFC 6749 §2.3.1 `Authorization: Basic ...` and omits `client_secret`
  from the form (exchange and refresh); static/`client_secret_post` stays in
  the form. Dynamic client method, `issuedAtMs` and `secretExpiresAtMs` are
  persisted alongside client id/secret.
- Refresh errors: `invalid_grant` clears tokens and requires authorization;
  `invalid_client`/`unauthorized_client` is a config failure for a static
  client and clears tokens for a dynamic client; 5xx/network failures fail
  soft (`Unchanged`) for proactive refresh and fail hard (`temporary=true`)
  for reactive refresh. `client_credentials` is supported as a direct grant.

Android adapters (`com.openminis.app.mcp.oauth`):

- `MCPOAuthConfig` supports modes `static`, `dynamic`, `client_credentials`
  and an optional `registration_endpoint`; static blocks still require
  client id + endpoints, dynamic/client-credentials blocks round-trip.
- `MCPOAuthStore` (EncryptedSharedPreferences) stores client id, client
  secret, tokens and optional scope; purge removes all three.
- `OkHttpMcpOAuthHttp` uses the shared `AppHttpClients` builder;
  `AndroidMcpOAuthPersistence` maps the store to the engine seam;
  `MCPOAuthRuntime` holds one process engine so UI/transport flows share locks.
- `MCPOAuthController` keeps `authorize()` (Custom Tab + loopback callback,
  now through the engine two-phase flow) and adds `refreshIfNeeded()` and
  `refresh(reactive=…)`. Existing `buildTokenExchangeBody` delegates to the
  engine form builder.

## 5. Server config, isolation, timeout and catalog staleness

`MCPRepository.MCPServerConfig` gains optional `isolation`
(`session`/`workspace`), `protocolVersion`, `timeoutMs` and `alwaysLoad`,
parsed from and round-tripped to `servers.json`; unknown values fall back to
`null` so old files/imports are unchanged. `McpPoolKey.forServer` returns a
session-only wire key for `isolation=session`, a workspace-hashed key for
`workspace`, and the legacy key when unspecified; `McpCallTool.execute`
passes the configured isolation through `McpCallOptions` so the cache/latch
`poolKey` and the guest `MINIS_MCP_POOL_KEY` are the same key, and uses
`timeoutMs` as the default call timeout when the model did not pass `timeout`
(clamped 5..300 s).

`McpToolCatalogCache` keeps its 30 min TTL/LRU/byte bounds and adds
`entriesFor(poolKey)`, `isStale(poolKey, server, now, maxAge)` and
`staleServers(...)` for explicit staleness checks. Descriptor timeouts remain
sanitized/clamped via `McpDescriptorSanitizer`.

## 6. Tests

New JVM suites:

- `McpToolSurfaceTest` — naming, annotations, filters, alwaysLoad, budget
  fallback, raw schema serialization/preflight view, capabilities/scheduler,
  wrapper call conversion.
- `McpToolSearchTest` — select/keyword ranking, loaded tools exclusion,
  pending/failed diagnostics.
- `McpServerWaitTest` — classification, bounded wait, registry transitions.
- `McpCatalogSafetyTest` — sanitized concurrency flags, digest change,
  staleness/entriesFor, pool isolation key.
- `McpOAuthProtocolTest` — discovery URLs/metadata validation, DCR, token
  forms/responses/errors, PKCE/resource helpers.
- `McpOAuthEngineTest` — dynamic discovery/DCR/PKCE flow, discovery cache
  expiry, static flow, client credentials, proactive refresh/rotation,
  failure semantics, concurrent single-flight refresh.
- `McpSurfaceToolsTest` — ToolSearch/WaitForMcpServers adapters, opt-in
  per-tool/deferred registry wiring, budget fallback, preflight, per-tool
  call through live recheck, status transitions.
- `McpOAuthConfigModesTest` — static/dynamic/client_credentials config
  round-trip.
- `MCPRepositoryConfigTest` (Robolectric) — new server config knobs
  round-trip.

The existing MCP P-31/P-26 suites and `ToolSurfaceAdapterTest` parity matrix
remain green.

## 7. Wiring and handoff (UI parked)

- `ChatViewModel` still registers/dispatches only the `mcp` wrapper and does
  not build an `McpToolSurfacePlan`, so production continues to use the
  wrapper until the UI/engine loop opts in (`mcpSurface`,
  `toolSearchEnabled`, `mcpWaitEnabled`) and passes `loadedDeferred` names
  from `ToolSearch` to `ToolRegistry.schemaFor`.
- `ChatViewModel` dispatch does not yet route `mcp__server__tool` names to
  `McpCallTool.executePerToolCore`; the engine/tools seam and tests are ready.
- `MCPIntegrationsScreen` does not yet edit `isolation`/`timeoutMs`/
  `alwaysLoad`/dynamic OAuth mode; the repository and controller accept them
  (including JSON import).
- The in-guest `minis-mcp-cli` transport bridge for dynamic OAuth tokens,
  `protocolVersion` and per-server `timeoutMs` consumption is not wired; the
  Android side persists and exposes the configuration and token refresh.

## 8. Boundaries (`[НП]`)

- Code-only: no APK/device/real PRoot, no G2/G3, no live OAuth server or
  Custom Tab run; OAuth engine tests use fake HTTP and a fake clock.
- UI/browser, plugin MCP, official CUA, `node_repl`/desktop host and
  cross-process OAuth locks are out of scope. The OAuth single-flight lock is
  process-local (Android app process); the guest CLI bridge is a separate task.
- Discovery metadata cache is process memory (24 h TTL); client/token
  persistence uses `MCPOAuthStore`.
- Per-tool schema budget uses the static `chars/4` estimator
  (`TOOL_SEARCH_RESIDENT_TOKENS` is an estimate), not a device tokenizer or
  G2 measurement; per-tool exposure stays opt-in until a measured comparison.
- `catalogOnly` tools are still projected into the catalog as destructive
  (so ToolSearch/visibility reflect them), but they are never callable: both
  `McpLiveRecheck` and `McpCallTool.executePerToolCore` refuse them.
