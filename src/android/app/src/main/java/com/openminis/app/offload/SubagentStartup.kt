package com.openminis.app.offload

import android.content.Context
import com.openminis.app.diagnostics.ColdStartTrace
import com.openminis.app.logging.AppLogger
import com.openminis.app.tools.BgTaskTools
import com.openminis.app.tools.SubagentPermissionAndroid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * [P-32] Single startup hook for the subagent/background subsystems.
 *
 * [markProcessStart] is the cheap part of the old startup hook: it only
 * stamps the process start so board rows from a dead process can be told
 * apart. [restore] performs the blocking SharedPreferences reads/commits for
 * child permission snapshots, the BG task registry and background subagent
 * run metadata; [P-44] callers run it on Dispatchers.IO after the safe-mode
 * gate, so safe-mode never touches these stores and the main thread never
 * pays the commits.
 */
object SubagentStartup {

    private const val NANOS_PER_MILLI = 1_000_000L

    /** Cheap process-start stamp; safe on the main thread (no disk I/O). */
    fun markProcessStart() {
        AgentBoardLogic.markProcessStart(System.currentTimeMillis())
    }

    /**
     * Restore persisted subagent/background state after process death.
     * Blocking (SharedPreferences read/commit + JSON parse): call off-main
     * and only after the safe-mode short-circuit.
     */
    fun restore(context: Context) {
        val startedNs = System.nanoTime()
        val app = context.applicationContext
        val permissionCount = try {
            SubagentPermissionAndroid.install(app)
        } catch (e: IllegalStateException) {
            AppLogger.warning("SubagentStartup", "permission restore failed: ${e.message}")
            0
        } catch (e: ClassCastException) {
            AppLogger.warning("SubagentStartup", "permission restore failed: ${e.message}")
            0
        }
        try {
            BgTaskTools.restoreFromDisk(app)
        } catch (e: IllegalStateException) {
            AppLogger.warning("SubagentStartup", "bg restore failed: ${e.message}")
        } catch (e: ClassCastException) {
            AppLogger.warning("SubagentStartup", "bg restore failed: ${e.message}")
        }
        val interrupted = try {
            SubagentBackgroundAndroid.install(app)
        } catch (e: IllegalStateException) {
            AppLogger.warning("SubagentStartup", "background restore failed: ${e.message}")
            emptyList()
        } catch (e: ClassCastException) {
            AppLogger.warning("SubagentStartup", "background restore failed: ${e.message}")
            emptyList()
        }
        if (interrupted.isNotEmpty()) {
            AppLogger.info(
                "SubagentStartup",
                "restored ${interrupted.size} background run(s) interrupted by process restart: " +
                    interrupted.joinToString { it.taskId },
            )
            CoroutineScope(Dispatchers.IO).launch {
                for (r in interrupted) {
                    val team = r.teamId ?: continue
                    AgentBoardRecorder.taskFinished(
                        context = app,
                        taskId = r.taskId,
                        teamId = team,
                        assignedAgentId = null,
                        succeeded = false,
                        result = "background run interrupted by process restart (${r.role})",
                    )
                }
            }
        }
        val durationMs = (System.nanoTime() - startedNs) / NANOS_PER_MILLI
        ColdStartTrace.mark(
            "subagentRestore",
            "snapshots=$permissionCount bgTasks=${BgTaskTools.all().size} " +
                "interrupted=${interrupted.size} ms=$durationMs",
        )
    }
}
