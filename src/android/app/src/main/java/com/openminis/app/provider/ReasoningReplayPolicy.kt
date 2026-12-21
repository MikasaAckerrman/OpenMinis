package com.openminis.app.provider

import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.ReasoningBlock
import com.openminis.app.data.model.ReasoningProviders
import java.security.MessageDigest
import java.util.Collections
import java.util.WeakHashMap

/**
 * [P-23] Cross-model reasoning replay rules and request-local 400 repair.
 *
 * Replaying provider-bound reasoning into another model/provider is a common
 * 400 source (Anthropic validates `thinking.signature`; OpenAI Responses
 * verifies `encrypted_content`). The rules here are deliberately conservative:
 * only same-provider, same-model blocks with the required opaque material are
 * replayed; everything else is stripped before the request is built.
 */
object ReasoningReplayPolicy {

    private val REPAIR_HINTS = listOf(
        "signature",
        "thinking block",
        "thinking.signature",
        "redacted_thinking",
        "encrypted_content",
        "invalid_encrypted_content",
        "encrypted content",
        "reasoning_content",
        "reasoning item",
        "reasoning_item",
    )

    /**
     * Blocks safe to emit to Anthropic for [targetModelId].
     * `allowUnsigned` is true only for custom interleaved-thinking compatible
     * proxies; signed/redacted blocks from the same model stay byte-identical.
     */
    fun blocksForAnthropic(
        blocks: List<ReasoningBlock>,
        targetModelId: String,
        allowUnsigned: Boolean,
    ): List<ReasoningBlock> = blocks.mapNotNull { block ->
        when (block) {
            is ReasoningBlock.Thinking -> when {
                block.provider != ReasoningProviders.ANTHROPIC -> null
                block.modelId != null && block.modelId != targetModelId -> null
                block.signature.isNullOrEmpty() && !allowUnsigned -> null
                else -> block
            }
            is ReasoningBlock.Redacted -> when {
                block.provider != ReasoningProviders.ANTHROPIC -> null
                block.modelId != null && block.modelId != targetModelId -> null
                else -> block
            }
            is ReasoningBlock.Opaque -> null
        }
    }

    /**
     * Opaque Responses items safe to echo for stateless Responses replay
     * (`store=false`): same provider/model, item id present, encrypted content
     * non-empty. Items without the opaque bytes cannot be verified upstream
     * and are dropped instead of provoking a 400.
     */
    fun blocksForOpenAIResponses(
        blocks: List<ReasoningBlock>,
        targetModelId: String,
    ): List<ReasoningBlock.Opaque> = blocks.filterIsInstance<ReasoningBlock.Opaque>().mapNotNull { block ->
        when {
            block.provider != ReasoningProviders.OPENAI_RESPONSES -> null
            block.modelId != null && block.modelId != targetModelId -> null
            block.itemId().isNullOrEmpty() -> null
            block.encryptedContent().isNullOrEmpty() -> null
            else -> block
        }
    }

    fun hasReasoning(messages: List<LLMMessage>): Boolean =
        messages.any { it.reasoningBlocks.isNotEmpty() || !it.reasoningContent.isNullOrEmpty() }

    /** True when a provider 400/error detail points at reasoning/signature replay. */
    fun isRepairableReasoningError(error: Throwable): Boolean {
        val detail = (error as? LLMError.ProviderError)?.detail ?: return false
        val lower = detail.lowercase()
        return REPAIR_HINTS.any { lower.contains(it) }
    }

    /**
     * Remove every reasoning field from the outbound copy. Used by the
     * one-shot repair retry; the caller's history is not mutated.
     */
    fun stripReasoning(messages: List<LLMMessage>): List<LLMMessage> = messages.map { msg ->
        if (msg.reasoningBlocks.isEmpty() && msg.reasoningContent == null) {
            msg
        } else {
            msg.copy(reasoningBlocks = emptyList(), reasoningContent = null)
        }
    }

    fun fingerprints(messages: List<LLMMessage>): Set<String> =
        messages.flatMap { msg -> msg.reasoningBlocks.map(::fingerprint) }.toSet()

    fun fingerprint(block: ReasoningBlock): String {
        val material = when (block) {
            is ReasoningBlock.Thinking -> "thinking|${block.provider}|${block.modelId ?: ""}|" +
                "${block.signature ?: ""}|${block.text}"
            is ReasoningBlock.Redacted -> "redacted|${block.provider}|${block.modelId ?: ""}|${block.data}"
            is ReasoningBlock.Opaque -> "opaque|${block.provider}|${block.modelId ?: ""}|${block.rawJson}"
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

/**
 * [P-23] In-memory `signedReasoningReset` per provider binding. After a
 * successful 400 repair retry the provider stays in "reasoning stripped" mode,
 * so later turns that reuse the same provider object do not re-send rejected
 * reasoning blocks or legacy reasoningContent. P-24 persists the marker across
 * cold restarts / new provider instances.
 */
object ReasoningRepairRegistry {
    private val resets: MutableMap<LLMProvider, Boolean> =
        Collections.synchronizedMap(WeakHashMap())

    fun isReset(provider: LLMProvider): Boolean = synchronized(resets) { resets[provider] == true }

    fun filter(provider: LLMProvider, messages: List<LLMMessage>): List<LLMMessage> =
        if (isReset(provider)) ReasoningReplayPolicy.stripReasoning(messages) else messages

    fun markReset(provider: LLMProvider, messages: List<LLMMessage>) {
        if (!ReasoningReplayPolicy.hasReasoning(messages)) return
        synchronized(resets) { resets[provider] = true }
    }

    fun clear(provider: LLMProvider) {
        synchronized(resets) { resets.remove(provider) }
    }
}
