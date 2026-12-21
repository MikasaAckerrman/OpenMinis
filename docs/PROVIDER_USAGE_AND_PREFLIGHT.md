# Usage / cache, per-attempt metadata, context anchor и preflight output (P-22)

P-22 закрывает разрывы ZC-CTX-006, ZC-CTX-010 и ZC-PP-012/013/015 в
не-UI слоях. UI-обработчик (`ui/chat/ChatViewModel.kt`) остаётся зоной P-24;
ниже перечислено, что именно он должен подключить.

## 1. Нормализованный контракт `LLMUsage`

`data/model/LLMUsage.kt`:

- `inputTokens` — только свежий вход (без cache read/write);
- `cacheReadInputTokens` / `cacheCreationInputTokens` — nullable, `null` при
  отсутствии отчёта; алиасы `cacheRead` / `cacheWrite` возвращают `0` для
  неотчитанных;
- `latestContextTokens` — полный измеренный контекст провайдера
  (fresh + cache read + cache write);
- `contextTokens` — `max(latestContextTokens, fullInputTokens)`; защищает
  старые строки Anthropic, где `latestContextTokens` хранил только fresh;
- `totalTokens` — `fullInputTokens + outputTokens` (каждый токен считается
  один раз);
- `reasoningTokens` — отдельные thinking-токены, если провайдер их отдаёт;
- `source: UsageSource` — `provider` / `persisted` / `engine` / `estimated` /
  `unknown`.

`data/model/UsageFacts.kt` — `UsageNormalization` (единые конструкторы для
диалектов), `UsageJsonCodec` (канонический JSON `token_usage` + legacy
snake_case/DeepSeek-ключи + опциональные `reasoningTokens`/`source`/`kind`),
`UsageKind` (`main` / `sidecar` / `compact`).

### Провайдеры

| Диалект | Wire-поля | Нормализация |
|---|---|---|
| OpenAI Chat Completions | `prompt_tokens`, `completion_tokens`, `prompt_tokens_details.cached_tokens` / DeepSeek `prompt_cache_hit_tokens`, `completion_tokens_details.reasoning_tokens` | `UsageNormalization.openAi`: fresh = prompt − cached, cacheRead отдельно, latest = полный prompt, reasoning сохраняется |
| OpenAI Responses | `input_tokens`, `output_tokens`, `input_tokens_details.cached_tokens`, `output_tokens_details.reasoning_tokens` | тот же `openAi`, cache/reasoning больше не теряются |
| Anthropic Messages | `input_tokens`, `output_tokens`, `cache_creation_input_tokens`, `cache_read_input_tokens` | `UsageNormalization.anthropic`: fresh остаётся `input_tokens`, `latestContextTokens = input + cacheCreation + cacheRead` |
| Gemini generateContent | `promptTokenCount`, `candidatesTokenCount`, `cachedContentTokenCount`, `thoughtsTokenCount` | `UsageNormalization.gemini`: fresh = prompt − cached, cacheRead = cachedContent, reasoning = thoughts, latest = prompt |

## 2. Per-attempt usage/error metadata

- `engine/AttemptUsage.kt` — `AttemptUsage` (attempt, outcome, токены/cache/
  reasoning/latest, `ttftMs`, `durationMs`, `retryReason`, `errorCode`,
  `errorMessage`, `failedUsage`, `rawFlags`, `createdAt`).
- `engine/AttemptUsageRecorder.kt` аккумулирует все usage-чанки одной попытки
  (Anthropic `message_start` + `message_delta`), засекает TTFT по первому
  контентному событию и длительность, формирует детерминированные флаги
  (`usage-reported` / `usage-missing`, `cache-read`, `cache-write`,
  `reasoning`, `retry`, `error`, `usage=failed`).
- `EngineLoopOptions.onAttemptUsage` — callback (не новый подтип `AgentEvent`,
  чтобы не ломать exhaustive `when` существующих UI-потребителей). Вызывается
  один раз на попытку: success, retry (с причиной/кодом) и terminal error.
  История retry не перезаписывается: каждая попытка — отдельный факт.
- `data/model/UsageAttempt.kt` — доменная модель, `UsageAttemptFactory`
  (immutable, уникальный id, raw flags), `UsageOutcome`.
- `data/db/UsageAttemptEntity.kt` + `UsageAttemptDao.kt` — append-only таблица
  `usage_attempts` (AppDatabase v19, `MIGRATION_18_19`, FK на `sessions` с
  CASCADE, индексы `session_id, created_at` и `message_id`), мапперы
  `toEntity()/toModel()`. `UsageAttemptDao.insert` использует ABORT — retry
  пишется новой строкой.
