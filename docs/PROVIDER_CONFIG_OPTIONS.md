# Provider configuration: option maps, layers, model selection (P-21)

Status: 20.12.2026, code-only. No UI integration (P-24), no real provider API
call and no device/APK run was made. Addresses ZC-PP-003, ZC-PP-004, ZC-PP-005,
ZC-PP-006 and ZC-PP-007 from the master plan.

## 1. Declarative option maps (ZC-PP-003)

`provider/ModelOptionMaps.kt` is the single source for reasoning and
max-tokens request shaping:

- `ProviderDialect` declares the four implemented dialects and their stable
  wire names: `openai-chat-completions`, `openai-responses`,
  `anthropic-messages`, `google-generative-ai`.
- `OptionMapPatch(path, value)` is a declarative JSON merge-patch operation;
  `OptionMapEngine.apply(body, patches)` applies it to the request
  `JSONObject`.
- The engine fails closed: duplicate paths with different values, ancestor/
  descendant path overlaps, a non-object intermediate and an existing
  conflicting leaf all throw `OptionMapConflictException`. Identical duplicate
  patches dedupe deterministically.
- `OptionMapContext` carries only request facts (`dialect`, `modelId`,
  `supportsReasoning`, `level`, `maxTokens`, and `OpenAiRoute` derived from
  base URL / Azure / OAuth). `ModelOptionMaps.patches(ctx)` returns the patch
  list for the dialect; provider executors call `ModelOptionMaps.apply(...)`
  once and no longer branch on model families for reasoning or max tokens.

Dialect / field contract:

| Dialect | max tokens field | reasoning shape |
|---|---|---|
| OpenAI Chat Completions | `max_completion_tokens` (OpenAI-compatible) / `max_tokens` (OpenRouter) | ordered `CHAT_ON_RULES` / `CHAT_OFF_RULES`: OpenRouter `reasoning.effort`; DeepSeek V4 native `thinking` enabled/disabled; o-series/GPT-5 `reasoning_effort`; Qwen `enable_thinking`/`thinking_budget` + `extra_body`; native self-reasoning families keep no params; generic relay `reasoning_effort` only when `supportsReasoning != false`; explicit OFF allowlist (`none` official OpenAI, `minimal` Ark/Doubao/seed) |
| OpenAI Responses | `max_output_tokens` (API-key only; omitted for Codex OAuth) | `reasoning: {effort, summary:"auto"}` when enabled, `{effort:"low", summary:"auto"}` for OAuth OFF, explicit OFF effort for reasoning-capable non-OAuth models |
| Anthropic Messages | `max_tokens` | adaptive (Claude >=4.6): `thinking:{type:"adaptive", display:"summarized"}` + `output_config.effort`, explicit `thinking:{type:"disabled"}` when OFF; legacy (<4.6): `thinking:{type:"enabled", budget_tokens}` strictly below `max_tokens` + `temperature:1` |
| Google Gemini generateContent | `generationConfig.maxOutputTokens` | Gemini 3 `thinkingLevel` + `includeThoughts`; 2.5 Pro/Flash `thinkingBudget` ranges + `includeThoughts`; 2.5 Flash Lite and unknown models omit `thinkingConfig` |

Rule details that were preserved from the old inline branches are pinned in
`ModelOptionMapsTest`:

- DeepSeek V4 native maps HIGH/MAX to `reasoning_effort:"max"` and other
  enabled levels to `"high"`; OFF sends `thinking.type:"disabled"`.
- On unified-effort gateways (Azure, Volcengine Ark) DeepSeek V4 and the
  native self-reasoning families fall through to `reasoning_effort`; Azure OFF
  is omitted rather than guessing an off tier.
- Qwen budget is clamped strictly below `max_completion_tokens` using the
  existing margin (`max(2048, maxTokens/8)`, ceiling at most `maxTokens-1`).
  Qwen always mirrors the fields in `extra_body` for DashScope.
- Gemini 3 `MAX` maps to `high` (the highest Gemini 3 tier); public requests
  are already validated/clamped against the catalog `HIGH` ceiling.
- MiMo/Agnes keep the xhigh→high defensive clamp in the map.

