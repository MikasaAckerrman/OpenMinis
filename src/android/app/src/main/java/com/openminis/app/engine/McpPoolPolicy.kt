package com.openminis.app.engine

import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import org.json.JSONObject

/**
 * [P-31][ZC-PP-033] Stable pool identity for one session/workspace pair.
 * The guest daemon receives this wire key in `MINIS_MCP_POOL_KEY`; two
 * sessions or two workspaces never share an MCP connection.
 */
data class McpPoolKey(
    val sessionId: String,
    val workspaceKey: String = "",
) {
    fun wireKey(): String {
        val session = sanitize(sessionId).ifEmpty { "session" }
        val workspace = workspaceKey.trim()
        if (workspace.isEmpty()) return session
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(workspace.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(WORKSPACE_HASH_CHARS)
        return "$session-$digest"
    }

    private fun sanitize(value: String): String = value.trim()
        .map { ch -> if (ch.isLetterOrDigit() || ch in "._-") ch else '_' }
        .joinToString("")
        .take(MAX_KEY_CHARS)

    companion object {
        private const val WORKSPACE_HASH_CHARS = 12
        private const val MAX_KEY_CHARS = 64

        /**
         * [P-57] Per-server isolation: `isolation: "session"` shares one
         * connection inside a session; `"workspace"` adds the workspace hash.
         * Unspecified keeps the legacy session+workspace key.
         */
        fun forServer(sessionId: String, workspaceKey: String, isolation: String?): McpPoolKey =
            when (isolation?.trim()?.lowercase()) {
                "session" -> McpPoolKey(sessionId, "")
                "workspace" -> McpPoolKey(sessionId, workspaceKey)
                else -> McpPoolKey(sessionId, workspaceKey)
            }
    }
}

/** [P-31] One error envelope emitted by `minis-mcp-cli --json`. */
data class McpCliError(
    val code: String,
    val message: String,
    val retryable: Boolean,
) {
    val terminal: Boolean get() = !retryable
}

/**
 * [P-31][ZC-PP-033] Recovery budget and terminal-error classification for
 * MCP calls. Only reconnectable transport/session failures are retried;
 * HTTP 5xx/4xx, timeouts and auth failures are terminal and surface at once.
 * The total loop is bounded by [MAX_RECOVERY_ATTEMPTS].
 */
object McpRecoveryPolicy {
    const val MAX_RECOVERY_ATTEMPTS = 5

    private val RETRY_LIMITS = mapOf(
        "SESSION_EXPIRED" to 1,
        "STDIO_CRASH" to 1,
        "CONNECTION_CLOSED" to 2,
    )

    private val TOOL_ERROR_CODES = mapOf(
        "TIMEOUT" to ToolErrorCode.TIMEOUT,
        "AUTH_REQUIRED" to ToolErrorCode.MCP_ERROR,
        "MCP_ERROR" to ToolErrorCode.MCP_ERROR,
        "CONNECTION_ERROR" to ToolErrorCode.MCP_ERROR,
    )

    fun parseCliError(output: String?): McpCliError? {
        val text = output?.trim().orEmpty()
        val json = if (text.isEmpty()) {
            null
        } else {
            try {
                JSONObject(text)
            } catch (_: JSONException) {
                null
            }
        }
        val error = json?.optString("error", "").orEmpty()
        val rawCode = json?.optString("code", "").orEmpty()
        val valid = json != null && (error.isNotEmpty() || rawCode.isNotEmpty())
        val code = rawCode.trim().uppercase().ifEmpty { "MCP_ERROR" }
        return if (valid) {
            McpCliError(code = code, message = error, retryable = code in RETRY_LIMITS)
        } else {
            null
        }
    }

    /**
     * [attempt] is the number of attempts already made (1 after the first
     * failure). [codeAttempts] counts prior retries for this same code.
     */
    fun shouldRetry(error: McpCliError, attempt: Int, codeAttempts: Int = 0): Boolean =
        attempt < MAX_RECOVERY_ATTEMPTS &&
            error.retryable &&
            codeAttempts < (RETRY_LIMITS[error.code] ?: 0)

    fun toolErrorCode(error: McpCliError?): ToolErrorCode? = error?.let { TOOL_ERROR_CODES[it.code] }
}

sealed interface McpLatchResult<out T> {
    data class Done<T>(val value: T) : McpLatchResult<T>
    data object TimedOut : McpLatchResult<Nothing>
}

/**
 * [P-31][ZC-RT-024] Bounded per-key serialization latch for cold MCP connects.
 * Callers sharing a key take turns instead of sharing one caller's final
 * result: the owner runs its own block to completion, and a waiter bounded by
 * its own wait deadline later acquires the gate and runs its own block.
 * [timeoutMs] limits only how long a caller waits to acquire the gate; the
 * block keeps its own execution budget (the MCP runner owns the CLI timeout).
 * Owner failure or cancellation releases the gate without cancelling waiters;
 * every caller only receives the result of its own block.
 */
class McpWaitLatch(
    private val clock: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {
    private val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    suspend fun <T> run(
        key: String,
        timeoutMs: Long = FIRST_CONNECT_WAIT_MS,
        block: suspend () -> T,
    ): McpLatchResult<T> {
        val deadline = clock() + timeoutMs.coerceAtLeast(1L)
        var outcome: McpLatchResult<T>? = null
        while (outcome == null) {
            val remaining = deadline - clock()
            outcome = if (remaining <= 0L) {
                McpLatchResult.TimedOut
            } else {
                acquireOrWait(key, remaining, block)
            }
        }
        return outcome
    }

    private suspend fun <T> acquireOrWait(
        key: String,
        remaining: Long,
        block: suspend () -> T,
    ): McpLatchResult<T>? {
        val gate = CompletableDeferred<Unit>()
        val existing = gates.putIfAbsent(key, gate)
        return if (existing == null) {
            runOwner(key, gate, block)
        } else {
            withTimeoutOrNull(remaining) { existing.await() }
            null
        }
    }

    private suspend fun <T> runOwner(
        key: String,
        gate: CompletableDeferred<Unit>,
        block: suspend () -> T,
    ): McpLatchResult<T> = try {
        McpLatchResult.Done(block())
    } finally {
        gates.remove(key, gate)
        gate.complete(Unit)
    }

    companion object {
        const val FIRST_CONNECT_WAIT_MS = 10_000L
        const val UI_WAIT_MS = 5_000L
        private const val NANOS_PER_MILLI = 1_000_000L
        val DEFAULT = McpWaitLatch()
    }
}
