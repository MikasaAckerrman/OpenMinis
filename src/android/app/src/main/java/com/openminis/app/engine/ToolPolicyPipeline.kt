package com.openminis.app.engine

import com.openminis.app.tools.ToolExecutionResult

/**
 * [P-25] Explicit deny-first rule. Denials are evaluated before mode and
 * allowlist, so an explicit user/project deny can never be bypassed by
 * AUTO/EDIT/allowlist.
 */
data class ToolDenyRule(
    /** Canonical or alias tool name; null matches every tool. */
    val tool: String? = null,
    /** Normalized top-level field to inspect; null inspects whole args JSON. */
    val field: String? = null,
    val equals: String? = null,
    val contains: String? = null,
    val regex: Regex? = null,
    val reason: String = "Tool call is denied by tool policy.",
) {
    fun matches(call: NormalizedToolCall): Boolean {
        val toolMatches = tool == null ||
            ToolCapabilitiesCatalog.canonicalName(tool) == call.toolName
        val subject = if (toolMatches) subjectOf(call) else null
        return toolMatches && subject != null &&
            (equals == null || subject == equals) &&
            (contains == null || subject.contains(contains)) &&
            (regex == null || regex.containsMatchIn(subject))
    }

    private fun subjectOf(call: NormalizedToolCall): String? {
        val fieldName = field
        val value = fieldName?.let { f ->
            call.args?.takeIf { it.has(f) }?.opt(f)
        }
        return when {
            fieldName == null -> call.argsJson
            value == null -> null
            value is String -> value
            else -> ToolArgsNormalizer.canonicalJson(value)
        }
    }
}

/** A deny list plus explicit rules; [NONE] denies nothing. */
class ToolDenyPolicy(
    val deniedTools: Set<String> = emptySet(),
    val rules: List<ToolDenyRule> = emptyList(),
    val custom: ((NormalizedToolCall) -> String?)? = null,
) {
    private val deniedCanonical: Set<String> =
        deniedTools.map { ToolCapabilitiesCatalog.canonicalName(it) }.toSet()

    fun denial(call: NormalizedToolCall): String? {
        val listReason = if (call.toolName in deniedCanonical) {
            "Tool '${call.toolName}' is denied by the explicit deny list."
        } else {
            null
        }
        return listReason
            ?: rules.firstOrNull { it.matches(call) }?.reason
            ?: custom?.invoke(call)
    }

    companion object {
        val NONE = ToolDenyPolicy()
    }
}

/**
 * Hook verdict consumed after mode/approval. [feedback] carries the separate
 * hook-feedback attachments; [message] remains the legacy warning text used
 * for block reasons and old callers (P-26).
 */
data class ToolHookResult(
    val blocked: Boolean = false,
    val message: String? = null,
    val feedback: List<HookFeedbackAttachment> = emptyList(),
)

fun interface ToolHookEvaluator {
    suspend fun evaluate(call: NormalizedToolCall): ToolHookResult?

    companion object {
        val NONE = ToolHookEvaluator { null }
    }
}

sealed interface ToolPolicyOutcome {
    data class Allowed(
        val call: NormalizedToolCall,
        val result: ToolExecutionResult,
        val hookMessage: String? = null,
        /** [P-26] Separate hook-feedback channel — never folded into result.output. */
        val hookFeedback: List<HookFeedbackAttachment> = emptyList(),
    ) : ToolPolicyOutcome

    data class Denied(
        val call: NormalizedToolCall,
        val reason: String,
        /** [P-27] Stable structured error code for the denial class. */
        val errorCode: ToolErrorCode = ToolErrorCode.POLICY_DENIED,
    ) : ToolPolicyOutcome

    data class ApprovalRequired(
        val call: NormalizedToolCall,
        val reason: String,
        /** [P-27] Stable structured error code for an approval wait. */
        val errorCode: ToolErrorCode = ToolErrorCode.APPROVAL_REQUIRED,
    ) : ToolPolicyOutcome
}

/**
 * [P-25] The single pipeline order:
 *
 *   Normalize → Deny → Mode/Approval → Hook → Execute
 *
 * The [NormalizedToolCall] produced in step 1 is the exact object passed to
 * deny, permission, hook and executor. Deny runs before mode/allowlist;
 * hook runs only after mode/approval allows; blocked hooks never execute.
 *
 * UI integration (wiring ChatViewModel calls onto this pipeline) is P-29;
 * the engine path already normalizes before its checks/executor.
 */
class ToolPolicyPipeline(
    private val gate: DefaultPermissionGate,
    private val hooks: ToolHookEvaluator = ToolHookEvaluator.NONE,
    /** [P-26] Optional full-text store for over-cap hook feedback (P-29 wiring). */
    private val hookArtifactStore: ((String) -> String?)? = null,
    /** [P-52] Executable PermissionRequest hooks evaluated on GateDecision.Ask. */
    private val executableHooks: HookRuntime = HookRuntime.NONE,
) {
    suspend fun run(
        toolName: String,
        rawArgsJson: String,
        hookContext: HookContext? = null,
        execute: suspend (NormalizedToolCall) -> ToolExecutionResult,
    ): ToolPolicyOutcome {
        val call = gate.normalize(toolName, rawArgsJson)
        val denyReason = if (call.valid) gate.denyReason(call) else null
        return when {
            !call.valid -> ToolPolicyOutcome.Denied(
                call,
                call.error ?: "Malformed JSON arguments",
                errorCode = ToolErrorCode.INVALID_ARGUMENTS,
            )
            denyReason != null -> ToolPolicyOutcome.Denied(call, denyReason)
            else -> {
                val decision = gate.checkMode(call)
                when (decision) {
                    is GateDecision.Deny ->
                        ToolPolicyOutcome.Denied(call, decision.reason)
                    is GateDecision.Ask ->
                        askOutcome(call, hookContext, execute)
                    GateDecision.Allow -> {
                        val hook = hooks.evaluate(call)
                        if (hook?.blocked == true) {
                            ToolPolicyOutcome.Denied(
                                call,
                                "Blocked by user hook: ${hook.message ?: "no reason given"}",
                                errorCode = ToolErrorCode.POLICY_DENIED,
                            )
                        } else {
                            val result = execute(call)
                            ToolPolicyOutcome.Allowed(
                                call = call,
                                result = result,
                                hookMessage = hook?.message,
                                hookFeedback = feedbackOf(hook),
                            )
                        }
                    }
                }
            }
        }
    }

    @Suppress("ReturnCount")
    private suspend fun askOutcome(
        call: NormalizedToolCall,
        hookContext: HookContext?,
        execute: suspend (NormalizedToolCall) -> ToolExecutionResult,
    ): ToolPolicyOutcome {
        val permission = if (hookContext == null) {
            HookEventOutcome.NONE
        } else {
            executableHooks.permissionRequest(
                context = hookContext,
                reason = "Approval required for '${call.toolName}'.",
                requestId = "perm:${call.toolName}:${call.argsJson.hashCode()}",
                toolName = call.toolName,
                argsJson = call.argsJson,
            )
        }
        if (permission.denied) {
            return ToolPolicyOutcome.Denied(
                call,
                permission.reason ?: "Blocked by PermissionRequest hook",
                ToolErrorCode.POLICY_DENIED,
            )
        }
        val allowed = permission.permissionDecision == HookPermissionDecision.ALLOW
        if (!allowed) {
            return ToolPolicyOutcome.ApprovalRequired(
                call,
                "Approval required for '${call.toolName}'.",
            )
        }
        val effectiveCall = when (val updated = permission.updatedInput) {
            null -> call
            else -> when (val checked = recheckUpdated(call, updated)) {
                is UpdatedCheck.Rejected -> return checked.outcome
                is UpdatedCheck.Allowed -> checked.call
            }
        }
        // [P-52 R2] The legacy hooks still gate an approved call before it runs.
        val hook = hooks.evaluate(effectiveCall)
        if (hook?.blocked == true) {
            return ToolPolicyOutcome.Denied(
                effectiveCall,
                "Blocked by user hook: ${hook.message ?: "no reason given"}",
                ToolErrorCode.POLICY_DENIED,
            )
        }
        val result = execute(effectiveCall)
        return ToolPolicyOutcome.Allowed(
            call = effectiveCall,
            result = result,
            hookMessage = hookMessages(permission.systemMessage, hook?.message),
            hookFeedback = permissionFeedback(permission) + feedbackOf(hook),
        )
    }

    private sealed interface UpdatedCheck {
        data class Allowed(val call: NormalizedToolCall) : UpdatedCheck
        data class Rejected(val outcome: ToolPolicyOutcome) : UpdatedCheck
    }

    /**
     * [P-52 R1] A PermissionRequest hook may rewrite the input; the rewrite
     * is re-evaluated through deny and mode/approval so it cannot bypass a
     * deny rule or silently turn a still-required approval into execution.
     */
    @Suppress("ReturnCount")
    private fun recheckUpdated(call: NormalizedToolCall, updated: String): UpdatedCheck {
        val normalized = gate.normalize(call.toolName, updated)
        if (!normalized.valid) {
            return UpdatedCheck.Rejected(
                ToolPolicyOutcome.Denied(
                    call,
                    normalized.error ?: "Invalid PermissionRequest updatedInput",
                    ToolErrorCode.INVALID_ARGUMENTS,
                ),
            )
        }
        gate.denyReason(normalized)?.let { reason ->
            return UpdatedCheck.Rejected(
                ToolPolicyOutcome.Denied(normalized, reason, ToolErrorCode.POLICY_DENIED),
            )
        }
        return when (val recheck = gate.checkMode(normalized)) {
            is GateDecision.Deny -> UpdatedCheck.Rejected(
                ToolPolicyOutcome.Denied(normalized, recheck.reason, ToolErrorCode.POLICY_DENIED),
            )
            GateDecision.Ask -> UpdatedCheck.Rejected(
                ToolPolicyOutcome.ApprovalRequired(
                    normalized,
                    "Approval required for '${normalized.toolName}' after updatedInput.",
                ),
            )
            GateDecision.Allow -> UpdatedCheck.Allowed(normalized)
        }
    }

    private fun hookMessages(permission: String?, legacy: String?): String? =
        listOfNotNull(
            permission?.takeIf { it.isNotBlank() },
            legacy?.takeIf { it.isNotBlank() },
        ).joinToString("\n").ifEmpty { null }

    private fun permissionFeedback(outcome: HookEventOutcome): List<HookFeedbackAttachment> {
        if (outcome.additionalContext.isEmpty()) return emptyList()
        val items = outcome.additionalContext.map {
            HookFeedbackCap.single(it, HookFeedbackPhase.PRE, HookEngine.Action.WARN)
        }
        return HookFeedbackCap.all(items, hookArtifactStore)
    }

    private fun feedbackOf(hook: ToolHookResult?): List<HookFeedbackAttachment> {
        if (hook == null) return emptyList()
        return when {
            hook.feedback.isNotEmpty() -> HookFeedbackCap.all(hook.feedback, hookArtifactStore)
            hook.message != null -> listOf(
                HookFeedbackCap.single(
                    hook.message,
                    HookFeedbackPhase.PRE,
                    store = hookArtifactStore,
                ),
            )
            else -> emptyList()
        }
    }
}
