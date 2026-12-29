package com.openminis.app.tools

import com.openminis.app.data.ToolResultCap
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.engine.McpLatchResult
import com.openminis.app.engine.McpLiveRecheck
import com.openminis.app.engine.McpExposedTool
import com.openminis.app.engine.McpPoolKey
import com.openminis.app.engine.McpServerState
import com.openminis.app.engine.McpServerStatusRegistry
import com.openminis.app.engine.McpToolSurfacePlanner
import com.openminis.app.engine.McpToolsParseResult
import com.openminis.app.engine.McpToolCatalogCache
import com.openminis.app.engine.McpWaitLatch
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
 * Workflow for the model: `mcp(action=list)` once per conversation →
 * server names; `mcp(action=tools, server=…)` when needed → tool names
 * and arg hints; `mcp(action=call, server=…, tool=…, args={…})` to run.
 * [P-31] Adds session/workspace pool keys, descriptor cache, bounded wait,
 * structured recovery codes and the approval envelope.
 */
@Suppress("TooManyFunctions")
object McpCallTool {

    const val NAME = "mcp"
    private const val MAX_OUTPUT_CHARS = ToolResultCap.MCP_MAX_CHARS
    private const val DEFAULT_TIMEOUT_SEC = 60
    private const val MIN_TIMEOUT_SEC = 5
    private const val MAX_TIMEOUT_SEC = 300
    private const val EXIT_TIMEOUT = 124
    private const val MILLIS_PER_SECOND = 1_000L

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
            "refresh" to AgentToolParam(
                type = "boolean",
                description = "For action=tools: bypass the descriptor cache and refetch live.",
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
        val workspaceKey = workspaceKeyOf(context, sessionId)
        val server = parseServerArg(argsJson)
        val serverConfig = server.takeIf { it.isNotEmpty() }?.let { target ->
            findServerConfig(context.applicationContext, target)
        }
        val poolKey = McpPoolKey.forServer(sessionId, workspaceKey, serverConfig?.isolation)
        val serverTimeoutSec = serverConfig?.timeoutMs
            ?.let { ((it + MILLIS_PER_SECOND - 1L) / MILLIS_PER_SECOND).toInt() }
            ?.coerceIn(MIN_TIMEOUT_SEC, MAX_TIMEOUT_SEC)
        executeCore(
            argsJson = argsJson,
            sessionId = sessionId,
            allowedServers = AgentMcpPolicyStore.policyFor(sessionId),
            runner = { argv, timeoutSec ->
                runCliRaw(sessionId, argv, timeoutSec, context, poolKey)
            },
            options = McpCallOptions(
                workspaceKey = workspaceKey,
                isolation = serverConfig?.isolation,
                serverTimeoutSec = serverTimeoutSec,
                cap = { output -> capOutput(output, sessionId, context) },
            ),
        )
    }

    private fun parseServerArg(argsJson: String): String = try {
        JSONObject(argsJson).optString("server", "")
    } catch (_: org.json.JSONException) {
        ""
    }.trim()

    @Suppress("TooGenericExceptionCaught")
    private fun findServerConfig(
        context: android.content.Context,
        target: String,
    ): com.openminis.app.data.repository.MCPRepository.MCPServerConfig? = try {
        com.openminis.app.data.repository.MCPRepository(context)
            .servers.value
            .firstOrNull { it.id.equals(target, ignoreCase = true) }
    } catch (_: Exception) {
        null
    }

    /**
     * [P-26] Pure-ish execution seam: the CLI runner is injected so the live
     * descriptor recheck and call ordering can be tested without a guest.
     * [P-31] Options carry pool/workspace, bounded-wait and approval envelope.
     */
    @Suppress("LongParameterList")
    internal suspend fun executePerToolCore(
        exposed: McpExposedTool,
        argsJson: String,
        sessionId: String,
        allowedServers: List<String>?,
        runner: suspend (argv: List<String>, timeoutSec: Int) -> ToolExecutionResult,
        options: McpCallOptions = McpCallOptions(),
    ): ToolExecutionResult {
        if (exposed.catalogOnly) {
            return ToolExecutionResult(
                "Error: MCP tool '${exposed.modelName}' is catalog-only and cannot be called.",
                false,
                errorCode = ToolErrorCode.MCP_ERROR,
            )
        }
        return executeCore(
            argsJson = McpToolSurfacePlanner.wrapperCallJson(exposed, argsJson),
            sessionId = sessionId,
            allowedServers = allowedServers,
            runner = runner,
            options = options,
        )
    }

    internal suspend fun executeCore(
        argsJson: String,
        sessionId: String,
        allowedServers: List<String>?,
        runner: suspend (argv: List<String>, timeoutSec: Int) -> ToolExecutionResult,
        options: McpCallOptions = McpCallOptions(),
    ): ToolExecutionResult {
        val args = runCatching { JSONObject(argsJson) }.getOrNull()
        return if (args == null) {
            ToolExecutionResult(
                "Error: malformed arguments", false,
                errorCode = ToolErrorCode.INVALID_ARGUMENTS,
            )
        } else {
            val action = args.optString("action", "").trim().lowercase()
            val server = args.optString("server", "").trim()
            val tool = args.optString("tool", "").trim()
            val toolArgs = args.optString("args", "").trim()
            val requestedTimeout = if (args.has("timeout") && !args.isNull("timeout")) {
                args.optInt("timeout", DEFAULT_TIMEOUT_SEC)
            } else {
                options.serverTimeoutSec ?: DEFAULT_TIMEOUT_SEC
            }
            val timeoutSec = requestedTimeout.coerceIn(MIN_TIMEOUT_SEC, MAX_TIMEOUT_SEC)
            val refresh = args.optBoolean("refresh", false)
            val approvalFailure = mcpApprovalFailure(options.approvalEnvelope, options.approvalGranted)
            val ctx = McpCallContext(
                sessionId = sessionId,
                allowedServers = allowedServers,
                timeoutSec = timeoutSec,
                runner = runner,
                cap = options.cap,
                poolKey = McpPoolKey.forServer(sessionId, options.workspaceKey, options.isolation),
                refresh = refresh,
                waitTimeoutMs = options.waitTimeoutMs,
            )
            when {
                approvalFailure != null -> approvalFailure
                action == "list" -> handleList(ctx)
                action == "tools" -> handleTools(server, ctx)
                action == "call" -> handleCall(server, tool, toolArgs, ctx)
                else -> ToolExecutionResult(
                    "Error: unknown action '$action' — use list | tools | call", false,
                    errorCode = ToolErrorCode.INVALID_ARGUMENTS,
                )
            }
        }
    }

