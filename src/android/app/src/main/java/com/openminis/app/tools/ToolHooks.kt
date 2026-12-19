package com.openminis.app.tools

import android.util.Log
import com.openminis.app.engine.EngineLogger
import com.openminis.app.engine.HookEngine
import com.openminis.app.engine.HookFeedbackAttachment
import com.openminis.app.engine.HookFeedbackCap
import com.openminis.app.engine.HookFeedbackPhase
import com.openminis.app.engine.HookRulesetStatus

/**
 * [T-tool-hooks] Tool hooks — user-side extensibility without forking the
 * app. A JSON ruleset at /var/minis/.config/hooks.json intercepts tool
 * calls:
 *
 * {
 *   "rules": [
 *     {"tool": "shell_execute", "match": "rm -rf", "action": "block",
 *      "message": "no rm -rf in this house"},
 *     {"tool": "bg_run", "match": "wget|curl", "action": "warn",
 *      "message": "background network access"},
 *     {"tool": "file_write", "match": "\\.kt$", "action": "warn",
 *      "phase": "post", "message": "remember to run the formatter"}
 *   ]
 * }
 *
 * "pre" (default) runs BEFORE execution: block refuses, warn returns
 * feedback. "post" runs AFTER execution and returns feedback (auto-format
 * reminders, audit hints). Matching: case-insensitive regex against the RAW
 * tool-arguments JSON (capped, ReDoS-bounded).
 *
 * [P-26] Fail-closed by default: a present but broken ruleset blocks PRE
 * calls instead of silently disappearing; an explicit ignore flag still logs
 * a warning. Content is digest/trust checked (SHA-256), so a replaced ruleset
 * must be explicitly re-admitted. Feedback is a separate attachment channel
 * ([HookFeedbackAttachment]) — never concatenated into the tool output; the
 * legacy [evaluatePost] string remains only for the pre-P-29 UI.
 *
 * The policy itself lives in the engine ([HookEngine]); this object is the
 * Android-facing adapter preserving the original evaluate() contract.
 */
object ToolHooks {

    private const val HOOKS_PATH = "/var/minis/.config/hooks.json"
    private const val TAG = "ToolHooks"

    class Verdict(
        val blocked: Boolean,
        val warning: String?,
        val feedback: HookFeedbackAttachment? = warning?.let {
            HookFeedbackCap.single(
                it,
                HookFeedbackPhase.PRE,
                if (blocked) HookEngine.Action.BLOCK else HookEngine.Action.WARN,
            )
        },
    )

    private val engine = HookEngine(
        rulesetPath = HOOKS_PATH,
        logger = EngineLogger { level, _, message ->
            when (level) {
                EngineLogger.Level.WARNING -> Log.w(TAG, message)
                EngineLogger.Level.ERROR -> Log.e(TAG, message)
                else -> Log.d(TAG, message)
            }
        },
    )

    fun hooksPath(): String = HOOKS_PATH

    /** Hot-path entry: returns null when no PRE rule engages (the common case). */
    fun evaluate(toolName: String, argsJson: String): Verdict? {
        val v = engine.evaluatePre(toolName, argsJson) ?: return null
        // The caller renders blocks as "Blocked by user hook: ${warning ?: ...}"
        // — carry the rule's message in both cases so a block says WHY
        // (the pre-engine implementation dropped it and every block read
        // "no reason given").
        return Verdict(
            blocked = v.action == HookEngine.Action.BLOCK,
            warning = v.message,
            feedback = HookFeedbackCap.single(v.message, HookFeedbackPhase.PRE, v.action),
        )
    }

    /**
     * [P-26] Post-execution feedback on the separate attachment channel.
     * P-29 renders/forwards this; it never belongs in result.output.
     */
    fun evaluatePostAttachment(
        toolName: String,
        argsJson: String,
        store: ((String) -> String?)? = null,
    ): HookFeedbackAttachment? =
        engine.evaluatePost(toolName, argsJson)?.let {
            HookFeedbackCap.single(it.message, HookFeedbackPhase.POST, it.action, store)
        }

    /**
     * Legacy string view of post feedback, kept for the current ChatViewModel
     * path until P-29 switches the processor to [evaluatePostAttachment].
     */
    fun evaluatePost(toolName: String, argsJson: String): String? =
        engine.evaluatePost(toolName, argsJson)?.message

    /**
     * [P-32 / ZC-RT-029] Stop hook on the shared engine (same ruleset,
     * digest trust and re-admission state as PRE/POST).
     */
    fun evaluateStop(turnContext: String): HookEngine.Verdict? =
        engine.evaluateStop(turnContext)

    /** Current ruleset lifecycle state (active/absent/broken/untrusted). */
    fun status(): HookRulesetStatus = engine.status

    /** Digest of the last ruleset bytes read, for trust diagnostics/UI. */
    fun rulesetDigest(): String? = engine.rulesetDigest

    /** Explicit user re-admission of changed hook content (P-29 trust UI). */
    fun trustCurrentRuleset(): Boolean = engine.trustCurrentRuleset()
}
