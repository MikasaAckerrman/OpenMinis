package com.openminis.app.engine

import com.openminis.app.logging.SecretRedaction
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * [P-26] Hook trust policy for the ruleset file. Hooks can block tools, so
 * an untrusted replacement must never take effect silently.
 *
 *  - [TrustOnFirstLoad] pins the first readable digest in this engine and
 *    rejects any later content change until [HookEngine.trustCurrentRuleset]
 *    explicitly re-admits it (the P-29 UI surfaces that confirmation).
 *    [P-52] Executable hooks are stricter: they also require an explicit
 *    admission (this call or a digest persisted in [HookEngineOptions.trustStorePath]).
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
    /**
     * [P-52] Optional path of the SHA-256 trust store for executable hooks.
     * A digest recorded here by [HookEngine.trustCurrentRuleset] stays
     * admitted across process restarts; absent means in-memory admission.
     */
    val trustStorePath: String? = null,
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
 * [P-52] The same trusted file may also declare executable hooks
 * (`enabled`, `events`, `timeoutMs`, `maxOutputBytes`); this class owns the
 * single trusted parse/reload snapshot and exposes it through
 * [executableSnapshot]. See [HookConfigParser] and [HookRuntime].
 *
 * Safety contract [P-26] + [P-52]:
 *  - Fail-closed: a present but malformed/invalid ruleset blocks PRE calls
 *    (a POST verdict is a warning). An explicit [HookEngineOptions.ignoreBrokenRules]
 *    flag degrades the failure to a warning — never silently to an empty list.
 *  - Digest/trust: reload re-hashes the file content on every interval
 *    (SHA-256, not mtime:length), so a same-mtime/same-length substitution
 *    is still detected; a changed digest is rejected unless trusted.
 *  - Executable hooks need explicit trust: trust-on-first-load admits legacy
 *    rules (P-26 compatibility) but leaves executable hooks pending until
 *    [trustCurrentRuleset] records the digest (persistently when a trust store
 *    path is configured).
 *  - A missing ruleset is [HookRulesetStatus.Absent] and means "no hooks",
 *    not "broken".
 */
