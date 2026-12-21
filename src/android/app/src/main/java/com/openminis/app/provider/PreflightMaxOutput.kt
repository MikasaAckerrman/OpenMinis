package com.openminis.app.provider

/**
 * [P-22 / ZC-PP-015] Preflight output budget shared by the UI (P-24) and
 * provider request builders:
 *
 *   ceiling = min(global, provider default, model max, session cap)
 *   maxOut  = min(ceiling, max(contextWindow - input - SAFETY_RESERVE, MIN))
 *
 * The 1 000-token safety reserve keeps the request from filling the window
 * exactly (provider tokenizers/overhead drift otherwise turns the last tokens
 * into a 400). Output never drops to zero: the existing 1 024-token floor is
 * preserved.
 *
 * Legacy Anthropic thinking budgets are fitted inside the same budget with
 * [fitThinkingBudget]: a thinking model always keeps at least
 * [MIN_VISIBLE_ANSWER_TOKENS] for the actual answer, and the budget stays
 * strictly below `max_tokens`.
 */
object PreflightMaxOutput {
    const val SAFETY_RESERVE_TOKENS = 1_000
    const val GLOBAL_MAX_OUTPUT_TOKENS = 128_000
    const val DEFAULT_MAX_OUTPUT_TOKENS = 16_384
    const val MIN_MAX_TOKENS = 1_024
    const val MIN_VISIBLE_ANSWER_TOKENS = 1_024

    data class Inputs(
        val contextWindow: Int = 0,
        val inputTokens: Int = 0,
        val globalMaxOutputTokens: Int = GLOBAL_MAX_OUTPUT_TOKENS,
        val providerMaxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
        val modelMaxOutputTokens: Int = 0,
        val sessionMaxOutputTokens: Int? = null,
        val safetyReserveTokens: Int = SAFETY_RESERVE_TOKENS,
        val minOutputTokens: Int = MIN_MAX_TOKENS,
        val requestedThinkingBudget: Int = 0,
        val minVisibleAnswerTokens: Int = MIN_VISIBLE_ANSWER_TOKENS,
    )

    data class Decision(
        val maxOutputTokens: Int,
        val ceiling: Int,
        val remainingTokens: Int,
        val safetyReserveTokens: Int,
        val thinkingBudgetTokens: Int,
        val thinkingDisabled: Boolean,
        val contextCapped: Boolean,
    )

    /** Effective ceiling = min(global, provider default, model max, session cap). */
    fun ceiling(inputs: Inputs): Int {
        val candidates = listOf(
            inputs.globalMaxOutputTokens,
            inputs.providerMaxOutputTokens,
            inputs.modelMaxOutputTokens,
            inputs.sessionMaxOutputTokens ?: 0,
        ).filter { it > 0 }
        return candidates.minOrNull() ?: GLOBAL_MAX_OUTPUT_TOKENS
    }

    /** Fit a legacy thinking budget inside [maxTokens], keeping visible answer room. */
    fun fitThinkingBudget(
        maxTokens: Int,
        requestedBudget: Int,
        minVisibleAnswerTokens: Int = MIN_VISIBLE_ANSWER_TOKENS,
    ): Int {
        if (maxTokens <= 0 || requestedBudget <= 0) return 0
        val capacity = (maxTokens - minVisibleAnswerTokens.coerceAtLeast(0)).coerceAtLeast(0)
        val strict = (maxTokens - 1).coerceAtLeast(0)
        return minOf(requestedBudget, capacity, strict)
    }

    fun plan(inputs: Inputs): Decision {
        val ceiling = ceiling(inputs)
        val reserve = inputs.safetyReserveTokens.coerceAtLeast(0)
        val minOut = inputs.minOutputTokens.coerceAtLeast(1)
        val input = inputs.inputTokens.coerceAtLeast(0)
        val hasWindow = inputs.contextWindow > 0
        val remaining = if (hasWindow) inputs.contextWindow - input else 0
        val maxOutput = if (!hasWindow) {
            ceiling
        } else {
            val available = remaining - reserve
            minOf(ceiling, maxOf(available, minOut))
        }
        val requestedBudget = inputs.requestedThinkingBudget.coerceAtLeast(0)
        val fittedBudget = fitThinkingBudget(
            maxTokens = maxOutput,
            requestedBudget = requestedBudget,
            minVisibleAnswerTokens = inputs.minVisibleAnswerTokens,
        )
        return Decision(
            maxOutputTokens = maxOutput,
            ceiling = ceiling,
            remainingTokens = remaining,
            safetyReserveTokens = reserve,
            thinkingBudgetTokens = fittedBudget,
            thinkingDisabled = requestedBudget > 0 && fittedBudget <= 0,
            contextCapped = hasWindow && maxOutput < ceiling,
        )
    }
}