    private suspend fun handleList(ctx: McpCallContext): ToolExecutionResult {
        val res = ctx.runner(listOf("list"), ctx.timeoutSec)
        if (!res.success) return mcpModelResult(res, ctx.cap, "MCP server list")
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
        val cached = if (!ctx.refresh) McpToolCatalogCache.DEFAULT.get(ctx.poolKey, server) else null
        return if (cached != null) {
            ToolExecutionResult(mcpCapModel(cached.rawOutput, ctx.cap), true)
        } else {
            McpServerStatusRegistry.DEFAULT.setStatus(server, McpServerState.PENDING, "fetching tools")
            val latch = McpWaitLatch.DEFAULT.run(mcpWaitKey(ctx, "tools", server), ctx.waitTimeoutMs) {
                val argv = if (ctx.refresh) listOf("tools", server, "--refresh") else listOf("tools", server)
                ctx.runner(argv, ctx.timeoutSec)
            }
            when (latch) {
                McpLatchResult.TimedOut -> mcpWaitTimeout(
                    server,
                    if (ctx.refresh) "tools refresh" else "tools request",
                )
                is McpLatchResult.Done<*> -> mcpToolsResult(
                    server, latch.value as ToolExecutionResult, ctx,
                )
            }
        }
    }

    private fun mcpToolsResult(
        server: String,
        res: ToolExecutionResult,
        ctx: McpCallContext,
    ): ToolExecutionResult {
        if (!res.success) {
            McpToolCatalogCache.DEFAULT.invalidate(ctx.poolKey, server)
            McpServerStatusRegistry.DEFAULT.recordResult(server, false, res.output)
            val operation = if (ctx.refresh) {
                "MCP tools refresh for server '$server'"
            } else {
                "MCP tools request for server '$server'"
            }
            return mcpModelResult(res, ctx.cap, operation)
        }
        return when (val parsed = McpLiveRecheck.parseToolsOutput(res.output)) {
            is McpToolsParseResult.Error -> {
                McpToolCatalogCache.DEFAULT.invalidate(ctx.poolKey, server)
                McpServerStatusRegistry.DEFAULT.recordResult(server, false, parsed.message)
                ToolExecutionResult(
                    "Error: invalid MCP tools/list output for '$server': ${parsed.message}",
                    false,
                    errorCode = ToolErrorCode.MCP_ERROR,
                )
            }
            is McpToolsParseResult.Ok -> {
                McpLiveRecheck.recordTools(ctx.sessionId, server, parsed.snapshot)
                McpToolCatalogCache.DEFAULT.put(ctx.poolKey, server, parsed.snapshot, res.output)
                McpServerStatusRegistry.DEFAULT.recordResult(server, true, "")
                ToolExecutionResult(mcpCapModel(res.output, ctx.cap), true)
            }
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
     * checked). [P-31] The pool key rides in MINIS_MCP_POOL_KEY so sessions
     * and workspaces stay isolated in the guest daemon.
     */
    private suspend fun runCliRaw(
        sessionId: String,
        argv: List<String>,
        timeoutSec: Int,
        context: android.content.Context,
        poolKey: McpPoolKey,
    ): ToolExecutionResult {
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
                            McpServerStatusRegistry.DEFAULT.setStatus(
                                server, McpServerState.DISABLED, "disabled in MCP settings",
                            )
                            return ToolExecutionResult(
                                "Server '$server' is disabled in the MCP settings", false,
                                errorCode = ToolErrorCode.MCP_ERROR)
                        }
                    }
                }
            }
        }
        val quoted = argv.joinToString(" ") { mcpShellQuote(it) }
        val poolEnv = "MINIS_MCP_POOL_KEY=${mcpShellQuote(poolKey.wireKey())} "
        val result = com.openminis.app.sandbox.ExecutionCoordinator.execute(
            sessionId = sessionId,
            command = "${poolEnv}minis-mcp-cli $quoted",
            timeout = timeoutSec * 1000L,
            output = com.openminis.app.sandbox.ExecutionCoordinator.OutputOptions(
                maxChars = null,
                artifactToolName = NAME,
            ),
        )
        val output = result.output.trim()
        val timedOut = result.exitCode == EXIT_TIMEOUT &&
            output.startsWith(RAW_TIMEOUT_OUTPUT_PREFIX)
        val ok = result.exitCode == 0
        return ToolExecutionResult(
            output = output,
            success = ok,
            timedOut = timedOut,
            errorCode = if (timedOut) ToolErrorCode.TIMEOUT else null,
        )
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
