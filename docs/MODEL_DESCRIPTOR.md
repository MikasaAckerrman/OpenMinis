# Model descriptor, capabilities and frozen snapshot (P-20)

Status: 20.12.2026, code-only. No UI integration (P-24), no real provider API
call and no device/APK run was made. Addresses ZC-PP-001, ZC-PP-002, ZC-PP-008
and ZC-PP-022 from the master plan.

## 1. Immutable capability contract

`provider/ModelDescriptor.kt` introduces:

- `ModelCapabilities` — every capability is a required non-null `Boolean`:
  `supportsToolCall`, `supportsJsonSchemaOutput`, `supportsReasoning`,
  `supportsReasoningSignature`, `supportsNativeWebSearch`,
  `supportsMidConversationSystem`, input/output flags for text/image/pdf/audio/
  video (`supportsTextInput`, `supportsImageInput`, `supportsPdfInput`,
  `supportsAudioInput`, `supportsVideoInput`, `supportsTextOutput`,
  `supportsImageOutput`, `supportsAudioOutput`, `supportsVideoOutput`).
- `ModelDescriptor` — immutable, versioned (`schemaVersion = 1`) identity
  (`id`, `displayName`, `provider`), `contextWindowTokens`, declared
  `maxOutputTokens` (`0` = catalog undeclared), `maxReasoningLevel` and the
  capability set. Its `init` rejects blank identity, non-positive context
  window, negative output limit and an inconsistent reasoning ceiling
  (`supportsReasoning=false` requires `OFF`, `true` requires non-`OFF`).
- `LLMModel.toModelDescriptor()` — explicit resolution of the legacy nullable
  fields once per binding:
  - missing modalities mean `text` in / `text` out (existing `LLMModel` shape);
  - `supportsToolCall`: explicit value, otherwise true for text-output models
    (image/audio-only generators are `false`);
  - `supportsJsonSchemaOutput`: explicit value, otherwise `false`;
  - `supportsReasoning`: only explicit `false` disables it (`null` keeps the
    historical permissive behaviour; `catalogMaxThinkingLevel` treats unknown
    as `HIGH`);
  - `supportsReasoningSignature`: Anthropic provider with reasoning;
  - `supportsNativeWebSearch` and `supportsMidConversationSystem`: `false`
    while the current dialects do not emit them.

`LLMModel` keeps its nullable catalog fields for persisted JSON/UI
compatibility and adds two optional raw flags, `supportsToolCall` and
`supportsJsonSchemaOutput`, parsed from models.dev `tool_call` /
`structured_output` in `ModelsDevApi` and preserved through
`applyDevData()` / `buildModels()` / provider JSON export-import.

## 2. Frozen snapshot per binding / turn

- `LLMProvider.model` is now a `val`; concrete providers (`OpenAIProvider`,
  `AnthropicProvider`, `GeminiProvider`) bind
  `override val modelSnapshot = ModelSnapshot.capture(model)` at construction.
  A model switch or config refresh creates a new provider object.
- `ProviderModelGateway` captures `provider.modelSnapshot` when a turn's
  gateway is constructed and uses that snapshot for `contextWindowTokens`,
  `contextMaxOutputTokens` and request validation. Reassigning a test provider's
  mutable model mid-turn does not change the in-flight gateway; a new gateway
  sees the new model (regression covered by `ModelFrozenSnapshotTest`).
- `ProviderFactory.create` keeps passing the selected immutable `LLMModel`
  into the provider constructor; no provider re-reads hot `ProviderInstance`
  fields for an already-created binding.

## 3. Pre-executor request validation

`provider/ModelRequestValidator.kt` defines `ModelRequestShape`,
`ModelRequestProjection` and `ModelRequestValidator.validate()`:

| Rejected request | Condition |
|---|---|
| tools | non-empty tools and `supportsToolCall=false` |
| JSON-schema output | non-blank `responseJsonSchema` and `supportsJsonSchemaOutput=false` |
| reasoning | enabled level on `supportsReasoning=false`, or level rank above `maxReasoningLevel` |
| audio input | messages with `audioParts` and `supportsAudioInput=false` |
| max tokens | non-positive `maxTokens` |

A rejection throws `LLMError.InvalidRequest` with the closed failure code
`LLMFailureCode.INVALID_REQUEST` (`reason="invalid_request"`,
`retryable=false`, `fallbackable=false`) and a message naming the model,
provider and violated capability. `LLMProvider.sendMessage` / `streamMessage`
validate before delegating (stream validation runs inside the cold flow);
`ProviderModelGateway` validates the turn snapshot before calling the provider
and converts a rejection into `StreamEvent.Failure(recoverable=false,
transient=false, code=INVALID_REQUEST)`. No network request is made.

Image attachments are not rejected: existing providers intentionally project
unsupported images to a text placeholder (T264); `ModelRequestProjection`
records `NATIVE` vs `TEXT_PLACEHOLDER` vs `NONE` and is covered by golden tests.
`responseJsonSchema` is part of the contract and projection; P-21's declarative
option maps cover reasoning/max-tokens/dialect shaping. Structured-output wire
emission remains an explicit handoff (no provider method/caller passes a schema
yet) rather than being guessed inside a provider branch.

## 4. `/v1/models` does not overwrite `baseModel`

`data/model/ModelCatalogMerge.mergeBaseModel(existing, fetched)` keeps every
non-null field of the existing `ModelEntry.baseModel` and only fills fields it
lacks from the refreshed catalog row; a different id is returned as a new
model. `ProviderRepository.replaceEntries` uses it for refreshed models, so a
sparse `/v1/models` response cannot clobber known capabilities or display
metadata while new entries still receive the fetched data.

## 5. Tests

New JVM tests (`[ИЗМ]` counts from the full JVM run):

- `provider/ModelDescriptorTest.kt` — all built-in models resolve to complete
  descriptors, golden capability resolution, models.dev flag parsing/apply,
  invalid descriptor invariants, snapshot capture.
- `provider/ModelRequestValidationTest.kt` — tools/schema/reasoning/audio/
  maxTokens rejections, non-zero executor call checks, golden projections and
  gateway `INVALID_REQUEST` mapping.
- `engine/ModelFrozenSnapshotTest.kt` — mid-turn model switch, new gateway
  capability rejection, `ProviderFactory` snapshot stability across config
  mutation.
- `data/model/ModelCatalogMergeTest.kt` — sparse/different catalog rows do not
  overwrite existing baseModel fields; missing fields are filled.

## 6. Limits / `[НП]`

- UI integration (composer/fallback clamping against the descriptor, P-24) is
  not part of P-20. Requests that pass a reasoning level the model cannot honor
  are now rejected locally instead of silently clamped; UI/P-21 selection must
  pass an effective level. Existing `clampThinkingLevel` remains as a defensive
  clamp for callers that pass a valid level.
- P-21 added declarative option maps, configuration layers and deterministic
  selection (`docs/PROVIDER_CONFIG_OPTIONS.md`); signatures replay is P-23;
  usage/cache anchor is P-22. Structured-output wire emission is still a
  handoff because no caller passes `responseJsonSchema`.
- Real API calls, device/G2 behavior and APK/G3 measurements are `[НП]`; the
  repository merge wiring is covered by the pure helper test, not by an Android
  Room integration test.
