package com.openminis.app.tools

import com.openminis.app.engine.McpApprovalEnvelope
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
    val waitTimeoutMs: Long = McpWaitLatch.FIRST_CONNECT_WAIT_MS,
    val approvalEnvelope: McpApprovalEnvelope? = null,
    val approvalGranted: Boolean = false,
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

internal fun mcpFailureCode(res: ToolExecutionResult): ToolErrorCode {
    if (res.success) return res.errorCode ?: ToolErrorCode.MCP_ERROR
    val parsed = McpRecoveryPolicy.parseCliError(res.output)
    return res.errorCode ?: McpRecoveryPolicy.toolErrorCode(parsed) ?: ToolErrorCode.MCP_ERROR
}

internal fun mcpModelResult(
    res: ToolExecutionResult,
    cap: (String) -> String,
): ToolExecutionResult = ToolExecutionResult(
    output = mcpCapModel(res.output, cap),
    success = res.success,
    errorCode = mcpFailureCode(res),
)

internal fun mcpCapModel(output: String, cap: (String) -> String): String =
    cap(if (output.isBlank()) "(no output)" else output)

internal fun mcpShellQuote(token: String): String {
    if (token.isEmpty()) return "''"
    val safe = token.all { it.isLetterOrDigit() || it in ".-_/:=@%+" }
    return if (safe) token else "'" + token.replace("'", "'\\''") + "'"
}