- `data/UsageAggregation.kt` — `summarize(rows)` и `summarizeAttempts(...)`:
  `main` / `sidecar` / `compact` агрегаты раздельны; context anchor и
  cache-hit берутся только из `main` (ZC-CTX-010).

## 3. Context anchor (usage + delta)

`data/ContextAnchor.kt`:

- `ContextAnchorPolicy.usagePlusDelta(nowEstimate, lastUsage, estimateAtUsage)`
  — единая формула `usage + max(0, nowEstimate − estimateAtUsage)`; её же
  использует `engine/TurnPressure.ofTokens` (формула `ContextWindowBudget`
  `T = W − reserve − 13K` не менялась).
- `ContextAnchorPolicy.resolve(ContextAnchorRequest)` — при совпадении
  `modelId` и `window` с `ContextUsageAttribution` возвращает
  `source=usage+delta` с cache-полями; при смене модели/окна или отсутствии
  usage — `source=estimate` (`estimated=true`).
- `ContextAnchorPolicy.fromPersisted(PersistedAnchorRequest)` — восстановление
  после resume: последняя непустая `MAIN`-строка `token_usage` +
  caller-delta; sidecar/compact игнорируются.
- `ContextAnchor` отдаёт `tokens`, `usageTokens`, `deltaTokens`, `estimated`,
  `percentOfWindow`, `overThreshold`, `overWindow`, `cacheReadTokens`,
  `cacheWriteTokens`, `asAttribution()` — поля для UI P-24.

## 4. Preflight max output

`provider/PreflightMaxOutput.kt`:

- `ceiling = min(global, provider default, model max, session cap)` (только
  положительные лимиты; fallback global 128 000);
- `maxOutputTokens = min(ceiling, max(contextWindow − inputTokens −
  SAFETY_RESERVE_TOKENS, MIN_MAX_TOKENS))`; `SAFETY_RESERVE_TOKENS = 1 000`,
  `MIN_MAX_TOKENS = 1 024` (нулевой output не отправляется);
- `fitThinkingBudget(maxTokens, requestedBudget)` оставляет
  `MIN_VISIBLE_ANSWER_TOKENS = 1 024` на видимый ответ и держит
  `budget_tokens < max_tokens`; при `maxTokens ≤ 1 024` thinking budget = 0
  (`thinkingDisabled = true`).
- `ModelOptionMaps.anthropicThinkingBudget` использует тот же
  `fitThinkingBudget`: legacy-бюджет `HIGH` на 100k остаётся 65 536, а `MAX`
  на 40k теперь 38 976 (было 39 999 — один токен на ответ), при 1 024
  thinking отключается, а не превращается в невалидный `budget_tokens = 1 023`.

## 5. UI handoff (P-24)

`ui/**` в P-22 не менялся. P-24 должен:

1. В engine-ветке `AgentEvent.Usage` сохранять `cacheRead/cacheWrite/
   reasoningTokens/latestContextTokens` (не писать нули); передавать в
   `EngineLoopOptions.onAttemptUsage` запись `UsageAttempt` через
   `UsageAttemptFactory`/`UsageAttemptDao` (или `toEntity()`), не перезаписывая
   retry-строки.
2. Писать `token_usage` через `UsageJsonCodec.encode(usage, kind)` — для
   main/sidecar/compact разные `kind`; `UsageAggregation.summarize` заменить
   ручной цикл в `loadSessionTokenStats`.
3. `dynamicMaxTokens` перевести на `PreflightMaxOutput.plan` (safety reserve +
   thinking budget, ceiling min(global/provider/model/session)).
4. Meter/гейты перевести с raw usage на `ContextAnchorPolicy.resolve` /
   `fromPersisted` (usage+delta, stale-attribution → estimate).
5. Убрать устаревший комментарий «clamps unknowns to HIGH» (P-21 уже даёт OFF).

## 6. Тесты и ограничения

- `UsageNormalizationTest` — golden-фикстуры OpenAI/Anthropic/Gemini,
  JSON round-trip canonical/legacy, агрегация main/sidecar/compact, фабрика
  попыток и `summarizeAttempts`.
- `ContextAnchorTest` — usage+delta, stale model/window, persisted resume,
  cache/attribution.
- `PreflightMaxOutputTest` — ceiling, границы окна/резерва/floor, thinking
  budget и модель-опция Anthropic.
- `EngineUsageAttemptTest` — успешная попытка с cache/reasoning/context,
  retry без перезаписи, terminal error, gateway-маппинг.
- `UsageAttemptDaoTest` — append-only DAO/round-trip/агрегация/cascade.
- `DatabaseMigrationTest`, `MigrationLedgerTest` — 18→19 и полная цепочка 1→19.
- `[НП]`: реальные API-вызовы, device/G2, APK/G3; полная Room-интеграция
  UI-записи появится в P-24.
