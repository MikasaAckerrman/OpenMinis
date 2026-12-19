package com.openminis.app.engine

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.json.JSONException
import org.json.JSONObject

/**
 * [P-26] Hook trust policy for the ruleset file. Hooks can block tools, so
 * an untrusted replacement must never take effect silently.
 *
 *  - [TrustOnFirstLoad] pins the first readable digest in this engine and
 *    rejects any later content change until [HookEngine.trustCurrentRuleset]
 *    explicitly re-admits it (the P-29 UI surfaces that confirmation).
 *  - [Pinned] accepts only the supplied digests (plus an explicit re-admission).
 *  - [AllowAny] disables trust pinning (tests / trusted development setups).
 */
sealed interface HookTrustPolicy {
    data object TrustOnFirstLoad : HookTrustPolicy

    data class Pinned(val digests: Set<String>) : HookTrustPolicy

    data object AllowAny : HookTrustPolicy
}

/** [P-26] Options for fail-closed and trust behavior. */
data class HookEngineOptions(
    val ignoreBrokenRules: Boolean = false,
    val trustPolicy: HookTrustPolicy = HookTrustPolicy.TrustOnFirstLoad,
)

/** Explicit lifecycle of the hook ruleset, exposed for diagnostics/UI. */
sealed interface HookRulesetStatus {
    data object Absent : HookRulesetStatus

    data class Active(val digest: String, val ruleCount: Int) : HookRulesetStatus

    data class Broken(val reason: String, val ignoredByFlag: Boolean) : HookRulesetStatus

    data class Untrusted(val digest: String, val trustedDigest: String?) : HookRulesetStatus
}

/**
 * [T-hook-engine][P-26] User-authored hook rulesets, engine-side.
 *
 * A JSON ruleset intercepts tool calls. Format (backwards compatible with
 * the original tools/ToolHooks file — existing hooks.json keeps working):
 *
 * {
 *   "rules": [
 *     {"tool": "shell_execute", "match": "rm -rf", "action": "block",
 *      "message": "no rm -rf in this house"},
 *     {"tool": "file_write", "match": "\\.kt$", "action": "warn",
 *      "phase": "post", "message": "remember to run the formatter"}
 *   ]
 * }
 *
 * Phases:
 *  - "pre"  (default) — evaluated BEFORE execution. "block" refuses the
 *    call with the rule's message; "warn" returns feedback.
 *  - "post" — evaluated AFTER execution; the message is returned as
 *    feedback (the ZCode hook-feedback loop). A "block" action in post phase
 *    cannot un-run the call and degrades to "warn".
 *
 * Safety contract [P-26]:
 *  - Fail-closed: a present but malformed/invalid ruleset blocks PRE calls
 *    (a POST verdict is a warning). An explicit [HookEngineOptions.ignoreBrokenRules]
 *    flag degrades the failure to a warning — never silently to an empty list.
 *  - Digest/trust: reload re-hashes the file content on every interval
 *    (SHA-256, not mtime:length), so a same-mtime/same-length substitution
 *    is still detected; a changed digest is rejected unless trusted.
 *  - A missing ruleset is [HookRulesetStatus.Absent] and means "no hooks",
 *    not "broken".
 */
