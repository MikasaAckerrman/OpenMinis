package com.openminis.app.tools

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.engine.McpSearchCandidate
import com.openminis.app.engine.McpSearchFailure
import com.openminis.app.engine.McpSearchResult
import com.openminis.app.engine.McpServerState
import com.openminis.app.engine.McpServerStatusRegistry
import com.openminis.app.engine.McpToolSearchEngine
import com.openminis.app.engine.ToolErrorCode
import org.json.JSONObject

/** [P-57] ZCode-compatible ToolSearch tool over the deferred MCP catalog. */
object ToolSearchTool {
    const val NAME = "ToolSearch"
    const val ALIAS = "LocalToolSearch"
    private const val MAX_OUTPUT_CHARS = 8_000
    private const val DEFAULT_PREVIEW_CHARS = 160
    private const val WAIT_TIMEOUT_MS = 5_000L

    data class Catalog(
        val candidates: List<McpSearchCandidate> = emptyList(),
        val pendingServers: List<String> = emptyList(),
        val failedServers: List<McpSearchFailure> = emptyList(),
    )

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Search deferred MCP tools and load their definitions. Use " +
            "`select:<name>` for an exact tool name or keywords for a ranked search. " +
            "Loaded tools are not searchable here and need no loading.",
        parameters = mapOf(
            "query" to AgentToolParam(
                type = "string",
                description = "Tool name (`select:mcp__server__tool`) or search keywords.",
            ),
            "max_results" to AgentToolParam(
                type = "integer",
                description = "Maximum matches (default ${McpToolSearchEngine.DEFAULT_MAX_RESULTS}, " +
                    "max ${McpToolSearchEngine.MAX_RESULTS_LIMIT}).",
            ),
        ),
        required = listOf("query"),
    )

    @Suppress("ReturnCount")
    internal suspend fun executeCore(
        argsJson: String,
        registry: McpServerStatusRegistry = McpServerStatusRegistry.DEFAULT,
        waitTimeoutMs: Long = WAIT_TIMEOUT_MS,
        catalog: () -> Catalog,
    ): ToolExecutionResult {
        val args = try {
            JSONObject(argsJson)
        } catch (_: org.json.JSONException) {
            null
        } ?: return invalidArguments("malformed arguments")
        val query = args.optString("query", "").trim()
        if (query.isEmpty()) return invalidArguments("'query' is required")
        val maxResults = args.optInt("max_results", McpToolSearchEngine.DEFAULT_MAX_RESULTS)
        val view = catalog()
        var result = search(query, maxResults, view)
        val pendingToWait = result.pendingServers.ifEmpty {
            registry.snapshot()
                .filter { it.state == McpServerState.PENDING }
                .map { it.name }
        }
        if (result.matches.isEmpty() && pendingToWait.isNotEmpty()) {
            registry.waitFor(
                pendingToWait,
                waitTimeoutMs.coerceIn(0L, WAIT_TIMEOUT_MS),
            )
            result = search(query, maxResults, catalog())
        }
        return ToolExecutionResult(
            output = cap(render(result)),
            success = true,
        )
    }

    private fun search(query: String, maxResults: Int, view: Catalog): McpSearchResult =
        McpToolSearchEngine.search(
            query = query,
            candidates = view.candidates,
            maxResults = maxResults,
            pendingServers = view.pendingServers,
            failedServers = view.failedServers,
        )

    private fun invalidArguments(reason: String): ToolExecutionResult = ToolExecutionResult(
        "Error: invalid ToolSearch arguments: $reason",
        false,
        errorCode = ToolErrorCode.INVALID_ARGUMENTS,
    )

    internal fun render(result: McpSearchResult): String {
        if (result.matches.isEmpty()) return renderMiss(result)
        return buildString {
            append("matches:\n")
            for (candidate in result.matches) {
                append("- name: ").append(candidate.name).append('\n')
                append("  server: ").append(candidate.serverName).append('\n')
                append("  tool: ").append(candidate.toolName).append('\n')
                if (candidate.description.isNotBlank()) {
                    append("  description: ")
                    append(candidate.description.take(DEFAULT_PREVIEW_CHARS))
                    append('\n')
                }
            }
            append("total_deferred_tools: ").append(result.totalDeferred)
        }
    }

    private fun renderMiss(result: McpSearchResult): String {
        if (result.pendingServers.isEmpty() && result.failedServers.isEmpty()) {
            return "No matching deferred tools found. Loaded tools are not searchable " +
                "here and need no loading. Check your loaded tool list and query; try " +
                "corrected spelling, alternative names, or broader keywords before " +
                "concluding a tool is missing."
        }
        return buildString {
            if (result.pendingServers.isNotEmpty()) {
                append("Pending MCP servers: ")
                append(result.pendingServers.joinToString(", "))
                append('\n')
            }
            if (result.failedServers.isNotEmpty()) {
                append("Failed MCP servers: ")
                append(result.failedServers.joinToString(", ") { failure ->
                    failure.message?.takeIf { it.isNotBlank() }?.let { "${failure.server} ($it)" }
                        ?: failure.server
                })
            }
        }.trim()
    }

    private fun cap(output: String): String =
        if (output.length <= MAX_OUTPUT_CHARS) {
            output
        } else {
            output.take(MAX_OUTPUT_CHARS) + "\n…(ToolSearch output truncated)"
        }
}
