package com.openminis.app.data.model

import kotlinx.serialization.Serializable

/** [P-22] Where a usage number came from. */
@Serializable
enum class UsageSource(val wireName: String) {
    /** Parsed from the provider's wire usage block. */
    PROVIDER("provider"),
    /** Restored from a persisted `token_usage` row. */
    PERSISTED("persisted"),
    /** Aggregated from engine per-attempt facts. */
    ENGINE("engine"),
    /** Local estimate, not a provider measurement. */
    ESTIMATED("estimated"),
    UNKNOWN("unknown");

    companion object {
        fun fromWire(raw: String?): UsageSource =
            entries.firstOrNull { it.wireName == raw } ?: UNKNOWN
    }
}

/** [P-22] Which turn stream a usage fact belongs to. */
@Serializable
enum class UsageKind(val wireName: String) {
    MAIN("main"),
    SIDECAR("sidecar"),
    COMPACT("compact");

    companion object {
        fun fromWire(raw: String?): UsageKind =
            entries.firstOrNull { it.wireName == raw } ?: MAIN
    }
}

/**
 * [P-22] Normalized usage contract shared by providers, the engine and the
 * persisted `token_usage` JSON:
 *
 *   - `inputTokens` is FRESH input only (cache read/write excluded);
 *   - `cacheReadInputTokens` / `cacheCreationInputTokens` are optional and
 *     null when the provider did not report them (zero means unreported);
 *   - `latestContextTokens` is the FULL context the provider measured
 *     (fresh input + cache read + cache write); `contextTokens` protects
 *     legacy rows that stored only the fresh input;
 *   - `totalTokens` is the billed input (fresh + cache read + cache write)
 *     plus output, counting each token once.
 */
@Serializable
data class LLMUsage(
    val inputTokens: Int,
    val outputTokens: Int,
    val cacheCreationInputTokens: Int? = null,
    val cacheReadInputTokens: Int? = null,
    /**
     * The total input token count reported by the API for this call.
     * Represents how much of the context window has been consumed.
     * Used by dynamicMaxTokens() to compute remaining space.
     * Mirrors iOS's latestContextTokens.
     */
    val latestContextTokens: Int = 0,
    /** [P-22] Reasoning/thinking output tokens when reported separately. */
    val reasoningTokens: Int? = null,
    /** [P-22] Provenance of these numbers (provider wire by default). */
    val source: UsageSource = UsageSource.PROVIDER,
) {
    /** [P-22] Normalized alias for cache reads (0 when unreported). */
    val cacheRead: Int get() = cacheReadInputTokens?.coerceAtLeast(0) ?: 0
    /** [P-22] Normalized alias for cache writes (0 when unreported). */
    val cacheWrite: Int get() = cacheCreationInputTokens?.coerceAtLeast(0) ?: 0
    /** Fresh input + cache read + cache write; cache is never counted twice. */
    val fullInputTokens: Int get() = inputTokens.coerceAtLeast(0) + cacheRead + cacheWrite
    /** Full context anchor; fixes legacy rows whose latestContextTokens lacked cache. */
    val contextTokens: Int get() = maxOf(latestContextTokens.coerceAtLeast(0), fullInputTokens)
    /** Billed tokens: full input once plus output. */
    val totalTokens: Int get() = fullInputTokens + outputTokens.coerceAtLeast(0)

    fun withSource(value: UsageSource): LLMUsage = copy(source = value)
}