@Suppress("TooManyFunctions")
class HookEngine(
    private val rulesetPath: String,
    private val logger: EngineLogger = EngineLogger.NONE,
    private val maxMatchInput: Int = 2000,
    private val reloadIntervalMs: Long = 5000,
    private val clock: () -> Long = System::currentTimeMillis,
    private val options: HookEngineOptions = HookEngineOptions(),
) {

    enum class Phase { PRE, POST, STOP }
    enum class Action { BLOCK, WARN }

    class Verdict(val action: Action, val message: String)

    private data class Snapshot(val rules: List<HookRule>, val status: HookRulesetStatus)

    private val lock = Any()
    private val pinnedDigests: Set<String> = when (val policy = options.trustPolicy) {
        is HookTrustPolicy.Pinned -> policy.digests.map { it.trim().lowercase() }.toSet()
        else -> emptySet()
    }

    @Volatile private var rules: List<HookRule> = emptyList()
    @Volatile private var currentStatus: HookRulesetStatus = HookRulesetStatus.Absent
    @Volatile private var trustedDigest: String? = null
    @Volatile private var seenDigest: String? = null
    private var hasLoaded = false
    private var loadedAtMs = 0L

    /** Current ruleset lifecycle state (for diagnostics and the P-29 UI). */
    val status: HookRulesetStatus get() = currentStatus

    /** SHA-256 digest of the last ruleset bytes read (null when absent). */
    val rulesetDigest: String? get() = seenDigest

    /** Hot path. Returns null when no PRE rule engages (the common case). */
    fun evaluatePre(toolName: String, argsJson: String): Verdict? =
        evaluate(Phase.PRE, toolName, argsJson)

    /** Post-execution feedback. Returns null when no POST rule engages. */
    fun evaluatePost(toolName: String, argsJson: String): Verdict? =
        evaluate(Phase.POST, toolName, argsJson)

    /**
     * [P-32 / ZC-RT-029] Stop hook: evaluated when the turn would finish
     * naturally. BLOCK refuses the stop; the engine allows at most
     * [StopHookPolicy.MAX_STOP_CONTINUATIONS] continuations per turn.
     */
    fun evaluateStop(contextText: String): Verdict? =
        evaluate(Phase.STOP, "", contextText)

    /**
     * Explicit user re-admission of the current ruleset content. Pins its
     * digest, forces a reload, and returns true when the file was readable
     * (a malformed file is still reported as Broken/fail-closed).
     */
    fun trustCurrentRuleset(): Boolean {
        val digest = when (val read = readHookRuleset(rulesetPath)) {
            is HookReadResult.Bytes -> hookSha256Hex(read.value)
            else -> return false
        }
        synchronized(lock) {
            trustedDigest = digest
            seenDigest = digest
            hasLoaded = false
            loadSnapshotLocked()
        }
        return currentStatus !is HookRulesetStatus.Untrusted
    }

    private fun evaluate(phase: Phase, toolName: String, argsJson: String): Verdict? {
        val snapshot = synchronized(lock) { loadSnapshotLocked() }
        return when (val state = snapshot.status) {
            HookRulesetStatus.Absent -> null
            is HookRulesetStatus.Untrusted -> hookBoundaryVerdict(
                phase,
                "Hook ruleset changed and is not trusted (digest " +
                    "${state.digest.take(HOOK_DIGEST_PREFIX_CHARS)}…): " +
                    "re-admit it before tools run.",
            )
            is HookRulesetStatus.Broken -> hookBrokenVerdict(phase, state)
            is HookRulesetStatus.Active ->
                matchRule(snapshot.rules, phase, toolName, argsJson)
        }
    }

    private fun matchRule(
        rules: List<HookRule>,
        phase: Phase,
        toolName: String,
        argsJson: String,
    ): Verdict? {
        val hay = argsJson.take(maxMatchInput).lowercase()
        return rules.firstOrNull { r ->
            r.phase == phase &&
                (r.tool == null || r.tool == toolName) &&
                (r.regex == null || r.regex.containsMatchIn(hay))
        }?.let { Verdict(it.action, it.message) }
    }

    private fun loadSnapshotLocked(): Snapshot {
        val now = clock()
        if (hasLoaded && now >= loadedAtMs && now - loadedAtMs <= reloadIntervalMs) {
            return Snapshot(rules, currentStatus)
        }
        hasLoaded = true
        loadedAtMs = now
        reloadLocked()
        return Snapshot(rules, currentStatus)
    }

    private fun reloadLocked() {
        when (val read = readHookRuleset(rulesetPath)) {
            HookReadResult.Absent -> {
                rules = emptyList()
                seenDigest = null
                currentStatus = HookRulesetStatus.Absent
            }
            is HookReadResult.Error -> applyBroken("cannot read ruleset: ${read.reason}")
            is HookReadResult.Bytes -> applyBytesLocked(read.value)
        }
    }

    private fun applyBytesLocked(bytes: ByteArray) {
        val digest = hookSha256Hex(bytes)
        seenDigest = digest
        if (!isTrusted(digest)) {
            rules = emptyList()
            currentStatus = HookRulesetStatus.Untrusted(digest, trustedDigest)
            logger.log(
                EngineLogger.Level.ERROR,
                "HookEngine",
                "ruleset digest ${digest.take(HOOK_DIGEST_PREFIX_CHARS)}… is not trusted — fail-closed",
            )
            return
        }
        val parsed = HookRulesetParser.parse(bytes.toString(Charsets.UTF_8))
        if (parsed.error != null) {
            applyBroken(parsed.error)
            return
        }
        rules = parsed.rules
        currentStatus = HookRulesetStatus.Active(digest, parsed.rules.size)
    }

    private fun applyBroken(reason: String) {
        rules = emptyList()
        val ignore = options.ignoreBrokenRules
        currentStatus = HookRulesetStatus.Broken(reason, ignore)
        val level = if (ignore) EngineLogger.Level.WARNING else EngineLogger.Level.ERROR
        val mode = if (ignore) "ignored by explicit flag" else "fail-closed"
        logger.log(level, "HookEngine", "ruleset invalid ($mode): $reason")
    }

    private fun isTrusted(digest: String): Boolean {
        val normalized = digest.trim().lowercase()
        return when (val policy = options.trustPolicy) {
            HookTrustPolicy.AllowAny -> true
            is HookTrustPolicy.Pinned -> normalized in pinnedDigests || normalized == trustedDigest
            HookTrustPolicy.TrustOnFirstLoad -> {
                val pinned = trustedDigest
                if (pinned == null) {
                    trustedDigest = normalized
                    true
                } else {
                    pinned == normalized
                }
            }
        }
    }
}

