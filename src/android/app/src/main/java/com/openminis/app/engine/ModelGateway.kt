package com.openminis.app.engine

import com.openminis.app.data.ContextBreakdown
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMFailureCode
import com.openminis.app.data.model.ReasoningBlock
import kotlinx.coroutines.flow.Flow

/**
 * [T-model-gateway] The engine's view of an LLM provider.
 *
 * The app's provider layer (OpenAI/Anthropic/Gemini/...) adapts into this
 * surface; the engine never sees OkHttp, SSE framing, or provider-specific
 * JSON. Engine-side message types are deliberately minimal — the adapter
 * maps between them and the app's LLMMessage graph.
 */

enum class EngineRole { SYSTEM, USER, ASSISTANT, TOOL }

data class EngineToolCall(
    val id: String,
    val name: String,
    val argsJson: String,
    /**
     * [P-27] Position of this call in the assistant round's block order.
     * Assigned by the engine loop, persisted in the turn journal and restored
     * on cold resume so live and recovered ordering are identical. The
     * provider wire mapping ignores it.
     */
    val blockIndex: Int = 0,
)

data class EngineMessage(
    val role: EngineRole,
    val text: String = "",
    val toolCalls: List<EngineToolCall> = emptyList(),
    /** For role == TOOL: the call this message answers. */
    val toolCallId: String? = null,
    /**
     * For role == TOOL: the called tool's name. The provider wire protocol
     * (Anthropic tool_result blocks) requires it alongside the id; the
     * gateway adapter reads it when mapping to AgentContentPart.ToolResult.
     */
    val toolName: String? = null,
    /**
     * [P1-context-live-diet] For role == TOOL: the tool reported failure
     * ([EngineAgentLoop.ToolOutcome.success] == false, or a persisted
     * ToolResult.isError at the history boundary). The in-turn diet never
     * clears an error body — it is exactly the context a later round needs
     * to avoid repeating a failed approach. Diet metadata only: the
     * provider wire mapping keeps its historical isError=false, this slice
     * changes no protocol flag.
     */
    val toolFailed: Boolean = false,
    /**
     * [T-m10-reasoning-echo] For role == ASSISTANT: the round's
     * reasoning/thinking content, captured from ReasoningDelta stream
     * events. DeepSeek-class models REJECT history where any assistant
     * turn lacks reasoning_content once thinking is enabled — the loop
     * fills this so a production swap keeps the DeepSeek contract alive
     * (the same invariant ReasoningElider trims on the request side).
     */
    val reasoningContent: String? = null,
    /**
     * [P-23] Structured reasoning blocks (signed/redacted/opaque) captured for
     * exact replay when the next round targets a compatible provider/model.
     */
    val reasoningBlocks: List<ReasoningBlock> = emptyList(),
)

/** Provider stream events, provider-agnostic. */
sealed interface StreamEvent {
    data class TextDelta(val text: String) : StreamEvent
    /** Progressive reasoning/thinking display (reasoning models). */
    data class ReasoningDelta(val text: String) : StreamEvent

    /**
     * [P-23] A completed structured reasoning block (Anthropic signed/redacted
     * thinking, OpenAI Responses opaque reasoning item) to be carried in the
     * assistant history message.
     */
    data class ReasoningBlockComplete(val block: ReasoningBlock) : StreamEvent
    /** A tool call's argument JSON is streaming in fragment-by-fragment. */
    data class ToolInputDelta(val callId: String, val fragment: String) : StreamEvent
    /** A tool call has been announced (id+name known, args not yet complete). */
    data class ToolUseStarted(val callId: String, val toolName: String) : StreamEvent
    data class ToolCall(val call: EngineToolCall) : StreamEvent

    /**
     * [T-wire-stats] The cache split rides along so the round's log line can
     * say how much of the input was a cache read: the providers parse it
     * (`cached_tokens`, `cache_read_input_tokens`) and the adapter maps it
     * through. 0 when the provider reports none.
     */
    data class Usage(
        val inputTokens: Int,
        val outputTokens: Int,
        val cacheReadTokens: Int = 0,
        val cacheWriteTokens: Int = 0,
        /** [P-22] Reasoning/thinking tokens when the provider reports them. */
        val reasoningTokens: Int? = null,
        /** [P-22] Full provider context count (fresh + cache read/write). */
        val latestContextTokens: Int = 0,
    ) : StreamEvent

