# Reasoning replay, per-attempt auth и redaction (P-23)

P-23 закрывает ZC-PP-011/020/021 в не-UI слоях: структурированная история
reasoning/thinking (подписи, redacted и opaque items), динамическая
аутентификация на каждую попытку и безопасная очистка debug-логов. UI-слой
(`ui/chat/ChatViewModel.kt`, `ui/**`) не менялся — зона P-24; ниже указано,
что именно он должен подключить.

## 1. Структурированные reasoning-блоки

`data/model/ReasoningBlock.kt`:

- `ReasoningBlock.Thinking(text, signature?, provider, modelId)` — текстовый
  thinking-блок Anthropic с точной подписью `signature_delta` (если была);
- `ReasoningBlock.Redacted(data, provider, modelId)` — opaque base64
  `redacted_thinking` без перекодирования;
- `ReasoningBlock.Opaque(rawJson, provider, modelId)` — полный JSON-item
  OpenAI Responses (`type:"reasoning"`, `id`, `summary`,
  `encrypted_content`, …) в исходном виде; `rawObject()`, `itemId()`,
  `encryptedContent()`;
- `ReasoningBlockCodec` — JSON round-trip для персистентности P-24:
  `encode(List<ReasoningBlock>)` / `decode(String?)`; `opaque.rawJson`
  хранится строкой и возвращается байт-в-байт; битые/неизвестные записи
  игнорируются.

Поля проброшены через не-UI слои:

- `LLMMessage.reasoningBlocks`, `LLMResponse.reasoningBlocks`;
- `LLMStreamChunk.ReasoningBlockComplete(block)` →
  `engine.StreamEvent.ReasoningBlockComplete(block)` (без нового подтипа
  `AgentEvent`, чтобы не ломать exhaustive `when` UI);
- `EngineMessage.reasoningBlocks` и `ProviderModelGateway`
  (`toLLMMessage` / `fromLLMMessage` сохраняют блоки в обе стороны);
- `EngineAgentLoop` собирает блоки раунда и кладёт их в assistant-сообщение
  (в т.ч. в tool-ветках), очищает при retry раунда.

Провайдеры:

- Anthropic stream: `content_block_start` типов `thinking`,
  `redacted_thinking`, `tool_use`; `thinking_delta` + `signature_delta`
  аккумулируются, на `content_block_stop` испускается один
  `ReasoningBlockComplete` с точными байтами; `signature` никогда не
  синтезируется. Non-stream `parseResponse` читает `thinking` и
  `redacted_thinking` из `content`.
- OpenAI Responses stream: `response.output_item.done` с `item.type ==
  "reasoning"` сохраняет item целиком; `response.completed.response.output`
  служит fallback-источником, если proxy не прислал per-item done; дубликаты
  отсекаются по `id` (или сырому JSON).

### Правила replay (`provider/ReasoningReplayPolicy.kt`)

- Anthropic: replay только `provider == "anthropic"` и того же `modelId`
  (если он записан). Подписанные `Thinking` и `Redacted` уходят дословно
  (`{"type":"thinking","thinking":…,"signature":…}` /
  `{"type":"redacted_thinking","data":…}`) и ставятся перед text/tool_use.
  Неподписанный `Thinking` пропускается; исключение — custom
  interleaved-compat proxy (`echoThinking`, `interleavedReasoningField !=
  null`), где unsigned-блок разрешён. `Opaque` в Anthropic не уходит.
- Legacy `reasoningContent` больше не превращается в unsigned thinking для
  официального Anthropic; fallback сохранён только для compat-proxy
  (`echoThinking=true`), чтобы не ломать issue #70.
- Trailing reasoning (assistant без следующего text/tool item) не
  отправляется; если после чистки сообщение стало пустым, Anthropic получает
  placeholder `[Thinking removed]`, OpenAI Responses — assistant-контент
  `[Thinking removed]`.
