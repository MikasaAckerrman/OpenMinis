package com.openminis.app.tools

import com.openminis.app.engine.McpApprovalEnvelope
import com.openminis.app.engine.McpApprovalPolicy
import com.openminis.app.engine.McpPoolKey
import com.openminis.app.engine.McpRecoveryPolicy
import com.openminis.app.engine.McpWaitLatch
import com.openminis.app.engine.ToolErrorCode
import org.json.JSONException
import org.json.JSONObject
import java.io.File

/** [P-31] Options for the pure-ish McpCallTool.executeCore seam. */
internal data class McpCallOptions(
    val workspaceKey: String = "",
    val isolation: String? = null,
    val waitTimeoutMs: Long = McpWaitLatch.FIRST_CONNECT_WAIT_MS,
    val approvalEnvelope: McpApprovalEnvelope? = null,
    val approvalGranted: Boolean = false,
    /** [P-57] Per-server default tool timeout (seconds). */
    val serverTimeoutSec: Int? = null,
    val cap: (String) -> String = { it },
)

internal data class McpCallContext(
    val sessionId: String,
    val allowedServers: List<String>?,
    val timeoutSec: Int,
    val runner: suspend (List<String>, Int) -> ToolExecutionResult,
    val cap: (String) -> String,
    val poolKey: McpPoolKey,
    val refresh: Boolean,
    val waitTimeoutMs: Long,
)

internal fun workspaceKeyOf(context: android.content.Context, sessionId: String): String =
    AgentWorkspaceStore.get(sessionId)
        ?: File(context.filesDir, "minis-sessions/$sessionId/workspace").absolutePath

internal fun mcpPrecheckTools(
    server: String,
    allowedServers: List<String>?,
): ToolExecutionResult? {
    if (server.isEmpty()) {
        return ToolExecutionResult(
            "Error: 'server' is required for action=tools", false,
            errorCode = ToolErrorCode.INVALID_ARGUMENTS,
        )
    }
    return mcpCheckServerAllowed(server, allowedServers)
}

internal fun mcpPrecheckCall(
    server: String,
    tool: String,
    toolArgs: String,
    allowedServers: List<String>?,
): ToolExecutionResult? {
    if (server.isEmpty() || tool.isEmpty()) {
        return ToolExecutionResult(
            "Error: 'server' and 'tool' are required for action=call", false,
            errorCode = ToolErrorCode.INVALID_ARGUMENTS,
        )
    }
    return mcpCheckServerAllowed(server, allowedServers) ?: mcpArgsValidationError(toolArgs)
}

private fun mcpArgsValidationError(toolArgs: String): ToolExecutionResult? {
    val valid = toolArgs.isEmpty() || try {
        JSONObject(toolArgs)
        true
    } catch (_: JSONException) {
        false
    }
    return if (valid) {
        null
    } else {
        ToolExecutionResult(
            "Error: 'args' must be a JSON object string — got: ${toolArgs.take(MAX_ARG_PREVIEW_CHARS)}",
            false,
            errorCode = ToolErrorCode.INVALID_ARGUMENTS,
        )
    }
}

private const val MAX_ARG_PREVIEW_CHARS = 120

private fun mcpCheckServerAllowed(
    server: String,
    allowedServers: List<String>?,
): ToolExecutionResult? =
    if (allowedServers == null || allowedServers.any { it.equals(server, ignoreCase = true) }) {
        null
    } else {
        ToolExecutionResult(
            "Error: MCP server '$server' is not allowed for this agent " +
                "(allowed: ${allowedServers.joinToString()})",
            false,
            errorCode = ToolErrorCode.POLICY_DENIED,
        )
    }

internal fun mcpEffectiveTimeoutSec(requestedSec: Int, timeoutMs: Long?): Int {
    if (timeoutMs == null || timeoutMs <= 0L) return requestedSec
    val descriptorSec = ((timeoutMs + MILLIS_PER_SECOND - 1L) / MILLIS_PER_SECOND)
        .toInt()
        .coerceAtLeast(MIN_TOOL_TIMEOUT_SEC)
    return minOf(requestedSec, descriptorSec, McpApprovalPolicy.MAX_TOOL_TIMEOUT_SEC)
}

private const val MILLIS_PER_SECOND = 1_000L
private const val MIN_TOOL_TIMEOUT_SEC = 5

internal fun mcpFailureCode(res: ToolExecutionResult): ToolErrorCode? {
    if (res.success) return null
    val parsed = McpRecoveryPolicy.parseCliError(res.output)
    val rawTimeout = res.output.trimStart().startsWith(RAW_TIMEOUT_OUTPUT_PREFIX)
    return res.errorCode ?: when {
        res.timedOut || rawTimeout -> ToolErrorCode.TIMEOUT
        else -> McpRecoveryPolicy.toolErrorCode(parsed)
    } ?: ToolErrorCode.MCP_ERROR
}

internal fun mcpModelResult(
    res: ToolExecutionResult,
    cap: (String) -> String,
    operation: String = "MCP request",
): ToolExecutionResult {
    val errorCode = mcpFailureCode(res)
    val timedOut = !res.success && errorCode == ToolErrorCode.TIMEOUT
    val raw = if (timedOut) {
        "Error: $operation timed out after it started — it may still finish on " +
            "the server; check before retrying.\n${res.output.ifBlank { "(no output)" }}"
    } else {
        res.output
    }
    return ToolExecutionResult(
        output = mcpCapModel(raw, cap),
        success = res.success,
        timedOut = timedOut,
        errorCode = errorCode,
    )
}

internal const val RAW_TIMEOUT_OUTPUT_PREFIX = "[Command timed out after"

internal fun mcpCapModel(output: String, cap: (String) -> String): String =
    cap(if (output.isBlank()) "(no output)" else output)

internal fun mcpShellQuote(token: String): String {
    if (token.isEmpty()) return "''"
    val safe = token.all { it.isLetterOrDigit() || it in ".-_/:=@%+" }
    return if (safe) token else "'" + token.replace("'", "'\\''") + "'"
}
