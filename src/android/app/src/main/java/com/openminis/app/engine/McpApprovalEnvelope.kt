package com.openminis.app.engine

import com.openminis.app.data.ToolResultCap

enum class McpApprovalVerdict { ALLOW, REQUIRE_APPROVAL, DEFER }

/**
 * [P-31][ZC-RT-023] Approval/budget envelope for one MCP action. Destructive,
 * mutating and unknown calls never slip through AUTO without an explicit
 * decision; when no approval channel is available (or the budget is spent)
 * the call is deferred with a structured reason instead of executing.
 */
data class McpApprovalEnvelope(
    val verdict: McpApprovalVerdict,
    val requiresApproval: Boolean,
    val deferred: Boolean,
    val reason: String?,
    val approvalTimeoutMs: Long,
    val defaultToolTimeoutSec: Int,
    val maxToolTimeoutSec: Int,
    val outputBudgetChars: Int,
) {
    companion object {
        fun allow(): McpApprovalEnvelope = McpApprovalEnvelope(
            verdict = McpApprovalVerdict.ALLOW,
            requiresApproval = false,
            deferred = false,
            reason = null,
            approvalTimeoutMs = McpApprovalPolicy.APPROVAL_TIMEOUT_MS,
            defaultToolTimeoutSec = McpApprovalPolicy.DEFAULT_TOOL_TIMEOUT_SEC,
            maxToolTimeoutSec = McpApprovalPolicy.MAX_TOOL_TIMEOUT_SEC,
            outputBudgetChars = McpApprovalPolicy.OUTPUT_BUDGET_CHARS,
        )
    }
}

object McpApprovalPolicy {
    const val APPROVAL_TIMEOUT_MS = 30_000L
    const val DEFAULT_TOOL_TIMEOUT_SEC = 60
    const val MAX_TOOL_TIMEOUT_SEC = 300
    const val OUTPUT_BUDGET_CHARS = ToolResultCap.MCP_MAX_CHARS

    fun actionOf(call: NormalizedToolCall): String =
        call.args?.optString("action", "")?.trim()?.lowercase().orEmpty()

    /** AUTO must not silently run `mcp(action=call)`; discovery actions stay allowed. */
    fun requiresAutoApproval(call: NormalizedToolCall): Boolean =
        call.toolName == "mcp" && actionOf(call) == "call"

    fun envelope(
        action: String,
        classification: McpToolClassification?,
        alwaysAsk: Boolean = false,
        approvalAvailable: Boolean = true,
        remainingBudgetChars: Int? = null,
    ): McpApprovalEnvelope {
        val normalizedAction = action.trim().lowercase()
        if (normalizedAction != "call") return McpApprovalEnvelope.allow()
        val needsApproval = alwaysAsk || classification != McpToolClassification.READ_ONLY
        val budgetExhausted = remainingBudgetChars != null && remainingBudgetChars <= 0
        return when {
            !needsApproval -> McpApprovalEnvelope.allow()
            !approvalAvailable || budgetExhausted -> deferredEnvelope(
                if (!approvalAvailable) {
                    "approval channel unavailable"
                } else {
                    "MCP result budget exhausted"
                },
            )
            else -> McpApprovalEnvelope(
                verdict = McpApprovalVerdict.REQUIRE_APPROVAL,
                requiresApproval = true,
                deferred = false,
                reason = "MCP tool call requires explicit approval.",
                approvalTimeoutMs = APPROVAL_TIMEOUT_MS,
                defaultToolTimeoutSec = DEFAULT_TOOL_TIMEOUT_SEC,
                maxToolTimeoutSec = MAX_TOOL_TIMEOUT_SEC,
                outputBudgetChars = OUTPUT_BUDGET_CHARS,
            )
        }
    }

    fun envelopeForCall(
        call: NormalizedToolCall,
        classification: McpToolClassification?,
        alwaysAsk: Boolean = false,
        approvalAvailable: Boolean = true,
        remainingBudgetChars: Int? = null,
    ): McpApprovalEnvelope = envelope(
        action = actionOf(call),
        classification = classification,
        alwaysAsk = alwaysAsk,
        approvalAvailable = approvalAvailable,
        remainingBudgetChars = remainingBudgetChars,
    )

    private fun deferredEnvelope(reason: String): McpApprovalEnvelope =
        McpApprovalEnvelope(
            verdict = McpApprovalVerdict.DEFER,
            requiresApproval = true,
            deferred = true,
            reason = "MCP tool call deferred: $reason.",
            approvalTimeoutMs = APPROVAL_TIMEOUT_MS,
            defaultToolTimeoutSec = DEFAULT_TOOL_TIMEOUT_SEC,
            maxToolTimeoutSec = MAX_TOOL_TIMEOUT_SEC,
            outputBudgetChars = OUTPUT_BUDGET_CHARS,
        )
}
