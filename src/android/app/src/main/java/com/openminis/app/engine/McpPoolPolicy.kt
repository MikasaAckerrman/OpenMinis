package com.openminis.app.engine

import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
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
 * [P-31][ZC-RT-024] Bounded single-flight wait/latch for cold MCP connects.
 * Concurrent callers for the same key share the first caller's result; the
 * owner's block is bounded by the same timeout, and waiters return an explicit
 * [McpLatchResult.TimedOut] instead of hanging past their deadline.
 */
class McpWaitLatch(
    private val clock: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {
    private val gates = ConcurrentHashMap<String, CompletableDeferred<McpLatchResult<Any?>>>()

    suspend fun <T> run(
        key: String,
        timeoutMs: Long = FIRST_CONNECT_WAIT_MS,
        block: suspend () -> T,
    ): McpLatchResult<T> {
        val deadline = clock() + timeoutMs.coerceAtLeast(1L)
        var result: McpLatchResult<T>? = null
        while (result == null) {
            val gate = CompletableDeferred<McpLatchResult<Any?>>()
            val existing = gates.putIfAbsent(key, gate)
            result = if (existing == null) {
                runOwner(key, gate, timeoutMs, block)
            } else {
                awaitShared(existing, deadline)
            }
        }
        return requireNotNull(result)
    }

    @Suppress("UNCHECKED_CAST", "TooGenericExceptionCaught")
    private suspend fun <T> runOwner(
        key: String,
        gate: CompletableDeferred<McpLatchResult<Any?>>,
        timeoutMs: Long,
        block: suspend () -> T,
    ): McpLatchResult<T> {
        var result: McpLatchResult<T>? = null
        try {
            val shared: McpLatchResult<Any?> =
                withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) { block() }
                    ?.let { McpLatchResult.Done(it) }
                    ?: McpLatchResult.TimedOut
            result = shared as McpLatchResult<T>
        } catch (e: Exception) {
            gates.remove(key, gate)
            gate.completeExceptionally(e)
            throw e
        } finally {
            val completed = result
            if (completed != null) {
                gates.remove(key, gate)
                gate.complete(completed as McpLatchResult<Any?>)
            }
        }
        return requireNotNull(result)
    }

    @Suppress("UNCHECKED_CAST", "TooGenericExceptionCaught", "InstanceOfCheckForException")
    private suspend fun <T> awaitShared(
        existing: CompletableDeferred<McpLatchResult<Any?>>,
        deadline: Long,
    ): McpLatchResult<T>? {
        val remaining = deadline - clock()
        val shared = if (remaining > 0L) {
            try {
                withTimeoutOrNull(remaining) { existing.await() }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                null
            }
        } else {
            null
        }
        return when {
            shared != null -> shared as McpLatchResult<T>
            clock() >= deadline -> McpLatchResult.TimedOut
            else -> null
        }
    }

    companion object {
        const val FIRST_CONNECT_WAIT_MS = 10_000L
        const val UI_WAIT_MS = 5_000L
        private const val NANOS_PER_MILLI = 1_000_000L
        val DEFAULT = McpWaitLatch()
    }
}
