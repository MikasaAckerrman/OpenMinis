package com.openminis.app.data

/**
 * [P2-context-budget] The working token budget, zcode §8.8.4 parity:
 *
 *   reserve = min(maxOutput ?? 32 000, max(21 000, floor(W · 0.08)))
 *   T       = max(0, W − reserve − 13 000)
 *
 * where `W` is the model's context window and `maxOutput` its declared output
 * ceiling. The 13 000-token buffer is zcode's own compact buffer; the 21 000
 * floor keeps room for one more answer on small windows; on large windows the
 * output ceiling wins (32 000 for a 400K/1M window).
 *
 * Why this exists: Minis used fixed headroom (window − 10K/20K), i.e. 84–98%
 * of the window, while zcode compacts at 73–95.5% — so the Minis ring
 * legitimately reached the top and then stalled, while zcode reset early.
 * The table this formula reproduces (maxOutput = 32 000):
 *
 *   W=64K → T=30 000 (47%)     W=128K → T=94 000 (73%)
 *   W=200K → T=166 000 (83%)   W=400K → T=355 000 (89%)
 *   W=1M   → T=955 000 (95.5%)
 *
 * [F4-context-budget] That table assumes maxOutput = 32 000. A model that
 * DECLARES a larger ceiling raises the reserve and lowers T: Claude's 1M
 * ids declare 128 000 (T=907 000) or 64 000 (T=923 000). Callers that know
 * the model must pass its ceiling — the engine does, and the UI directive
 * does the same on the warning path.
 *
 * This is a BUDGET, not an auto-compactor: the product decision of 05.12
 * (automatic rewriting is off) still stands. [ContextPolicy] uses [threshold]
 * so the warning fires at T instead of at 90% of the window; the actual
 * working diet inside a turn is ContextLiveDiet (P1).
 *
 * Pure data, no Android — the engine and the UI must agree on the number.
 */
object ContextWindowBudget {

    /** zcode's compact buffer: the part of the window kept free beyond the reserve. */
    const val COMPACT_BUFFER_TOKENS = 13_000

    /** Reserve when the model does not declare maxOutputTokens. */
    const val DEFAULT_MAX_OUTPUT_TOKENS = 32_000

    /** Lower bound of the reserve on small windows. */
    const val MIN_RESERVE_TOKENS = 21_000

    /**
     * Tokens reserved for the answer (and the compact pass) on [window].
     * [maxOutputTokens] <= 0 means "unknown" and uses the default.
     */
    fun reserveTokens(window: Int, maxOutputTokens: Int = 0): Int {
        if (window <= 0) return 0
        val output = if (maxOutputTokens > 0) maxOutputTokens else DEFAULT_MAX_OUTPUT_TOKENS
        return minOf(output, maxOf(MIN_RESERVE_TOKENS, window * 8 / 100))
    }

    /**
     * The working threshold T on [window]; 0 means "no window known".
     * At or above T the request is at the compact line.
     */
    fun threshold(window: Int, maxOutputTokens: Int = 0): Int {
        if (window <= 0) return 0
        return (window - reserveTokens(window, maxOutputTokens) - COMPACT_BUFFER_TOKENS)
            .coerceAtLeast(0)
    }
}
