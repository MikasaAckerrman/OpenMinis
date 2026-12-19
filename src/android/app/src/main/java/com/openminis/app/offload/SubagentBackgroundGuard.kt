package com.openminis.app.offload

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [P-32 / ZC-RT-020] Watchdog wrapper for background subagent runs.
 *
 * Foreground batch members were guarded by spawn_many's withTimeoutOrNull +
 * stall watcher, while background spawns had no ceiling at all: a wedged
 * background run held its backgroundLimiter slot and kept a hidden session
 * alive indefinitely. This wrapper applies the SAME pure policy
 * ([SubagentWatchdogPolicy]: effectiveTimeoutMs ceiling + 60s stall after
 * proven stream life) around a background run and reports a typed outcome
 * so the caller can leave an honest section on the board.
 */
internal object SubagentBackgroundGuard {

    sealed interface Outcome<out T> {
        data class Completed<T>(val value: T) : Outcome<T>
        data class TimedOut(val timeoutMs: Long) : Outcome<Nothing>
        data class Stalled(val stallTimeoutMs: Long) : Outcome<Nothing>
    }

    suspend fun <T : Any> run(
        taskId: String,
        timeoutMs: Long,
        block: suspend () -> T,
    ): Outcome<T> {
        val stalled = AtomicBoolean(false)
        val watchdogParent = Job()
        val result: T? = try {
            withTimeoutOrNull(timeoutMs) {
                val runJob = Job(kotlin.coroutines.coroutineContext[Job])
                val watchdog = CoroutineScope(Dispatchers.Default + watchdogParent).launch {
                    while (isActive) {
                        delay(SubagentWatchdogPolicy.STALL_CHECK_INTERVAL_MS)
                        if (SubagentWatchdogPolicy.shouldBackgroundStallCancel(
                                AgentRunProgress.idleMs(taskId),
                                AgentRunProgress.hasStreamLife(taskId),
                            )
                        ) {
                            stalled.set(true)
                            runJob.cancel()
                            break
                        }
                    }
                }
                try {
                    withContext(runJob) { block() }
                } catch (e: java.util.concurrent.CancellationException) {
                    // A stall cancels THIS child only; the parent coroutine
                    // must keep running to record the stalled outcome.
                    if (stalled.get()) null else throw e
                } finally {
                    watchdog.cancel()
                }
            }
        } finally {
            watchdogParent.cancel()
        }
        return when {
            result != null -> Outcome.Completed(result)
            stalled.get() -> Outcome.Stalled(SubagentWatchdogPolicy.STALL_TIMEOUT_MS)
            else -> Outcome.TimedOut(timeoutMs)
        }
    }
}
