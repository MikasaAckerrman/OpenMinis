package com.openminis.app.tools

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.engine.McpServerStatusRegistry
import com.openminis.app.engine.McpWaitOutcome
import com.openminis.app.engine.ToolErrorCode
import org.json.JSONArray
import org.json.JSONObject

/**
 * [P-57] ZCode WaitForMcpServers: bounded wait (<= 5 s) for MCP servers that
 * are still connecting. It only reads the status registry and never starts
 * or authorizes a connection itself.
 */
object WaitForMcpServersTool {
    const val NAME = "WaitForMcpServers"
    private const val WAIT_TIMEOUT_MS = 5_000L

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Wait for MCP servers that are still connecting and whose tools " +
            "are not yet in your tool list. Pass `servers` to wait for specific ones, " +
            "or omit it to wait for all pending servers. Returns ready=true when " +
            "servers are ready and ready=false when they failed, need authentication " +
            "or are disabled.",
        parameters = mapOf(
            "servers" to AgentToolParam(
                type = "array",
                description = "Optional server names to wait for.",
            ),
        ),
        required = emptyList(),
    )

    @Suppress("ReturnCount")
    internal suspend fun executeCore(
        argsJson: String,
        registry: McpServerStatusRegistry,
        timeoutMs: Long = WAIT_TIMEOUT_MS,
    ): ToolExecutionResult {
        val args = try {
            JSONObject(argsJson)
        } catch (_: org.json.JSONException) {
            null
        } ?: return invalidArguments("malformed arguments")
        val servers = if (!args.has("servers") || args.isNull("servers")) {
            null
        } else {
            parseServers(args) ?: return invalidArguments("'servers' must be an array of names")
        }
        val outcome = registry.waitFor(servers, timeoutMs.coerceAtMost(WAIT_TIMEOUT_MS))
        return ToolExecutionResult(render(outcome), true)
    }

    @Suppress("ReturnCount")
    private fun parseServers(args: JSONObject): List<String>? {
        val raw = args.opt("servers")
        if (raw is JSONArray) {
            val out = ArrayList<String>()
            for (index in 0 until raw.length()) {
                val item = raw.opt(index)
                if (item !is String) return null
                if (item.isNotBlank()) out.add(item)
            }
            return out
        }
        return null
    }

    private fun invalidArguments(reason: String): ToolExecutionResult = ToolExecutionResult(
        "Error: invalid WaitForMcpServers arguments: $reason",
        false,
        errorCode = ToolErrorCode.INVALID_ARGUMENTS,
    )

    internal fun render(outcome: McpWaitOutcome): String = buildString {
        append("ready: ").append(outcome.ready)
        appendGroup("Connected (their tools are now available — call them directly)", outcome.connected)
        appendGroup("Failed to connect", outcome.failed)
        appendGroup("Still connecting (try again or proceed without)", outcome.stillPending)
        appendGroup("Needs authentication (ask the user to authorize them in MCP settings)", outcome.needsAuth)
        appendGroup("Disabled (ask the user to enable them in MCP settings)", outcome.disabled)
        appendGroup("Unknown (no MCP server with this name is configured)", outcome.unknown)
    }

    private fun StringBuilder.appendGroup(label: String, names: List<String>) {
        if (names.isEmpty()) return
        append('\n').append(label).append(": ").append(names.joinToString(", "))
    }
}