- OpenAI Responses (`store=false`): replay только `Opaque` того же
  provider/model, с непустыми `id` и `encrypted_content`, и только перед
  видимым текстом/tool item. Chat Completions opaque-блоки не отправляет.
- 400-repair: `LLMProvider.sendMessage` / `streamMessage` ловят
  `LLMError.ProviderError`, чей `detail` указывает на signature/thinking/
  encrypted-content ошибку (`signature`, `thinking block`,
  `redacted_thinking`, `encrypted_content`, `encrypted content`,
  `reasoning item`, …), и один раз повторяют запрос с полностью
  очищенным reasoning (`stripReasoning`). После этого
  `ReasoningRepairRegistry` держит provider-binding в режиме reset и
  автоматически вырезает reasoning из последующих запросов того же
  provider-объекта. Повторной бесконечной попытки нет.
- `RequestBudget.estimateBytes` учитывает размер `reasoningBlocks`
  (thinking text+signature, redacted data, opaque rawJson), чтобы
  транспортный бюджет видел исходящий объём.

`ReasoningElider` структурированные блоки не трогает (подписи привязаны к
conversation/model; решение об элизии старых блоков — отдельная задача).

## 2. Per-attempt dynamic auth

`provider/DynamicAuth.kt`:

- `AuthToken(value, fingerprint, scope)` и `AuthTokenSource.resolve(
  forceRefresh, rejectedToken)`;
- `DynamicAuth.currentToken()` вызывается на **каждую попытку** запроса
  (включая retry движка/внутренний retry), валидирует `scope` и
  `fingerprint` и падает fail-closed `LLMError.InvalidApiKey` при
  несовпадении/пустом токене;
- `DynamicAuth.refreshAfterUnauthorized(rejectedToken)` — ровно один forced
  refresh после 401: сравнение идёт с токеном, который реально отправил
  неуспешный attempt (`LLMError.InvalidApiKey.rejectedToken`, внутреннее поле
  без попадания в message/логи), а не со снимком текущего кэша. Поэтому
  поздний 401 от параллельного attempt со старым токеном после успешной
  ротации возвращает уже обновлённый токен без второго refresh; concurrent
  401 коалесцируются, вернувшийся тот же rejected токен трактуется как
  неудача (null), бесконечного цикла нет; `refreshAttempts()` отдаёт счётчик
  forced refresh.

`auth/OAuthManager.kt`:

- `validAccessTokenForAttempt(forceRefresh, rejectedToken)` — ручной bearer
  имеет приоритет и не обновляется (если он же rejected → null); при
  `forceRefresh=true` вызывается `refreshToken()` под общим per-instance
  mutex (`attemptMutexFor`), перед сетевым refresh проверяется, не обновил
  ли токен другой ожидающий, и rejected-токен никогда не возвращается;
- существующий single-flight подклассов (`ClaudeOAuthManager`,
  `GeminiOAuthManager`, `KimiOAuthManager`, per-instance `Mutex` +
  `refreshTokenClassified`) сохранён; `KimiOAuthManager.refreshToken()`
  делегирует `refreshTokenClassified()`, чтобы forced refresh сохранял
  `device_id`/`last_refresh`.

`provider/ProviderFactory.kt`:

- для OAuth-инстансов Anthropic (`ClaudeOAuthManager`), Gemini
  (`GeminiOAuthManager`), OpenAI Codex (`OpenAIOAuthManager`), xAI
  (`XAIOAuthManager`) и Kimi (`KimiOAuthManager`) создаётся `DynamicAuth` с
  `scope = "<ProviderType>:<instanceId>"`, `fingerprint = instanceId`;
- статический `apiKey` используется только как fallback нормального
  (не-forced) пути для legacy-импортов без сохранённого OAuth-блока; после
  401 fallback не применяется;
