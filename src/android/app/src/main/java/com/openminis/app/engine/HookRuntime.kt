package com.openminis.app.engine

import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * [P-52] Executable hook runtime: matches configured hooks for the seven
 * events, invokes [HookProcessRunner], parses JSON stdin/stdout and merges
 * verdicts per event. Config and trust come from [HookEngine] through
 * [configSource] (production: ToolHooks -> HookEngine.executableSnapshot()).
 *
 * Fail-closed boundaries:
 *  - untrusted/broken ruleset or executable hooks pending explicit trust
 *    blocks PreToolUse / PermissionRequest / UserPromptSubmit;
 *  - PreToolUse hook failures apply `onError` (default allow, ZCode contract);
 *  - every hook-originated text is redacted before it reaches context/logs.
 */
@Suppress(
    "TooGenericExceptionCaught",
    "InstanceOfCheckForException",
    "TooManyFunctions",
    "LongParameterList",
    "ReturnCount",
)
class HookRuntime(
    private val configSource: () -> ExecutableHookSnapshot = {
        ExecutableHookSnapshot(HookRulesetStatus.Absent, null)
    },
    private val processRunner: HookProcessRunner = HookProcessRunner.NONE,
    private val clock: () -> Long = System::currentTimeMillis,
    private val logWarning: (String) -> Unit = {},
) {

    private val startedSessions: MutableSet<String> = ConcurrentHashMap.newKeySet()

    suspend fun sessionStart(
        context: HookContext,
        source: String = "startup",
        model: String? = context.model,
    ): HookEventOutcome {
        if (!startedSessions.add(context.sessionId)) return HookEventOutcome.NONE
        val payload = HookPayloads.sessionStart(context, source, model, clock())
        return runEvent(HookEvent.SESSION_START, listOf(source), context, payload)
    }

    suspend fun userPromptSubmit(
        context: HookContext,
        prompt: String,
        attachmentsSummary: String? = null,
    ): HookEventOutcome {
        val payload = HookPayloads.userPromptSubmit(
            context,
            prompt,
            attachmentsSummary,
            clock(),
        )
        return runEvent(HookEvent.USER_PROMPT_SUBMIT, emptyList(), context, payload)
    }

    suspend fun preToolUse(
        context: HookContext,
        toolName: String,
        toolCallId: String,
        argsJson: String,
    ): HookEventOutcome {
        val payload = HookPayloads.preToolUse(context, toolName, toolCallId, argsJson, clock())
        return runEvent(
            HookEvent.PRE_TOOL_USE,
            toolMatchValues(toolName),
            context,
            payload,
        )
    }

    suspend fun permissionRequest(
        context: HookContext,
        reason: String,
        requestId: String,
        toolName: String,
        argsJson: String,
        permissionSuggestions: List<String> = emptyList(),
    ): HookEventOutcome {
        val payload = HookPayloads.permissionRequest(
            context,
            reason,
            requestId,
            toolName,
            argsJson,
            permissionSuggestions,
            clock(),
        )
        return runEvent(
            HookEvent.PERMISSION_REQUEST,
            toolMatchValues(toolName),
            context,
            payload,
        )
    }

    suspend fun postToolUse(
        context: HookContext,
        toolName: String,
        toolCallId: String,
        argsJson: String,
        toolResponse: String,
        artifactRefs: List<String> = emptyList(),
    ): HookEventOutcome {
        val payload = HookPayloads.postToolUse(
            context,
            toolName,
            toolCallId,
            argsJson,
            toolResponse,
            artifactRefs,
            clock(),
        )
        return runEvent(
            HookEvent.POST_TOOL_USE,
            toolMatchValues(toolName),
            context,
            payload,
        )
    }

    suspend fun postToolUseFailure(
        context: HookContext,
        toolName: String,
        toolCallId: String,
        argsJson: String,
        errorMessage: String,
        errorType: String,
        isInterrupt: Boolean,
    ): HookEventOutcome {
        val payload = HookPayloads.postToolUseFailure(
            context,
            toolName,
            toolCallId,
            argsJson,
            errorMessage,
            errorType,
            isInterrupt,
            clock(),
        )
        return runEvent(
            HookEvent.POST_TOOL_USE_FAILURE,
            toolMatchValues(toolName),
            context,
            payload,
        )
    }

    suspend fun stop(
        context: HookContext,
        responseText: String,
        stopHookActive: Boolean,
        toolCallCount: Int,
    ): HookEventOutcome {
        val payload = HookPayloads.stop(
            context,
            responseText,
            stopHookActive,
            toolCallCount,
            clock(),
        )
        return runEvent(HookEvent.STOP, emptyList(), context, payload)
    }

    internal fun resetStartedSessionsForTest() {
        startedSessions.clear()
    }

    /** [P-52] Drop the SessionStart marker so a recreated session starts fresh. */
    fun forgetSession(sessionId: String) {
        startedSessions.remove(sessionId)
    }

    private suspend fun runEvent(
        event: HookEvent,
        matchValues: List<String>,
        context: HookContext,
        payload: JSONObject,
    ): HookEventOutcome {
        val snapshot = configSource()
        val config = snapshot.config
        if (config == null) {
            return boundaryOutcome(event, snapshot.boundaryMessage)
        }
        if (!config.enabled || !config.hasHooks) return HookEventOutcome.NONE
        val hooks = ArrayList<ExecutableHook>()
        for (matcher in config.matchersFor(event)) {
            if (!matcher.matches(matchValues)) continue
            for (hook in matcher.hooks) {
                if (hook.enabled) hooks.add(hook)
            }
        }
        if (hooks.isEmpty()) return HookEventOutcome.NONE
        // The hook process is still untrusted input: mask credentials in the
        // serialized payload before writing it to stdin. SecretRedaction masks
        // only secret spans with `***`, which keeps the JSON valid.
        val stdin = HookRedaction.redact(payload.toString()) + "\n"
        val outcomes = ArrayList<HookEventOutcome>(hooks.size)
        val diagnostics = ArrayList<String>()
        for (hook in hooks) {
            val partial = runOne(event, hook, config, context, stdin)
            partial.outcome?.let { outcomes.add(it) }
            diagnostics.addAll(partial.diagnostics)
        }
        val merged = merge(event, outcomes, diagnostics)
        for (note in merged.diagnostics.take(MAX_LOGGED_DIAGNOSTICS)) logWarning(note)
        return merged
    }

    private suspend fun runOne(
        event: HookEvent,
        hook: ExecutableHook,
        config: ExecutableHooksConfig,
        context: HookContext,
        stdin: String,
    ): HookPartial {
        val request = HookProcessRequest(
            type = hook.type,
            command = hook.command,
            args = hook.args,
            shell = hook.shell,
            stdin = stdin,
            timeoutMs = hook.timeoutMs,
            maxOutputBytes = config.maxOutputBytes,
            env = HookPayloads.envFor(context, event),
            cwd = context.cwd,
        )
        val result = try {
            processRunner.run(request)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            HookProcessResult.failed(
                "hook runner error: ${e.message ?: e.javaClass.simpleName}",
            )
        }
        return evaluateResult(event, hook, result)
    }

    private fun evaluateResult(
        event: HookEvent,
        hook: ExecutableHook,
        result: HookProcessResult,
    ): HookPartial {
        if (result.timedOut) return failure(event, hook, "hook timed out after ${hook.timeoutMs}ms")
        if (result.failed) return failure(event, hook, result.failure ?: "hook failed to start")
        return when (result.exitCode) {
            0 -> evaluateExitZero(event, hook, result)
            2 -> blockExit(event, result)
            else -> failure(
                event,
                hook,
                "hook exited with code ${result.exitCode}${stderrSuffix(result.stderr)}",
            )
        }
    }

    private fun evaluateExitZero(
        event: HookEvent,
        hook: ExecutableHook,
        result: HookProcessResult,
    ): HookPartial {
        val trimmed = result.stdout.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) {
            val notes = ArrayList<String>()
            if (trimmed.isNotEmpty()) {
                notes.add(
                    "hook stdout is not JSON: " +
                        HookRedaction.redact(trimmed.take(HOOK_PREVIEW_CHARS)),
                )
            }
            if (result.stderr.isNotBlank()) {
                notes.add(
                    "hook stderr: " +
                        HookRedaction.redact(result.stderr.trim().take(HOOK_STDERR_PREVIEW_CHARS)),
                )
            }
            return HookPartial(null, notes)
        }
        val parsed = HookOutputParser.parse(event, trimmed)
        if (parsed.error != null) return failure(event, hook, parsed.error)
        return HookPartial(parsed.outcome, parsed.diagnostics)
    }

    private fun failure(
        event: HookEvent,
        hook: ExecutableHook,
        message: String,
    ): HookPartial {
        val clean = HookRedaction.redact(message).take(HOOK_STDERR_PREVIEW_CHARS)
        val diagnostics = listOf(clean)
        if (event == HookEvent.PRE_TOOL_USE && hook.onError == HookOnError.DENY) {
            val reason = "PreToolUse hook failed and its onError is \"deny\": $clean"
            return HookPartial(
                HookEventOutcome(
                    blocked = true,
                    reason = reason,
                    permissionDecision = HookPermissionDecision.DENY,
                    diagnostics = diagnostics,
                ),
                diagnostics,
            )
        }
        return HookPartial(null, diagnostics)
    }

    private fun blockExit(event: HookEvent, result: HookProcessResult): HookPartial {
        val raw = result.stderr.ifBlank { result.stdout }.trim()
            .ifEmpty { "hook blocked (exit 2)" }
        val clean = HookRedaction.redact(raw).take(HOOK_STDERR_PREVIEW_CHARS)
        val note = "${event.wireName} hook blocked: ${clean.take(HOOK_PREVIEW_CHARS)}"
        val outcome = when (event) {
            HookEvent.PRE_TOOL_USE -> HookEventOutcome(
                blocked = true,
                reason = "PreToolUse hook blocked: $clean",
                permissionDecision = HookPermissionDecision.DENY,
                diagnostics = listOf(note),
            )
            HookEvent.PERMISSION_REQUEST -> HookEventOutcome(
                blocked = true,
                reason = "PermissionRequest hook denied: $clean",
                permissionDecision = HookPermissionDecision.DENY,
                diagnostics = listOf(note),
            )
            HookEvent.USER_PROMPT_SUBMIT -> HookEventOutcome(
                blocked = true,
                reason = "UserPromptSubmit hook blocked: $clean",
                diagnostics = listOf(note),
            )
            HookEvent.STOP -> HookEventOutcome(
                blocked = false,
                reason = clean,
                additionalContext = listOf(clean),
                stopContinue = true,
                diagnostics = listOf(note),
            )
            HookEvent.SESSION_START,
            HookEvent.POST_TOOL_USE,
            HookEvent.POST_TOOL_USE_FAILURE -> HookEventOutcome(
                blocked = true,
                reason = clean,
                diagnostics = listOf(note),
            )
        }
        return HookPartial(outcome, listOf(note))
    }

    private fun boundaryOutcome(event: HookEvent, message: String?): HookEventOutcome {
        if (message == null) return HookEventOutcome.NONE
        val notes = listOf(message)
        return when (event) {
            HookEvent.PRE_TOOL_USE -> HookEventOutcome(
                blocked = true,
                reason = message,
                permissionDecision = HookPermissionDecision.DENY,
                diagnostics = notes,
            )
            HookEvent.PERMISSION_REQUEST -> HookEventOutcome(
                blocked = true,
                reason = message,
                permissionDecision = HookPermissionDecision.DENY,
                diagnostics = notes,
            )
            HookEvent.USER_PROMPT_SUBMIT -> HookEventOutcome(
                blocked = true,
                reason = message,
                diagnostics = notes,
            )
            HookEvent.SESSION_START,
            HookEvent.POST_TOOL_USE,
            HookEvent.POST_TOOL_USE_FAILURE,
            HookEvent.STOP -> HookEventOutcome(diagnostics = notes)
        }
    }

    private fun merge(
        event: HookEvent,
        outcomes: List<HookEventOutcome>,
        diagnostics: List<String>,
    ): HookEventOutcome {
        val contexts = outcomes.flatMap { it.additionalContext }
        val notes = diagnostics + outcomes.flatMap { it.diagnostics }
        val system = outcomes.firstNotNullOfOrNull { it.systemMessage }
        val updated = outcomes.firstNotNullOfOrNull { it.updatedInput }
        if (outcomes.isEmpty()) {
            return HookEventOutcome(diagnostics = notes)
        }
        return when (event) {
            HookEvent.PRE_TOOL_USE -> mergePreToolUse(outcomes, contexts, system, updated, notes)
            HookEvent.PERMISSION_REQUEST ->
                mergePermissionRequest(outcomes, contexts, system, updated, notes)
            HookEvent.STOP -> mergeStop(outcomes, contexts, system, notes)
            HookEvent.SESSION_START,
            HookEvent.USER_PROMPT_SUBMIT,
            HookEvent.POST_TOOL_USE,
            HookEvent.POST_TOOL_USE_FAILURE ->
                mergeBlocking(outcomes, contexts, system, notes)
        }
    }

    private fun mergePreToolUse(
        outcomes: List<HookEventOutcome>,
        contexts: List<String>,
        system: String?,
        updated: String?,
        notes: List<String>,
    ): HookEventOutcome {
        val deny = outcomes.firstOrNull {
            it.denied || it.permissionDecision == HookPermissionDecision.DENY
        }
        val ask = outcomes.firstOrNull { it.permissionDecision == HookPermissionDecision.ASK }
        val allow = outcomes.firstOrNull { it.permissionDecision == HookPermissionDecision.ALLOW }
        val decision = when {
            deny != null -> HookPermissionDecision.DENY
            ask != null -> HookPermissionDecision.ASK
            allow != null -> HookPermissionDecision.ALLOW
            else -> HookPermissionDecision.NONE
        }
        val blockedHook = outcomes.firstOrNull { it.blocked }
        val reason = deny?.reason ?: ask?.reason ?: blockedHook?.reason
        return HookEventOutcome(
            blocked = decision == HookPermissionDecision.DENY || blockedHook != null,
            reason = reason,
            permissionDecision = decision,
            updatedInput = updated,
            additionalContext = contexts,
            systemMessage = system,
            diagnostics = notes,
        )
    }

    private fun mergePermissionRequest(
        outcomes: List<HookEventOutcome>,
        contexts: List<String>,
        system: String?,
        updated: String?,
        notes: List<String>,
    ): HookEventOutcome {
        val deny = outcomes.firstOrNull {
            it.denied || it.permissionDecision == HookPermissionDecision.DENY
        }
        val allow = outcomes.firstOrNull { it.permissionDecision == HookPermissionDecision.ALLOW }
        val blockedHook = outcomes.firstOrNull { it.blocked }
        val decision = when {
            deny != null -> HookPermissionDecision.DENY
            allow != null -> HookPermissionDecision.ALLOW
            else -> HookPermissionDecision.NONE
        }
        return HookEventOutcome(
            blocked = deny != null || blockedHook != null,
            reason = deny?.reason ?: blockedHook?.reason,
            permissionDecision = decision,
            updatedInput = updated,
            additionalContext = contexts,
            systemMessage = system,
            diagnostics = notes,
        )
    }

    private fun mergeStop(
        outcomes: List<HookEventOutcome>,
        contexts: List<String>,
        system: String?,
        notes: List<String>,
    ): HookEventOutcome {
        val cont = outcomes.firstOrNull { it.stopContinue }
        val feedback = cont?.reason
        val contextOut = if (cont != null && contexts.isEmpty() && !feedback.isNullOrBlank()) {
            listOf(feedback)
        } else {
            contexts
        }
        return HookEventOutcome(
            reason = feedback ?: outcomes.firstNotNullOfOrNull { it.reason },
            additionalContext = contextOut,
            stopContinue = cont != null,
            systemMessage = system,
            diagnostics = notes,
        )
    }

    private fun mergeBlocking(
        outcomes: List<HookEventOutcome>,
        contexts: List<String>,
        system: String?,
        notes: List<String>,
    ): HookEventOutcome {
        val blocked = outcomes.firstOrNull { it.blocked }
        return HookEventOutcome(
            blocked = blocked != null,
            reason = blocked?.reason ?: outcomes.firstNotNullOfOrNull { it.reason },
            additionalContext = contexts,
            systemMessage = system,
            diagnostics = notes,
        )
    }

    private fun toolMatchValues(toolName: String): List<String> {
        val canonical = ToolCapabilitiesCatalog.canonicalName(toolName)
        return if (canonical == toolName) listOf(toolName) else listOf(toolName, canonical)
    }

    private fun stderrSuffix(stderr: String): String {
        if (stderr.isBlank()) return ""
        val clean = HookRedaction.redact(stderr.trim()).take(HOOK_STDERR_PREVIEW_CHARS)
        return ": $clean"
    }

    companion object {
        private const val MAX_LOGGED_DIAGNOSTICS = 8

        val NONE = HookRuntime()
    }
}

private data class HookPartial(
    val outcome: HookEventOutcome?,
    val diagnostics: List<String>,
)
