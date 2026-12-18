package com.openminis.app.tools

import com.openminis.app.data.ToolResultCap
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.engine.McpLiveRecheck
import com.openminis.app.engine.McpRecheckDecision
import com.openminis.app.engine.McpToolsParseResult
import com.openminis.app.engine.ToolErrorCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * [T-mcp-first-class] MCP as a first-class agent tool — closes the
 * "discovery and calls go through raw shell" gap from the ZCode
 * comparison without exploding the tool schema: ONE structured tool
 * instead of `minis-mcp-cli` invocations via shell_execute.
 *
 * What this buys over the shell path:
 * - no shell-quoting of JSON arguments (the #1 source of mangled calls);
 * - server allowlist from servers.json (disabled servers are refused);
 * - output capped and JSON-structured for the model, not raw terminal;
 * - the schema carries the usage pattern, so no prompt-space is spent.
 *
 * Workflow for the model: `mcp(action=list)` once per conversation →
 * server names; `mcp(action=tools, server=…)` when needed → tool names
 * and arg hints; `mcp(action=call, server=…, tool=…, args={…})` to run.
 *
 * Execution goes through the in-guest `minis-mcp-cli` (same daemon the
 * manual shell path uses — one subprocess per call, stdin-free, no
 * shared state) via ExecutionCoordinator.
 */
object McpCallTool {

    const val NAME = "mcp"
    private const val MAX_OUTPUT_CHARS = ToolResultCap.MCP_MAX_CHARS
    private const val DEFAULT_TIMEOUT_SEC = 60

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Call MCP (Model Context Protocol) servers — FIRST-CLASS: do NOT " +
            "use shell_execute with minis-mcp-cli, use this tool. Workflow: " +
            "1) mcp(action=\"list\") → configured servers; " +
            "2) mcp(action=\"tools\", server=\"…\") → that server's tools with argument " +
            "hints; 3) mcp(action=\"call\", server=\"…\", tool=\"…\", args=\"{…}\") → result. " +
            "args is a JSON object string. Use it for gmail/github/telegram/search " +
            "integrations — one call, structured output.",
        parameters = mapOf(
            "action" to AgentToolParam(
                type = "string",
                description = "list | tools | call",
                enumValues = listOf("list", "tools", "call"),
            ),
            "server" to AgentToolParam(
                type = "string",
                description = "Server name (from action=list / the settings).",
            ),
            "tool" to AgentToolParam(
                type = "string",
                description = "Tool name on that server (from action=tools).",
            ),
            "args" to AgentToolParam(
                type = "string",
                description = "JSON object string with the tool's input, e.g. \"{\\\"q\\\":\\\"…\\\"}\".",
            ),
            "timeout" to AgentToolParam(
                type = "integer",
                description = "Seconds for the call (default 60, max 300).",
            ),
        ),
        required = listOf("action"),
    )

    suspend fun execute(
        argsJson: String,
        sessionId: String,
        context: android.content.Context,
    ): ToolExecutionResult = withContext(Dispatchers.IO) {
        executeCore(
            argsJson = argsJson,
            sessionId = sessionId,
            allowedServers = AgentMcpPolicyStore.policyFor(sessionId),
            runner = { argv, timeoutSec -> runCliRaw(sessionId, argv, timeoutSec, context) },
            cap = { output -> capOutput(output, sessionId, context) },
        )
    }

    /**
     * [P-26] Pure-ish execution seam: the CLI runner is injected so the live
     * descriptor recheck and call ordering can be tested without a guest.
     */
    internal suspend fun executeCore(
        argsJson: String,
        sessionId: String,
        allowedServers: List<String>?,
        runner: suspend (argv: List<String>, timeoutSec: Int) -> ToolExecutionResult,
        cap: (String) -> String = { it },
    ): ToolExecutionResult {
        val args = runCatching { JSONObject(argsJson) }.getOrElse {
            return ToolExecutionResult(
                "Error: malformed arguments", false,
                errorCode = ToolErrorCode.INVALID_ARGUMENTS,
            )
        }
        val action = args.optString("action", "").trim().lowercase()
        val server = args.optString("server", "").trim()
        val tool = args.optString("tool", "").trim()
        val toolArgs = args.optString("args", "").trim()
        val timeoutSec = args.optInt("timeout", DEFAULT_TIMEOUT_SEC).coerceIn(5, 300)
        val ctx = McpCallContext(sessionId, allowedServers, timeoutSec, runner, cap)
        return when (action) {
            "list" -> handleList(ctx)
            "tools" -> handleTools(server, ctx)
            "call" -> handleCall(server, tool, toolArgs, ctx)
            else -> ToolExecutionResult(
                "Error: unknown action '$action' — use list | tools | call", false,
                errorCode = ToolErrorCode.INVALID_ARGUMENTS,
            )
        }
    }

    private suspend fun handleList(ctx: McpCallContext): ToolExecutionResult {
        val res = ctx.runner(listOf("list"), ctx.timeoutSec)
        if (!res.success) return mcpModelResult(res, ctx.cap)
        val filtered = if (ctx.allowedServers != null) {
            filterListOutput(res.output, ctx.allowedServers)
        } else {
            res.output
        }
        return ToolExecutionResult(mcpCapModel(filtered, ctx.cap), true)
    }

    private suspend fun handleTools(server: String, ctx: McpCallContext): ToolExecutionResult {
        val invalid = mcpPrecheckTools(server, ctx.allowedServers)
        if (invalid != null) return invalid
        val res = ctx.runner(listOf("tools", server), ctx.timeoutSec)
        return if (!res.success) {
            mcpModelResult(res, ctx.cap)
        } else {
            mcpRecordToolsOrError(res.output, ctx.sessionId, server)
                ?: ToolExecutionResult(mcpCapModel(res.output, ctx.cap), true)
        }
    }

    private suspend fun handleCall(
        server: String,
        tool: String,
        toolArgs: String,
        ctx: McpCallContext,
    ): ToolExecutionResult {
        val invalid = mcpPrecheckCall(server, tool, toolArgs, ctx.allowedServers)
        if (invalid != null) return invalid
        return mcpLiveRecheckAndCall(server, tool, toolArgs, ctx)
    }

    /**
     * [B16-stage2b] Filter MCP server listing to only allowed servers.
     * Supports JSON array of objects, JSON object with "servers"/"mcpServers",
     * or line-based format.
     */
    internal fun filterListOutput(output: String, allowedServers: List<String>): String {
        val allowedSet = allowedServers.map { it.lowercase() }.toSet()
        val jsonArray = runCatching { org.json.JSONArray(output) }.getOrNull()
        if (jsonArray != null) {
            val filtered = org.json.JSONArray()
            for (i in 0 until jsonArray.length()) {
                val item = jsonArray.optJSONObject(i) ?: continue
                val name = item.optString("name", item.optString("id", "")).lowercase()
                if (name in allowedSet) {
                    filtered.put(item)
                }
            }
            return filtered.toString(2)
        }
        val jsonObj = runCatching { JSONObject(output) }.getOrNull()
        if (jsonObj != null) {
            val key = if (jsonObj.has("servers")) "servers" else if (jsonObj.has("mcpServers")) "mcpServers" else null
            if (key != null) {
                val arr = jsonObj.optJSONArray(key)
                if (arr != null) {
                    val filteredArr = org.json.JSONArray()
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val name = item.optString("name", item.optString("id", "")).lowercase()
                        if (name in allowedSet) {
                            filteredArr.put(item)
                        }
                    }
                    val filteredObj = JSONObject()
                    filteredObj.put(key, filteredArr)
                    return filteredObj.toString(2)
                }
            }
        }
        val lines = output.lines().filter { line ->
            allowedSet.any { server -> line.contains(server, ignoreCase = true) }
        }
        return if (lines.isEmpty()) "[]" else lines.joinToString("\n")
    }

    /**
     * One guest invocation of minis-mcp-cli with RAW output. [P-26] Callers
     * cap only what goes to the model: internal tools/list descriptors must
     * be parsed at full fidelity (a truncated JSON document cannot be
     * checked). The command is assembled from validated parts only — never
     * string-concatenated from raw model input (no injection surface).
     */
    private suspend fun runCliRaw(
        sessionId: String,
        argv: List<String>,
        timeoutSec: Int,
        context: android.content.Context,
    ): ToolExecutionResult {
        // Server allowlist: disabled servers are refused before the guest
        // roundtrip. The HOST path mirrors MCPRepository's dir
        // (filesDir/minis-global/mcp-servers ↔ guest /var/minis/mcp-servers).
        val serversJson = File(context.filesDir, "minis-global/mcp-servers/servers.json")
        if (serversJson.exists() && argv.size >= 2 && argv[0] != "list") {
            val server = argv[1]
            runCatching {
                val root = JSONObject(serversJson.readText())
                val arr = root.optJSONArray("servers") ?: root.optJSONArray("mcpServers")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        if (o.optString("name", o.optString("id", "")) == server &&
                            o.optBoolean("enabled", true) == false
                        ) {
                            return ToolExecutionResult(
                                "Server '$server' is disabled in the MCP settings", false,
                                errorCode = ToolErrorCode.MCP_ERROR)
                        }
                    }
                }
            }
        }
        // --input payload rides shell-quoted by mcpShellQuote (the injection
        // defense: tokens come from validated parts only — the JSON passed
        // a JSONObject check, names are single tokens).
        val quoted = argv.joinToString(" ") { mcpShellQuote(it) }
        val result = com.openminis.app.sandbox.ExecutionCoordinator.execute(
            sessionId = sessionId,
            command = "minis-mcp-cli $quoted",
            timeout = timeoutSec * 1000L,
            // [P-16] Raw output: MCP applies its own 8K cap and persists the
            // complete output as an artifact instead of double-capping.
            output = com.openminis.app.sandbox.ExecutionCoordinator.OutputOptions(
                maxChars = null,
                artifactToolName = NAME,
            ),
        )
        val output = result.output.trim()
        val ok = result.exitCode == 0
        return ToolExecutionResult(output, ok)
    }

    /**
     * [P-16] Unified cap/artifact contract for one MCP CLI output. Exposed
     * internally so the preview+artifact wiring is tested without a guest.
     */
    internal fun capOutput(
        output: String,
        sessionId: String,
        context: android.content.Context,
    ): String = ToolResultCap.capAndStore(
        fullText = output,
        maxChars = MAX_OUTPUT_CHARS,
        marker = { omitted -> "…(truncated, $omitted chars dropped)" },
        store = ToolResultCap.sessionStore(context, sessionId, NAME),
    ).output
}