    /**
     * [P-28] The provider's normalized finish reason (`stop`, `length`,
     * `max_tokens`, `tool_calls`, ...), emitted before [Done] when known.
     * The loop uses it for [com.openminis.app.provider.OutputLimitPolicy]
     * continuation; legacy fakes that only emit [Done] keep reason=null.
     */
    data class FinishReason(val reason: String?) : StreamEvent

    /**
     * [B42-network-retry] The stream died. [transient] is the gateway's
     * cause classification ([NetworkRetryPolicy.isTransientCause]) — the
     * engine loop auto-retries the round only for the transport class and
     * only before any tool was dispatched, so the verdict must ride the
     * event: by the time the loop sees it, the original throwable is gone.
     * [P-28] adds the closed [code] and the server's Retry-After hint.
     */
    data class Failure(
        val message: String,
        val recoverable: Boolean,
        val transient: Boolean = false,
        val code: LLMFailureCode = LLMFailureCode.UNKNOWN,
        val retryAfterMs: Long? = null,
    ) : StreamEvent
    object Done : StreamEvent
}

interface ModelGateway {
    val modelId: String

    /**
     * [P-48] Endpoint/host label for the network journal. Production
     * [ProviderModelGateway] reports the provider's throttle key (its
     * request host); headless/fake gateways leave it null.
     */
    val diagnosticHost: String? get() = null

    /** [P-48] Model-id label for diagnostics; production reports the real model id. */
    val diagnosticModelId: String get() = modelId

    /**
     * [Pressure] The target model's context window in tokens; 0 = unknown
     * (headless callers and fake gateways). The loop only reads it for the
     * `[Pressure]` log line — nothing gates on it.
     */
    val contextWindowTokens: Int get() = 0

    /**
     * [P2-context-budget] The model's declared output ceiling, or 0 when the
     * model does not declare one. The loop's `[Context]` line passes it to
     * [com.openminis.app.data.ContextWindowBudget] (0 = use the default
     * reserve). Headless callers keep 0.
     */
    val contextMaxOutputTokens: Int get() = 0

    /**
     * [P2-context-budget] Tokens of everything that rides the request but is
     * NOT in the engine history: the system prompt and the tool schemas.
     * Turn-scoped image parts are bytes, not text, and are accounted
     * separately. Default 0 (headless/fake gateways); the production adapter
     * measures the real prompt and schema, so `[Context] est` is the whole
     * request rather than history alone.
     */
    fun contextOverheadTokens(tools: List<AgentToolDefinition>): Int = 0

    /**
     * [P-14] Category breakdown of the whole request estimate: system prompt
     * (split into system/memory/skills/MCP/runtime), tool schemas, outbound
     * history and turn attachments. The production gateway attributes the
     * real system prompt and schema; headless/fake gateways report history
     * only, matching their zero [contextOverheadTokens]. UI and P-22 consume
     * this contract instead of re-deriving categories.
     */
    fun contextBreakdown(
        tools: List<AgentToolDefinition>,
        historyChars: Int = 0,
    ): ContextBreakdown = ContextBreakdown.of(
        systemPrompt = null,
        toolsChars = 0,
        historyChars = historyChars,
    )

    /**
     * [W2-39] Called right before the loop retries a transient failure.
     *
     * The production gateway evicts the shared connection pool when the
     * failure text says the SOCKET itself is suspect (stale TTFB hang,
     * RST_STREAM, GOAWAY). Retrying without that hands the next attempt the
     * same dead pooled tunnel, which hangs again — the exact failure the
     * providers' TTFB watchdog reports as "no response from server".
     * Default: no-op (headless callers and fake gateways own no pool).
     */
    fun onTransientRetry(errorMessage: String) {}

    /**
     * Stream one completion. The flow is cold: collection starts the
     * request, cancellation aborts it. Emits TextDelta/ToolCall deltas and
     * terminates with exactly one of Done / Failure.
     */
    fun stream(
        messages: List<EngineMessage>,
        tools: List<AgentToolDefinition>,
        maxTokens: Int,
    ): Flow<StreamEvent>
}