@Suppress("TooManyFunctions", "ReturnCount")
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

    private data class Snapshot(
        val rules: List<HookRule>,
        val executable: ExecutableHooksConfig,
        val status: HookRulesetStatus,
    )

    private val lock = Any()
    private val pinnedDigests: Set<String> = when (val policy = options.trustPolicy) {
        is HookTrustPolicy.Pinned -> policy.digests.map { it.trim().lowercase() }.toSet()
        else -> emptySet()
    }
    private val persistedTrusted: MutableSet<String> = LinkedHashSet()

    @Volatile private var rules: List<HookRule> = emptyList()
    @Volatile private var executable: ExecutableHooksConfig = ExecutableHooksConfig.empty()
    @Volatile private var currentStatus: HookRulesetStatus = HookRulesetStatus.Absent
    @Volatile private var trustedDigest: String? = null
    @Volatile private var explicitTrustedDigest: String? = null
    @Volatile private var seenDigest: String? = null
    private var hasLoaded = false
    private var loadedAtMs = 0L

    init {
        loadPersistedTrust()
    }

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
     * [P-52] Trusted executable-hooks snapshot for [HookRuntime]. `config` is
     * null when the ruleset is absent/broken/untrusted/disabled; a non-null
     * [ExecutableHookSnapshot.boundaryMessage] means controlling events must
     * fail closed (malformed or untrusted ruleset, or pending explicit trust).
     */
    fun executableSnapshot(): ExecutableHookSnapshot {
        val snapshot = synchronized(lock) { loadSnapshotLocked() }
        return when (val state = snapshot.status) {
            HookRulesetStatus.Absent ->
                ExecutableHookSnapshot(state, null)
            is HookRulesetStatus.Untrusted ->
                ExecutableHookSnapshot(
                    state,
                    null,
                    boundaryMessage = "Hook ruleset changed and is not trusted (digest " +
                        "${state.digest.take(HOOK_DIGEST_PREFIX_CHARS)}…): " +
                        "re-admit it before tools run.",
                )
            is HookRulesetStatus.Broken ->
                ExecutableHookSnapshot(
                    state,
                    null,
                    boundaryMessage = if (state.ignoredByFlag) {
                        null
                    } else {
                        "Hook ruleset invalid — blocked (fail-closed): ${state.reason}"
                    },
                )
            is HookRulesetStatus.Active -> executableActiveSnapshot(state, snapshot.executable)
        }
    }

    private fun executableActiveSnapshot(
        status: HookRulesetStatus.Active,
        config: ExecutableHooksConfig,
    ): ExecutableHookSnapshot {
        if (!config.enabled || !config.hasHooks) {
            return ExecutableHookSnapshot(status, config)
        }
        if (!isExecutableDigestTrusted(status.digest)) {
            return ExecutableHookSnapshot(
                status = status,
                config = null,
                boundaryMessage = "Executable hooks are not trusted yet (digest " +
                    "${status.digest.take(HOOK_DIGEST_PREFIX_CHARS)}…): " +
                    "re-admit the ruleset before tools run.",
                pendingTrust = true,
            )
        }
        return ExecutableHookSnapshot(status, config)
    }

    /**
     * Explicit user re-admission of the current ruleset content. Pins its
     * digest, forces a reload, persists it when a trust store is configured,
     * and returns true when the file was readable (a malformed file is still
     * reported as Broken/fail-closed).
     */
    fun trustCurrentRuleset(): Boolean {
        val digest = when (val read = readHookRuleset(rulesetPath)) {
            is HookReadResult.Bytes -> hookSha256Hex(read.value)
            else -> return false
        }
        synchronized(lock) {
            trustedDigest = digest
            explicitTrustedDigest = digest
            persistTrusted(digest)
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
            return Snapshot(rules, executable, currentStatus)
        }
        hasLoaded = true
        loadedAtMs = now
        reloadLocked()
        return Snapshot(rules, executable, currentStatus)
    }

    private fun reloadLocked() {
        when (val read = readHookRuleset(rulesetPath)) {
            HookReadResult.Absent -> {
                rules = emptyList()
                executable = ExecutableHooksConfig.empty()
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
            executable = ExecutableHooksConfig.empty()
            currentStatus = HookRulesetStatus.Untrusted(digest, trustedDigest)
            logger.log(
                EngineLogger.Level.ERROR,
                "HookEngine",
                "ruleset digest ${digest.take(HOOK_DIGEST_PREFIX_CHARS)}… is not trusted — fail-closed",
            )
            return
        }
        val parsed = HookConfigParser.parse(bytes.toString(Charsets.UTF_8))
        if (parsed.error != null) {
            applyBroken(parsed.error)
            return
        }
        rules = parsed.rules
        executable = parsed.executable
        currentStatus = HookRulesetStatus.Active(
            digest,
            parsed.rules.size + parsed.executable.hookCount,
        )
    }

    private fun applyBroken(reason: String) {
        rules = emptyList()
        executable = ExecutableHooksConfig.empty()
        val ignore = options.ignoreBrokenRules
        val clean = SecretRedaction.mask(reason)
        currentStatus = HookRulesetStatus.Broken(clean, ignore)
        val level = if (ignore) EngineLogger.Level.WARNING else EngineLogger.Level.ERROR
        val mode = if (ignore) "ignored by explicit flag" else "fail-closed"
        logger.log(level, "HookEngine", "ruleset invalid ($mode): $clean")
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

    private fun isExecutableDigestTrusted(digest: String): Boolean {
        val normalized = digest.trim().lowercase()
        if (options.trustPolicy is HookTrustPolicy.AllowAny) return true
        if (normalized == explicitTrustedDigest) return true
        if (normalized in pinnedDigests) return true
        synchronized(persistedTrusted) {
            if (normalized in persistedTrusted) return true
        }
        return false
    }

    private fun loadPersistedTrust() {
        val path = options.trustStorePath ?: return
        val file = File(path)
        try {
            if (!file.isFile) return
            val lines = file.readLines(Charsets.UTF_8)
            synchronized(persistedTrusted) {
                for (line in lines.takeLast(MAX_TRUST_STORE_ENTRIES)) {
                    val candidate = line.trim().lowercase()
                    if (HOOK_DIGEST_PATTERN.matches(candidate)) {
                        persistedTrusted.add(candidate)
                    }
                }
            }
        } catch (e: IOException) {
            logger.log(
                EngineLogger.Level.WARNING,
                "HookEngine",
                "cannot read hook trust store: ${e.message}",
            )
        } catch (e: SecurityException) {
            logger.log(
                EngineLogger.Level.WARNING,
                "HookEngine",
                "cannot read hook trust store: ${e.message}",
            )
        }
    }

    private fun persistTrusted(digest: String) {
        val path = options.trustStorePath ?: return
        val snapshot: List<String>
        synchronized(persistedTrusted) {
            persistedTrusted.remove(digest)
            persistedTrusted.add(digest)
            while (persistedTrusted.size > MAX_TRUST_STORE_ENTRIES) {
                val oldest = persistedTrusted.firstOrNull() ?: break
                persistedTrusted.remove(oldest)
            }
            snapshot = persistedTrusted.toList()
        }
        val file = File(path)
        try {
            file.parentFile?.mkdirs()
            file.writeText(snapshot.joinToString("\n") + "\n", Charsets.UTF_8)
        } catch (e: IOException) {
            logger.log(
                EngineLogger.Level.WARNING,
                "HookEngine",
                "cannot write hook trust store: ${e.message}",
            )
        } catch (e: SecurityException) {
            logger.log(
                EngineLogger.Level.WARNING,
                "HookEngine",
                "cannot write hook trust store: ${e.message}",
            )
        }
    }
}

private const val HOOK_DIGEST_PREFIX_CHARS = 12
private const val MAX_TRUST_STORE_ENTRIES = 32
private val HOOK_DIGEST_PATTERN = Regex("^[0-9a-f]{64}$")

private sealed interface HookReadResult {
    data object Absent : HookReadResult
    data class Bytes(val value: ByteArray) : HookReadResult
    data class Error(val reason: String) : HookReadResult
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
