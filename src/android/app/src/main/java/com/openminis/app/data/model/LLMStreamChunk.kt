package com.openminis.app.data.model

import org.json.JSONObject

sealed class LLMStreamChunk {
    data object Started : LLMStreamChunk()
    data class Text(val text: String) : LLMStreamChunk()
    data class Usage(val usage: LLMUsage) : LLMStreamChunk()
    data class Finished(val stopReason: String?) : LLMStreamChunk()

    /** Thinking/reasoning streaming event */
    data class ThinkingDelta(val text: String) : LLMStreamChunk()

    /** Opaque accumulated reasoning content (DeepSeek/Kimi/QwQ `reasoning_content` field).
     *  Unlike ThinkingDelta (real-time increments), this is the full accumulated blob
     *  echoed back on subsequent turns to preserve the model's chain of thought. */
    data class ReasoningContent(val content: String) : LLMStreamChunk()

    /**
     * [P-23] A complete structured reasoning block (Anthropic signed/redacted
     * thinking, OpenAI Responses opaque reasoning item). The visible thinking
     * text still streams through [ThinkingDelta]; this chunk carries the
     * bytes needed for exact replay on the next turn.
     */
    data class ReasoningBlockComplete(val block: ReasoningBlock) : LLMStreamChunk()

    /** Tool use streaming events */
    data class ToolUseStart(val id: String, val name: String) : LLMStreamChunk()
    /**
     * [T-perf-toolinput-partial] The provider emits ONLY the newly received
     * fragment (not a full accumulated snapshot: re-copying the whole
     * buffer per delta was quadratic — hundreds of MB of short-lived
     * strings per tool-heavy turn, the measured gcFreed=249MB/19s storm).
     * The receiver accumulates locally and materializes full snapshots
     * only on its own UI/preflight cadence.
     */
    data class ToolInputDelta(val id: String, val partial: String) : LLMStreamChunk()
    data class ToolCallComplete(val id: String, val name: String, val args: JSONObject) : LLMStreamChunk()

    /**
     * [T-codex-gpt-image2-oauth-android] A model-generated media attachment
     * (e.g. an image from the Codex image_generation tool). Carried through the
     * stream so non-streaming callers (sendMessage → minis-model-use) can
     * collect it into LLMResponse.mediaAttachments. Image-output models are
     * one-shot, so this typically arrives once near the end of the stream.
     */
    data class MediaAttachment(val attachment: LLMMediaAttachment) : LLMStreamChunk()
}
