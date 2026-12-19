package com.openminis.app.offload

import android.content.Context
import com.openminis.app.logging.AppLogger
import com.openminis.app.tools.BgTaskTools
import com.openminis.app.tools.SubagentPermissionAndroid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * [P-32] Single startup hook for the subagent/background subsystems.
 *
 * Called from MinisApp.onCreate at the exact point where the board process
 * start is recorded: the same moment ("the old process is gone") is used to
 * restore the state that must survive process death — child permission
 * snapshots, background subagent run metadata (closed as interrupted) and
 * the BG task registry (RUNNING rows become LOST).
 */
object SubagentStartup {

    fun onAppCreate(context: Context) {
        val app = context.applicationContext
        AgentBoardLogic.markProcessStart(System.currentTimeMillis())
        try {
            SubagentPermissionAndroid.install(app)
        } catch (e: IllegalStateException) {
            AppLogger.warning("SubagentStartup", "permission restore failed: ${e.message}")
        } catch (e: ClassCastException) {
            AppLogger.warning("SubagentStartup", "permission restore failed: ${e.message}")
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
    }
}
