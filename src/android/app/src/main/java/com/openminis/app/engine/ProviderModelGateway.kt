package com.openminis.app.engine

import com.openminis.app.data.ContextBreakdown
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.LLMFailureCode
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.LLMStreamChunk.ThinkingDelta
import com.openminis.app.data.model.LLMStreamChunk.ToolCallComplete
import com.openminis.app.data.model.LLMStreamChunk.ToolInputDelta
import com.openminis.app.data.model.LLMStreamChunk.ToolUseStart
import com.openminis.app.data.model.LLMStreamChunk.Usage
import com.openminis.app.data.model.LLMStreamChunk.Finished
import com.openminis.app.data.model.LLMStreamChunk.ReasoningContent
import com.openminis.app.data.model.LLMStreamChunk.MediaAttachment
import com.openminis.app.data.model.LLMStreamChunk.Started
import com.openminis.app.data.model.LLMStreamChunk.Text
import com.openminis.app.provider.LLMProvider
import com.openminis.app.provider.ModelRequestShape
import com.openminis.app.provider.ModelRequestValidator
import com.openminis.app.provider.ModelSnapshot
import com.openminis.app.data.model.ThinkingLevel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transform
import org.json.JSONObject

private const val NANOS_PER_MILLI = 1_000_000L

/**
 * [T-m8-gateway] The production adapter: the app's [LLMProvider] behind
 * the engine's [ModelGateway] contract (M8 slice 1 — the load-bearing
 * wiring every later loop migration streams through).
 *
 * Message mapping mirrors the production request shape EXACTLY:
 *  - USER → [LLMMessage] user with plain content;
 *  - ASSISTANT + toolCalls → assistant with [AgentContentPart.ToolUse]
 *    parts (the same shape the ViewModel loop persists and the provider
 *    layer serializes);
 *  - TOOL → a USER message carrying [AgentContentPart.ToolResult] — the
 *    app-level representation OpenAIProvider emits as separate
 *    role:"tool" wire messages and AnthropicProvider renders as
 *    tool_result blocks.
 *
 * Event mapping: Text→TextDelta, ToolCallComplete→ToolCall (args
 * serialized once — the engine's preflight re-parses; ToolInputDelta
 * fragments map through since M9, the progressive-args surface the
 * production UI renders). Usage→Usage, Finished→Done. ThinkingDelta→
 * ReasoningDelta and ReasoningContent→ReasoningDelta carry the
 * thinking stream since M9/M10 — the loop accumulates them into the
 * round's reasoningContent (DeepSeek history invariant).
 *
 * Stream failures (thrown from the cold flow — connection closed, TLS,
 * provider errors) become [StreamEvent.Failure] with recoverable=true:
 * transport-class by definition, matching the auto-resume policy's
 * classification of raw IOExceptions.
 */
