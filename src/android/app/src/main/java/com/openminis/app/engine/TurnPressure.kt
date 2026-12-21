package com.openminis.app.engine

import com.openminis.app.data.ContextAnchorPolicy
import com.openminis.app.data.ContextNative
import com.openminis.app.data.ContextPolicy
import com.openminis.app.data.TokenEstimator

/**
 * [Pressure] How full the model's context already is BEFORE a request leaves:
 * the last request's measured input tokens plus an estimate of everything the
 * turn appended after it. One log line per round, no gate, no trim, no
 * behaviour change — the instrument that answers "how close was this round to
 * the window?" with a number that survives in the log after the session.
 *
 * Why two sources:
 *  - `usage+delta` — the provider told us the exact input size of the last
 *    round ([StreamEvent.Usage]); what was appended since (assistant text,
 *    tool calls, tool results) has not been billed yet, so it is estimated.
 *    The measured number is the WHOLE request, system prompt and tool schema
 *    included.
 *  - `estimate` — no usage has arrived in this turn yet (first round, or a
 *    provider that sends none): the whole working history is estimated.
 *    [review-F4] History ONLY — the system prompt (~5 500 tokens of tool
 *    documentation here) and the tool schema are not part of
 *    [EngineMessage], so the first line of a turn reads much lower than the
 *    real request. Compare lines of one source across rounds; do not read an
 *    `estimate` line as the request's absolute size.
 *
 * [P2-context-budget] The estimate is the app's single wire ratio
 * ([TokenEstimator], characters / 3.5, ceil) — the same number the UI uses.
 * Before P2 this line divided by 4 while the UI divided by 3.5, so the two
 * logs disagreed about one history.
 * [threshold] is the production line for the window
 * ([ContextPolicy.forContextWindow]): the compact trigger when the tier has
 * one, the offload line when compact is disabled, and 90 % of the window for
 * the tiers that only surface "exhausted". A window of 0 (headless callers,
 * fake gateways) means "unknown" and yields threshold 0 — the line still
 * carries the number, the caller reads it as "no window".
 */
data class TurnPressure(
    val tokens: Int,
    val threshold: Int,
    val source: String,
    val usage: Int?,
    val delta: Int,
    val window: Int,
    /** [P-14] Provider cache split of the anchor request (0 when unreported). */
    val cacheReadTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
) {
    /** True when the number is a local estimate rather than provider usage. */
    val isEstimated: Boolean get() = source == SOURCE_ESTIMATE

    /** [P-14] Attach provider cache fields to a usage-anchored pressure value. */
    fun withCache(cache: CacheSplit): TurnPressure = if (usage == null) {
        this
    } else {
        copy(
            cacheReadTokens = cache.readTokens.coerceAtLeast(0),
            cacheWriteTokens = cache.writeTokens.coerceAtLeast(0),
        )
    }

    fun describe(): String =
        "tokens=$tokens threshold=$threshold source=$source " +
            "usage=${usage ?: "-"} delta=$delta window=$window" +
            if (cacheReadTokens == 0 && cacheWriteTokens == 0) {
                ""
            } else {
                " cacheRead=$cacheReadTokens cacheWrite=$cacheWriteTokens"
            }

    /** [P-14] Provider cache split carried with usage for P-22 and the UI. */
    data class CacheSplit(val readTokens: Int = 0, val writeTokens: Int = 0)

    companion object {
        /** Characters per token — the app's single wire ratio (see [TokenEstimator]). */
        const val CHARS_PER_TOKEN = TokenEstimator.CHARS_PER_TOKEN

        const val SOURCE_ESTIMATE = "estimate"
        const val SOURCE_USAGE = "usage+delta"

        /** Cheap size of a whole history in tokens (characters / 3.5, ceil). */
        fun estimateTokens(history: List<EngineMessage>): Int =
            estimateTokens(TurnWireStats.measure(history))

        /**
         * [F1-context-wire] Tokens for an ALREADY measured list. The loop
         * measures the outbound (post-diet) history once and feeds this to
         * `[Context]`, `[Wire]` and `[Pressure]` — no second O(n) pass, and
         * no line that measures a list the provider never sees.
         */
        fun estimateTokens(stats: TurnWireStats): Int =
            // [P5-context-native] null (gate off) → Kotlin reference unchanged.
            ContextNative.estimateTokens(stats.totalChars.toLong())
                ?: TokenEstimator.ofChars(stats.totalChars.toLong())

        /**
         * The production pressure line for [window], via [ContextPolicy].
         * [F4-context-budget] [maxOutputTokens] is the model's DECLARED
         * ceiling (0 = unknown): the working budget T shrinks when the model
         * reserves more for its answer, and the engine and UI must pass the
         * same number.
         */
        fun thresholdFor(window: Int, maxOutputTokens: Int = 0): Int {
            if (window <= 0) return 0
            // [P5-context-native] only the tier thresholds are read here;
            // estimatedTokens=0 keeps the canonical policy shape complete.
            val policy = ContextNative.policy(window, maxOutputTokens, 0)
                ?: ContextPolicy.forContextWindow(window, maxOutputTokens)
            return when {
                policy.compactThreshold > 0 -> policy.compactThreshold
                policy.offloadThreshold > 0 -> policy.offloadThreshold
                else -> window * 9 / 10
            }
        }

        /**
         * [lastUsage] = input tokens the provider reported for the most recent
         * request this turn, or null when none arrived yet. [estimateAtUsage]
         * is [estimateTokens] of the request's history at that moment; only
         * additions happen inside a turn, so the difference is the delta.
         */
        fun of(
            history: List<EngineMessage>,
            lastUsage: Int?,
            estimateAtUsage: Int,
            window: Int,
            maxOutputTokens: Int = 0,
        ): TurnPressure = ofTokens(
            estimateTokens(history),
            lastUsage,
            estimateAtUsage,
            window,
            maxOutputTokens,
        )

        /**
         * [F1-context-wire] The same math on an already measured OUTBOUND
         * list. The loop passes the post-diet estimate here, so the pressure
         * line describes the request the provider receives — not the longer
         * working history the diet view hides.
         */
        fun ofTokens(
            nowTokens: Int,
            lastUsage: Int?,
            estimateAtUsage: Int,
            window: Int,
            maxOutputTokens: Int = 0,
        ): TurnPressure {
            val threshold = thresholdFor(window, maxOutputTokens)
            // [P-22] One usage+delta implementation shared with the UI meter.
            val anchor = ContextAnchorPolicy.usagePlusDelta(nowTokens, lastUsage, estimateAtUsage)
            return if (anchor.usageTokens == null) {
                TurnPressure(anchor.tokens, threshold, SOURCE_ESTIMATE, null, 0, window)
            } else {
                TurnPressure(
                    anchor.tokens,
                    threshold,
                    SOURCE_USAGE,
                    anchor.usageTokens,
                    anchor.deltaTokens,
                    window,
                )
            }
        }
    }
}
