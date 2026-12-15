package com.openminis.app.engine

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
) {
    fun describe(): String =
        "tokens=$tokens threshold=$threshold source=$source " +
            "usage=${usage ?: "-"} delta=$delta window=$window"

    companion object {
        /** Characters per token — the app's single wire ratio (see [TokenEstimator]). */
        const val CHARS_PER_TOKEN = TokenEstimator.CHARS_PER_TOKEN

        const val SOURCE_ESTIMATE = "estimate"
        const val SOURCE_USAGE = "usage+delta"

        /** Cheap size of a whole history in tokens (characters / 3.5, ceil). */
        fun estimateTokens(history: List<EngineMessage>): Int {
            val s = TurnWireStats.measure(history)
            val chars = s.systemChars + s.userChars + s.assistantChars +
                s.reasoningChars + s.toolCallChars + s.toolResultChars
            return TokenEstimator.ofChars(chars.toLong())
        }

        /** The production pressure line for [window], via [ContextPolicy]. */
        fun thresholdFor(window: Int): Int {
            if (window <= 0) return 0
            val policy = ContextPolicy.forContextWindow(window)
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
        ): TurnPressure {
            val now = estimateTokens(history)
            val threshold = thresholdFor(window)
            return if (lastUsage == null) {
                TurnPressure(now, threshold, SOURCE_ESTIMATE, null, 0, window)
            } else {
                val delta = (now - estimateAtUsage).coerceAtLeast(0)
                TurnPressure(lastUsage + delta, threshold, SOURCE_USAGE, lastUsage, delta, window)
            }
        }
    }
}
