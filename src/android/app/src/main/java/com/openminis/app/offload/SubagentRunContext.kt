package com.openminis.app.offload

import java.util.concurrent.ConcurrentHashMap

/**
 * [P-32 / ZC-RT-018] Parent session lookup for a running subagent task.
 *
 * The graph runner creates worker sessions via [AgentSessionManager] with
 * the run's `taskId` ([com.openminis.app.data.model.AgentGraphRunner] passes
 * `agentRunId = state.taskId`). The spawn path knows the spawning session
 * (its team id); binding that pair here lets session creation compute the
 * child's permission snapshot without threading another parameter through
 * the graph model or the runner's public signature.
 *
 * In-memory only: a run does not survive process death; what must survive
 * (the child permission snapshot) is persisted separately in
 * [com.openminis.app.tools.SubagentPermissionStore].
 */
object SubagentRunContext {

    data class NodeOptions(val requestedMode: String?, val plugin: Boolean)

    private val parentByTask = ConcurrentHashMap<String, String>()
    private val optionsByTask = ConcurrentHashMap<String, NodeOptions>()

    fun bind(taskId: String, parentSessionId: String?) {
        if (taskId.isBlank()) return
        if (parentSessionId.isNullOrBlank()) {
            parentByTask.remove(taskId)
        } else {
            parentByTask[taskId] = parentSessionId
        }
    }

    fun bindOptions(taskId: String, requestedMode: String?, plugin: Boolean) {
        if (taskId.isBlank()) return
        if (requestedMode.isNullOrBlank() && !plugin) {
            optionsByTask.remove(taskId)
        } else {
            optionsByTask[taskId] = NodeOptions(requestedMode, plugin)
        }
    }

    fun parentFor(taskId: String?): String? =
        if (taskId.isNullOrBlank()) null else parentByTask[taskId]

    fun optionsFor(taskId: String?): NodeOptions? =
        if (taskId.isNullOrBlank()) null else optionsByTask[taskId]

    fun unbind(taskId: String?) {
        if (taskId.isNullOrBlank()) return
        parentByTask.remove(taskId)
        optionsByTask.remove(taskId)
    }

    internal fun resetForTests() {
        parentByTask.clear()
        optionsByTask.clear()
    }
}
