package com.openminis.app.engine

/**
 * [T-permission-gate] Session permission modes — the ZCode plan/edit/yolo
 * contract, engine-side. [P-25] Policy now reads [ToolCapabilities] metadata
 * and a deny-first [ToolDenyPolicy] before any mode/approval decision.
 *
 *  - PLAN  — explicit read-only matrix ([PlanModeMatrix]): read-only tools
 *    run; browser_use/todo_write/writes/executors are denied except a
 *    provably read-only shell command. Mutating tools are also stripped from
 *    the model-visible schema by [ToolRegistry.schemaFor] so the model cannot
 *    plan around them.
 *  - EDIT  — reads run; tools with needsApproval ask unless allowlisted (or
 *    a provably read-only shell); alwaysAsk tools always ask; other writes
 *    run without asking.
 *  - AUTO  — everything runs except deny-first exclusions and alwaysAsk.
 *
 * The gate is pure policy: it never prompts and never executes. The agent
 * loop asks it before every tool call and renders [GateDecision.Ask]
 * through the session's UI gate.
 */
enum class PermissionMode { PLAN, EDIT, AUTO }

sealed interface GateDecision {
    object Allow : GateDecision

    /** The call needs a user confirmation; the dispatcher owns the prompt. */
    object Ask : GateDecision

    /** Refused. [reason] is addressed to the model, not the user. */
    data class Deny(val reason: String) : GateDecision
}

/**
 * Decides whether a shell-style command mutates state. The app's existing
 * write policy (AgentWritePolicyStore — git-mutation and destructive-command
 * detection) plugs in here; the default is conservative: unknown = mutating.
 */
fun interface WritePolicy {
    fun isMutatingCommand(command: String): Boolean

    companion object {
        val CONSERVATIVE = WritePolicy { true }
    }
}

class DefaultPermissionGate(
    private val mode: PermissionMode,
    private val writePolicy: WritePolicy = WritePolicy.CONSERVATIVE,
    /** Learned user approvals: (canonical toolName, canonical argsJson). */
    private val allowlist: (toolName: String, argsJson: String) -> Boolean = { _, _ -> false },
    /** [P-25] Explicit deny list/rules — evaluated before mode and allowlist. */
    private val denyPolicy: ToolDenyPolicy = ToolDenyPolicy.NONE,
    /** [P-25] Metadata lookup; tests/a new tool may inject their catalog. */
    private val capabilitiesOf: (String) -> ToolCapabilities? =
        { ToolCapabilitiesCatalog.find(it) },
) {

    /** Normalize one call once for every policy step. */
    fun normalize(toolName: String, rawArgsJson: String): NormalizedToolCall =
        ToolArgsNormalizer.normalize(toolName, rawArgsJson)

    /** Deny-first check against the explicit deny policy. */
    fun denyReason(call: NormalizedToolCall): String? = denyPolicy.denial(call)

    fun check(toolName: String, mutation: MutationKind, argsJson: String): GateDecision {
        val call = normalize(toolName, argsJson)
        val capabilities = capabilitiesOf(call.toolName)
            ?: ToolCapabilitiesCatalog.fallback(call.toolName, mutation)
        return checkResolved(call, capabilities, applyDeny = true)
    }

    /**
     * Mode/approval step only (no deny). The [ToolPolicyPipeline] calls
     * [denyReason] first, then this method, preserving the explicit
     * Normalize → Deny → Mode/Approval → Hook → Execute order.
     */
    fun checkMode(call: NormalizedToolCall): GateDecision {
        val capabilities = capabilitiesOf(call.toolName)
            ?: ToolCapabilitiesCatalog.fallback(call.toolName, MutationKind.EXECUTE)
        return checkResolved(call, capabilities, applyDeny = false)
    }

    private fun checkResolved(
        call: NormalizedToolCall,
        capabilities: ToolCapabilities,
        applyDeny: Boolean,
    ): GateDecision {
        if (applyDeny) {
            denyReason(call)?.let { return GateDecision.Deny(it) }
        }
        return when (mode) {
            PermissionMode.PLAN ->
                PlanModeMatrix.decide(call, capabilities, writePolicy)
            PermissionMode.EDIT -> editDecision(call, capabilities)
            PermissionMode.AUTO -> when {
                // [P-31] MCP calls are side effects even in AUTO; discovery
                // actions stay allowed, calls ask through the approval envelope.
                McpApprovalPolicy.requiresAutoApproval(call) -> GateDecision.Ask
                capabilities.alwaysAsk -> GateDecision.Ask
                else -> GateDecision.Allow
            }
        }
    }

    private fun editDecision(
        call: NormalizedToolCall,
        capabilities: ToolCapabilities,
    ): GateDecision {
        val readOnlySafe = capabilities.readOnly &&
            !capabilities.destructive &&
            !capabilities.needsApproval &&
            !capabilities.alwaysAsk
        val mustAsk = !readOnlySafe && (
            capabilities.alwaysAsk ||
                (
                    capabilities.needsApproval &&
                        !allowlist(call.toolName, call.argsJson) &&
                        !(capabilities.planPolicy == PlanModePolicy.SHELL_READ_ONLY &&
                            isProvablyReadOnlyShell(call))
                    )
            )
        return if (mustAsk) GateDecision.Ask else GateDecision.Allow
    }

    private fun isProvablyReadOnlyShell(call: NormalizedToolCall): Boolean {
        val command = commandOf(call) ?: return false
        return !writePolicy.isMutatingCommand(command)
    }

    /** The shell-style "command" field from normalized arguments. */
    private fun commandOf(call: NormalizedToolCall): String? {
        val args = call.args ?: return null
        return args.optString("command", "").trim().ifEmpty { null }
    }

    /**
     * Legacy mutation-only visibility check (kept for callers/tests that
     * carry only a kind). Capability-aware callers use the overload below.
     */
    fun visibleInSchema(mutation: MutationKind): Boolean =
        !(mode == PermissionMode.PLAN && mutation == MutationKind.WRITE)

    /** [P-25] Visibility from the explicit Plan matrix metadata. */
    fun visibleInSchema(capabilities: ToolCapabilities): Boolean =
        mode != PermissionMode.PLAN || PlanModeMatrix.visibleInSchema(capabilities)
}