- провайдеры (`AnthropicProvider`, `GeminiProvider`, `OpenAIProvider`,
  `OpenAIProvider.oauthOpenAICompat`) резолвят токен в каждом запросе
  (`resolveRequestToken()` / `getToken()`), переопределяют
  `refreshAuthAfterUnauthorized(rejectedToken)` и привязывают токен
  неуспешного запроса к `InvalidApiKey` в `mapHttpError`;
  - Gemini: OAuth (`dynamicAuth != null`) отправляет `Authorization: Bearer`,
    API-key режим — `x-goog-api-key`; OAuth-токен никогда не уходит в
    API-key заголовок.

`LLMProvider` default wrappers:

- `sendMessage`/`streamMessage` ловят `InvalidApiKey` только с непустым
  `rejectedToken` → один вызов `refreshAuthAfterUnauthorized(rejectedToken)` →
  один retry; повторный 401 пробрасывается наружу без нового refresh;
  `streamHandlesRepairRetries` для OpenAI не даёт двойному retry-слою (его
  `sendMessageClamped` уже идёт через `streamMessage`);
- repair-логика reasoning и auth-refresh работают в одном обработчике,
  каждый — не более одного раза на вызов.

## 3. Redaction

`logging/SecretRedaction.kt`:

- добавлены форматы: `ya29.`, `SG.…`, `xapp-`, `npm_`, `pypi-`, `pplx-`,
  `gsk_`, `xai-`, `dop_v1_`, `shpat_`, `ASIA…` (временные AWS), JWT `eyJ…`;
- `X-Minis-Token` в заголовке/JSON/`key=value` с кавычками и без — значение
  маскируется, ключ/кавычки сохраняются;
- `mask(input, secrets: Collection<String>)` — request-owned явные секреты
  (токен биллинга/запроса/куки) заменяются литерально, longest-first, до
  regex-проходов; короткие (<8) игнорируются.

`logging/RequestLogRedaction.kt`:

- `SAFE_HEADERS` — allowlist несекретных заголовков (`accept`,
  `anthropic-version`, `content-type`, `openai-beta`, `openai-version`,
  `user-agent`, `x-request-id`); остальные имена (включая `Authorization`,
  `x-api-key`, `Cookie`) не логируются;
- `summarizeRequestBody` — только структурная сводка (`redacted`,
  `bodyChars`, `model`, `stream`, `itemCount`, `toolCount`, `hasImages`,
  `hasAudio`, `hasSystem`); текст сообщений, tool payload и base64 media не
  сохраняются;
- `summarizeResponseBody` — только `redacted`, `bodyChars` и (при наличии)
  `errorType`/`errorCode`; сырое тело/медиа не сохраняются;
- `sanitizeUrl` — маскирует userinfo и credential-query (`key`, `api_key`,
  `token`, `access_token`, `sig`, `signature`, …);
- `safePreview` — ограниченный preview для debug-строк (SSE): сжимает
  `data:…;base64,` и длинные base64-подобные blob, маскирует секреты.

`debug/LLMRequestLog.kt`: `add()` прогоняет URL/headers/requestBody/
responseBody через `RequestLogRedaction` до помещения в ring buffer; release
по-прежнему short-circuit. `debug.llmRequests` теперь отдаёт очищенную
сводку (обновлено в `docs/specs/debug-server-api.md`).

Прочие утечки закрыты:

- `OpenAIProvider`: убран raw error body и значения `openai-*` заголовков из
  логов; `[T321] → REQ` логирует очищенный `sanitizeUrl` URL; `images/generations`
  error → summary; `RAW SSE` → `safePreview`; `mapHttpError` маскирует и
  request-owned токен в detail; config/passthrough-заголовки
  (`extraHeaders`, `chatExtraHeaders`, `imageExtraHeaders`, raw passthrough)
  не могут переопределить request-owned `Authorization`, `Content-Type`,
  `Content-Length`, `Host`, `x-api-key`, `api-key`;
- `AnthropicProvider`: error body → summary; `RAW SSE` → `safePreview`;
  `mapHttpError` маскирует секреты (включая request-owned токен) в detail;
