package com.openminis.app.data

import com.openminis.app.data.model.UsageJsonCodec
import com.openminis.app.data.model.UsageKind

/**
 * [P-22 / ZC-CTX-006 / ZC-PP-014] Single context anchor for the meter, the
 * compact warning and usage display (UI handoff P-24):
 *
 *   - when the model/window matches the attributed provider usage:
 *       tokens = usage + max(0, currentEstimate - estimateAtUsage)
 *     (`source=usage+delta`); cache fields ride along;
 *   - otherwise (no usage, model switch, window changed):
 *       tokens = currentEstimate (`source=estimate`, [estimated] true);
 *   - after resume: [ContextAnchorPolicy.fromPersistedRows] restores the last
 *     MAIN row's full context token count (sidecar/compact rows excluded) and
 *     adds the caller's delta estimate.
 *
 * The budget formula itself is untouched: [ContextWindowBudget] remains the
 * only owner of `T = W - reserve - 13K`.
 */
data class ContextAnchor(
    val tokens: Int,
    val usageTokens: Int?,
    val deltaTokens: Int,
    val estimated: Boolean,
    val source: String,
    val window: Int,
    val thresholdTokens: Int,
    val modelId: String?,
    val cacheReadTokens: Int,
    val cacheWriteTokens: Int,
) {
    val percentOfWindow: Double?
        get() = if (window > 0) tokens.coerceAtLeast(0).toDouble() / window * PERCENT_SCALE else null
    val overThreshold: Boolean get() = thresholdTokens > 0 && tokens >= thresholdTokens
    val overWindow: Boolean get() = window > 0 && tokens > window
    val isEstimated: Boolean get() = estimated

    /** Attribution to store on the next turn (cache stays on the same anchor). */
    fun asAttribution(): ContextUsageAttribution =
        ContextUsageAttribution.capture(tokens, modelId, window, cacheReadTokens, cacheWriteTokens)

    fun describe(): String =
        "tokens=$tokens threshold=$thresholdTokens source=$source " +
            "usage=${usageTokens ?: "-"} delta=$deltaTokens window=$window" +
            if (cacheReadTokens == 0 && cacheWriteTokens == 0) {
                ""
            } else {
                " cacheRead=$cacheReadTokens cacheWrite=$cacheWriteTokens"
            }
}

object ContextAnchorPolicy {
    const val SOURCE_ESTIMATE = "estimate"
    const val SOURCE_USAGE = "usage+delta"
    const val SOURCE_PERSISTED = "persisted+delta"

    data class AnchorTokens(
        val tokens: Int,
        val usageTokens: Int?,
        val deltaTokens: Int,
    )

    /** Shared usage+delta math consumed by both the engine and the meter. */
    fun usagePlusDelta(
        nowEstimateTokens: Int,
        lastUsageTokens: Int?,
        estimateAtUsageTokens: Int,
    ): AnchorTokens {
        val estimateNow = nowEstimateTokens.coerceAtLeast(0)
        if (lastUsageTokens == null) {
            return AnchorTokens(estimateNow, null, 0)
        }
        val delta = (estimateNow - estimateAtUsageTokens.coerceAtLeast(0)).coerceAtLeast(0)
        return AnchorTokens(lastUsageTokens + delta, lastUsageTokens, delta)
    }

    fun resolve(request: ContextAnchorRequest): ContextAnchor {
        val lastUsage = request.lastUsage
        val attributed = lastUsage?.tokensFor(request.modelId, request.window)?.takeIf { it > 0 }
        val math = usagePlusDelta(
            request.estimatedNowTokens,
            attributed,
            request.estimateAtUsage,
        )
        val modelId = request.modelId
        val safeWindow = request.window.coerceAtLeast(0)
        val safeThreshold = request.thresholdTokens.coerceAtLeast(0)
        if (math.usageTokens == null) {
            return ContextAnchor(
                tokens = math.tokens,
                usageTokens = null,
                deltaTokens = 0,
                estimated = true,
                source = SOURCE_ESTIMATE,
                window = safeWindow,
                thresholdTokens = safeThreshold,
                modelId = modelId,
                cacheReadTokens = 0,
                cacheWriteTokens = 0,
            )
        }
        return ContextAnchor(
            tokens = math.tokens,
            usageTokens = math.usageTokens,
            deltaTokens = math.deltaTokens,
            estimated = false,
            source = SOURCE_USAGE,
            window = safeWindow,
            thresholdTokens = safeThreshold,
            modelId = modelId,
            cacheReadTokens = lastUsage?.cacheReadTokens ?: 0,
            cacheWriteTokens = lastUsage?.cacheWriteTokens ?: 0,
        )
    }

    /**
     * Restore the anchor after resume from persisted `token_usage` rows:
     * latest MAIN row with a non-zero context count wins; sidecar/compact rows
     * are ignored. Returns null when no usable row exists (caller estimates).
     */
    fun fromPersisted(request: PersistedAnchorRequest): ContextAnchor? {
        var tokens = 0
        var cacheRead = 0
        var cacheWrite = 0
        val matching = request.rows
            .mapNotNull { UsageJsonCodec.decode(it) }
            .filter { it.kind == request.kind }
        for (row in matching) {
            val context = row.usage.contextTokens
            if (context > 0) {
                tokens = context
                cacheRead = row.usage.cacheRead
                cacheWrite = row.usage.cacheWrite
            }
        }
        if (tokens <= 0) return null
        val delta = request.deltaTokens.coerceAtLeast(0)
        return ContextAnchor(
            tokens = tokens + delta,
            usageTokens = tokens,
            deltaTokens = delta,
            estimated = false,
            source = SOURCE_PERSISTED,
            window = request.window.coerceAtLeast(0),
            thresholdTokens = request.thresholdTokens.coerceAtLeast(0),
            modelId = request.modelId,
            cacheReadTokens = cacheRead,
            cacheWriteTokens = cacheWrite,
        )
    }
}

/** [P-22] Inputs of [ContextAnchorPolicy.resolve]. */
data class ContextAnchorRequest(
    val estimatedNowTokens: Int,
    val window: Int,
    val lastUsage: ContextUsageAttribution? = null,
    val modelId: String? = null,
    val estimateAtUsage: Int = 0,
    val thresholdTokens: Int = 0,
)

/** [P-22] Inputs of [ContextAnchorPolicy.fromPersisted]. */
data class PersistedAnchorRequest(
    val rows: List<String>,
    val modelId: String?,
    val window: Int,
    val deltaTokens: Int = 0,
    val thresholdTokens: Int = 0,
    val kind: UsageKind = UsageKind.MAIN,
)

private const val PERCENT_SCALE = 100.0
