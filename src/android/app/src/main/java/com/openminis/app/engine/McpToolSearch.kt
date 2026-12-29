package com.openminis.app.engine

/** [P-57] One deferred-search candidate projected from an exposed MCP tool. */
data class McpSearchCandidate(
    val name: String,
    val serverName: String,
    val toolName: String,
    val description: String,
    val searchHint: String?,
    val deferred: Boolean,
)

data class McpSearchFailure(val server: String, val message: String? = null)

/**
 * [P-57] Result of a ToolSearch lookup. Pending/failed MCP servers ride the
 * result only on a miss so ToolSearch can explain why a tool is not there.
 */
data class McpSearchResult(
    val query: String,
    val matches: List<McpSearchCandidate>,
    val totalDeferred: Int,
    val pendingServers: List<String> = emptyList(),
    val failedServers: List<McpSearchFailure> = emptyList(),
)

/**
 * [P-57] Pure deferred-tool search (ZCode ToolSearch semantics):
 * `select:a,b` matches exact names; otherwise keywords rank over tool name,
 * server/tool, search hint and description. Only deferred tools are
 * searchable — already-loaded tools need no search.
 */
object McpToolSearchEngine {
    const val DEFAULT_MAX_RESULTS = 5
    const val MAX_RESULTS_LIMIT = 50
    private const val SELECT_PREFIX = "select:"
    private const val SCORE_EXACT = 100
    private const val SCORE_TOOL_EXACT = 80
    private const val SCORE_NAME = 40
    private const val SCORE_TOOL = 30
    private const val SCORE_SERVER = 20
    private const val SCORE_HINT = 15
    private const val SCORE_DESCRIPTION = 10

    fun candidates(plan: McpToolSurfacePlan): List<McpSearchCandidate> =
        plan.tools.map { tool ->
            McpSearchCandidate(
                name = tool.modelName,
                serverName = tool.serverName,
                toolName = tool.toolName,
                description = tool.description,
                searchHint = tool.searchHint,
                deferred = tool.shouldDefer && !tool.alwaysLoad,
            )
        }

    fun search(
        query: String,
        candidates: List<McpSearchCandidate>,
        maxResults: Int = DEFAULT_MAX_RESULTS,
        pendingServers: List<String> = emptyList(),
        failedServers: List<McpSearchFailure> = emptyList(),
    ): McpSearchResult {
        val deferred = candidates.filter { it.deferred }
        val trimmed = query.trim()
        val cap = maxResults.coerceIn(1, MAX_RESULTS_LIMIT)
        val matches = if (trimmed.startsWith(SELECT_PREFIX, ignoreCase = true)) {
            selectMatches(trimmed.substring(SELECT_PREFIX.length), deferred).take(cap)
        } else {
            keywordMatches(trimmed, deferred).take(cap)
        }
        return McpSearchResult(
            query = query,
            matches = matches,
            totalDeferred = deferred.size,
            pendingServers = pendingServers.takeIf { matches.isEmpty() }.orEmpty(),
            failedServers = failedServers.takeIf { matches.isEmpty() }.orEmpty(),
        )
    }

    private fun selectMatches(raw: String, candidates: List<McpSearchCandidate>): List<McpSearchCandidate> {
        val requested = raw.split(',')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        if (requested.isEmpty()) return emptyList()
        return requested.flatMap { name ->
            candidates.filter {
                it.name.lowercase() == name || it.toolName.lowercase() == name
            }
        }.distinctBy { it.name }
    }

    private fun keywordMatches(query: String, candidates: List<McpSearchCandidate>): List<McpSearchCandidate> {
        val tokens = query.lowercase().split(WHITESPACE).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()
        return candidates
            .map { candidate -> candidate to score(candidate, tokens) }
            .filter { (_, score) -> score > 0 }
            .sortedWith(compareByDescending<Pair<McpSearchCandidate, Int>> { it.second }
                .thenBy { it.first.name })
            .map { it.first }
    }

    private fun score(candidate: McpSearchCandidate, tokens: List<String>): Int {
        val name = candidate.name.lowercase()
        val tool = candidate.toolName.lowercase()
        val server = candidate.serverName.lowercase()
        val description = candidate.description.lowercase()
        val hint = candidate.searchHint?.lowercase().orEmpty()
        var score = 0
        for (token in tokens) {
            score += when {
                name == token || name.endsWith("__$token") -> SCORE_EXACT
                tool == token -> SCORE_TOOL_EXACT
                name.contains(token) -> SCORE_NAME
                tool.contains(token) -> SCORE_TOOL
                server.contains(token) -> SCORE_SERVER
                hint.contains(token) -> SCORE_HINT
                description.contains(token) -> SCORE_DESCRIPTION
                else -> 0
            }
        }
        return score
    }

    private val WHITESPACE = Regex("\\s+")
}
