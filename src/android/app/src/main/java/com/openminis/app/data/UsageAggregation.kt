package com.openminis.app.data

import com.openminis.app.data.model.PersistedUsage
import com.openminis.app.data.model.UsageAttempt
import com.openminis.app.data.model.UsageJsonCodec
import com.openminis.app.data.model.UsageKind
import com.openminis.app.data.model.UsageOutcome

/** [P-22] Normalized usage totals; tokens are counted once (cache is separate). */
data class UsageTotals(
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val cacheReadTokens: Long = 0L,
    val cacheWriteTokens: Long = 0L,
    val reasoningTokens: Long = 0L,
    val requestCount: Int = 0,
    val failedCount: Int = 0,
) {
    val fullInputTokens: Long get() = inputTokens + cacheReadTokens + cacheWriteTokens
    val totalTokens: Long get() = fullInputTokens + outputTokens
    operator fun plus(other: UsageTotals): UsageTotals = UsageTotals(
        inputTokens = inputTokens + other.inputTokens,
        outputTokens = outputTokens + other.outputTokens,
        cacheReadTokens = cacheReadTokens + other.cacheReadTokens,
        cacheWriteTokens = cacheWriteTokens + other.cacheWriteTokens,
        reasoningTokens = reasoningTokens + other.reasoningTokens,
        requestCount = requestCount + other.requestCount,
        failedCount = failedCount + other.failedCount,
    )
}

/**
 * [P-22 / ZC-CTX-010] Session aggregate split by turn-stream kind. The context
 * anchor and cache-hit aggregate come from MAIN rows only — sidecar/compact
 * calls never move the main context meter.
 */
data class SessionUsageSummary(
    val main: UsageTotals = UsageTotals(),
    val sidecar: UsageTotals = UsageTotals(),
    val compact: UsageTotals = UsageTotals(),
    val latestMainContextTokens: Int = 0,
    val latestMainCacheReadTokens: Int = 0,
    val latestMainCacheWriteTokens: Int = 0,
) {
    val all: UsageTotals get() = main + sidecar + compact
}

object UsageAggregation {
    fun parseRows(rows: List<String>): List<PersistedUsage> =
        rows.mapNotNull { UsageJsonCodec.decode(it) }

    fun summarize(rows: List<String>): SessionUsageSummary {
        var main = UsageTotals()
        var sidecar = UsageTotals()
        var compact = UsageTotals()
        var latestContext = 0
        var latestRead = 0
        var latestWrite = 0
        for (row in parseRows(rows)) {
            val usage = row.usage
            val totals = UsageTotals(
                inputTokens = usage.inputTokens.toLong(),
                outputTokens = usage.outputTokens.toLong(),
                cacheReadTokens = usage.cacheRead.toLong(),
                cacheWriteTokens = usage.cacheWrite.toLong(),
                reasoningTokens = (usage.reasoningTokens ?: 0).toLong(),
                requestCount = 1,
            )
            when (row.kind) {
                UsageKind.MAIN -> {
                    main += totals
                    val ctx = usage.contextTokens
                    if (ctx > 0) {
                        latestContext = ctx
                        latestRead = usage.cacheRead
                        latestWrite = usage.cacheWrite
                    }
                }
                UsageKind.SIDECAR -> sidecar += totals
                UsageKind.COMPACT -> compact += totals
            }
        }
        return SessionUsageSummary(
            main = main,
            sidecar = sidecar,
            compact = compact,
            latestMainContextTokens = latestContext,
            latestMainCacheReadTokens = latestRead,
            latestMainCacheWriteTokens = latestWrite,
        )
    }
}

/** [P-22] Aggregate per-attempt facts; MAIN drives context/cache, sidecar is separate. */
fun summarizeAttempts(attempts: List<UsageAttempt>): SessionUsageSummary {
    var main = UsageTotals()
    var sidecar = UsageTotals()
    var compact = UsageTotals()
    var latestContext = 0
    var latestRead = 0
    var latestWrite = 0
    for (attempt in attempts) {
        val usage = attempt.usage
        val totals = UsageTotals(
            inputTokens = (usage?.inputTokens ?: 0).toLong(),
            outputTokens = (usage?.outputTokens ?: 0).toLong(),
            cacheReadTokens = (usage?.cacheRead ?: 0).toLong(),
            cacheWriteTokens = (usage?.cacheWrite ?: 0).toLong(),
            reasoningTokens = (usage?.reasoningTokens ?: 0).toLong(),
            requestCount = 1,
            failedCount = if (attempt.outcome == UsageOutcome.SUCCESS) 0 else 1,
        )
        when (attempt.kind) {
            UsageKind.MAIN -> {
                main += totals
                val context = attempt.latestContextTokens
                if (attempt.outcome == UsageOutcome.SUCCESS && context > 0) {
                    latestContext = context
                    latestRead = attempt.cacheReadTokens
                    latestWrite = attempt.cacheWriteTokens
                }
            }
            UsageKind.SIDECAR -> sidecar += totals
            UsageKind.COMPACT -> compact += totals
        }
    }
    return SessionUsageSummary(
        main = main,
        sidecar = sidecar,
        compact = compact,
        latestMainContextTokens = latestContext,
        latestMainCacheReadTokens = latestRead,
        latestMainCacheWriteTokens = latestWrite,
    )
}
