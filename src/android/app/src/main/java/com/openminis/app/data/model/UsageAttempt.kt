package com.openminis.app.data.model

/** [P-22] Outcome of one provider attempt (retry history is append-only). */
enum class UsageOutcome(val wireName: String) {
    SUCCESS("success"),
    RETRY("retry"),
    ERROR("error");

    companion object {
        fun fromWire(raw: String?): UsageOutcome =
            entries.firstOrNull { it.wireName == raw } ?: ERROR
    }
}

/** [P-22] Static context of one attempt; the model snapshot is frozen at start. */
data class UsageAttemptContext(
    val sessionId: String,
    val modelId: String,
    val turnId: String? = null,
    val messageId: String? = null,
    val providerInstanceId: String? = null,
    val kind: UsageKind = UsageKind.MAIN,
)

/** [P-22] Error/retry fields carried by a failed or retried attempt. */
data class UsageFailure(
    val outcome: UsageOutcome = UsageOutcome.RETRY,
    val retryReason: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
)

/** [P-22 / ZC-PP-013] One attempt row — retries append instead of overwriting. */
data class UsageAttempt(
    val id: String,
    val sessionId: String,
    val modelId: String,
    val turnId: String? = null,
    val messageId: String? = null,
    val providerInstanceId: String? = null,
    val kind: UsageKind = UsageKind.MAIN,
    val attempt: Int = 1,
    val outcome: UsageOutcome = UsageOutcome.SUCCESS,
    val usage: LLMUsage? = null,
    val ttftMs: Long? = null,
    val durationMs: Long? = null,
    val retryReason: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val rawFlags: List<String> = emptyList(),
    val createdAt: Long,
) {
    val failed: Boolean get() = outcome != UsageOutcome.SUCCESS
    val inputTokens: Int get() = usage?.inputTokens ?: 0
    val outputTokens: Int get() = usage?.outputTokens ?: 0
    val cacheReadTokens: Int get() = usage?.cacheRead ?: 0
    val cacheWriteTokens: Int get() = usage?.cacheWrite ?: 0
    val reasoningTokens: Int get() = usage?.reasoningTokens ?: 0
    val latestContextTokens: Int get() = usage?.contextTokens ?: 0
}

/** [P-22] Grouped input for [UsageAttemptFactory.create]. */
data class UsageAttemptSpec(
    val context: UsageAttemptContext,
    val attempt: Int,
    val outcome: UsageOutcome = UsageOutcome.SUCCESS,
    val usage: LLMUsage? = null,
    val failure: UsageFailure? = null,
    val ttftMs: Long? = null,
    val durationMs: Long? = null,
    val createdAt: Long,
    val extraFlags: List<String> = emptyList(),
)

/** [P-22] Builds immutable per-attempt facts with deterministic raw flags. */
object UsageAttemptFactory {
    const val FLAG_USAGE_REPORTED = "usage-reported"
    const val FLAG_USAGE_MISSING = "usage-missing"
    const val FLAG_FAILED_USAGE = "usage=failed"
    const val FLAG_CACHE_READ = "cache-read"
    const val FLAG_CACHE_WRITE = "cache-write"
    const val FLAG_REASONING = "reasoning"
    const val FLAG_RETRY = "retry"
    const val FLAG_ERROR = "error"

    fun create(spec: UsageAttemptSpec): UsageAttempt {
        val usage = spec.usage
        val flags = linkedSetOf<String>()
        if (usage != null && (usage.inputTokens > 0 || usage.outputTokens > 0)) {
            flags += FLAG_USAGE_REPORTED
        } else {
            flags += FLAG_USAGE_MISSING
        }
        if (usage != null && usage.cacheRead > 0) flags += FLAG_CACHE_READ
        if (usage != null && usage.cacheWrite > 0) flags += FLAG_CACHE_WRITE
        if (usage != null && (usage.reasoningTokens ?: 0) > 0) flags += FLAG_REASONING
        when (spec.outcome) {
            UsageOutcome.SUCCESS -> Unit
            UsageOutcome.RETRY -> {
                flags += FLAG_RETRY
                flags += FLAG_FAILED_USAGE
            }
            UsageOutcome.ERROR -> {
                flags += FLAG_ERROR
                flags += FLAG_FAILED_USAGE
            }
        }
        flags += spec.extraFlags.filter { it.isNotBlank() }
        val failure = spec.failure
        return UsageAttempt(
            id = java.util.UUID.randomUUID().toString(),
            sessionId = spec.context.sessionId,
            modelId = spec.context.modelId,
            turnId = spec.context.turnId,
            messageId = spec.context.messageId,
            providerInstanceId = spec.context.providerInstanceId,
            kind = spec.context.kind,
            attempt = spec.attempt,
            outcome = spec.outcome,
            usage = usage,
            ttftMs = spec.ttftMs?.coerceAtLeast(0),
            durationMs = spec.durationMs?.coerceAtLeast(0),
            retryReason = failure?.retryReason,
            errorCode = failure?.errorCode,
            errorMessage = failure?.errorMessage,
            rawFlags = flags.toList(),
            createdAt = spec.createdAt,
        )
    }
}
