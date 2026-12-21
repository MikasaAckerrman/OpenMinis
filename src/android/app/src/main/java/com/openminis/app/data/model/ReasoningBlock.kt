package com.openminis.app.data.model

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONException

object ReasoningProviders {
    const val ANTHROPIC = "anthropic"
    const val OPENAI_RESPONSES = "openai_responses"
    const val OPENAI_CHAT = "openai_chat"
    const val GOOGLE = "google"
}

/**
 * [P-23] Structured reasoning history carried next to the visible assistant
 * output. A plain `reasoningContent` string is not enough:
 *
 *  - Anthropic signs its `thinking` blocks (`signature_delta`) and can emit
 *    opaque `redacted_thinking` blocks; replay must preserve the exact bytes
 *    and must never invent an unsigned block for a signed endpoint;
 *  - OpenAI Responses returns opaque `reasoning` output items (`id`,
 *    `encrypted_content`, ...); stateless replay must echo the exact item
 *    object back as input;
 *  - provider/model-bound blocks are dropped when the target model/provider
 *    changes, and a 400 signature/encrypted-content rejection can be repaired
 *    by stripping the blocks and retrying once.
 *
 * `provider` + `modelId` record where a block came from; compatibility is
 * decided by [com.openminis.app.provider.ReasoningReplayPolicy], not here.
 */
sealed class ReasoningBlock {
    abstract val provider: String
    abstract val modelId: String?

    /** Anthropic-compatible interleaved thinking text (+ optional signature). */
    data class Thinking(
        val text: String,
        val signature: String? = null,
        override val provider: String = ReasoningProviders.ANTHROPIC,
        override val modelId: String? = null,
    ) : ReasoningBlock()

    /** Anthropic `redacted_thinking` block: opaque base64 `data`, bytes kept verbatim. */
    data class Redacted(
        val data: String,
        override val provider: String = ReasoningProviders.ANTHROPIC,
        override val modelId: String? = null,
    ) : ReasoningBlock()

    /**
     * Opaque provider item (OpenAI Responses `type:"reasoning"`). `rawJson` is
     * the exact item object received on the wire — including `id`, `summary`
     * and `encrypted_content` — and is replayed without rewriting its fields.
     */
    data class Opaque(
        val rawJson: String,
        override val provider: String = ReasoningProviders.OPENAI_RESPONSES,
        override val modelId: String? = null,
    ) : ReasoningBlock() {
        fun rawObject(): JSONObject? =
            try {
                JSONObject(rawJson)
            } catch (_: JSONException) {
                null
            }

        fun itemId(): String? =
            rawObject()?.optString("id", "")?.takeIf { it.isNotEmpty() }

        fun encryptedContent(): String? =
            rawObject()?.optString("encrypted_content", "")?.takeIf { it.isNotEmpty() }
    }
}

/**
 * [P-23] JSON codec for [ReasoningBlock] lists. Used by persistence (P-24) and
 * round-trip tests; the opaque item payload stays as its original JSON string
 * so signatures / encrypted content / redacted data are never re-derived.
 */
object ReasoningBlockCodec {
    fun toJson(block: ReasoningBlock): JSONObject = when (block) {
        is ReasoningBlock.Thinking -> JSONObject().apply {
            put("kind", "thinking")
            put("text", block.text)
            block.signature?.let { put("signature", it) }
            put("provider", block.provider)
            block.modelId?.let { put("modelId", it) }
        }
        is ReasoningBlock.Redacted -> JSONObject().apply {
            put("kind", "redacted")
            put("data", block.data)
            put("provider", block.provider)
            block.modelId?.let { put("modelId", it) }
        }
        is ReasoningBlock.Opaque -> JSONObject().apply {
            put("kind", "opaque")
            put("rawJson", block.rawJson)
            put("provider", block.provider)
            block.modelId?.let { put("modelId", it) }
        }
    }

    fun fromJson(json: JSONObject): ReasoningBlock? {
        val provider = json.optString("provider", "")
        val modelId = json.optString("modelId", "").takeIf { it.isNotEmpty() }
        return when (json.optString("kind", "")) {
            "thinking" -> ReasoningBlock.Thinking(
                text = json.optString("text", ""),
                signature = json.optString("signature", "").takeIf { it.isNotEmpty() },
                provider = provider.ifEmpty { ReasoningProviders.ANTHROPIC },
                modelId = modelId,
            )
            "redacted" -> ReasoningBlock.Redacted(
                data = json.optString("data", ""),
                provider = provider.ifEmpty { ReasoningProviders.ANTHROPIC },
                modelId = modelId,
            )
            "opaque" -> {
                val raw = json.optString("rawJson", "")
                if (raw.isEmpty()) null else ReasoningBlock.Opaque(
                    rawJson = raw,
                    provider = provider.ifEmpty { ReasoningProviders.OPENAI_RESPONSES },
                    modelId = modelId,
                )
            }
            else -> null
        }
    }

    fun encode(blocks: List<ReasoningBlock>): String {
        val array = JSONArray()
        for (block in blocks) array.put(toJson(block))
        return array.toString()
    }

    fun decode(raw: String?): List<ReasoningBlock> {
        val array = if (raw.isNullOrBlank()) {
            null
        } else {
            try {
                JSONArray(raw)
            } catch (_: JSONException) {
                null
            }
        }
        if (array == null) return emptyList()
        val out = ArrayList<ReasoningBlock>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            fromJson(obj)?.let { out.add(it) }
        }
        return out
    }
}
