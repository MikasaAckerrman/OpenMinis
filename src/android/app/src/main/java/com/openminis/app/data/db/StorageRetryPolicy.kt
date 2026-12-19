package com.openminis.app.data.db

/**
 * [P-33 / ZC-PP-025] Bounded retry policy for transient SQLite lock/busy
 * failures during database open and migration.
 *
 * All waits are bounded and small: 8 attempts with exponential backoff
 * (25, 50, 100, 200 … ms) sum to 975 ms, and the outer migration file lock
 * waits at most [LOCK_TIMEOUT_MS] = 5 s. There is no hour-long wait: a stuck
 * lock fails fast with a clear error instead of hanging startup forever.
 */
object StorageRetryPolicy {

    const val MAX_ATTEMPTS = 8
    const val INITIAL_BACKOFF_MS = 25L
    const val MAX_BACKOFF_MS = 200L
    const val LOCK_TIMEOUT_MS = 5_000L
    const val LOCK_POLL_MS = 25L
    private const val BACKOFF_FACTOR = 2
    private const val MAX_CAUSE_DEPTH = 8

    /** Delay after a failed attempt (1-based): 25, 50, 100, 200, 200… ms. */
    fun backoffMs(failedAttempt: Int): Long {
        if (failedAttempt <= 1) return INITIAL_BACKOFF_MS
        var delay = INITIAL_BACKOFF_MS
        var i = 1
        while (i < failedAttempt) {
            delay = (delay * BACKOFF_FACTOR).coerceAtMost(MAX_BACKOFF_MS)
            i++
        }
        return delay
    }

    /** Worst-case total backoff for [MAX_ATTEMPTS] attempts (bounded). */
    fun maxTotalBackoffMs(): Long {
        var total = 0L
        for (attempt in 1 until MAX_ATTEMPTS) total += backoffMs(attempt)
        return total
    }

    private fun isLockBusy(error: Throwable): Boolean {
        val name = error.javaClass.name
        val message = error.message?.lowercase().orEmpty()
        return name.contains("SQLiteDatabaseLockedException") ||
            name.contains("SQLiteBusyException") ||
            message.contains("locked") ||
            message.contains("busy")
    }

    /** True for SQLite lock/busy failures in the cause chain. */
    fun isRetryable(error: Throwable): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            if (isLockBusy(current)) return true
            current = current.cause
            depth++
        }
        return false
    }

    /**
     * Run [block] with bounded retry on retryable failures. [sleep] and
     * [onRetry] are injectable so tests verify attempts/delays without real
     * waiting; production uses Thread.sleep and closes the failed helper.
     */
    @Suppress("TooGenericExceptionCaught")
    fun <T> run(
        sleep: (Long) -> Unit = { Thread.sleep(it) },
        onRetry: (Int, Throwable) -> Unit = { _, _ -> },
        block: () -> T,
    ): T {
        var attempt = 1
        while (true) {
            try {
                return block()
            } catch (e: RuntimeException) {
                if (attempt >= MAX_ATTEMPTS || !isRetryable(e)) throw e
                onRetry(attempt, e)
                sleep(backoffMs(attempt))
                attempt++
            }
        }
    }
}
