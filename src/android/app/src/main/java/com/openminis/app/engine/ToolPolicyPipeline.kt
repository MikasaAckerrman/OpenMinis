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

/** Minimal hook verdict consumed after mode/approval — runtime is P-26. */
data class ToolHookResult(
    val blocked: Boolean = false,
    val message: String? = null,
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
    ) : ToolPolicyOutcome

    data class Denied(
        val call: NormalizedToolCall,
        val reason: String,
    ) : ToolPolicyOutcome

    data class ApprovalRequired(
        val call: NormalizedToolCall,
        val reason: String,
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
) {
    suspend fun run(
        toolName: String,
        rawArgsJson: String,
        execute: suspend (NormalizedToolCall) -> ToolExecutionResult,
    ): ToolPolicyOutcome {
        val call = gate.normalize(toolName, rawArgsJson)
        val denyReason = if (call.valid) gate.denyReason(call) else null
        return when {
            !call.valid -> ToolPolicyOutcome.Denied(
                call,
                call.error ?: "Malformed JSON arguments",
            )
            denyReason != null -> ToolPolicyOutcome.Denied(call, denyReason)
            else -> {
                val decision = gate.checkMode(call)
                when (decision) {
                    is GateDecision.Deny ->
                        ToolPolicyOutcome.Denied(call, decision.reason)
                    is GateDecision.Ask ->
                        ToolPolicyOutcome.ApprovalRequired(
                            call,
                            "Approval required for '${call.toolName}'.",
                        )
                    GateDecision.Allow -> {
                        val hook = hooks.evaluate(call)
                        if (hook?.blocked == true) {
                            ToolPolicyOutcome.Denied(
                                call,
                                "Blocked by user hook: ${hook.message ?: "no reason given"}",
                            )
                        } else {
                            ToolPolicyOutcome.Allowed(call, execute(call), hook?.message)
                        }
                    }
                }
            }
        }
    }
}