class ProviderModelGateway(
    private val provider: LLMProvider,
    private val systemPrompt: String? = null,
    private val thinkingLevel: ThinkingLevel = ThinkingLevel.OFF,
    /**
     * [T-m12-image-parts] The turn's user image attachments — turn-scoped
     * input exactly like [systemPrompt], so they ride the same constructor
     * seam. The engine message history is text-shaped; attachments enter
     * at the wire call where the production path passes them.
     */
    private val imageParts: List<LLMMessage.ImagePart> = emptyList(),
    /**
     * [F6-context-budget] Image-token seam. The production default is the same
     * grid heuristic the UI uses ([com.openminis.app.data.BPETokenizer]), so
     * `[Context] est` and the context bar count images identically. Tests
     * inject a constant (BitmapFactory is not available on a plain JVM).
     */
    private val imageTokenCounter: (ByteArray) -> Int = {
        com.openminis.app.data.BPETokenizer.countImageTokens(it)
    },
) : ModelGateway {

    /**
     * [P-20] Frozen at gateway construction (one turn): later model/config
     * refresh produces a new provider/gateway and cannot reshape this turn.
     */
    val modelSnapshot: ModelSnapshot = provider.modelSnapshot

    override val modelId: String get() = provider.name

    /** [P-48] The request endpoint host for the network journal. */
    override val diagnosticHost: String? get() = provider.throttleKey

    /** [P-48] The real model id for the journal's fallback line. */
    override val diagnosticModelId: String get() = provider.model.id

    /** [Pressure] The frozen snapshot carries the window (models.dev/override). */
    override val contextWindowTokens: Int get() = modelSnapshot.descriptor.contextWindowTokens

    /**
     * [P2-context-budget] The model's DECLARED output ceiling, or 0 when it
     * declares none — the budget then uses the zcode default reserve (32K).
     * [LLMProvider.effectiveMaxOutputTokens] is not used here on purpose: its
     * 16K fallback would masquerade as a declared value.
     */
    override val contextMaxOutputTokens: Int get() = modelSnapshot.descriptor.maxOutputTokens

    /**
     * [P2-context-budget] System prompt + serialized tool schemas, the part of
     * the request the engine history does not carry. The schema array is the
     * same cached one `buildRequestBody` puts on the wire ([ToolWireCache]),
     * so this is the production byte count, not a guess.
     *
     * [F6-context-budget] The turn's images ride [imageParts] outside the
     * history; they are counted with the UI's image-grid heuristic so a
     * screenshot-heavy session does not show a low `[Context] est` while the
     * context bar is high.
     */
    override fun contextOverheadTokens(tools: List<AgentToolDefinition>): Int {
        val systemChars = systemPrompt?.length ?: 0
        val schemaBytes = com.openminis.app.provider.openai.ToolWireCache.wire(tools).totalBytes
        val imageTokens = imageParts.sumOf { imageTokenCounter(it.data) }
        val overheadChars = systemChars.toLong() + schemaBytes
        // [P5-context-native] null (gate off) → Kotlin reference unchanged.
        val textTokens = com.openminis.app.data.ContextNative.estimateTokens(overheadChars)
            ?: com.openminis.app.data.TokenEstimator.ofChars(overheadChars)
        return textTokens + imageTokens
    }

    /**
     * [P-14] Category breakdown of the request, with the same estimator path
     * ([ContextNative] when armed, [TokenEstimator] otherwise) and the same
     * schema/image inputs as [contextOverheadTokens]. The total therefore
     * equals `[Context] est` by construction.
     */
    override fun contextBreakdown(
        tools: List<AgentToolDefinition>,
        historyChars: Int,
    ): ContextBreakdown = ContextBreakdown.of(
        systemPrompt = systemPrompt,
        toolsChars = com.openminis.app.provider.openai.ToolWireCache.wire(tools).totalBytes,
        historyChars = historyChars,
        attachmentTokens = imageParts.sumOf { imageTokenCounter(it.data) },
        estimator = { chars ->
            com.openminis.app.data.ContextNative.estimateTokens(chars)
                ?: com.openminis.app.data.TokenEstimator.ofChars(chars)
        },
    )

    /**
     * [W2-39] Evict the shared LLM pool before a retry whose failure means the
     * pooled socket is dead (stale TTFB / stream reset / GOAWAY). This is the
     * wiring the policy was written for: [StaleConnectionPolicy] had no
     * production caller, so the pre-retry eviction never ran.
     */
    override fun onTransientRetry(errorMessage: String) {
        if (com.openminis.app.data.StaleConnectionPolicy.shouldEvictBeforeRetry(errorMessage)) {
            com.openminis.app.network.NetworkMonitor.evictLLMConnectionsNow()
        }
    }

    override fun stream(
        messages: List<EngineMessage>,
        tools: List<AgentToolDefinition>,
        maxTokens: Int,
    ): Flow<StreamEvent> {
        // [F1-context-wire] The diet view is built ONCE by EngineAgentLoop
        // (ContextLiveDiet), which measures that same outbound list for
        // [Context]/[Wire]/[Pressure] before calling here. This adapter maps
        // exactly what it is given — applying the view again would duplicate
        // the work and make the logs describe a different list than the wire.
        // [P-38 / ZC-UP-029] TTFT is measured from request launch to the
        // first content event on monotonic time. One local boolean guards the
        // per-token path; no allocation/logging happens after the first token.
        val requestStartNs = System.nanoTime()
        var ttftRecorded = false
        val snapshot = modelSnapshot
        val requestShape = ModelRequestShape(
            tools = tools,
            thinkingLevel = thinkingLevel,
            maxTokens = maxTokens,
        )
        // History mapping stays eager at the boundary (a TOOL message without
        // toolCallId still fails fast, as before); only capability validation
        // is deferred into the cold flow.
        val mappedMessages = messages.map(::toLLMMessage)
        return flow {
            // [P-20] Pre-executor validation against the turn's frozen snapshot
            // runs inside the cold flow; InvalidRequest becomes a non-retryable
            // Failure below instead of reaching provider.streamMessage.
            ModelRequestValidator.validate(snapshot.descriptor, requestShape)
            emitAll(
                provider.streamMessage(
                    messages = mappedMessages,
                    systemPrompt = systemPrompt,
                    maxTokens = maxTokens,
                    tools = tools,
                    thinkingLevel = thinkingLevel,
                    imageParts = imageParts,
                ),
            )
        }
            .transform { chunk ->
                val events = toStreamEvents(chunk)
                if (!ttftRecorded) {
                    for (event in events) {
                        if (isFirstTokenEvent(event)) {
                            ttftRecorded = true
                            com.openminis.app.diagnostics.StartupTelemetry.recordTtft(
                                provider.name,
                                (System.nanoTime() - requestStartNs) / NANOS_PER_MILLI,
                            )
                            break
                        }
                    }
                }
                for (event in events) emit(event)
            }
            .catch { cause ->
                val code = LLMError.failureCodeOf(cause)
                emit(
                    StreamEvent.Failure(
                        message = cause.message ?: cause.javaClass.simpleName,
                        // [P-20] A local capability rejection is not recoverable.
                        recoverable = code != LLMFailureCode.INVALID_REQUEST,
                        // [B42-network-retry] The loop can only retry what it can
                        // classify — the original throwable dies in this catch,
                        // so the transport verdict rides the event itself.
                        // [P-28] The closed code and Retry-After hint ride too.
                        transient = NetworkRetryPolicy.isTransientCause(cause) || code.retryable,
                        code = code,
                        retryAfterMs = (cause as? LLMError.RateLimited)?.retryAfterMs,
                    ),
                )
            }
    }

    /** Engine history → the app's provider message shape. */
    internal fun toLLMMessage(msg: EngineMessage): LLMMessage = when (msg.role) {        EngineRole.USER -> LLMMessage(
            role = LLMMessage.Role.USER,
            content = msg.text,
        )
        EngineRole.ASSISTANT -> {
            val parts = msg.toolCalls.map { call ->
                AgentContentPart.ToolUse(
                    id = call.id,
                    name = call.name,
                    input = runCatching { JSONObject(call.argsJson) }
                        .getOrElse { JSONObject() },
                )
            }
            LLMMessage(
                role = LLMMessage.Role.ASSISTANT,
                content = msg.text,
                contentParts = parts,
                // [T-m10-reasoning-echo] DeepSeek thinking-history contract:
                // assistant rounds carry their reasoning when thinking is
                // enabled. Same field the production loop persists.
                reasoningContent = msg.reasoningContent,
                reasoningBlocks = msg.reasoningBlocks,
            )
        }
        EngineRole.TOOL -> {
            // Fail fast at the boundary: an empty tool_call_id would be
            // rejected by the provider with a cryptic wire-level error;
            // here the caller sees the actual contract violation.
            val callId = msg.toolCallId
                ?: throw IllegalStateException(
                    "EngineMessage(TOOL) requires toolCallId — the provider " +
                        "wire protocol answers a specific call.",
                )
            LLMMessage(
                role = LLMMessage.Role.USER,
                content = "",
                contentParts = listOf(
                    AgentContentPart.ToolResult(
                        id = callId,
                        name = msg.toolName ?: "",
                        content = msg.text,
                    ),
                ),
            )
        }
        // The gateway carries the system prompt as a constructor seam.
        // Mapping SYSTEM content to a USER message would silently poison
        // the request — a future SYSTEM emitter must surface HERE, not as
        // an invisible masquerade at the provider.
        EngineRole.SYSTEM -> throw IllegalStateException(
            "EngineMessage(SYSTEM) is not mapped: the gateway owns the " +
                "system prompt (constructor parameter). Inject context " +
                "through that seam, not through the history.",
        )
    }

    /**
     * Provider chunks → engine events. Progressive surfaces map 1:1
     * (ThinkingDelta→ReasoningDelta, ToolUseStart→ToolUseStarted,
     * ToolInputDelta→ToolInputDelta) so the production reasoning UI
     * survives a loop swap. ReasoningContent (the accumulated blob
     * echoed by DeepSeek-class models), MediaAttachment, and Started
     * still map to NULL — they are request-side/persistence concerns
     * the engine loop does not consume; their handling lives in the
     * persistence seam (M10), never as synthetic stream events.
     */
    private fun isFirstTokenEvent(event: StreamEvent): Boolean = when (event) {
        is StreamEvent.TextDelta,
        is StreamEvent.ReasoningDelta,
        is StreamEvent.ReasoningBlockComplete,
        is StreamEvent.ToolUseStarted,
        is StreamEvent.ToolCall,
        -> true
        else -> false
    }

    internal fun toStreamEvents(chunk: LLMStreamChunk): List<StreamEvent> = when (chunk) {
        is Finished -> listOf(
            StreamEvent.FinishReason(chunk.stopReason),
            StreamEvent.Done,
        )
        else -> listOfNotNull(toStreamEvent(chunk))
    }

    internal fun toStreamEvent(chunk: LLMStreamChunk): StreamEvent? = when (chunk) {
        is Text -> StreamEvent.TextDelta(chunk.text)
        is ThinkingDelta -> StreamEvent.ReasoningDelta(chunk.text)
        is ToolUseStart -> StreamEvent.ToolUseStarted(chunk.id, chunk.name)
        is ToolInputDelta -> StreamEvent.ToolInputDelta(chunk.id, chunk.partial)
        is ToolCallComplete -> StreamEvent.ToolCall(
            EngineToolCall(
                id = chunk.id,
                name = chunk.name,
                argsJson = chunk.args.toString(),
            ),
        )
        is Usage -> StreamEvent.Usage(
            chunk.usage.inputTokens,
            chunk.usage.outputTokens,
            chunk.usage.cacheReadInputTokens ?: 0,
            chunk.usage.cacheCreationInputTokens ?: 0,
            reasoningTokens = chunk.usage.reasoningTokens,
            latestContextTokens = chunk.usage.latestContextTokens,
        )
        is Finished -> null
        is LLMStreamChunk.ReasoningBlockComplete -> StreamEvent.ReasoningBlockComplete(chunk.block)
        is ReasoningContent, is MediaAttachment, is Started -> null
    }



    companion object {
    /**
     * [T-m12-engine-swap] History direction: the production agent history is
     * LLMMessage-shaped; the engine chain consumes EngineMessage. This is
     * the inverse of [toLLMMessage] — ToolUse contentParts become engine
     * toolCalls, ToolResult parts become TOOL messages, reasoning rides the
     * same field the DeepSeek contract expects on the way back out.
     */
    fun fromLLMMessage(msg: LLMMessage): List<EngineMessage> {
        val parts = msg.contentParts ?: return listOf(
            EngineMessage(
                role = when (msg.role) {
                    LLMMessage.Role.USER -> EngineRole.USER
                    LLMMessage.Role.ASSISTANT -> EngineRole.ASSISTANT
                },
                text = msg.content,
                reasoningContent = msg.reasoningContent,
                reasoningBlocks = msg.reasoningBlocks,
            ),
        )
        val out = mutableListOf<EngineMessage>()
        var toolBlockIndex = 0
        val toolCalls = parts.mapNotNull { p ->
            (p as? AgentContentPart.ToolUse)?.let {
                EngineToolCall(
                    id = it.id,
                    name = it.name,
                    argsJson = it.input.toString(),
                    blockIndex = toolBlockIndex++,
                )
            }
        }
        // [T-engine-user-text-annihilation] USER text parts were silently
        // dropped here: a user message with contentParts — which is EVERY
        // message the send path produces (send() builds [Text(trimmed), …]
        // before agentHistory.add) — converted to an EMPTY list. The engine
        // request then carried zero user messages: the model pattern-continued
        // the last assistant/tool turn instead of answering the user (the
        // 07.10 vc100 "agent doesn't see my messages" incident — diet sent
        // 116 messages, engine kept 105, the 11 missing were exactly the
        // user turns). USER text now maps to an EngineMessage(USER) before
        // any tool emissions. ImageData parts stay unconverted: the engine
        // message model is text-only — send() already plants a
        // "[attached image: path]" text placeholder, so the model keeps
        // awareness; full image fidelity remains a legacy-path feature and
        // one of the reasons the swap flag defaults OFF.
        if (msg.role == LLMMessage.Role.USER) {
            val textFromParts = parts.mapNotNull { p ->
                (p as? AgentContentPart.Text)?.text
            }.joinToString("\n").trim()
            // [T-engine-user-text-annihilation] Part-less user messages:
            // contentParts defaults to emptyList (NOT null) — a message
            // built without parts carries its text in msg.content and the
            // null-branch above never fires. Fall back so the text survives
            // in both shapes (caught by the plain-message regression test).
            val userText = textFromParts.ifEmpty { msg.content.trim() }
            if (userText.isNotEmpty()) {
                out += EngineMessage(role = EngineRole.USER, text = userText)
            }
        }
        if (toolCalls.isNotEmpty() || msg.role == LLMMessage.Role.ASSISTANT) {
            out += EngineMessage(
                role = EngineRole.ASSISTANT,
                text = msg.content,
                toolCalls = toolCalls,
                reasoningContent = msg.reasoningContent,
                reasoningBlocks = msg.reasoningBlocks,
            )
        }
        parts.mapNotNull { p ->
            (p as? AgentContentPart.ToolResult)?.let { r ->
                EngineMessage(
                    role = EngineRole.TOOL,
                    toolCallId = r.id,
                    toolName = r.name,
                    text = r.content,
                    // [P1-context-live-diet] Errors survive the in-turn diet.
                    toolFailed = r.isError,
                )
            }
        }.forEach { out += it }
        return out
    }
}


}
