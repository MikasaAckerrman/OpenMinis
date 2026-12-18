package com.openminis.app.engine

/** [P-26] Conservative classification of one live MCP tool descriptor. */
enum class McpToolClassification { READ_ONLY, MUTATING, DESTRUCTIVE, UNKNOWN }

/** Normalized descriptor of one MCP tool as returned by live `tools/list`. */
data class McpToolDescriptor(
    val name: String,
    val description: String,
    val schemaJson: String,
    val schemaDigest: String,
    val descriptorDigest: String,
    val classification: McpToolClassification,
    val readOnlyHint: Boolean? = null,
    val destructiveHint: Boolean? = null,
    /** [P-31] Raw tool timeout metadata (ms); sanitized/clamped by the catalog cache. */
    val timeoutMs: Long? = null,
    val visibility: String? = null,
    val alwaysLoad: Boolean = false,
    val searchHint: String? = null,
)

/** Whole live `tools/list` snapshot for one `(session, server)` baseline. */
data class McpToolsSnapshot(
    val tools: Map<String, McpToolDescriptor>,
    val digest: String,
) {
    fun tool(name: String): McpToolDescriptor? = tools[name]
}

sealed interface McpToolsParseResult {
    data class Ok(val snapshot: McpToolsSnapshot) : McpToolsParseResult
    data class Error(val message: String) : McpToolsParseResult
}

sealed interface McpRecheckDecision {
    data class Allowed(
        val descriptor: McpToolDescriptor,
        val baselineCreated: Boolean,
    ) : McpRecheckDecision

    data class Blocked(val reason: String) : McpRecheckDecision
}

/**
 * [P-26][ZC-RT-022] Live MCP descriptor guard.
 *
 * `action=tools` records a per-(session, server) snapshot of the live
 * descriptor list. Before every `action=call`, McpCallTool re-fetches
 * `tools/list` and passes the raw output here: the requested tool must still
 * be advertised, its arguments must satisfy the live schema, and the whole
 * live snapshot (schema + classification digest) must still match the
 * recorded baseline. A changed descriptor blocks the call instead of
 * executing a tool blindly; calling `action=tools` refreshes the baseline.
 */
object McpLiveRecheck {

    private val lock = Any()
    private val snapshots = mutableMapOf<String, MutableMap<String, McpToolsSnapshot>>()

    fun parseToolsOutput(output: String): McpToolsParseResult = parseMcpToolsOutput(output)

    fun recordTools(sessionId: String, server: String, snapshot: McpToolsSnapshot) {
        synchronized(lock) {
            sessionsFor(sessionId)[mcpServerKey(server)] = snapshot
        }
    }

    fun recordedDigest(sessionId: String, server: String): String? = synchronized(lock) {
        snapshots[sessionId]?.get(mcpServerKey(server))?.digest
    }

    /** [P-31] Latest recorded classification for one tool, if a baseline exists. */
    fun classificationFor(
        sessionId: String,
        server: String,
        toolName: String,
    ): McpToolClassification? = synchronized(lock) {
        snapshots[sessionId]?.get(mcpServerKey(server))?.tool(toolName)?.classification
    }

    fun verifyCall(
        sessionId: String,
        server: String,
        toolName: String,
        liveToolsOutput: String,
        argsJson: String,
    ): McpRecheckDecision = when (val parsed = parseMcpToolsOutput(liveToolsOutput)) {
        is McpToolsParseResult.Error -> McpRecheckDecision.Blocked(
            "MCP live descriptor check failed for server '$server': ${parsed.message}; " +
                "tool was not called.",
        )
        is McpToolsParseResult.Ok ->
            verifyParsedCall(sessionId, server, toolName, parsed.snapshot, argsJson)
    }

    fun clearSession(sessionId: String) {
        synchronized(lock) { snapshots.remove(sessionId) }
    }

    fun clearAllForTests() {
        synchronized(lock) { snapshots.clear() }
    }

    private fun verifyParsedCall(
        sessionId: String,
        server: String,
        toolName: String,
        snapshot: McpToolsSnapshot,
        argsJson: String,
    ): McpRecheckDecision {
        val live = snapshot.tool(toolName)
        val argError = live?.let { validateMcpArguments(it, argsJson) }
        return when {
            live == null -> McpRecheckDecision.Blocked(
                "MCP tool '$toolName' is no longer advertised by server '$server' after live " +
                    "tools/list; tool was not called. Run mcp(action=\"tools\", " +
                    "server=\"$server\") to refresh.",
            )
            argError != null -> McpRecheckDecision.Blocked(
                "MCP arguments do not match the live schema for '$toolName': $argError; " +
                    "tool was not called.",
            )
            else -> compareWithBaseline(sessionId, server, toolName, snapshot, live)
        }
    }

    private fun compareWithBaseline(
        sessionId: String,
        server: String,
        toolName: String,
        snapshot: McpToolsSnapshot,
        live: McpToolDescriptor,
    ): McpRecheckDecision = synchronized(lock) {
        val key = mcpServerKey(server)
        val prior = snapshots[sessionId]?.get(key)
        when {
            prior == null -> {
                sessionsFor(sessionId)[key] = snapshot
                McpRecheckDecision.Allowed(live, baselineCreated = true)
            }
            prior.digest != snapshot.digest ||
                prior.tool(toolName)?.descriptorDigest != live.descriptorDigest -> {
                val reason = mcpChangeDescription(prior.tool(toolName), live)
                McpRecheckDecision.Blocked(
                    "MCP descriptor changed for server '$server' ($reason); tool '$toolName' " +
                        "was not called. Re-run mcp(action=\"tools\", server=\"$server\") " +
                        "before calling it.",
                )
            }
            else -> McpRecheckDecision.Allowed(live, baselineCreated = false)
        }
    }

    private fun sessionsFor(sessionId: String): MutableMap<String, McpToolsSnapshot> =
        snapshots.getOrPut(sessionId) { mutableMapOf() }
}

private fun mcpServerKey(server: String): String = server.trim().lowercase()

private fun mcpChangeDescription(
    previous: McpToolDescriptor?,
    live: McpToolDescriptor,
): String = when {
    previous == null -> "tool added"
    previous.classification != live.classification ->
        "classification ${previous.classification} -> ${live.classification}"
    previous.schemaDigest != live.schemaDigest -> "input schema changed"
    else -> "descriptor changed"
}
