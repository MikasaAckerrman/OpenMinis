package com.openminis.app.data.model

/**
 * [W0-dead-weight] Pruned: the agent-loop `AgentStreamEvent` superset
 * (AgentStreamEvent / AgentBlockStart / AgentStopReason / ToolCallMetadata)
 * had zero references outside this file — the live stream path is
 * LLMStreamChunk + the engine's AgentEvent. Only the two live members
 * remain (AgentMessage, sanitizeToolId).
 */

/**
 * Agent-layer message type — content is a list of typed parts (text / tool_use /
 * tool_result / image) rather than a flat string. Mirrors iOS `AgentMessage`.
 *
 * [isInterrupted] flags a stream that was cancelled mid-flight so the agent
 * loop knows whether to inject placeholder tool_result blocks.
 * [reasoningContent] preserves opaque chain-of-thought for reasoning models
 * (Kimi/DeepSeek/QwQ) that must be echoed back on later turns.
 */
data class AgentMessage(
    val role: Role,
    var parts: List<AgentContentPart>,
    var isInterrupted: Boolean = false,
    var reasoningContent: String? = null,
    var dbMessageId: String? = null,
    /** [P-23] Structured reasoning blocks for exact provider replay. */
    var reasoningBlocks: List<ReasoningBlock> = emptyList(),
) {
    enum class Role(val value: String) {
        USER("user"),
        ASSISTANT("assistant"),
    }
}

/**
 * Normalize a tool-use id to the regex Anthropic accepts (`^[a-zA-Z0-9_-]+$`).
 * OpenAI Responses can emit ids like `call_abc|fc_def` which Anthropic rejects
 * on the follow-up turn, so every provider echoes ids through this filter.
 */
fun sanitizeToolId(id: String): String = buildString(id.length) {
    for (ch in id) {
        append(if (ch.isLetterOrDigit() || ch == '_' || ch == '-') ch else '-')
    }
}