private data class McpCallContext(
    val sessionId: String,
    val allowedServers: List<String>?,
    val timeoutSec: Int,
    val runner: suspend (List<String>, Int) -> ToolExecutionResult,
    val cap: (String) -> String,
)

private fun mcpPrecheckTools(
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

private fun mcpRecordToolsOrError(
    output: String,
    sessionId: String,
    server: String,
): ToolExecutionResult? = when (val parsed = McpLiveRecheck.parseToolsOutput(output)) {
    is McpToolsParseResult.Error -> ToolExecutionResult(
        "Error: invalid MCP tools/list output for '$server': ${parsed.message}",
        false,
        errorCode = ToolErrorCode.MCP_ERROR,
    )
    is McpToolsParseResult.Ok -> {
        McpLiveRecheck.recordTools(sessionId, server, parsed.snapshot)
        null
    }
}

private fun mcpPrecheckCall(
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
    if (toolArgs.isEmpty() || runCatching { JSONObject(toolArgs) }.isSuccess) return null
    return ToolExecutionResult(
        "Error: 'args' must be a JSON object string — got: ${toolArgs.take(MAX_ARG_PREVIEW_CHARS)}",
        false,
        errorCode = ToolErrorCode.INVALID_ARGUMENTS,
    )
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

private suspend fun mcpLiveRecheckAndCall(
    server: String,
    tool: String,
    toolArgs: String,
    ctx: McpCallContext,
): ToolExecutionResult {
    val live = ctx.runner(listOf("tools", server), ctx.timeoutSec)
    return when {
        !live.success -> ToolExecutionResult(
            "Error: MCP live descriptor check failed for server '$server' — tool " +
                "'$tool' was not called.\n${mcpCapModel(live.output, ctx.cap)}",
            false,
            errorCode = ToolErrorCode.MCP_ERROR,
        )
        else -> mcpAfterLiveCheck(server, tool, toolArgs, live.output, ctx)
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
        is McpRecheckDecision.Blocked -> ToolExecutionResult(
            "Error: ${decision.reason}", false,
            errorCode = ToolErrorCode.MCP_ERROR,
        )
        is McpRecheckDecision.Allowed -> {
            val argv = mutableListOf("call", server, tool)
            if (toolArgs.isNotEmpty()) {
                argv.add("--input")
                argv.add(toolArgs)
            }
            mcpModelResult(ctx.runner(argv, ctx.timeoutSec), ctx.cap)
        }
    }
}

private fun mcpModelResult(
    res: ToolExecutionResult,
    cap: (String) -> String,
): ToolExecutionResult = ToolExecutionResult(
    output = mcpCapModel(res.output, cap),
    success = res.success,
    errorCode = res.errorCode ?: if (res.success) null else ToolErrorCode.MCP_ERROR,
)

private fun mcpCapModel(output: String, cap: (String) -> String): String =
    cap(if (output.isBlank()) "(no output)" else output)

private fun mcpShellQuote(token: String): String {
    if (token.isEmpty()) return "''"
    val safe = token.all { it.isLetterOrDigit() || it in ".-_/:=@%+" }
    return if (safe) token else "'" + token.replace("'", "'\\''") + "'"
}
