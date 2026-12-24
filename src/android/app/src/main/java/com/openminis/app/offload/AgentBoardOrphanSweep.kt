package com.openminis.app.offload

import android.content.Context
import com.openminis.app.data.db.AgentTaskEntity
import com.openminis.app.data.db.ProviderDatabase
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * [P-48] Event-driven orphan sweep for the agent task board.
 *
 * The previous implementation ran `while (active) { delay(60s); query }`
 * forever in every main process, even when the board was empty [MinisApp.kt
 * old sweep]. This class removes the process-lifetime poll:
 *
 *  - one one-shot startup sweep closes rows from a dead process;
 *  - a task start arms a single fallback tick (no DB query);
 *  - a terminal task event ([onTaskFinished]) runs the orphan check
 *    immediately;
 *  - the fallback tick reschedules itself ONLY when the board still has
 *    active rows. When the sweep sees none, it stops — idle is zero queries.
 *
 * `activeTasks`/`cancelOrphans`/`cancelOrphansBefore` are injected so the
 * scheduling/terminal semantics are unit-testable without Room; production
 * wiring is [AgentBoardOrphanWatch].
 */
@Suppress("LongParameterList", "TooGenericExceptionCaught", "InstanceOfCheckForException")
internal class AgentBoardOrphanSweeper(
    private val activeTasks: suspend () -> List<AgentTaskEntity>,
    private val cancelOrphans: suspend (
        rows: List<AgentTaskEntity>,
        now: Long,
        reason: String,
        isStillOrphan: (AgentTaskEntity) -> Boolean,
    ) -> Int,
    private val cancelOrphansBefore: suspend (cutoff: Long, now: Long) -> Int,
    private val liveTaskIds: () -> Set<String> = { AgentBoardLiveness.liveTaskIds() },
    private val processStartMs: () -> Long = { AgentBoardLogic.processStartMs },
    private val clock: () -> Long = System::currentTimeMillis,
    private val intervalMs: Long = AgentBoardLogic.ORPHAN_SWEEP_INTERVAL_MS,
    private val withRegistryLock: suspend (suspend () -> Unit) -> Unit = { block ->
        AgentBoardLiveness.withExclusive { block() }
    },
    private val logInfo: (String) -> Unit = {},
    private val logWarning: (String) -> Unit = {},
) {
    private val lock = Any()
    private var scope: CoroutineScope? = null
    private var fallbackJob: Job? = null
    private var startupRetryJob: Job? = null

    /** Bumped by every [onTaskStarted]; orders a task start against a running sweep. */
    private var startGeneration = 0L

    /**
     * Arm the startup one-shot sweep. No fallback timer is started here:
     * at process start there are no tasks owned by this process yet, and the
     * dead-process rows are exactly what [cancelOrphansBefore] closes.
     */
    fun start(scope: CoroutineScope) {
        synchronized(lock) {
            this.scope = scope
            startupRetryJob?.cancel()
            startupRetryJob = null
        }
        scope.launch { runStartupSweep() }
    }

    /** Called after a task row has been written and marked live. */
    fun onTaskStarted() {
        synchronized(lock) {
            startGeneration++
            armFallbackLocked()
        }
    }

    /**
     * Called where a task becomes terminal (after [AgentBoardLiveness.markDone]
     * in [AgentBoardRecorder.taskFinished]). Runs the event-driven check
     * immediately, then arms or disarms the fallback timer from the board's
     * observed active-row count.
     */
    suspend fun onTaskFinished() = withContext(NonCancellable) {
        val startedBefore = synchronized(lock) { startGeneration }
        val remaining = sweepActive()
        synchronized(lock) {
            // A task that started after the sweep's snapshot was read must
            // not lose its fallback tick to this sweep's stale "0 rows"
            // count; its own start already armed one. A failed sweep leaves
            // the board's state unknown, so it must not disarm the fallback
            // either: the next tick is the retry.
            if (remaining == null || remaining > 0 || startGeneration != startedBefore) {
                armFallbackLocked()
            } else {
                disarmFallbackLocked()
            }
        }
    }

    internal fun isFallbackArmedForTest(): Boolean = synchronized(lock) {
        fallbackJob?.isActive == true
    }

    private suspend fun runStartupSweep() {
        try {
            val closed = cancelOrphansBefore(processStartMs(), clock())
            if (closed > 0) {
                logInfo("closed $closed task row(s) left behind by a dead process")
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            logWarning("orphan sweep failed (non-fatal): ${t.message}")
            scheduleStartupRetry()
        }
    }

    /** Retry a failed startup one-shot after the normal sweep interval. */
    private fun scheduleStartupRetry() {
        val job = synchronized(lock) {
            if (startupRetryJob?.isActive == true) return
            val scheduler = scope ?: return
            val created = scheduler.launch(start = CoroutineStart.LAZY) {
                val self = coroutineContext[Job]
                delay(intervalMs)
                synchronized(lock) {
                    if (startupRetryJob === self) startupRetryJob = null
                }
                runStartupSweep()
            }
            startupRetryJob = created
            created
        }
        job.start()
    }

    /** Returns active rows left after the check, or null when the check failed. */
    private suspend fun sweepActive(): Int? = try {
        var remaining = 0
        // The registry is locked for the whole check and the whole close. A
        // task that becomes live while the sweep runs must not be closed on a
        // reading that is already old, so a registration has to wait until
        // the close is done.
        withRegistryLock {
            val live = liveTaskIds()
            val now = clock()
            val rows = activeTasks()
            val orphans = rows.filter { row ->
                AgentBoardLogic.isOrphan(
                    status = row.status,
                    updatedAt = row.updatedAt,
                    taskId = row.id,
                    liveTaskIds = live,
                    nowMs = now,
                )
            }
            val closed = if (orphans.isEmpty()) 0 else {
                cancelOrphans(
                    orphans,
                    now,
                    "the executor of this run is gone",
                ) { row ->
                    // The live set above is a reading from before. Ask again
                    // with a fresh one right before the write: a task that
                    // became live again in between must not be closed.
                    AgentBoardLogic.isOrphan(
                        status = row.status,
                        updatedAt = row.updatedAt,
                        taskId = row.id,
                        liveTaskIds = liveTaskIds(),
                        nowMs = clock(),
                    )
                }
            }
            if (closed > 0) {
                logInfo("orphan sweep closed $closed row(s) without an executor")
            }
            remaining = (rows.size - closed).coerceAtLeast(0)
        }
        remaining
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        logWarning("orphan sweep failed: ${t.message}")
        null
    }

    private fun armFallbackLocked() {
        val scheduler = scope ?: return
        if (fallbackJob?.isActive == true) return
        val job = scheduler.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            delay(intervalMs)
            val startedBefore = synchronized(lock) { startGeneration }
            val remaining = sweepActive()
            synchronized(lock) {
                val wasCurrent = fallbackJob === self
                if (wasCurrent) fallbackJob = null
                // Only the live tick may schedule its successor; a tick
                // cancelled by a terminal event must not re-arm itself.
                // A failed sweep (null) or a task that started while this
                // tick was reading (generation changed) keeps the fallback
                // armed, otherwise an error or a start race would silently
                // retire the only timer watching the board.
                if (wasCurrent && shouldKeepFallbackLocked(remaining, startedBefore)) {
                    armFallbackLocked()
                }
            }
        }
        fallbackJob = job
        job.start()
    }

    private fun shouldKeepFallbackLocked(remaining: Int?, startedBefore: Long): Boolean =
        remaining == null || remaining > 0 || startGeneration != startedBefore

    private fun disarmFallbackLocked() {
        fallbackJob?.cancel()
        fallbackJob = null
    }
}

