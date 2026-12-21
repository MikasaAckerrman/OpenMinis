package com.openminis.app.data.model

import org.json.JSONException
import org.json.JSONObject

/**
 * [P-22 / ZC-PP-012] Provider usage normalization. All three dialects land on
 * one contract:
 *
 *   inputTokens   = fresh input only (cache excluded)
 *   cacheRead     = cache hits, null when unreported
 *   cacheWrite    = cache writes, null when unreported
 *   latestContext = full measured input (fresh + cache read + cache write)
 *   reasoning     = separate thinking tokens when reported
 *   totalTokens   = billed input once + output
 */
object UsageNormalization {
    fun openAi(
        promptTokens: Int,
        completionTokens: Int,
        cachedTokens: Int = 0,
        reasoningTokens: Int = 0,
    ): LLMUsage {
        val prompt = promptTokens.coerceAtLeast(0)
        val cached = cachedTokens.coerceIn(0, prompt)
        return LLMUsage(
            inputTokens = prompt - cached,
            outputTokens = completionTokens.coerceAtLeast(0),
            cacheReadInputTokens = cached.takeIf { it > 0 },
            latestContextTokens = prompt,
            reasoningTokens = reasoningTokens.takeIf { it > 0 },
            source = UsageSource.PROVIDER,
        )
    }

    fun anthropic(
        inputTokens: Int,
        outputTokens: Int,
        cacheCreationTokens: Int = 0,
        cacheReadTokens: Int = 0,
    ): LLMUsage {
        val fresh = inputTokens.coerceAtLeast(0)
        val write = cacheCreationTokens.coerceAtLeast(0)
        val read = cacheReadTokens.coerceAtLeast(0)
        return LLMUsage(
            inputTokens = fresh,
            outputTokens = outputTokens.coerceAtLeast(0),
            cacheCreationInputTokens = write.takeIf { it > 0 },
            cacheReadInputTokens = read.takeIf { it > 0 },
            latestContextTokens = fresh + write + read,
            source = UsageSource.PROVIDER,
        )
    }

    fun gemini(
        promptTokens: Int,
        candidatesTokens: Int,
        cachedContentTokens: Int = 0,
        thoughtsTokens: Int = 0,
    ): LLMUsage {
        val prompt = promptTokens.coerceAtLeast(0)
        val cached = cachedContentTokens.coerceIn(0, prompt)
        return LLMUsage(
            inputTokens = prompt - cached,
            outputTokens = candidatesTokens.coerceAtLeast(0),
            cacheReadInputTokens = cached.takeIf { it > 0 },
            latestContextTokens = prompt,
            reasoningTokens = thoughtsTokens.takeIf { it > 0 },
            source = UsageSource.PROVIDER,
        )
    }
}

/** [P-22 / ZC-PP-013] Persisted usage JSON row with its turn-stream kind. */
data class PersistedUsage(val usage: LLMUsage, val kind: UsageKind) {
    val totalTokens: Int get() = usage.totalTokens
    val contextTokens: Int get() = usage.contextTokens
}

/**
 * [P-22] Single codec for the `messages.token_usage` JSON shape. Encoding
 * keeps the original camelCase keys (UI/settings/debug readers stay
 * compatible) and adds optional reasoning/source/kind keys. Decoding accepts
 * both canonical and legacy snake_case/DeepSeek keys.
 */
object UsageJsonCodec {
    fun encode(usage: LLMUsage, kind: UsageKind = UsageKind.MAIN): String =
        JSONObject().apply {
            put("inputTokens", usage.inputTokens.coerceAtLeast(0))
            put("outputTokens", usage.outputTokens.coerceAtLeast(0))
            put("cacheCreationTokens", usage.cacheWrite)
            put("cacheReadTokens", usage.cacheRead)
            put("latestContextTokens", usage.contextTokens)
            usage.reasoningTokens?.takeIf { it > 0 }?.let { put("reasoningTokens", it) }
            put("source", usage.source.wireName)
            put("kind", kind.wireName)
        }.toString()

    @Suppress("SwallowedException")
    fun decode(raw: String?): PersistedUsage? {
        val json = raw?.takeIf { it.isNotBlank() }
            ?.let { text ->
                try {
                    JSONObject(text)
                } catch (e: JSONException) {
                    null
                }
            }
            ?: return null
        val fresh = firstInt(json, "inputTokens", "input_tokens").coerceAtLeast(0)
        val output = firstInt(json, "outputTokens", "output_tokens").coerceAtLeast(0)
        val cacheWrite = (firstNullableInt(
            json,
            "cacheCreationTokens",
            "cache_creation_tokens",
            "cacheCreationInputTokens",
            "cache_creation_input_tokens",
        ) ?: 0).coerceAtLeast(0)
        val cacheRead = (firstNullableInt(
            json,
            "cacheReadTokens",
            "cache_read_tokens",
            "cacheReadInputTokens",
            "cache_read_input_tokens",
            "prompt_cache_hit_tokens",
        ) ?: 0).coerceAtLeast(0)
        val latest = (firstNullableInt(json, "latestContextTokens", "latest_context_tokens") ?: 0)
            .coerceAtLeast(0)
        val reasoning = firstNullableInt(json, "reasoningTokens", "reasoning_tokens")
            ?.takeIf { it > 0 }
        val source = UsageSource.fromWire(json.optString("source", "")).let {
            if (it == UsageSource.UNKNOWN) UsageSource.PERSISTED else it
        }
        val kind = UsageKind.fromWire(json.optString("kind", "").ifEmpty { null })
        val usage = LLMUsage(
            inputTokens = fresh,
            outputTokens = output,
            cacheCreationInputTokens = cacheWrite.takeIf { it > 0 },
            cacheReadInputTokens = cacheRead.takeIf { it > 0 },
            latestContextTokens = latest,
            reasoningTokens = reasoning,
            source = source,
        )
        return PersistedUsage(usage, kind)
    }

    private fun firstInt(json: JSONObject, vararg keys: String): Int =
        firstNullableInt(json, *keys) ?: 0

    private fun firstNullableInt(json: JSONObject, vararg keys: String): Int? {
        for (key in keys) {
            if (json.has(key) && !json.isNull(key)) {
                return json.optInt(key, 0)
            }
        }
        return null
    }
}
