package com.openminis.app.provider.anthropic

import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMUsage
import com.openminis.app.data.model.ReasoningBlock
import com.openminis.app.data.model.ReasoningProviders
import com.openminis.app.data.model.UsageNormalization
import com.openminis.app.provider.ReasoningReplayPolicy
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * [P-23] Anthropic streaming reasoning accumulator: reassembles
 * `thinking` + `thinking_delta` + `signature_delta` and `redacted_thinking`
 * into structured [ReasoningBlock]s with exact wire bytes.
 */
internal class AnthropicStreamReasoning {
    var blockType: String? = null
        private set
    private val thinkingText = StringBuilder()
    private val thinkingSignature = StringBuilder()
    private var redactedData: String? = null

    /** Returns initial thinking text (if any) to forward as a delta. */
    fun onBlockStart(contentBlock: JSONObject?): String? {
        blockType = contentBlock?.optString("type", "").orEmpty()
        redactedData = null
        return when (blockType) {
            "thinking" -> {
                thinkingText.setLength(0)
                thinkingSignature.setLength(0)
                val initial = contentBlock?.optString("thinking", "").orEmpty()
                if (initial.isNotEmpty()) thinkingText.append(initial)
                contentBlock?.optString("signature", "").orEmpty()
                    .takeIf { it.isNotEmpty() }
                    ?.let { thinkingSignature.append(it) }
                initial.takeIf { it.isNotEmpty() }
            }
            "redacted_thinking" -> {
                redactedData = contentBlock?.optString("data", "").orEmpty()
                null
            }
            else -> null
        }
    }

    fun onThinkingDelta(thinking: String) {
        if (blockType == "thinking") thinkingText.append(thinking)
    }

    fun onSignatureDelta(signature: String) {
        if (blockType == "thinking") thinkingSignature.append(signature)
    }

    fun onBlockStop(modelId: String): ReasoningBlock? {
        val block = when (blockType) {
            "thinking" -> ReasoningBlock.Thinking(
                text = thinkingText.toString(),
                signature = thinkingSignature.toString().ifEmpty { null },
                provider = ReasoningProviders.ANTHROPIC,
                modelId = modelId,
            )
            "redacted_thinking" -> redactedData?.let {
                ReasoningBlock.Redacted(
                    data = it,
                    provider = ReasoningProviders.ANTHROPIC,
                    modelId = modelId,
                )
            }
            else -> null
        }
        thinkingText.setLength(0)
        thinkingSignature.setLength(0)
        redactedData = null
        blockType = null
        return block
    }
}

/** [P-23] Anthropic reasoning replay/parse helpers extracted from the provider file. */
internal object AnthropicReasoningSupport {
    private const val THINKING_REMOVED_TEXT = "[Thinking removed]"

    fun hasFollowingVisibleItem(msg: LLMMessage): Boolean =
        msg.content.isNotBlank() || msg.contentParts.any { part ->
            (part is AgentContentPart.Text && part.text.isNotEmpty()) ||
                part is AgentContentPart.ToolUse
        }

    fun appendReasoningBlocks(
        contentArray: JSONArray,
        msg: LLMMessage,
        modelId: String,
        echoThinking: Boolean,
    ): Int {
        val following = hasFollowingVisibleItem(msg)
        return when {
            msg.reasoningBlocks.isNotEmpty() ->
                if (following) {
                    appendStructuredBlocks(contentArray, msg.reasoningBlocks, modelId, echoThinking)
                } else {
                    0
                }
            echoThinking && (following || msg.reasoningContent != null) -> {
                // [T-android-anthropic-thinking-echo] Legacy compat fallback
                // (issue #70): proxies using interleaved unsigned thinking
                // require the field on every assistant turn. Official
                // Anthropic is gated out by echoThinking.
                contentArray.put(JSONObject().apply {
                    put("type", "thinking")
                    put("thinking", msg.reasoningContent ?: "")
                })
                1
            }
            else -> 0
        }
    }

    private fun appendStructuredBlocks(
        contentArray: JSONArray,
        blocks: List<ReasoningBlock>,
        modelId: String,
        allowUnsigned: Boolean,
    ): Int {
        var appended = 0
        for (block in ReasoningReplayPolicy.blocksForAnthropic(blocks, modelId, allowUnsigned)) {
            when (block) {
                is ReasoningBlock.Thinking -> {
                    contentArray.put(JSONObject().apply {
                        put("type", "thinking")
                        put("thinking", block.text)
                        block.signature?.takeIf { it.isNotEmpty() }?.let { put("signature", it) }
                    })
                    appended++
                }
                is ReasoningBlock.Redacted -> {
                    contentArray.put(JSONObject().apply {
                        put("type", "redacted_thinking")
                        put("data", block.data)
                    })
                    appended++
                }
                is ReasoningBlock.Opaque -> Unit
            }
        }
        return appended
    }

    fun parseReasoningBlocks(content: JSONArray?, modelId: String): List<ReasoningBlock> {
        if (content == null) return emptyList()
        val blocks = mutableListOf<ReasoningBlock>()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            when (block.optString("type", "")) {
                "thinking" -> blocks.add(
                    ReasoningBlock.Thinking(
                        text = block.optString("thinking", ""),
                        signature = block.optString("signature", "").ifEmpty { null },
                        provider = ReasoningProviders.ANTHROPIC,
                        modelId = modelId,
                    ),
                )
                "redacted_thinking" -> blocks.add(
                    ReasoningBlock.Redacted(
                        data = block.optString("data", ""),
                        provider = ReasoningProviders.ANTHROPIC,
                        modelId = modelId,
                    ),
                )
            }
        }
        return blocks
    }

    fun appendThinkingRemovedPlaceholder(contentArray: JSONArray) {
        contentArray.put(JSONObject().apply {
            put("type", "text")
            put("text", THINKING_REMOVED_TEXT)
        })
    }

    fun applyAuthHeader(
        builder: Request.Builder,
        token: String,
        isOAuth: Boolean,
        isCustomEndpoint: Boolean,
    ): Request.Builder =
        if (isOAuth || isCustomEndpoint) {
            builder.header("Authorization", "Bearer $token")
        } else {
            builder.header("x-api-key", token)
        }

    fun parseUsage(json: JSONObject): LLMUsage =
        UsageNormalization.anthropic(
            inputTokens = json.optInt("input_tokens", 0),
            outputTokens = json.optInt("output_tokens", 0),
            cacheCreationTokens = json.optInt("cache_creation_input_tokens", 0),
            cacheReadTokens = json.optInt("cache_read_input_tokens", 0),
        )
}
