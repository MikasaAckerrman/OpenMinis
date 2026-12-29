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
    /** [P-57] ZCode safety annotations used for concurrency/approval decisions. */
    val idempotentHint: Boolean? = null,
    val catalogOnly: Boolean = false,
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

private const val CACHE_MAX_SESSIONS = 64
private const val CACHE_MAX_SERVERS_PER_SESSION = 16
private const val CACHE_TTL_MS = 30L * 60L * 1000L
private const val CACHE_INITIAL_SESSIONS = 16
private const val CACHE_INITIAL_SERVERS = 4
private const val CACHE_LOAD_FACTOR = 0.75f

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
 *
 * [P-48] The per-session map is bounded and expires idle sessions: at most
 * [MAX_SESSIONS] sessions (LRU), [MAX_SERVERS_PER_SESSION] servers each, and
 * a baseline older than [TTL_MS] is dropped (the next live call creates a
 * fresh baseline). `SessionPurge` clears a deleted session explicitly.
 */
object McpLiveRecheck {
    internal const val MAX_SESSIONS = CACHE_MAX_SESSIONS
    internal const val MAX_SERVERS_PER_SESSION = CACHE_MAX_SERVERS_PER_SESSION
    internal const val TTL_MS = CACHE_TTL_MS

    /** [P-48] Test seam for TTL/eviction; null = wall clock. */
    @Volatile
    internal var clockForTest: (() -> Long)? = null

    private val cache = McpSnapshotCache { clockForTest?.invoke() ?: System.currentTimeMillis() }

    fun parseToolsOutput(output: String): McpToolsParseResult = parseMcpToolsOutput(output)

    fun recordTools(sessionId: String, server: String, snapshot: McpToolsSnapshot) {
        cache.put(sessionId, server, snapshot)
    }

    fun recordedDigest(sessionId: String, server: String): String? =
        cache.digest(sessionId, server)

    /** [P-31] Latest recorded classification for one tool, if a baseline exists. */
    fun classificationFor(
        sessionId: String,
        server: String,
        toolName: String,
    ): McpToolClassification? = cache.classification(sessionId, server, toolName)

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
        cache.clearSession(sessionId)
    }

    fun clearAllForTests() {
        cache.clear()
        clockForTest = null
    }

    internal fun sessionCountForTest(): Int = cache.sessionCount()

    internal fun serverCountForTest(sessionId: String): Int = cache.serverCount(sessionId)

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
            live.catalogOnly -> McpRecheckDecision.Blocked(
                "MCP tool '$toolName' on server '$server' is catalog-only and cannot be called; " +
                    "tool was not called.",
            )
            argError != null -> McpRecheckDecision.Blocked(
                "MCP arguments do not match the live schema for '$toolName': $argError; " +
                    "tool was not called.",
            )
            else -> cache.verifyBaseline(sessionId, server, toolName, snapshot, live)
        }
    }
}

/**
 * [P-48] Bounded per-session snapshot store with idle-TTL and LRU eviction.
 * All methods are synchronized on the cache instance.
 */
private class SessionSnapshots(
    val servers: MutableMap<String, McpToolsSnapshot> = LinkedHashMap(
        CACHE_INITIAL_SERVERS,
        CACHE_LOAD_FACTOR,
        true,
    ),
    var touchedAtMs: Long,
)

private class McpSnapshotCache(private val clock: () -> Long) {
    private val snapshots = LinkedHashMap<String, SessionSnapshots>(
        CACHE_INITIAL_SESSIONS,
        CACHE_LOAD_FACTOR,
        true,
    )

    @Synchronized
    fun put(sessionId: String, server: String, snapshot: McpToolsSnapshot) {
        val now = clock()
        pruneExpiredLocked(snapshots, now)
        val session = sessionForLocked(sessionId, now)
        session.servers[mcpServerKey(server)] = snapshot
        trimServersLocked(session)
        trimSessionsLocked(snapshots)
    }

    @Synchronized
    fun digest(sessionId: String, server: String): String? =
        sessionLocked(sessionId)?.servers?.get(mcpServerKey(server))?.digest

    @Synchronized
    fun classification(
        sessionId: String,
        server: String,
        toolName: String,
    ): McpToolClassification? =
        sessionLocked(sessionId)?.servers?.get(mcpServerKey(server))?.tool(toolName)?.classification

    @Synchronized
    fun verifyBaseline(
        sessionId: String,
        server: String,
        toolName: String,
        snapshot: McpToolsSnapshot,
        live: McpToolDescriptor,
    ): McpRecheckDecision {
        val now = clock()
        pruneExpiredLocked(snapshots, now)
        val key = mcpServerKey(server)
        val session = sessionForLocked(sessionId, now)
        val prior = session.servers[key]
        return when {
            prior == null -> {
                session.servers[key] = snapshot
                trimServersLocked(session)
                trimSessionsLocked(snapshots)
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

    @Synchronized
    fun clearSession(sessionId: String) {
        snapshots.remove(sessionId)
    }

    @Synchronized
    fun clear() {
        snapshots.clear()
    }

    @Synchronized
    fun sessionCount(): Int = snapshots.size

    @Synchronized
    fun serverCount(sessionId: String): Int = snapshots[sessionId]?.servers?.size ?: 0

    private fun sessionLocked(sessionId: String): SessionSnapshots? {
        val now = clock()
        pruneExpiredLocked(snapshots, now)
        val session = snapshots[sessionId] ?: return null
        session.touchedAtMs = now
        return session
    }

    private fun sessionForLocked(sessionId: String, now: Long): SessionSnapshots {
        val session = snapshots.getOrPut(sessionId) { SessionSnapshots(touchedAtMs = now) }
        session.touchedAtMs = now
        return session
    }
}

private fun pruneExpiredLocked(snapshots: MutableMap<String, SessionSnapshots>, now: Long) {
    val iterator = snapshots.entries.iterator()
    while (iterator.hasNext()) {
        if (now - iterator.next().value.touchedAtMs > CACHE_TTL_MS) iterator.remove()
    }
}

private fun trimServersLocked(session: SessionSnapshots) {
    while (session.servers.size > CACHE_MAX_SERVERS_PER_SESSION) {
        val eldest = session.servers.keys.firstOrNull() ?: break
        session.servers.remove(eldest)
    }
}

private fun trimSessionsLocked(snapshots: MutableMap<String, SessionSnapshots>) {
    while (snapshots.size > CACHE_MAX_SESSIONS) {
        val eldest = snapshots.keys.firstOrNull() ?: break
        snapshots.remove(eldest)
    }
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
