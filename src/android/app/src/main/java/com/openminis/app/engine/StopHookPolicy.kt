package com.openminis.app.engine

/**
 * [P-32 / ZC-RT-029] Stop hook policy: a hook may refuse a turn's natural
 * stop and force the agent to continue — at most [MAX_STOP_CONTINUATIONS]
 * times per turn, so a broken or hostile ruleset cannot create an endless
 * loop.
 *
 * Semantics mirror the PRE hook vocabulary:
 *  - BLOCK — the stop is refused; [continuationPrompt] feeds the hook's
 *    message back as a USER continuation inside the same turn;
 *  - WARN  — informational only, the turn stops normally.
 *
 * The evaluator is a pure seam: production wires [com.openminis.app.tools.ToolHooks.evaluateStop]
 * (shared engine + trust pinning); tests inject a fixed verdict.
 */
object StopHookPolicy {

    const val MAX_STOP_CONTINUATIONS = 3
    const val MAX_CONTEXT_TEXT_CHARS = 4000
    const val MAX_LOG_REASON_CHARS = 120

    data class Decision(
        val continueTurn: Boolean,
        val feedback: String? = null,
        val note: String? = null,
    )

    fun decide(verdict: HookEngine.Verdict?, continuationsUsed: Int): Decision {
        if (verdict == null) return Decision(continueTurn = false)
        return when (verdict.action) {
            HookEngine.Action.WARN ->
                Decision(continueTurn = false, note = "warn: ${verdict.message}")
            HookEngine.Action.BLOCK ->
                if (continuationsUsed < MAX_STOP_CONTINUATIONS) {
                    Decision(continueTurn = true, feedback = verdict.message)
                } else {
                    Decision(
                        continueTurn = false,
                        note = "stop hook blocked $MAX_STOP_CONTINUATIONS continuations — allowing stop",
                    )
                }
        }
    }

    fun continuationPrompt(message: String, continuation: Int): String =
        "STOP HOOK ($continuation/$MAX_STOP_CONTINUATIONS): the turn cannot stop yet: $message\n" +
            "Resolve the hook's condition, then finish the turn."

    /** Plain-text context matched by STOP rules (no org.json in the engine). */
    fun context(sessionId: String, turnText: String, reason: String = "stop"): String =
        "session=$sessionId\nreason=$reason\ntext=${turnText.takeLast(MAX_CONTEXT_TEXT_CHARS)}"
}

/** [P-32] Evaluator seam: production reads hooks.json, tests inject. */
fun interface StopHookEvaluator {
    fun evaluate(context: String): HookEngine.Verdict?
}
