package com.openminis.app.data

/**
 * Pure-logic policy that decides, given a token estimate and the model's
 * context window, whether the agent loop should offload big tool results,
 * trigger a compact/summarize pass, or surface "context exhausted" to the UI.
 *
 * Mirrors iOS `ContextPolicy` (ContextPolicy.swift): 4-tier thresholds keyed
 * off the model's context window, with no summarization algorithm embedded —
 * the actual compact + offload execution lives in the agent loop, this struct
 * only answers "what state are we in?".
 *
 * [P2-context-budget] The compact line is now the zcode-parity working budget
 * [ContextWindowBudget.threshold] (`T = W − reserve − 13K`), not a fixed
 * window − 20K headroom: on a 200K model the warning fires at 166K (83%)
 * instead of 180K (90%), leaving room for the answer plus one more turn.
 * The offload lines (disk spillover) stay at their own fixed headroom.
 */
data class ContextPolicy(
    /** Above this token count, next tool result should be written to disk. 0 disables. */
    val offloadThreshold: Int,
    /** After offload, shrink context toward this target (lower than threshold). */
    val offloadTarget: Int,
    /**
     * [P2-context-budget] The WORKING BUDGET T (`W − reserve − 13K`): the
     * warning line (`checkWarning`) and the `[Pressure]`/`[Context]` logs.
     * 0 disables the tier's warning.
     */
    val compactThreshold: Int,
    /**
     * [F3-auto-compact-line] The ACTION line for the autonomous (G5) mode —
     * the pre-P2 headroom (window − 10K / window − 20K). It is deliberately
     * separate from [compactThreshold]: moving the warning to T must not make
     * auto mode rewrite history earlier than the user approved.
     */
    val autoCompactThreshold: Int,
    /** When true, the tier is too small for auto-compact; only surface .exhausted. */
    val exhaustedOnly: Boolean,
    /** Whether the "Compact now" button is offered in the UI. */
    val manualCompactAllowed: Boolean,
) {
    enum class CheckResult { OK, NEEDS_COMPACT, EXHAUSTED }

    /**
     * [F3-auto-compact-line] The ACTION classification used by auto mode
     * (G5): it fires at [autoCompactThreshold], the pre-P2 line. The warning
     * path must use [checkWarning] instead; keeping the two calls apart is
     * what stops a warning-threshold change from silently compacting sooner.
     *
     * Priority:
     *   1. If compact is available and tokens crossed [autoCompactThreshold] → NEEDS_COMPACT.
     *   2. If this is a small-window tier (`exhaustedOnly`) and we're past the
     *      offload line or 90% of the window → EXHAUSTED.
     *   3. Otherwise OK.
     */
    fun check(estimatedTokens: Int, contextWindow: Int): CheckResult {
        if (autoCompactThreshold > 0 && estimatedTokens >= autoCompactThreshold) {
            return CheckResult.NEEDS_COMPACT
        }
        return exhaustedOrOk(estimatedTokens, contextWindow)
    }

    /**
     * [P2-context-budget] The WARNING classification: the working budget T
     * ([compactThreshold]) instead of the action line. Normal-mode sends are
     * manual-only (decision 05.12), so this result only drives the user-facing
     * "compact now" message — it never rewrites history.
     */
    fun checkWarning(estimatedTokens: Int, contextWindow: Int): CheckResult {
        if (compactThreshold > 0 && estimatedTokens >= compactThreshold) {
            return CheckResult.NEEDS_COMPACT
        }
        return exhaustedOrOk(estimatedTokens, contextWindow)
    }

    private fun exhaustedOrOk(estimatedTokens: Int, contextWindow: Int): CheckResult {
        if (exhaustedOnly) {
            val exhaustLine = if (offloadThreshold > 0) offloadThreshold else (contextWindow * 9 / 10)
            if (estimatedTokens >= exhaustLine) return CheckResult.EXHAUSTED
        }
        return CheckResult.OK
    }

    /** Whether the next tool result should be offloaded to disk. */
    fun shouldOffload(estimatedTokens: Int): Boolean =
        offloadThreshold > 0 && estimatedTokens >= offloadThreshold

    companion object {
        /**
         * Produce the policy for a given context window size. Four tiers:
         *   - `<32K`   → offload/compact disabled; UI tells user to start a new chat.
         *   - `32K–64K` → offload only; exhaust line = ctx − 10k.
         *   - `64K–128K` → offload + compact; compact line = [ContextWindowBudget.threshold].
         *   - `≥128K`  → generous offload + compact; compact line = [ContextWindowBudget.threshold].
         *
         * [P2-context-budget] The two compact tiers carry TWO lines:
         *  - [compactThreshold] = the working budget T (`W − reserve − 13K`),
         *    the WARNING line ([checkWarning], [com.openminis.app.engine.TurnPressure]);
         *  - [autoCompactThreshold] = the pre-P2 headroom (`W − 10K/20K`), the
         *    ACTION line of the autonomous mode ([check]). They are separate
         *    so a warning change cannot silently compact earlier.
         * [F4-context-budget] [maxOutputTokens] is the model's DECLARED
         * ceiling (0 = unknown → default 32K reserve). The UI and the engine
         * must pass the same value or their T numbers diverge on 1M models.
         * The 32K–64K tier has no compact at all, so it keeps its offload line.
         */
        fun forContextWindow(contextWindow: Int, maxOutputTokens: Int = 0): ContextPolicy = when {
            contextWindow < 32_000 -> ContextPolicy(
                offloadThreshold = 0,
                offloadTarget = 0,
                compactThreshold = 0,
                autoCompactThreshold = 0,
                exhaustedOnly = true,
                manualCompactAllowed = false,
            )
            contextWindow < 64_000 -> ContextPolicy(
                offloadThreshold = contextWindow - 10_000,
                offloadTarget = contextWindow - 15_000,
                compactThreshold = 0,
                autoCompactThreshold = 0,
                exhaustedOnly = true,
                manualCompactAllowed = true,
            )
            contextWindow < 128_000 -> ContextPolicy(
                offloadThreshold = contextWindow - 20_000,
                offloadTarget = contextWindow - 30_000,
                compactThreshold = ContextWindowBudget.threshold(contextWindow, maxOutputTokens),
                autoCompactThreshold = contextWindow - 10_000,
                exhaustedOnly = false,
                manualCompactAllowed = true,
            )
            else -> ContextPolicy(
                offloadThreshold = contextWindow - 40_000,
                offloadTarget = contextWindow - 60_000,
                compactThreshold = ContextWindowBudget.threshold(contextWindow, maxOutputTokens),
                autoCompactThreshold = contextWindow - 20_000,
                exhaustedOnly = false,
                manualCompactAllowed = true,
            )
        }
    }
}