`responseJsonSchema` remains part of the P-20 capability contract and
pre-executor validator. P-21's option maps do not add structured-output wire
emission because no provider method/caller supplies a schema yet; wiring it
needs a request parameter through the provider/gateway boundary and is recorded
as a handoff, not silently guessed in option maps.

## 2. Configuration layers and validation (ZC-PP-004 adapt)

`data/model/ModelConfigLayers.kt` formalizes the existing three layers without
changing Room/JSON persistence:

1. **builtin** — provider seed catalog (`ProviderType.builtInModels`).
2. **fetched** — `/v1/models` or models.dev fallback. A fetched row introduces
   new models and fills null fields; existing non-null base-row fields remain
   authoritative (the P-20 `/v1/models` merge rule). A fetched row with a
   different id for an existing model is rejected by
   `resolveBaseModel` rather than merged.
3. **overrides** — `ModelOverrides` is the highest-priority layer and is
   validated/sanitized by `ModelConfigLayers.applyOverrides`.

Rules:

- `ModelEntry.model` now resolves through `applyOverrides`; an invalid
  persisted override is ignored deterministically (the base value stays) and
  reported by `validationIssues` / `isExecutable` instead of producing an
  invalid descriptor.
- `displayName` override must be non-blank; `maxOutputTokens` and
  `contextWindow` overrides must be positive; modality lists are normalized
  (`image_input` → `image`), filtered to supported modalities
  (`text/image/pdf/audio/video`), and empty/unknown-only overrides are
  reported and ignored.
- `supportsReasoning=false` together with an enabled `maxThinkingLevel`
  is reported as an invalid override.
