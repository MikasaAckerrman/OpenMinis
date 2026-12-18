package com.openminis.app.engine

/**
 * [P-25] Explicit PLAN-mode matrix, evaluated from capability metadata
 * rather than the old "hide WRITE only" rule.
 *
 * Plan is a strict read-only exploration mode:
 *  - read-only tools (read/grep/glob/memory reads/web reads/list/board...)
 *    are allowed;
 *  - `plan_submit` (mode exit) and `ask_user` are the only side-effect-free
 *    interaction tools allowed;
 *  - `shell_execute` is allowed only when [ReadOnlyShellPolicy] proves the
 *    command read-only (per call);
 *  - `browser_use` (browser actions/network), `todo_write` (session state
 *    write), writes and all other mutating/executing tools are denied,
 *    regardless of mode/allowlist and independently of schema hiding.
 */
object PlanModeMatrix {

    fun decide(
        call: NormalizedToolCall,
        capabilities: ToolCapabilities,
        writePolicy: WritePolicy,
    ): GateDecision = if (!call.valid) {
        GateDecision.Deny(call.error ?: "Malformed JSON arguments")
    } else {
        when (capabilities.planPolicy) {
            PlanModePolicy.ALLOW -> GateDecision.Allow
            PlanModePolicy.DENY -> deny(call.toolName)
            PlanModePolicy.SHELL_READ_ONLY -> {
                val command = commandOf(call)
                if (command == null || writePolicy.isMutatingCommand(command)) {
                    deny(call.toolName)
                } else {
                    GateDecision.Allow
                }
            }
        }
    }

    /** Whether a capability remains model-visible in a PLAN schema. */
    fun visibleInSchema(capabilities: ToolCapabilities): Boolean =
        capabilities.planPolicy != PlanModePolicy.DENY

    /** Name-based helper for legacy schema builders (unknown -> hidden). */
    fun visibleInSchema(toolName: String): Boolean =
        ToolCapabilitiesCatalog.find(toolName)?.let(::visibleInSchema) ?: false

    private fun commandOf(call: NormalizedToolCall): String? {
        val args = call.args ?: return null
        val command = args.optString("command", "").trim()
        return command.ifEmpty { null }
    }

    private fun deny(toolName: String) = GateDecision.Deny(
        "[PLAN MODE] '$toolName' is disabled until the plan is approved. " +
            "Finish your read-only exploration and present the full plan to the " +
            "user; execution resumes after approval.",
    )
}