/**
 * Production wiring for [AgentBoardOrphanSweeper]. MinisApp starts it once
 * (main process only, after the :acra early return); [AgentBoardRecorder]
 * fires the start/finish events through [onTaskStarted]/[onTaskFinished].
 */
object AgentBoardOrphanWatch {
    @Volatile
    private var sweeper: AgentBoardOrphanSweeper? = null

    fun start(context: Context, scope: CoroutineScope) {
        // Resolve the database lazily inside the IO coroutines/events below:
        // ProviderDatabase.getInstance must not run on the main thread during
        // MinisApp.onCreate (P-44 contract).
        val appContext = context.applicationContext
        val dao = { ProviderDatabase.getInstance(appContext).agentBoardDao() }
        val instance = AgentBoardOrphanSweeper(
            activeTasks = { dao().activeTasks() },
            cancelOrphans = { rows, now, reason, isStillOrphan ->
                dao().cancelOrphans(rows, now, reason, isStillOrphan)
            },
            cancelOrphansBefore = { cutoff, now -> dao().cancelOrphansBefore(cutoff, now) },
            logInfo = { AppLogger.info("AgentBoard", it) },
            logWarning = { AppLogger.warning("AgentBoard", it) },
        )
        sweeper = instance
        instance.start(scope)
    }

    fun onTaskStarted() {
        sweeper?.onTaskStarted()
    }

    suspend fun onTaskFinished() {
        sweeper?.onTaskFinished()
    }

    internal fun setForTest(instance: AgentBoardOrphanSweeper?) {
        sweeper = instance
    }

    internal fun resetForTest() {
        sweeper = null
    }
}
