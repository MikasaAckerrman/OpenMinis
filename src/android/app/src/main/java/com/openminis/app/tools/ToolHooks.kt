package com.openminis.app.tools

import android.content.Context
import android.util.Log
import com.openminis.app.engine.EngineLogger
import com.openminis.app.engine.ExecutableHookSnapshot
import com.openminis.app.engine.HookEngine
import com.openminis.app.engine.HookEngineOptions
import com.openminis.app.engine.HookFeedbackAttachment
import com.openminis.app.engine.HookFeedbackCap
import com.openminis.app.engine.HookFeedbackPhase
import com.openminis.app.engine.HookRulesetStatus
import com.openminis.app.engine.HookRuntime
import com.openminis.app.sandbox.PRootHookProcessRunner
import com.openminis.app.sandbox.RootfsManager
import java.io.File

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
 * [P-52] The same file can declare executable hooks (`enabled`, `events`,
 * `timeoutMs`, `maxOutputBytes`); [hookRuntime] returns the runtime consumed
 * by the engine loop and tool dispatcher. [configure] resolves the Android
 * guest path inside the PRoot rootfs and the app-private trust store once the
 * deferred startup runs (no main-thread I/O).
 *
 * The policy itself lives in the engine ([HookEngine]); this object is the
 * Android-facing adapter preserving the original evaluate() contract.
 */
@Suppress("TooManyFunctions")
object ToolHooks {

    private const val HOOKS_PATH = "/var/minis/.config/hooks.json"
    private const val TAG = "ToolHooks"
    private const val TRUST_STORE_FILE = "hooks-trust-v1.txt"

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

    @Volatile private var configured = false
    @Volatile private var currentHooksPath: String = HOOKS_PATH
    @Volatile private var engine: HookEngine = createEngine(HOOKS_PATH, trustStorePath = null)
    @Volatile private var runtime: HookRuntime = createRuntime(
        engine = engine,
        prootTmpDir = null,
    )

    private fun logger(): EngineLogger = EngineLogger { level, _, message ->
        when (level) {
            EngineLogger.Level.WARNING -> Log.w(TAG, message)
            EngineLogger.Level.ERROR -> Log.e(TAG, message)
            else -> Log.d(TAG, message)
        }
    }

    private fun createEngine(path: String, trustStorePath: String?): HookEngine =
        HookEngine(
            rulesetPath = path,
            logger = logger(),
            options = HookEngineOptions(trustStorePath = trustStorePath),
        )

    private fun createRuntime(engine: HookEngine, prootTmpDir: String?): HookRuntime =
        HookRuntime(
            configSource = { engine.executableSnapshot() },
            processRunner = PRootHookProcessRunner(prootTmpDir = prootTmpDir),
            logWarning = { message -> Log.w(TAG, message) },
        )

    /**
     * [P-52] Resolve the real Android config path (PRoot guest rootfs) and
     * the app-private trust store. Idempotent; called from deferred startup.
     */
    fun configure(context: Context) {
        if (configured) return
        synchronized(this) {
            if (configured) return
            val app = context.applicationContext
            val rootfs = RootfsManager.getInstance(app).rootfsDir
            val configPath = File(rootfs, "var/minis/.config/hooks.json").absolutePath
            val trustPath = File(app.filesDir, TRUST_STORE_FILE).absolutePath
            val tmpDir = File(app.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            val configuredEngine = createEngine(configPath, trustPath)
            engine = configuredEngine
            currentHooksPath = configPath
            runtime = createRuntime(configuredEngine, tmpDir)
            configured = true
        }
    }

    fun hooksPath(): String = currentHooksPath

    /** [P-52] Executable-hook runtime wired into EngineAgentLoop/dispatcher. */
    fun hookRuntime(): HookRuntime = runtime

    /** [P-52] Trusted config snapshot used by [hookRuntime]. */
    fun executableSnapshot(): ExecutableHookSnapshot = engine.executableSnapshot()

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

    /** [P-52] Drop session-scoped SessionStart bookkeeping on session delete. */
    fun forgetSession(sessionId: String) {
        runtime.forgetSession(sessionId)
    }

    internal fun resetForTest() {
        configured = false
        currentHooksPath = HOOKS_PATH
        engine = createEngine(HOOKS_PATH, trustStorePath = null)
        runtime = createRuntime(engine, prootTmpDir = null)
    }
}