private const val HOOK_DIGEST_PREFIX_CHARS = 12
private const val HOOK_DEFAULT_MESSAGE = "hook engaged"

private data class HookRule(
    val tool: String?,
    val regex: Regex?,
    val action: HookEngine.Action,
    val phase: HookEngine.Phase,
    val message: String,
)

private sealed interface HookReadResult {
    data object Absent : HookReadResult
    data class Bytes(val value: ByteArray) : HookReadResult
    data class Error(val reason: String) : HookReadResult
}

private data class HookParseOutcome(val rules: List<HookRule>, val error: String?)

private class HookRulesetError(message: String) : RuntimeException(message)

private object HookRulesetParser {

    fun parse(text: String): HookParseOutcome {
        var parsed: List<HookRule>? = null
        var error: String? = null
        try {
            parsed = parseRulesOrThrow(text)
        } catch (e: JSONException) {
            error = "invalid JSON: ${e.message}"
        } catch (e: HookRulesetError) {
            error = e.message ?: "invalid ruleset"
        }
        return HookParseOutcome(parsed ?: emptyList(), error)
    }

    private fun parseRulesOrThrow(text: String): List<HookRule> {
        val root = JSONObject(text)
        val arr = root.optJSONArray("rules")
            ?: failRules("ruleset must contain a 'rules' array")
        val out = ArrayList<HookRule>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: failRules("rule[$i] must be an object")
            out.add(parseRule(o, i))
        }
        return out
    }

    private fun parseRule(o: JSONObject, index: Int): HookRule {
        val tool = optionalString(o, "tool", index)?.trim()?.lowercase()?.ifEmpty { null }
        val pattern = optionalString(o, "match", index)?.trim().orEmpty()
        val regex = if (pattern.isEmpty()) {
            null
        } else {
            runCatching { Regex(pattern.lowercase()) }.getOrElse {
                failRules("rule[$index] has invalid regex '$pattern': ${it.message}")
            }
        }
        val phase = parsePhase(optionalString(o, "phase", index), index)
        val action = parseAction(optionalString(o, "action", index), phase, index)
        val message = optionalString(o, "message", index)?.ifBlank { HOOK_DEFAULT_MESSAGE }
            ?: HOOK_DEFAULT_MESSAGE
        return HookRule(tool, regex, action, phase, message)
    }

    private fun parsePhase(raw: String?, index: Int): HookEngine.Phase =
        when (raw?.trim()?.lowercase()) {
            null, "", "pre" -> HookEngine.Phase.PRE
            "post" -> HookEngine.Phase.POST
            "stop" -> HookEngine.Phase.STOP
            else -> failRules("rule[$index] has unknown phase '$raw'")
        }

    private fun parseAction(
        raw: String?,
        phase: HookEngine.Phase,
        index: Int,
    ): HookEngine.Action = when (raw?.trim()?.lowercase()) {
        null, "", "warn" -> HookEngine.Action.WARN
        "block" -> if (phase == HookEngine.Phase.POST) HookEngine.Action.WARN else HookEngine.Action.BLOCK
        else -> failRules("rule[$index] has unknown action '$raw'")
    }

    private fun optionalString(o: JSONObject, key: String, index: Int): String? {
        if (!o.has(key) || o.isNull(key)) return null
        val value = o.opt(key)
        return if (value is String) {
            value
        } else {
            failRules("rule[$index] field '$key' must be a string")
        }
    }

    private fun failRules(message: String): Nothing = throw HookRulesetError(message)
}

private fun hookBoundaryVerdict(phase: HookEngine.Phase, message: String): HookEngine.Verdict =
    HookEngine.Verdict(
        if (phase == HookEngine.Phase.PRE || phase == HookEngine.Phase.STOP) {
            HookEngine.Action.BLOCK
        } else {
            HookEngine.Action.WARN
        },
        message,
    )

private fun hookBrokenVerdict(
    phase: HookEngine.Phase,
    state: HookRulesetStatus.Broken,
): HookEngine.Verdict {
    if (state.ignoredByFlag) {
        return HookEngine.Verdict(
            HookEngine.Action.WARN,
            "Hook ruleset ignored (broken): ${state.reason}",
        )
    }
    return hookBoundaryVerdict(
        phase,
        "Hook ruleset invalid — blocked (fail-closed): ${state.reason}",
    )
}

private fun readHookRuleset(path: String): HookReadResult {
    val file = File(path)
    return try {
        if (!file.exists()) {
            HookReadResult.Absent
        } else {
            HookReadResult.Bytes(file.readBytes())
        }
    } catch (e: IOException) {
        HookReadResult.Error(e.message ?: "I/O error")
    } catch (e: SecurityException) {
        HookReadResult.Error(e.message ?: "security error")
    }
}

private fun hookSha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }
