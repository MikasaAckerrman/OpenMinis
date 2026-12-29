package com.openminis.app.tools

import com.openminis.app.engine.McpApprovalEnvelope
import com.openminis.app.engine.McpLatchResult
import com.openminis.app.engine.McpLiveRecheck
import com.openminis.app.engine.McpRecheckDecision
import com.openminis.app.engine.McpServerState
import com.openminis.app.engine.McpServerStatusRegistry
import com.openminis.app.engine.McpToolsParseResult
import com.openminis.app.engine.McpToolCatalogCache
import com.openminis.app.engine.McpWaitLatch
import com.openminis.app.engine.ToolErrorCode

internal suspend fun mcpLiveRecheckAndCall(
    server: String,
    tool: String,
    toolArgs: String,
    ctx: McpCallContext,
): ToolExecutionResult {
    val latch = McpWaitLatch.DEFAULT.run(mcpWaitKey(ctx, "call", server), ctx.waitTimeoutMs) {
        mcpLiveRecheckAndCallNow(server, tool, toolArgs, ctx)
    }
    return when (latch) {
        McpLatchResult.TimedOut -> mcpWaitTimeout(server, "call")
        is McpLatchResult.Done<*> -> latch.value as ToolExecutionResult
    }
}

private suspend fun mcpLiveRecheckAndCallNow(
    server: String,
    tool: String,
    toolArgs: String,
    ctx: McpCallContext,
): ToolExecutionResult {
    // [P-31] Live recheck bypasses the catalog cache but reuses the warm pool
    // session (`--live`), preserving P-26 descriptor-change detection.
    McpServerStatusRegistry.DEFAULT.setStatus(server, McpServerState.PENDING, "live descriptor check")
    val live = ctx.runner(listOf("tools", server, "--live"), ctx.timeoutSec)
    return if (!live.success) {
        McpToolCatalogCache.DEFAULT.invalidate(ctx.poolKey, server)
        McpServerStatusRegistry.DEFAULT.recordResult(server, false, live.output)
        val failureCode = mcpFailureCode(live)
        val message = if (failureCode == ToolErrorCode.TIMEOUT) {
            "Error: MCP live descriptor check timed out for server '$server' — tool " +
                "'$tool' was not called; check server health before retrying.\n" +
                mcpCapModel(live.output, ctx.cap)
        } else {
            "Error: MCP live descriptor check failed for server '$server' — tool " +
                "'$tool' was not called.\n${mcpCapModel(live.output, ctx.cap)}"
        }
        ToolExecutionResult(
            message,
            false,
            timedOut = failureCode == ToolErrorCode.TIMEOUT,
            errorCode = failureCode,
        )
    } else {
        McpServerStatusRegistry.DEFAULT.recordResult(server, true, "")
        mcpAfterLiveCheck(server, tool, toolArgs, live.output, ctx)
    }
}

private suspend fun mcpAfterLiveCheck(
    server: String,
    tool: String,
    toolArgs: String,
    liveOutput: String,
    ctx: McpCallContext,
): ToolExecutionResult {
    val decision = McpLiveRecheck.verifyCall(
        ctx.sessionId, server, tool, liveOutput, toolArgs.ifEmpty { "{}" },
    )
    return when (decision) {
        is McpRecheckDecision.Blocked -> {
            McpToolCatalogCache.DEFAULT.invalidate(ctx.poolKey, server)
            ToolExecutionResult(
                "Error: ${decision.reason}", false,
                errorCode = ToolErrorCode.MCP_ERROR,
            )
        }
        is McpRecheckDecision.Allowed -> {
            val argv = mutableListOf("call", server, tool)
            if (toolArgs.isNotEmpty()) {
                argv.add("--input")
                argv.add(toolArgs)
            }
            val effectiveTimeout = mcpEffectiveTimeoutSec(
                ctx.timeoutSec, decision.descriptor.timeoutMs,
            )
            val res = ctx.runner(argv, effectiveTimeout)
            mcpRememberLiveCatalog(server, liveOutput, res.success, ctx)
            McpServerStatusRegistry.DEFAULT.recordResult(server, res.success, res.output)
            if (!res.success) McpToolCatalogCache.DEFAULT.invalidate(ctx.poolKey, server)
            mcpModelResult(res, ctx.cap, "MCP call for server '$server'")
        }
    }
}

private fun mcpRememberLiveCatalog(
    server: String,
    liveOutput: String,
    success: Boolean,
    ctx: McpCallContext,
) {
    if (!success) return
    val parsed = McpLiveRecheck.parseToolsOutput(liveOutput)
    if (parsed is McpToolsParseResult.Ok) {
        McpToolCatalogCache.DEFAULT.put(ctx.poolKey, server, parsed.snapshot, liveOutput)
    }
}

internal fun mcpWaitKey(ctx: McpCallContext, phase: String, server: String): String =
    "$phase:${ctx.poolKey.wireKey()}:${server.trim().lowercase()}"

internal fun mcpWaitTimeout(server: String, operation: String = "call"): ToolExecutionResult =
    ToolExecutionResult(
        "Error: MCP wait timed out for server '$server' — $operation was not executed; try again.",
        false,
        timedOut = true,
        errorCode = ToolErrorCode.TIMEOUT,
    )

internal fun mcpApprovalFailure(
    envelope: McpApprovalEnvelope?,
    granted: Boolean,
): ToolExecutionResult? = when {
    envelope == null -> null
    envelope.deferred -> ToolExecutionResult(
        "Error: MCP tool call deferred — ${envelope.reason ?: "approval required"}",
        false,
        errorCode = ToolErrorCode.APPROVAL_REQUIRED,
    )
    envelope.requiresApproval && !granted -> ToolExecutionResult(
        "Error: ${envelope.reason ?: "MCP tool call requires approval."} " +
            "(approval timeout ${envelope.approvalTimeoutMs}ms)",
        false,
        errorCode = ToolErrorCode.APPROVAL_REQUIRED,
    )
    else -> null
}
