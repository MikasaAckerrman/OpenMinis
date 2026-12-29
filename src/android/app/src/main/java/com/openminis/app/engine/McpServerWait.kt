package com.openminis.app.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** [P-57] Server lifecycle state used by WaitForMcpServers and ToolSearch. */
enum class McpServerState { CONNECTED, PENDING, FAILED, NEEDS_AUTH, DISABLED, UNKNOWN }

data class McpServerStatus(
    val name: String,
    val state: McpServerState,
    val detail: String? = null,
)

data class McpWaitOutcome(
    val ready: Boolean,
    val connected: List<String>,
    val failed: List<String>,
    val stillPending: List<String>,
    val needsAuth: List<String>,
    val disabled: List<String>,
    val unknown: List<String>,
)

/** [P-57] Pure ZCode WaitForMcpServers classification. */
object McpServerWaitEngine {
    fun classify(
        statuses: Collection<McpServerStatus>,
        requested: List<String>?,
    ): McpWaitOutcome {
        val selected = selection(statuses, requested)
        val groups = selected.groupBy { it.state }
        val connected = groups.names(McpServerState.CONNECTED)
        val failed = groups.names(McpServerState.FAILED)
        val pending = groups.names(McpServerState.PENDING)
        val needsAuth = groups.names(McpServerState.NEEDS_AUTH)
        val disabled = groups.names(McpServerState.DISABLED)
        val unknown = groups.names(McpServerState.UNKNOWN)
        return McpWaitOutcome(
            ready = failed.isEmpty() && pending.isEmpty() && needsAuth.isEmpty() &&
                disabled.isEmpty() && unknown.isEmpty(),
            connected = connected,
            failed = failed,
            stillPending = pending,
            needsAuth = needsAuth,
            disabled = disabled,
            unknown = unknown,
        )
    }

    @Suppress("ReturnCount")
    private fun selection(
        all: Collection<McpServerStatus>,
        requested: List<String>?,
    ): List<McpServerStatus> {
        val names = requested
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
        if (names == null) return all.sortedBy { it.name.lowercase() }
        if (names.isEmpty()) return all.sortedBy { it.name.lowercase() }
        val byName = all.associateBy { it.name.trim().lowercase() }
        return names.map { name ->
            byName[name.lowercase()] ?: McpServerStatus(name, McpServerState.UNKNOWN)
        }
    }

    private fun Map<McpServerState, List<McpServerStatus>>.names(
        state: McpServerState,
    ): List<String> = this[state].orEmpty().map { it.name }
}

/**
 * [P-57] Process-wide MCP server status registry. Connections/calls publish
 * state transitions; WaitForMcpServers waits for PENDING servers until the
 * injected deadline (bounded to 5 s by the tool) without creating or
 * authorizing connections itself.
 */
class McpServerStatusRegistry(
    private val clockMs: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {
    private val lock = Any()
    private val states = LinkedHashMap<String, McpServerStatus>()
    private val waiters = ArrayList<CompletableDeferred<Unit>>()

    fun setStatus(name: String, state: McpServerState, detail: String? = null) {
        val key = name.trim().lowercase()
        if (key.isEmpty()) return
        val toComplete = synchronized(lock) {
            states[key] = McpServerStatus(name.trim(), state, detail)
            val current = waiters.toList()
            waiters.clear()
            current
        }
        toComplete.forEach { it.complete(Unit) }
    }

    fun status(name: String): McpServerStatus? =
        synchronized(lock) { states[name.trim().lowercase()] }

    fun snapshot(): List<McpServerStatus> =
        synchronized(lock) { states.values.toList() }

    fun clearForTests() {
        synchronized(lock) {
            states.clear()
            val current = waiters.toList()
            waiters.clear()
            current.forEach { it.complete(Unit) }
        }
    }

    suspend fun waitFor(
        servers: List<String>?,
        timeoutMs: Long = DEFAULT_WAIT_MS,
    ): McpWaitOutcome {
        val deadline = clockMs() + timeoutMs.coerceAtLeast(0L)
        while (true) {
            val remaining = deadline - clockMs()
            val (outcome, gate) = synchronized(lock) {
                val current = McpServerWaitEngine.classify(states.values, servers)
                if (current.stillPending.isEmpty() || remaining <= 0L) {
                    current to null
                } else {
                    val next = CompletableDeferred<Unit>()
                    waiters.add(next)
                    current to next
                }
            }
            if (gate == null) return outcome
            try {
                withTimeoutOrNull(remaining) { gate.await() }
            } finally {
                synchronized(lock) { waiters.remove(gate) }
            }
        }
    }

    /** [P-57] Map one MCP runner outcome to the registry state. */
    fun recordResult(server: String, success: Boolean, output: String) {
        if (!success && status(server)?.state == McpServerState.DISABLED) return
        val state = when {
            success -> McpServerState.CONNECTED
            needsAuth(output) -> McpServerState.NEEDS_AUTH
            else -> McpServerState.FAILED
        }
        setStatus(server, state, if (success) null else output.take(DETAIL_CHARS))
    }

    private fun needsAuth(output: String): Boolean {
        val text = output.lowercase()
        return "401" in text || "unauthorized" in text || "auth_required" in text ||
            "needs auth" in text || "authentication" in text
    }

    companion object {
        const val DEFAULT_WAIT_MS = 5_000L
        private const val DETAIL_CHARS = 200
        private const val NANOS_PER_MILLI = 1_000_000L
        val DEFAULT = McpServerStatusRegistry()
    }
}
