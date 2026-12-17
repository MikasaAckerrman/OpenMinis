package com.openminis.app.data

import kotlin.math.ceil

/**
 * [P2-context-budget] The single chars→tokens estimator for WIRE/CONTEXT
 * accounting (the `[Context]` and `[Pressure]` lines).
 *
 * Before this object the same question was answered with three different
 * ratios in three places: `/ 3.5` in the UI estimate (ChatViewModel), `/ 4`
 * in the engine pressure line (TurnPressure), and codepoints `/ 3` in
 * BPETokenizer. The numbers in one log line therefore did not mean the same
 * thing as the numbers in the next, and the budget could not be compared
 * with the provider's measured usage.
 *
 * The chosen ratio is **3.5 chars/token**: it is the ratio the UI estimate
 * already uses, a middle ground between English prose/code (~3.5–4) and
 * Russian text (~3), and it keeps the engine's estimate in the same family
 * as the number the user sees. It is deliberately still a heuristic — the
 * exact tokenizer runs server-side; ±10–15% is the working tolerance.
 *
 * Deliberately NOT routed here:
 *  - [BPETokenizer.countTokens] — the per-part counter behind offload
 *    decisions and the image grid (iOS parity, documented ±15%); its
 *    codepoint walk and image-token formula answer a different question;
 *  - [com.openminis.app.offload.ContextBudget] — the subagent graph's
 *    digest budget, not the session context window.
 *
 * [P-14] That separation is the contract pinned by
 * [com.openminis.app.data.TokenEstimatorContractTest]: wire/context-pressure
 * counts use this object only, offload/tail ranking uses BPETokenizer only,
 * and [ContextBreakdown] allocates this aggregate estimate across categories
 * without changing the total. UI adoption of the shared contract happens in
 * the UI particle (P-15); engine code must never fall back to `/ 4` or
 * `/ 3` here.
 */
object TokenEstimator {

    /** Characters per token for the wire/context estimate. */
    const val CHARS_PER_TOKEN = 3.5

    /** Tokens for a character count; 0 for 0 (empty input costs nothing). */
    fun ofChars(chars: Long): Int =
        if (chars <= 0L) 0 else ceil(chars / CHARS_PER_TOKEN).toInt()

    /** Tokens for a string, using the same ratio. */
    fun ofText(text: CharSequence): Int = ofChars(text.length.toLong())
}
