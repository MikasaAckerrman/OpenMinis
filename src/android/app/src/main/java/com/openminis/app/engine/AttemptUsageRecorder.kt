package com.openminis.app.engine

import com.openminis.app.data.model.UsageAttemptFactory
import com.openminis.app.data.model.UsageOutcome

/**
 * [P-22 / ZC-PP-013] Accumulates one provider attempt into a single
 * [AttemptUsage] fact: providers may emit several usage chunks per
 * stream (Anthropic message_start + message_delta), a retry starts a fresh
 * attempt, and failed attempts still emit a fact with their flags.
 */
internal class AttemptUsageRecorder(
    private val clockMs: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {
    private var startMs = 0L
    private var firstTokenMs: Long? = null
    private var inputTokens = 0
    private var outputTokens = 0
    private var cacheReadTokens = 0
    private var cacheWriteTokens = 0
    private var reasoningTokens: Int? = null
    private var latestContextTokens = 0
    private var sawUsage = false

    fun start() {
        startMs = clockMs()
        firstTokenMs = null
        inputTokens = 0
        outputTokens = 0
        cacheReadTokens = 0
        cacheWriteTokens = 0
        reasoningTokens = null
        latestContextTokens = 0
        sawUsage = false
    }

    fun markFirstToken() {
        if (firstTokenMs == null) firstTokenMs = clockMs()
    }

    fun recordUsage(event: StreamEvent.Usage) {
        sawUsage = true
        if (event.inputTokens > 0) inputTokens = event.inputTokens
        if (event.outputTokens > 0) outputTokens = event.outputTokens
        if (event.cacheReadTokens > 0) cacheReadTokens = event.cacheReadTokens
        if (event.cacheWriteTokens > 0) cacheWriteTokens = event.cacheWriteTokens
        event.reasoningTokens?.takeIf { it > 0 }?.let { reasoningTokens = it }
        if (event.latestContextTokens > 0) latestContextTokens = event.latestContextTokens
    }

    fun finish(
        outcome: UsageOutcome,
        attempt: Int,
        createdAt: Long,
        failure: AttemptFailure? = null,
        failedUsage: Boolean = false,
    ): AttemptUsage {
        val endedMs = clockMs()
        val ttft = firstTokenMs?.let { (it - startMs).coerceAtLeast(0) }
        val duration = (endedMs - startMs).coerceAtLeast(0)
        val flags = linkedSetOf<String>()
        if (sawUsage && (inputTokens > 0 || outputTokens > 0)) {
            flags += UsageAttemptFactory.FLAG_USAGE_REPORTED
        } else {
            flags += UsageAttemptFactory.FLAG_USAGE_MISSING
        }
        if (cacheReadTokens > 0) flags += UsageAttemptFactory.FLAG_CACHE_READ
        if (cacheWriteTokens > 0) flags += UsageAttemptFactory.FLAG_CACHE_WRITE
        if ((reasoningTokens ?: 0) > 0) flags += UsageAttemptFactory.FLAG_REASONING
        val failedSlot = failedUsage || outcome != UsageOutcome.SUCCESS
        when (outcome) {
            UsageOutcome.SUCCESS -> Unit
            UsageOutcome.RETRY -> flags += UsageAttemptFactory.FLAG_RETRY
            UsageOutcome.ERROR -> flags += UsageAttemptFactory.FLAG_ERROR
        }
        if (failedSlot) flags += UsageAttemptFactory.FLAG_FAILED_USAGE
        return AttemptUsage(
            attempt = attempt,
            outcome = outcome,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            cacheReadTokens = cacheReadTokens,
            cacheWriteTokens = cacheWriteTokens,
            reasoningTokens = reasoningTokens,
            latestContextTokens = latestContextTokens,
            ttftMs = ttft,
            durationMs = duration,
            retryReason = failure?.retryReason,
            errorCode = failure?.errorCode,
            errorMessage = failure?.errorMessage,
            failedUsage = failedSlot,
            rawFlags = flags.toList(),
            createdAt = createdAt,
        )
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

/** [P-22] Error/retry text of a failed attempt. */
data class AttemptFailure(
    val retryReason: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
)