- `GeminiProvider`: `mapHttpError` маскирует секреты (включая request-owned
  токен) в detail;
- `AnthropicModelsApi`: логирует ключи заголовков (не значения) и
  очищенный URL/body preview;
- `OpenRouterOAuthManager`: PKCE verifier/challenge и exchange code больше не
  логируются значениями/префиксами (только длины/статус), тело exchange и
  ответа не попадает в логи, исключение содержит только HTTP-статус без
  `responseBody`;
- `OpenAIOAuthManager`, `XAIOAuthManager`, `OAuthManager.sanitizeBody`:
  token-exchange body проходит `sanitizeBody` (JSON credential-поля +
  `SecretRedaction`), сырые тела в лог/исключение не попадают.

## 4. Тесты

- `data/model/ReasoningBlockCodecTest.kt` — байтовый round-trip
  thinking/signature/redacted/opaque, битые входы;
- `provider/ReasoningReplayPolicyTest.kt` — cross-model strip, unsigned
  gate, OpenAI Responses criteria, error-hint matching, strip без мутации,
  fingerprints, reset registry;
- `provider/AnthropicReasoningReplayTest.kt` — SSE fixture
  `thinking`+`thinking_delta`+`signature_delta`+`redacted_thinking`,
  non-stream парсинг, replay байт-в-байт, отсутствие unsigned-синтеза,
  contentParts+legacy/foreign reasoning без ведущего placeholder,
  cross-model strip, 400 repair once + marker, stream repair;
- `provider/OpenAIResponsesReasoningTest.kt` — capture из
  `output_item.done`/`response.completed`, stateless replay, неполные/
  чужие items strip, trailing reasoning, 400
  `invalid_encrypted_content` repair + marker, Chat Completions не
  отправляет opaque;
- `provider/DynamicAuthTest.kt` — scope/fingerprint fail-closed,
  per-attempt resolve, coalescing concurrent 401, same-token failure,
  поздний 401 со старым rejected-токеном без второго refresh;
- `provider/ProviderDynamicAuthTest.kt` — 401→refresh→retry once для
  Anthropic (stream/non-stream)/Gemini OAuth Bearer/OpenAI (mock), Gemini
  API-key `x-goog-api-key`, rejected-токен доходит до source, late-401 reuse,
  no-loop на втором 401, scope mismatch до сети, маскирование
  request-owned токена в error detail;
- `auth/OAuthAttemptRefreshTest.kt` — ручной bearer, forced refresh,
  rejected-token fail-closed, concurrent coalescing (Robolectric + in-memory
  fake OAuthManager);
- `auth/OpenRouterOAuthRedactionTest.kt` — PKCE/exchange не логируют
  code/verifier/body/API-key, исключение не содержит responseBody;
- `logging/RequestLogRedactionTest.kt`, `logging/SecretRedactionTest.kt`,
  `auth/OAuthLogRedactionTest.kt` — allowlist, summaries, URL/preview,
  новые форматы секретов и явные request-owned секреты.

## 5. Границы и `[НП]`

- `ui/**` не тронут. P-24 должен: сохранять/читать `reasoningBlocks` через
  `ReasoningBlockCodec` в Room (новая колонка/таблица + миграция), пробрасывать
  их в историю/retry/resume, убрать ручной refresh токена в `ChatViewModel`
  (теперь `ProviderFactory` + `DynamicAuth` делают это на каждую попытку),
  обновить debug UI под очищенную сводку `debug.llmRequests`.
- Реальные API-вызовы (Anthropic signatures/redacted, OpenAI Responses
  `encrypted_content`), device/G2 и APK/G3 — `[НП]` до соответствующих гейтов.
- iOS-эквивалент (`src/ios/**`) в P-23 не аудировался и не менялся: его
  поведение по подписям/redaction/динамическому auth не проверено `[НП]`.
- Структурированные блоки пока не персистятся в Room до P-24; кодек и
  проводка через engine/gateway готовы.