- Identity is not overridable: overrides cannot change model id/provider; a
  fetched layer must match the builtin id. Custom models remain a separate
  `isCustom=true` entry (Minis already supports adding them on any provider;
  this is the deliberate adaptation of ZCode's personal-overlay rule).
- Voice provider templates are applied last in
  `resolveFetchedEntry(existingBase, fetched, voiceTemplate)`, so a
  template-authoritative ASR/TTS modality wins over both existing and fetched
  rows (resolves the stale “template's shape wins last” comment from P-20).
- The resolver is pure: Room schemas and the JSON mirror/hash-resync path are
  untouched; no new persisted fields were added.

`ModelConfigLayers.resolveEntry` returns `ResolvedModelConfig(model, issues)`;
`isExecutable` is `issues.isEmpty()`. `selectionIssues(entry, instance)`
additionally requires an existing enabled provider, a non-hidden entry and
text output for chat defaults.

## 3. Model selection and reasoning defaults (ZC-PP-006 adapt)

Selection is deterministic in `ModelConfigLayers`:

- `selectLastUsedEntry(entries, instances, lastUsedId)` accepts either the
  canonical `{instanceId}/{modelId}` alias or an entry uuid, and returns it
  only when the provider is enabled, the entry is visible, its overrides are
  valid and it can output text. Stale/hidden/disabled/non-text/invalid ids
  return null, so the caller falls through.
- `selectNewestTextEntry(entries, instances)` orders enabled providers by
  `createdAt` descending, breaking ties by later position in the instances
  list, then returns the last selectable text entry in add order. Disabled
  providers, hidden entries, non-text models and invalid overrides are skipped
  without discarding older providers.
- `selectNewChatEntry` is the full chain: valid last-used → determined newest
  text model. `ProviderRepository.lastUsedVisibleEntry()` and
  `newestProviderNewestTextEntry()` delegate to this policy.

Reasoning is no longer silently guessed as HIGH:

- `ThinkingLevel.decodeOrNull(raw)` accepts the five names plus legacy aliases
  `XHIGH→HIGH`, `ULTRA→MAX`; anything else returns null.
  `ThinkingLevel.decoded(raw)` returns `decodeOrNull(raw) ?: OFF`. The lenient
  kotlinx serializer still keeps the rest of an overrides blob intact, but an
  unknown persisted level now deterministically becomes OFF.
- `ModelEntry.effectiveMaxThinkingLevel` caps a user override at
  `catalogMaxThinkingLevel` and never lifts a non-reasoning model above OFF.
- `ModelConfigLayers.resolveReasoning(requested, supportsReasoning, ceiling)`
  returns an effective level or an explicit rejection reason for
  non-reasoning models / levels above the ceiling. P-20's pre-executor
  validator continues to reject over-ceiling requests locally as
  `INVALID_REQUEST` with no network call.

UI handoff (P-24/P-21): `ChatViewModel` restores persisted
`session.thinkingOverride` and passes `_thinkingLevel.value` directly; it
should pass an effective level produced with `effectiveMaxThinkingLevel` /
`resolveReasoning` before building the gateway, otherwise an old session with
`MAX` on a model whose ceiling is `HIGH` now gets the P-20 local rejection
(the prior silent clamp no longer hides it). The UI file was not edited here.

## 4. ZC-PP-005 and ZC-PP-007 decisions

### ZC-PP-005 — built-in release sync: keep bundled/cache, no signed release sync

Decision: **do not adopt** ZCode's signed built-in release synchronizer
(LKG + active cache + remote release, monotonic revision, leases, 1h
redownload/backoff) in P-21. Keep the existing `ModelsDevApi` flow: memory →
disk → bundled asset with a 48h TTL and HTTPS `models.dev/api.json` refresh,
plus `ProviderModelsCache` keyed by a SHA-256 credential digest. Rationale:

- Minis has no account/plan layer and no remote executable provider release;
  models.dev supplies model metadata only (limits, modalities, reasoning,
  tool/JSON-schema flags), never code or credentials.
- The bundled asset remains the offline fallback; a failed refresh leaves the
  previous disk/memory/bundled catalog in place, and P-20 validation plus the
  `/v1/models` non-null baseModel merge constrain what metadata changes can do.
- Signing/revision/lease/LKG machinery would add network and trust complexity
  without a user-visible need; it remains an explicit non-goal until remote
  model/provider distribution is actually required.

### ZC-PP-007 — dialects: keep four, add no speculative dialects

Decision: keep the four implemented dialects (`openai-chat-completions`,
`openai-responses`, `anthropic-messages`, `google-generative-ai`). Do **not**
add `google-interactions` (or a new dialect “just in case”): Minis has no real
provider/endpoint or live contract test for it. Gemini `generateContent` is
already stateless per request (no server-side conversation/store state), so
the separate “Google stateless” variant does not represent a distinct Minis
dialect. Add a dialect only together with a real provider and contract tests
for URL/auth/body/usage parsing; `ModelOptionMapsTest` locks the current four
wire names.

## 5. Tests and verification

New/updated JVM tests:

- `provider/ModelOptionMapsTest.kt` — golden wire JSON for all four dialects
  and model-family rules (OpenAI chat/Responses, Anthropic adaptive/legacy,
  Gemini 3/2.5/lite), plus option-map conflict/overlap/non-object tests.
- `data/model/ModelConfigLayersTest.kt` — builtin/fetched/override precedence,
  override validation and sanitization, template-last resolution, reasoning
  ceil/decision rules, deterministic last-used/newest selection.
- `data/ThinkingLevelTest.kt` — unknown persisted names now decode to OFF;
  legacy aliases remain accepted.
- `provider/OpenAIProviderTest.kt`, `AnthropicProviderTest.kt`,
  `GeminiProviderTest.kt` — one wiring assertion per provider that the
  option map reaches the real request body (plus existing suites).

Full JVM, gates and measured counts are recorded in `PLAN-OF-RECORD.md` for
P-21; this doc does not duplicate unmeasured numbers.

## 6. Limits / `[НП]`

- UI integration, composer/fallback clamping and session restore are P-24.
- Account/plan configuration layer is not implemented (no account subsystem).
- Remote catalog remains unsigned HTTPS metadata with the bundled fallback;
  signed LKG/revision sync is deliberately not adopted.
- Structured-output (`responseJsonSchema`) wire emission is not wired; the
  validator/capability contract remains. Signatures replay is P-23; usage/cache
  anchor is P-22.
- Real API calls, device G2 behavior and APK/G3 measurements are `[НП]`.
  Repository wiring (`replaceEntries`, selection delegates) is covered by the
  pure resolver tests, not an Android Room integration test.
