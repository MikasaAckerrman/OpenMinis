package com.openminis.app.offload

import android.content.Context
import com.openminis.app.data.model.AgentGraph
import com.openminis.app.data.model.AgentNode
import com.openminis.app.data.model.AgentRole
import com.openminis.app.data.model.GraphConfig
import com.openminis.app.data.model.GraphRunResult
import com.openminis.app.data.model.RunStatus
import com.openminis.app.MinisApp
import com.openminis.app.data.ParallelPoolStore
import com.openminis.app.sandbox.PRootGate
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * [T-spawn-subagent-executor] Executes runtime-spawned subagents.
 *
 * Design (Claude Code + OpenAI Agents SDK pattern):
 * - spawn() creates an ephemeral single-node graph with the requested role
 * - Runs through the existing AgentGraphRunner (gets parallelism, scope
 *   enforcement, timeout, retry machinery for free)
 * - Foreground: suspend until done, return result text
 * - Background: launch concurrently, result delivered via callback
 *
 * The ephemeral graph is registered (Runner loads by id) then deleted after.
 */
object SubagentExecutor {

    private const val TAG = "SubagentExecutor"
    /** [event-matrix M2] Assembled spawn_many result cap + per-handoff cap. */
    private const val RESULT_CAP_CHARS = 24_000
    private const val HANDOFF_CAP = 6_000

    /**
     * Active background subagents: spawnId → preview + the job that runs it.
     *
     * [T-subagent-cancel-by-id] The job is kept here so a background agent
     * can be cancelled by its spawn id. The map used to hold the preview
     * string alone, which meant the only way to stop a background agent was
     * to let it finish - a spawn that had gone wrong kept its slot, its
     * model calls and its share of the concurrency budget until the whole
     * task was over.
     */
    private val activeBackground = ConcurrentHashMap<String, ActiveBackground>()

    /**
     * [T-agent-cancel-scope] Foreground children by spawnId: the batch
     * agents of spawn_many. A single foreground spawn from the MAIN chat is
     * the turn itself (it runs in the caller's job) and is deliberately
     * NEVER registered here — cancelling it would mean cancelling the turn,
     * which is the one thing a tool must not do. A foreground spawn from a
     * WORKER session goes through launchBackground (A10) and lives in
     * [activeBackground] instead.
     *
     * Registration happens BEFORE the board row goes RUNNING (runSingle
     * writes it), so an id the model could have learned from task_board is
     * always either already registered or already gone: the
     * cancel-before-register race is closed by ordering, the same way
     * earlyStops does in the reference designs.
     */
    private val foregroundRuns = ConcurrentHashMap<String, Job>()

    /**
     * [T-graph-cancel] The graph runs that can be stopped.
     *
     * A separate registry from the background spawns: they are different
     * things with different limits, and one run of one kind must not be
     * able to hide a run of the other kind behind the same id.
     */
    private val graphScopes = AgentGraphScopes()

    private class ActiveBackground(val preview: String, val job: kotlinx.coroutines.Job)

    /** [T-spawn-many] Phone ceilings: parallel tool agents + background spawns. */
    // [T-parallel-agents] The ceilings come from AgentConcurrency so the
    // executor and the scheduler agree. They used to be fixed at 3 while the
    // scheduler allowed a wave of 4, which left a spawn waiting behind a
    // gate nobody planned for.
    // [B20 Thermal Guard] Getters, not vals: the thermal/RAM clamp
    // (DeviceGuard) shrinks the ceilings at runtime, and the refusal
    // messages must quote the CURRENT ceiling, not the boot-time one.
    val MAX_PARALLEL: Int get() = com.openminis.app.engine.AgentConcurrency.parallel
    val MAX_BACKGROUND: Int get() = com.openminis.app.engine.AgentConcurrency.background

    /**
     * [B36] Per-agent hard ceiling and stall threshold live in
     * [SubagentWatchdogPolicy] (pure, unit-tested). This override is the
     * settings seam the spec names ("настройка в диапазоне 30-180с"); null
     * means the 90s default. Volatile: a settings write applies to the NEXT
     * batch without a restart, mirroring the AgentConcurrency thermal clamp.
     */
    @Volatile
    internal var timeoutOverrideMs: Long? = null

    /**
     * [T-soft-cancel-signal] How long a parent waits for a background child's
     * ready signal before reporting and returning its turn.
     *
     * [B36] Was 600_000L (10 minutes of a frozen parent for a signal that is
     * usually lost for good); the watchdog spec caps ALL subagent waits at
     * the same 90s ceiling. The child itself keeps working either way — the
     * board keeps the outcome when it lands.
     */
    private val AWAIT_CHILD_RESULT_MS: Long get() = SubagentWatchdogPolicy.effectiveTimeoutMs(timeoutOverrideMs)
    // [B20-followup] Dynamic gates: the ceiling is re-read on EVERY
    // acquire (AgentConcurrency), so DeviceGuard's thermal/RAM clamp
    // applies to new spawns without re-creating the gate. Permits held
    // by running agents are never revoked (reviewer invariant).
    // Reviewer note (02.11): kotlinx Mutex has no owner - the unlockSession
    // wrapper trusts its callers to be holders. Keep it that way.
    private val parallelLimiter = com.openminis.app.engine.DynamicGate({ com.openminis.app.engine.AgentConcurrency.parallel })

    /**
     * [T-subagent-background-ceiling] The background ceiling, enforced.
     *
     * The check used to be `activeBackground.size >= MAX_BACKGROUND` followed
     * by the launch, which is a test-then-act: two spawns that arrive at the
     * same time both see a size below the ceiling and both start, so the
     * ceiling was not a ceiling. On a phone, background agents are live
     * model calls, live view models and live sessions, and the whole point
     * of the limit is to bound them.
     *
     * A semaphore makes the test and the reservation one step, the same way
     * parallelLimiter already does for the foreground limit.
     */
    private val backgroundLimiter = com.openminis.app.engine.DynamicGate({ com.openminis.app.engine.AgentConcurrency.background })

    /** [T-spawn-many] One agent of a spawn_many batch. */
    data class SpawnSpec(val role: String, val task: String)

    /**
     * [T-spawn-many] The ephemeral single-node graph every spawned subagent
     * runs in (was inline in spawn()).
     */
    private fun buildEphemeralGraph(
        agentRole: AgentRole,
        task: String,
        allowNesting: Boolean = true,
    ): Pair<AgentGraph, AgentNode> {
        val node = AgentNode(
            id = "spawn-${UUID.randomUUID().toString().take(16)}",
            role = agentRole,
            // [T-spawn-subagent-to] A single-node run has no next agent, so the
            // generic "TO: whichever role is next" leaves the model guessing a
            // value the parser will reject (it must be an exact AgentRole enum
            // name). Name the one target that always exists: the caller.
            systemPrompt = promptForRole(agentRole, task) + handoffToGuidance(agentRole),
            // [T-subagent-nesting] Depth cap, structurally: a worker's spawn
            // (allowNesting=false) strips the delegation tools from the
            // grandchild's schema — the orchestrator delegation lives ONE
            // level deep, exactly as designed.
            allowedTools = SubagentRoles.toolsForChild(
                defaultToolsForRole(agentRole), allowNesting,
            ),
            maxTurns = 8,
            modelRole = modelRoleFor(agentRole),
        )
        val graph = AgentGraph(
            id = "ephemeral-${node.id}",
            name = "Spawn: ${agentRole.name.lowercase().replace('_', ' ')}",
            nodes = listOf(node),
            edges = emptyList(),
            entryNodeId = node.id,
            exitNodeIds = listOf(node.id),
            config = GraphConfig(
                maxParallelNodes = 1,
                defaultTimeoutMs = 180_000,
                defaultMaxOutputTokens = 8_192,
            ),
        )
        return graph to node
    }

    /**
     * Run one ephemeral subagent to completion. Shared by spawn()'s foreground
     * path and spawnMany(): saves the graph, runs ephemeral, formats, deletes
     * the graph config. Worker-session deletion is the runner's job
     * (ephemeral=true).
     */
    private suspend fun runSingle(
        context: Context,
        app: MinisApp,
        graph: AgentGraph,
        node: AgentNode,
        role: String,
        task: String,
        /** [T-task-board] The spawner's session id — the team the run records under. */
        teamId: String? = null,
        /** [T-task-board] JSON array of predecessor task ids (enforced before the run). */
        dependsOnJson: String = "[]",
        /**
         * [T-agent-card-live] The run's task id, the moment the run starts.
         *
         * The chat draws a line per agent, and the line has to show what
         * that agent is doing RIGHT NOW. The live progress of a run is
         * filed under its task id, so the line cannot find it without
         * being told the id. It is the same id the board row is filed
         * under, and the same one the progress registry is keyed by.
         */
        onStarted: ((taskId: String) -> Unit)? = null,
    ): String = try {
        // [T-task-board] Durable ledger: the run exists from THIS moment, not
        // from completion — a crash mid-run leaves a RUNNING row with history
        // instead of vanishing (the "what happened to my agent" answer).
        if (teamId != null) {
            AgentBoardRecorder.taskStarted(
                context, taskId = node.id, teamId = teamId,
                roleRequired = role, title = task.lineSequence().firstOrNull().orEmpty(),
                description = task, workspaceDir = null, dependsOnJson = dependsOnJson,
            )
        }
        // [T-agent-card-live] The id is known BEFORE the run starts, so
        // the line can be attached to the live progress from the first
        // moment - not from the moment the agent says something.
        onStarted?.invoke(node.id)
        // [T-board-cancelled-status] A run that is cancelled must still
        // close its task. Before, the cancellation propagated straight out
        // of this function and the board row stayed RUNNING for good - a
        // zombie that no one would ever finish.
        val result = try {
            AgentGraphRunner.run(context, graph.id, task, taskId = node.id, ephemeral = true)
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (teamId != null) {
                AgentBoardRecorder.taskFinished(
                    context, taskId = node.id, teamId = teamId,
                    assignedAgentId = null, succeeded = false,
                    result = "run cancelled",
                    cancelled = true,
                )
            }
            throw e
        } catch (e: Exception) {
            // [F3-failure-reason] Before, only launchBackground had this
            // second catch: a foreground run that crashed outside its own
            // graph runner left a RUNNING row on the board forever, and the
            // exception escaped to the tool layer with no cause text.
            // runGraph's own catch (right below) is the template. Mirror it:
            // close the row with the exception, then rethrow so the caller's
            // own cancellation/error handling still applies.
            com.openminis.app.logging.AppLogger.error(
                TAG, "foreground subagent run failed: ${e.javaClass.simpleName}: ${e.message}",
            )
            if (teamId != null) {
                AgentBoardRecorder.taskFinished(
                    context, taskId = node.id, teamId = teamId,
                    assignedAgentId = null, succeeded = false,
                    result = "run failed: ${e.javaClass.simpleName}: ${e.message}",
                )
            }
            throw e
        }
        if (teamId != null) {
            AgentBoardRecorder.taskFinished(
                context, taskId = node.id, teamId = teamId,
                assignedAgentId = null,
                succeeded = result.status == RunStatus.SUCCESS,
                result = formatResult(role, result),
            )
        }
        formatResult(role, result)
    } finally {
        app.providerRepository.deleteAgentGraph(graph.id)
    }

    /**
     * [T-spawn-crash] Shared background path for spawn()/spawnCustom().
     *
     * A raw `CoroutineScope(Dispatchers.IO)` has NO exception handler: before
     * this helper, any failure inside the launched block — the model run, the
     * result formatting, or the caller's callback — escaped to the default
     * handler and KILLED THE APP. A failed background subagent is a tool
     * error to report, not a crash. runCatching at every hop, finally for
     * the bookkeeping (ceiling slot, ephemeral graph config).
     */
    private fun launchBackground(
        context: Context,
        app: MinisApp,
        graph: AgentGraph,
        spawnId: String,
        role: String,
        task: String,
        onBackgroundResult: ((spawnId: String, role: String, result: String) -> Unit)?,
        /** [T-task-board] The spawner's session id — the team the run records under. */
        teamId: String? = null,
        /** [T-task-board] JSON array of predecessor task ids (enforced before the run). */
        dependsOnJson: String = "[]",
        parentJob: kotlinx.coroutines.Job? = null,
    ): String {
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.Dispatchers.IO + (parentJob ?: kotlinx.coroutines.Job())
        )
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            var deliver: String? = null
            try {
                // [T-task-board] Durable ledger for background runs too — a
                // background agent that dies with the process leaves a
                // RUNNING row explaining WHERE it went instead of silence.
                if (teamId != null) {
                    AgentBoardRecorder.taskStarted(
                        context, taskId = spawnId, teamId = teamId,
                        roleRequired = role, title = task.lineSequence().firstOrNull().orEmpty(),
                        description = task, workspaceDir = null, dependsOnJson = dependsOnJson,
                    )
                }
                val text = try {
                    val result = AgentGraphRunner.run(context, graph.id, task, taskId = spawnId, ephemeral = true)
                    val formatted = formatResult(role, result)
                    if (teamId != null) {
                        AgentBoardRecorder.taskFinished(
                            context, taskId = spawnId, teamId = teamId,
                            assignedAgentId = null,
                            succeeded = result.status == RunStatus.SUCCESS,
                            result = formatted,
                        )
                    }
                    formatted
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // [T-subagent-background-ceiling] A cancelled run is not a
                    // failed run.
                    //
                    // CancellationException is an Exception, so the general
                    // handler below would swallow it: the cancellation would
                    // stop propagating, which is the one thing structured
                    // concurrency depends on, and the task would be recorded
                    // on the board as FAILED - a claim about the run that is
                    // not true.
                    //
                    // The board is told the truth first, so the row does not
                    // stay RUNNING for a run that no longer exists, and then
                    // the cancellation is rethrown.
                    if (teamId != null) {
                        AgentBoardRecorder.taskFinished(
                            context, taskId = spawnId, teamId = teamId,
                            assignedAgentId = null, succeeded = false,
                            result = "background run cancelled",
                            // [T-board-cancelled-status] The user stopped
                            // it. Recording that as FAILED would say the run
                            // broke, which is not what happened.
                            cancelled = true,
                        )
                    }
                    throw e
                } catch (e: Exception) {
                    com.openminis.app.logging.AppLogger.warning(
                        TAG, "background subagent $spawnId failed: ${e.message}",
                    )
                    if (teamId != null) {
                        AgentBoardRecorder.taskFinished(
                            context, taskId = spawnId, teamId = teamId,
                            assignedAgentId = null, succeeded = false,
                            result = "background run failed: ${e.message}",
                        )
                    }
                    "Subagent (${role.lowercase()}) background run failed: ${e.message}"
                }
                deliver = text
            } finally {
                activeBackground.remove(spawnId)
                backgroundLimiter.release()
                runCatching { app.providerRepository.deleteAgentGraph(graph.id) }
                // [T-soft-cancel-signal] Exactly ONE delivery on EVERY
                // terminal path. The callback used to fire only when the run
                // produced a result, so a cancelled run - or a failure before
                // the run started - left the parent waiting on its deferred
                // forever: the parent's turn hung, with no result and no
                // error, while the child was already gone. The signal now
                // belongs to the bookkeeping, next to the permit release.
                runCatching {
                    onBackgroundResult?.invoke(
                        spawnId,
                        role,
                        deliver ?: "Subagent (${role.lowercase()}) ended without a result " +
                            "(the run was cancelled or failed before it produced output).",
                    )
                }.onFailure {
                    com.openminis.app.logging.AppLogger.warning(
                        TAG, "background result callback failed: ${it.message}",
                    )
                }
            }
        }
        activeBackground[spawnId] = ActiveBackground("$role: ${task.take(80)}", job)
        job.start()
        return "spawned: $spawnId ($role, running in background — result will arrive as notification)"
    }

    /**
     * [T-agent-file] Spawn a user-defined agent (role="custom:<name>"). Same
     * contract as spawn(): foreground waits, background notifies, ephemeral
     * cleanup. The custom file drives tools/model/budget; the runner role is
     * DOCUMENTATION_AGENT (not scope-guarded as non-writing, so a custom
     * agent MAY ship code when its tools allow it).
     */
    /**
     * [T-task-board] The dependency gate, shared by the builtin and custom
     * spawn paths (deep-analysis fix: customs previously bypassed it).
     * Returns the refusal text, or null when the spawn may proceed.
     */
    /**
     * [T-agent-dedup] Single-spawn duplicate gate: the new task is compared
     * (TaskDedup, mechanical token similarity) against this team's ACTIVE
     * board rows — an in-flight agent already doing this exact work makes
     * the spawn a waste of tokens and a source of contradictory output.
     * Failed/COMPLETED rows are not matched: re-delegation stays allowed.
     */
    private suspend fun duplicateRefusal(
        context: Context,
        spawnerSessionId: String?,
        task: String,
    ): String? {
        if (spawnerSessionId.isNullOrBlank()) return null
        val active = runCatching {
            com.openminis.app.data.db.ProviderDatabase.getInstance(context)
                .agentBoardDao()
                .activeTasksForTeam(spawnerSessionId, limit = 50)
                .associate { it.id to (it.title + "\n" + it.description) }
        }.getOrNull() ?: return null
        val dup = TaskDedup.findDuplicate(task, active) ?: return null
        return "spawn refused: an ACTIVE task already covers this exact work — " +
            "${dup.first} (similarity ${(dup.second * 100).toInt()}%). Read its result via " +
            "await_result/task_board instead of re-spawning, or reword it with a distinct focus."
    }

    private suspend fun dependencyRefusal(
        context: Context,
        spawnerSessionId: String?,
        dependsOn: List<String>,
    ): String? {
        val now = System.currentTimeMillis()
        if (dependsOn.isEmpty()) return null
        if (spawnerSessionId.isNullOrBlank()) {
            return "depends_on refused: no team context (this spawn has no spawner session " +
                "to read the board of). Drop depends_on or spawn from the team's chat."
        }
        val teamTasks = com.openminis.app.data.db.ProviderDatabase
            .getInstance(context).agentBoardDao()
            .tasksByIds(dependsOn)
        val unmet = dependsOn.filter { dep ->
            teamTasks.find { it.id == dep }?.let { it.status != AgentBoardLogic.STATUS_COMPLETED } ?: true
        }
        if (unmet.isEmpty()) return null
        val detail = unmet.joinToString { dep ->
            val row = teamTasks.find { it.id == dep }
            // [T-board-stale-exact] A run still visible in this process is
            // alive, however old its row is: the row's updated_at is a birth
            // stamp, not a heartbeat, and treating it as one told the
            // orchestrator to re-spawn an agent that was still working.
            val stale = row != null &&
                AgentBoardLogic.isStale(
                    status = row.status,
                    updatedAt = row.updatedAt,
                    nowMs = now,
                    hasLiveProgress = AgentRunProgress.snapshots.value.containsKey(dep),
                )
            when {
                row == null -> "$dep (unknown/pruned)"
                stale -> "$dep (RUNNING >1h — the run likely died with its process; re-spawn it or drop the dependency)"
                row.status == AgentBoardLogic.STATUS_RUNNING -> "$dep (still running)"
                row.status == AgentBoardLogic.STATUS_FAILED -> "$dep (FAILED — re-delegate it or drop the dependency)"
                else -> "$dep (${row.status})"
            }
        }
        return "spawn refused: dependencies not satisfied — $detail. " +
            "Call task_board to see the board, then re-spawn when they are COMPLETED."
    }

    /**
     * [T-task-board] Deps list → board JSON. Single source: the string was
     * built in two places (custom + builtin paths) — duplicated builders of
     * the same wire format drift, and a drifted one corrupts the board's
     * dependency graph silently.
     */
    private fun depsJson(dependsOn: List<String>): String =
        if (dependsOn.isEmpty()) "[]" else
            dependsOn.joinToString(prefix = "[", postfix = "]") { "\"${it}\"" }

    private suspend fun spawnCustom(
        context: Context,
        app: MinisApp,
        name: String,
        task: String,
        foreground: Boolean,
        onBackgroundResult: ((spawnId: String, role: String, result: String) -> Unit)?,
        /** [T-subagent-nesting] Depth cap — see spawn(spawnerSessionId). */
        spawnerSessionId: String? = null,
        /** [T-task-board] JSON array of predecessor task ids (gate enforced). */
        dependsOnJson: String = "[]",
    ): String {
        val agent = AgentFileStore.find(context, name)
            ?: return "No custom agent '$name' in ${AgentFileStore.SANDBOX_DIR}. " +
                "Call list_agents to see what exists (or create the file with file_write)."
        val label = "custom:${agent.name}"
        // [T-subagent-nesting] Custom agents customarily serve as focused
        // workers: delegation is allowed ONLY from the main chat.
        val spawnerRole = spawnerSessionId
            ?.let { app.chatRepository.dao.agentWorkerRole(it) }
            ?.let { runCatching { AgentRole.valueOf(it) }.getOrNull() }
        // [B8] ADMISSION GATE (childRole == null is the matrix's encoding of
        // a custom agent): a worker session hiring a custom agent is
        // refused before any graph exists — same policy as the builtin
        // spawn path above.
        if (!mayDelegate(null, spawnerRole)) {
            return "spawn refused: role '${spawnerRole?.name ?: "MAIN"}' is not permitted " +
                "to spawn custom agents (delegation matrix policy)."
        }
        val (graph, node) = buildCustomGraph(agent, task, spawnerRole == null)
        app.providerRepository.saveAgentGraph(graph)

        return if (foreground) {
            runSingle(context, app, graph, node, label, task, teamId = spawnerSessionId, dependsOnJson = dependsOnJson)
        } else {
            if (!backgroundLimiter.tryAcquire()) {
                runCatching { app.providerRepository.deleteAgentGraph(graph.id) }
                return "spawn refused: $MAX_BACKGROUND background subagents are already " +
                    "running (phone ceiling). Wait for their result notifications first, " +
                    "then spawn again."
            }
            launchBackground(context, app, graph, node.id, label, task, onBackgroundResult, spawnerSessionId, dependsOnJson)
        }
    }

    /**
     * [T-agent-file] Resolve a role string (builtin enum or "custom:<name>")
     * to its ephemeral graph. Null = unresolvable (bad custom name).
     */
    private fun buildGraphFor(
        context: Context,
        role: String,
        task: String,
        allowNesting: Boolean = true,
    ): Pair<AgentGraph, AgentNode>? {
        if (role.startsWith("custom:")) {
            val agent = AgentFileStore.find(context, role.removePrefix("custom:").trim()) ?: return null
            return buildCustomGraph(agent, task, allowNesting)
        }
        val agentRole = resolveRole(role) ?: return null
        return buildEphemeralGraph(agentRole, task, allowNesting)
    }

    /** [T-agent-file] The ephemeral graph for a user-defined agent. */
    private fun buildCustomGraph(
        agent: AgentFileParser.AgentFile,
        task: String,
        allowNesting: Boolean = true,
    ): Pair<AgentGraph, AgentNode> {
        val node = AgentNode(
            id = "spawn-${UUID.randomUUID().toString().take(16)}",
            role = AgentRole.DOCUMENTATION_AGENT,
            systemPrompt = agent.instructions + handoffToGuidance(AgentRole.DOCUMENTATION_AGENT),
            // [T-subagent-nesting] A custom agent file may list spawn tools,
            // but the SAME structural cap applies: a spawn issued from a
            // worker session strips them — custom agents nest exactly one
            // level deep, like the builtin roles.
            allowedTools = SubagentRoles.toolsForChild(
                agent.tools ?: defaultToolsForRole(AgentRole.DOCUMENTATION_AGENT), allowNesting,
            ),
            maxTurns = agent.maxTurns,
            modelEntryId = agent.modelEntryId.orEmpty(),
            modelRole = if (agent.modelEntryId != null) "" else (agent.modelRole ?: "analyst"),
            mcpServers = agent.mcpServers,
        )
        val graph = AgentGraph(
            id = "ephemeral-${node.id}",
            name = "Agent: ${agent.name}",
            nodes = listOf(node),
            edges = emptyList(),
            entryNodeId = node.id,
            exitNodeIds = listOf(node.id),
            config = GraphConfig(
                maxParallelNodes = 1,
                defaultTimeoutMs = 180_000,
                defaultMaxOutputTokens = 8_192,
            ),
        )
        return graph to node
    }

    /**
     * [T-spawn-many] Claude Code's "N Task calls, one join point", with the
     * conflict safety the prompt cannot guarantee:
     *
     *  1. TaskConflictDetector extracts file paths from every task text and
     *     serializes tasks that touch the same file/dir (two writers on one
     *     file is silent data loss, not a speedup).
     *  2. Independent tasks run concurrently, capped at [MAX_PARALLEL]
     *     (phone: memory, provider rate limits).
     *  3. One tool result carries ALL answers, numbered, so the orchestrator
     *     sees the batch as a single decision point.
     */
    /**
     * [B50-spawn-gate] Device-truth for the slot-serialization question. The
     * app side was exonerated in code (DynamicGate re-reads its ceiling on
     * every acquire; LlmDispatchGate caps 32 app-wide streams with pacing
     * DISABLED in the shipped default; no OkHttp Dispatcher overrides), so a
     * batch whose per-child "after=<ms>" values cluster within ~1s proves the
     * app fires concurrently — any stagger downstream is the relay's, not
     * ours. Formatters extracted pure so the device-grep contract is pinned
     * by a test, and one batch line carries the whole admission chain —
     * including the raw thermal status, since the vc165 device truth showed
     * the ceiling's WHY (MODERATE -> 2 slots) is the first question any
     * reader asks: the line must answer it itself.
     */
    internal fun spawnGateBatchLine(
        batchSize: Int,
        serial: Boolean,
        cpuCeiling: Int,
        thermalStatus: Int,
        llmStreams: Int,
        pacingEnabled: Boolean,
    ): String =
        "[SpawnGate] batch=$batchSize serial=$serial cpuCeiling=$cpuCeiling " +
            "thermal=$thermalStatus llmStreams=$llmStreams " +
            "pacing=${if (pacingEnabled) "on" else "off"}"

    internal fun spawnGateChildLine(
        index: Int,
        batchSize: Int,
        role: String,
        afterMs: Long,
        model: String? = null,
    ): String =
        "[SpawnGate] child ${index + 1}/$batchSize role=$role " +
            (model?.let { "model=$it " } ?: "") +
            "acquired slot after=${afterMs}ms"

    suspend fun spawnMany(
        context: Context,
        agents: List<SpawnSpec>,
        serial: Boolean = false,
        synthesize: Boolean = false,
        review: Boolean = false,
        /**
         * [T-review-gate] The last checkpoint of a batch. The reviewer says
         * whether the synthesis holds; the gatekeeper says whether the work
         * may be called done, and names the blockers it can point at in the
         * code. It fixes nothing itself.
         */
        gate: Boolean = false,
        /**
         * [B49-spawn-timeout] Batch-wide ceiling for EVERY member, from the
         * spawn_many `timeout` argument (already clamped through
         * [SubagentWatchdogPolicy.fromToolArgSeconds]). Absent -> the
         * internal test seam ([timeoutOverrideMs]) -> the 90s default.
         * A distinct name on purpose: shadowing the seam var would make a
         * default-null param silently ignore it.
         */
        timeoutArgMs: Long? = null,
        /** [T-subagent-nesting] Depth cap — see spawn(spawnerSessionId). */
        spawnerSessionId: String? = null,
        /**
         * [T-subagent-block-live] Called once per agent, the moment that
         * agent is done.
         *
         * The chat draws a line per agent, and the line has to stop when
         * THAT agent stops - not when the batch is through, which for
         * agents of different length is a different moment entirely. So
         * the call is made from inside the agent's own coroutine, where
         * its result exists.
         *
         * It runs on an IO thread: whatever receives it has to reach the
         * main thread on its own.
         */
        onAgentDone: (index: Int, role: String, result: String, ok: Boolean) -> Unit =
            { _, _, _, _ -> },
        /**
         * [T-agent-card-live] The run's task id, per agent, the moment that
         * agent starts. The batch runs agents concurrently, so each one
         * reports its own id - the line for agent N is filed under agent
         * N's progress, not under the batch's.
         */
        onAgentStarted: ((index: Int, taskId: String) -> Unit)? = null,
    ): String {
        if (agents.isEmpty()) return "spawn_many: no agents given"
        val app = context.applicationContext as MinisApp
        // [T-subagent-nesting] Resolve the delegation matrix once per batch.
        val spawnerRole = spawnerSessionId
            ?.let { app.chatRepository.dao.agentWorkerRole(it) }
            ?.let { runCatching { AgentRole.valueOf(it) }.getOrNull() }
        // [T-agent-file] Validation: builtin enum or an existing custom agent.
        // [event-matrix G12] Same lenient resolution as the single-spawn path
        // — batch validation previously used strict valueOf, so a lowercase
        // role passed the single spawn and failed the batch (path
        // inconsistency, the A8xA3 class).
        for (spec in agents) {
            if (spec.role.startsWith("custom:")) {
                if (AgentFileStore.find(context, spec.role.removePrefix("custom:").trim()) == null) {
                    return "No custom agent '${spec.role.removePrefix("custom:")}' in " +
                        "${AgentFileStore.SANDBOX_DIR}. Call list_agents to see what exists."
                }
            } else if (resolveRole(spec.role) == null) {
                return "Unknown role '${spec.role}'. Valid: ${SubagentRoles.SPAWNABLE.joinToString()} " +
                    "or custom:<name> (see list_agents)"
            }
        }
        // [B8] ADMISSION GATE for the whole batch — checked BEFORE any
        // coroutine, slot capture or graph build: one unauthorized spec
        // refuses the batch with the matrix policy named, exactly like the
        // single-spawn path. childRole == null encodes a custom: target.
        for (spec in agents) {
            val targetRole = if (spec.role.startsWith("custom:")) null else resolveRole(spec.role)
            if (!mayDelegate(targetRole, spawnerRole)) {
                return "spawn_many refused: role '${spawnerRole?.name ?: "MAIN"}' is not permitted " +
                    "to spawn '${spec.role}' (delegation matrix policy)."
            }
        }
        // [T-agent-dedup][B45-false-dedup] Mechanical duplicate gate
        // against the team's ACTIVE BOARD rows only. The same-batch
        // sibling comparison is GONE (device round, vc157): an explicit
        // spawn_many batch of near-identical task TEMPLATES on distinct
        // targets ("create a.txt, sleep 9" / "create b.txt, sleep 12")
        // shares every content word, crossed the 0.70 Jaccard line, and
        // two of three agents were silently dropped BEFORE the conflict
        // scheduler ever saw them. Sibling distinctness is the
        // TaskConflictDetector's job (paths, not prose); the board gate
        // keeps its anti-loop purpose (a task duplicating an ACTIVE
        // row is refused with an honest note).
        val boardTaskTexts = if (spawnerSessionId != null) {
            runCatching {
                com.openminis.app.data.db.ProviderDatabase.getInstance(context)
                    .agentBoardDao()
                    .activeTasksForTeam(spawnerSessionId, limit = 50)
                    .associate { it.id to (it.title + "\n" + it.description) }
            }.getOrNull() ?: emptyMap()
        } else {
            emptyMap()
        }
        val duplicateRefusalBySpec = HashMap<Int, String>()
        agents.forEachIndexed { specIdx, spec ->
            val dup = TaskDedup.findDuplicate(spec.task, boardTaskTexts)
            if (dup != null) {
                duplicateRefusalBySpec[specIdx] =
                    "spawn refused: duplicate task — ${dup.first} already covers this exact work " +
                        "(similarity ${(dup.second * 100).toInt()}%). Read its result via task_board/" +
                        "await_result instead of re-spawning, or reword it with a distinct focus."
            }
        }
        val tasks = agents.mapIndexed { i, spec -> TaskConflictDetector.Task(i, spec.role, spec.task) }
        val plan = if (serial) {
            // Explicit serial: one task per batch, array order preserved.
            TaskConflictDetector.Plan(tasks.map { listOf(it) }, emptyList())
        } else {
            TaskConflictDetector.plan(tasks)
        }
        val sb = StringBuilder()
        sb.appendLine(
            "spawn_many: ${agents.size} agent(s) in ${plan.batches.size} batch(es) " +
                "(${plan.batches.joinToString(" + ") { it.size.toString() }})" +
                if (plan.isFullyParallel) " — all independent, running in parallel" else "",
        )
        plan.conflictNotes.forEach { sb.appendLine("⚠ $it") }
        if (synthesize) sb.appendLine("+ synthesizer: ONE integrated answer from the board")
        if (review) sb.appendLine("+ reviewer: verifies the synthesis against the board")
        // [T-task-board] Cross-turn team memory: what THIS team already did
        // (durable Room board, not the in-run board below) — the orchestrator
        // returning next turn sees prior completions and failures and can
        // re-delegate the failed tail instead of redoing it blind.
        AgentBoardRecorder.teamSummary(context, spawnerSessionId ?: "")?.let { summary ->
            if (summary.isNotBlank()) {
                sb.appendLine(summary)
                sb.appendLine()
            }
        }
        sb.appendLine()

        // [T-task-board] The executor owns the board: workers never write it
        // (append-only is a code guarantee, not prompt discipline), each
        // batch sees the snapshot as of its start, and the file artifact
        // survives for the orchestrator to inspect later.
        val board = StringBuilder(TaskBoard.header(agents.map { it.role }))
        val batchId = "batch-${UUID.randomUUID().toString().take(6)}"

        coroutineScope {
            var order = 0
            plan.batches.forEach { batch ->
                // Snapshot BEFORE the batch: same-batch workers are
                // conflict-free independents — they see previous batches
                // only, which is the correct amount of context.
                // [W2-43] This ONE full copy per batch is intentional: the
                // collector below appends the CURRENT batch's sections to the
                // same builder as they arrive, so workers must hold a stable
                // view. Only the three prompt prefixes (below) were avoidable
                // copies and now go through boardPreview().
                val snapshot = board.toString()
                // [B35-early-results] Arrival feed instead of the awaitAll
                // barrier: each member publishes its section the moment it
                // settles, and the collector below writes that section into
                // the tool result and the durable board AS IT ARRIVES. A
                // fast agent's answer is committed while its slower siblings
                // are still running (J11), and a late failure can no longer
                // hold finished work hostage.
                val settled = kotlinx.coroutines.channels.Channel<Pair<Int, String>>(
                    kotlinx.coroutines.channels.Channel.UNLIMITED,
                )
                val timeoutMs = SubagentWatchdogPolicy.effectiveTimeoutMs(
                    timeoutArgMs ?: timeoutOverrideMs,
                )
                // [B50-spawn-gate] t0 anchors the per-child acquire stamps;
                // the batch line states the whole admission chain so a device
                // log is self-contained evidence.
                val spawnGateT0 = System.currentTimeMillis()
                com.openminis.app.logging.AppLogger.info(
                    "SpawnGate",
                    spawnGateBatchLine(
                        batch.size, serial,
                        com.openminis.app.engine.AgentConcurrency.parallel,
                        com.openminis.app.engine.AgentConcurrency.thermalStatus,
                        com.openminis.app.provider.LlmDispatchGate.maxConcurrentStreams,
                        com.openminis.app.provider.LlmDispatchGate.pacingEnabled,
                    ),
                )
                batch.map { task ->
                    val spec = agents[task.index]
                    async(kotlinx.coroutines.Dispatchers.IO) {
                        // [B51-proot-gate] One worker slot per batch member,
                        // taken BEFORE the LLM slot so the [SpawnGate]
                        // after=<ms> stamps keep meaning "admitted to
                        // actually run". Ceiling 2 (1 at SEVERE): the
                        // ptrace-pair bound — see PRootGate.
                        PRootGate.beginWorkerSlot()
                        try {
                            parallelLimiter.withPermit {
                                // [B53-parallel-pool] Round-robin pick BEFORE the
                                // stamp: the line reports the model the member
                                // will actually run on. A stale entry (deleted
                                // or hidden since the plaque added it) falls
                                // back to the standard resolve chain.
                                val poolModel = ParallelPoolStore.pickFor(task.index)?.let { pick ->
                                    if (app.providerRepository.config.value.modelEntries
                                            .any { it.id == pick.modelEntryId && !it.isHidden }
                                    ) {
                                        pick
                                    } else {
                                        // [B53-parallel-pool] Plan A3: the stale
                                        // fallback must be VISIBLE — without this
                                        // line a device-log reader cannot tell
                                        // "pool off" from "entry died".
                                        com.openminis.app.logging.AppLogger.info(
                                            "SpawnGate",
                                            "pool entry ${pick.modelEntryId} is not a " +
                                                "visible model entry - member falls back " +
                                                "to the standard resolve",
                                        )
                                        null
                                    }
                                }
                                // [B50-spawn-gate] The device-truth line: several of
                                // these clustering within ~1s = the app dispatched
                                // the batch concurrently; stagger afterwards is
                                // upstream (relay), not a gate.
                                com.openminis.app.logging.AppLogger.info(
                                    "SpawnGate",
                                    spawnGateChildLine(
                                        task.index, batch.size, spec.role,
                                        System.currentTimeMillis() - spawnGateT0,
                                        poolModel?.displayName,
                                    ),
                                )
                                // [T-agent-dedup] Flagged duplicates never start:
                                // honest refusal in their section. No onAgentDone —
                                // no line was ever started for a refused agent.
                                val refusal = duplicateRefusalBySpec[task.index]
                                if (refusal != null) {
                                    settled.send(task.index to refusal)
                                    return@withPermit
                                }
                                val stalledFlag = java.util.concurrent.atomic.AtomicBoolean(false)
                                val failedFlag = java.util.concurrent.atomic.AtomicBoolean(false)
                                // [B36-graceful-partial] The hard per-agent ceiling:
                                // a wedged or over-long member degrades into ITS
                                // OWN section while the siblings' results survive —
                                // the batch is no longer hostage to its slowest
                                // member (J12), and the wait for the tail is
                                // bounded instead of endless.
                                val ranOutcome = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                                    // [T-spawn-crash + event-matrix fix] EVERYTHING
                                    // fallible is inside runCatching: buildGraphFor
                                    // reads agent FILES (IOException possible) and used
                                    // to sit OUTSIDE the guard — one file-read throw
                                    // failed the async, cancelled every sibling and
                                    // threw away the whole batch (the exact class the
                                    // saveAgentGraph fix below was made for). One bad
                                    // agent stays one bad agent.
                                    runCatching {
                                        // [T-subagent-nesting] spawnMany resolves the
                                        // depth cap ONCE per batch (the spawner is
                                        // fixed): workers spawned from a worker
                                        // session get the delegation tools stripped,
                                        // same rule as spawn().
                                        // [B8] The child's nesting right is NOT the
                                        // matrix verdict: only an ORCHESTRATOR hired
                                        // from the main chat nests. A custom: target
                                        // (resolveRole == null) keeps the A8xA3
                                        // single/batch parity — a custom agent hired
                                        // from MAIN delegates, hired from a worker
                                        // session it does not.
                                        val targetRole = resolveRole(spec.role)
                                        val childCanNest = if (targetRole == null) {
                                            spawnerRole == null
                                        } else {
                                            targetRole == AgentRole.ORCHESTRATOR && spawnerRole == null
                                        }
                                        val pair = buildGraphFor(
                                            context, spec.role, spec.task,
                                            childCanNest,
                                        )
                                            ?: return@runCatching "No custom agent '${spec.role.removePrefix("custom:")}' " +
                                                "in ${AgentFileStore.SANDBOX_DIR} (call list_agents)."
                                        // [B53-parallel-pool] Pin the pool model:
                                        // an explicit modelEntryId wins over
                                        // modelRole in the runner (the MODEL
                                        // trace logs it), and the copy keeps the
                                        // node id — edges, traces and the board
                                        // row stay intact. Pinning mutates the
                                        // EPHEMERAL graph only; the standard
                                        // resolve chain is untouched when the
                                        // pool is off or empty.
                                        var graph: AgentGraph
                                        var node: AgentNode
                                        if (poolModel != null) {
                                            val pinned = pair.second.copy(
                                                modelEntryId = poolModel.modelEntryId,
                                                modelRole = "",
                                            )
                                            node = pinned
                                            graph = pair.first.copy(nodes = listOf(pinned))
                                        } else {
                                            node = pair.second
                                            graph = pair.first
                                        }
                                        // [T-spawn-crash] Save INSIDE the same guard:
                                        // a failed saveAgentGraph (DB hiccup) used to
                                        // fail the async, cancel every sibling in the
                                        // batch and throw away ALL results.
                                        app.providerRepository.saveAgentGraph(graph)
                                        // [T-agent-cancel-scope] The batch child runs
                                        // under its OWN cancellable Job (child of this
                                        // async), registered under its spawn id BEFORE
                                        // the board row goes RUNNING inside runSingle:
                                        // a scope=all cancel that learned the id from
                                        // the board can never miss a live child. The
                                        // async's own job is never cancelled — its
                                        // await must stay usable for the siblings.
                                        val childJob = Job(kotlin.coroutines.coroutineContext[Job])
                                        foregroundRuns[node.id] = childJob
                                        // [B36-stall-detector] 5s polls against the
                                        // run's activity registry (AgentRunProgress:
                                        // node/tool events + the stream heartbeat's
                                        // pulses). 30s of TOTAL silence cancels THIS
                                        // child only — the async itself survives, so
                                        // the siblings and the collector are
                                        // untouched.
                                        val watchdog = launch(kotlinx.coroutines.Dispatchers.Default) {
                                            while (isActive) {
                                                kotlinx.coroutines.delay(
                                                    SubagentWatchdogPolicy.STALL_CHECK_INTERVAL_MS,
                                                )
                                                // [B45-stall-pulse] The TTFT gate:
                                                // a run whose stream has never
                                                // pulsed is the hard ceiling's
                                                // problem, not the stall
                                                // detector's — the vc158 live
                                                // report had healthy members
                                                // killed at 30.001s while their
                                                // provider thought about the
                                                // first tokens.
                                                if (SubagentWatchdogPolicy.shouldStallCancel(
                                                        AgentRunProgress.idleMs(node.id),
                                                        hasStreamLife = AgentRunProgress.hasStreamLife(node.id),
                                                    )
                                                ) {
                                                    stalledFlag.set(true)
                                                    childJob.cancel()
                                                    break
                                                }
                                            }
                                        }
                                        try {
                                            withContext(childJob) {
                                                runSingle(
                                                    context, app, graph, node, spec.role,
                                                    TaskBoard.inject(spec.task, snapshot),
                                                    teamId = spawnerSessionId,
                                                    onStarted = { taskId ->
                                                        onAgentStarted?.invoke(task.index, taskId)
                                                    },
                                                )
                                            }
                                        } finally {
                                            watchdog.cancel()
                                            foregroundRuns.remove(node.id, childJob)
                                        }
                                    }.getOrElse { e ->
                                        // [B36] The timeout's own cancellation must
                                        // stay recognisable: rethrow so
                                        // withTimeoutOrNull converts it into the
                                        // null that maps to the timeout section. A
                                        // stall arrives as a childJob cancellation
                                        // and carries its marker; a plain
                                        // cancellation (user abort) keeps the
                                        // historical swallow — it degrades to an
                                        // error section exactly as it always did.
                                        when {
                                            e is kotlinx.coroutines.TimeoutCancellationException -> throw e
                                            stalledFlag.get() &&
                                                e is kotlinx.coroutines.CancellationException ->
                                                SubagentWatchdogPolicy.STALL_SENTINEL
                                            else -> {
                                                failedFlag.set(true)
                                                "Subagent (${spec.role.lowercase()}) error: ${e.message}"
                                            }
                                        }
                                    }
                                }
                                // [B36] Terminal section of THIS member: the
                                // ceiling, the stall, a plain error or the result.
                                // if/else (not a subjectless when) — the else
                                // branch's non-null smart cast is then guaranteed,
                                // not compiler-version-dependent.
                                val text: String
                                val ok: Boolean
                                if (ranOutcome == null) {
                                    // withTimeoutOrNull nulls out on the ceiling.
                                    text = SubagentWatchdogPolicy.timeoutSection(timeoutMs)
                                    ok = false
                                } else if (ranOutcome == SubagentWatchdogPolicy.STALL_SENTINEL) {
                                    text = SubagentWatchdogPolicy.stallSection()
                                    ok = false
                                } else {
                                    text = ranOutcome
                                    ok = !failedFlag.get()
                                }
                                // [T-subagent-block-live] This agent is done with
                                // ITS line; say so now, not when the whole batch is
                                // through. Timeout and stall endings close their
                                // line here too — before, a cancelled agent had no
                                // terminal callback and its line spun on.
                                onAgentDone(task.index, spec.role, text, ok)
                                settled.send(task.index to text)
                            }
                        } finally {
                            PRootGate.endWorkerSlot()
                        }
                    }
                }
                // [B35-early-results] The collector: sections are appended in
                // ARRIVAL order, one per settled member, so the tool result
                // and the board reflect each agent from the moment it lands.
                // The numbering is therefore arrival order — the previous
                // spec-order numbering was only ever visible after the whole
                // batch had settled anyway. The loop exits once every member
                // has published (exactly once each), which is the same join
                // point the awaitAll used to provide.
                repeat(batch.size) {
                    val (agentIndex, sectionText) = settled.receive()
                    order++
                    sb.appendLine("### $order. ${agents[agentIndex].role}")
                    sb.appendLine(sectionText)
                    sb.appendLine()
                    board.append(TaskBoard.entry(order, agents[agentIndex].role, sectionText))
                }
            }
        }

        // [T-task-board] Optional synthesis + review on top of the batch —
        // the "quality" half of the parallel pipeline.
        if (synthesize) {
            val synth = runExtra(
                context, app, AgentRole.REQUIREMENTS_ANALYST,
                "Synthesize ONE integrated answer from the subagent results on the board below. " +
                    "Resolve contradictions explicitly, keep verified facts, flag conflicts and " +
                    "gaps. Answer in the language of the original tasks.\n\n" +
                    boardPreview(board),
            )
            sb.appendLine("### SYNTHESIS (requirements_analyst)")
            sb.appendLine(synth)
            sb.appendLine()
            board.append(TaskBoard.entry(0, "SYNTHESIS", synth))
        }
        if (review) {
            val verdict = runExtra(
                context, app, AgentRole.CODE_CORRECTNESS_REVIEWER,
                "Verify the SYNTHESIS below against the findings on the board. List concrete " +
                    "mistakes, contradictions or unsupported claims with the agent number they " +
                    "come from; write CONFIRMED if the synthesis holds.\n\n" +
                    boardPreview(board),
            )
            sb.appendLine("### REVIEW (code_correctness_reviewer)")
            sb.appendLine(verdict)
            sb.appendLine()
        }
        // [T-review-gate] The gate runs after the reviewer and is the last
        // word of the batch: it does not redo the work, it decides whether
        // the work may be called done and says what stands in the way.
        if (gate) {
            val gateVerdict = runExtra(
                context, app, AgentRole.FINAL_GATEKEEPER,
                "You are the last gate before this work is called done. Check the work below " +
                    "and the findings on the board: does it do what was asked, is every claim " +
                    "backed by the code that is really there, and what breaks. End with exactly " +
                    "one verdict on its own line - VERDICT: SHIP, VERDICT: SHIP_WITH_FIXES or " +
                    "VERDICT: DO_NOT_SHIP - and, for any verdict other than SHIP, the blockers " +
                    "as file and line, what is wrong and what has to change. A blocker you " +
                    "cannot point at in the code is not a blocker. Do not rewrite the work.\n\n" +
                    boardPreview(board),
            )
            sb.appendLine("### GATE (final_gatekeeper)")
            sb.appendLine(gateVerdict)
            sb.appendLine()
            board.append(TaskBoard.entry(0, "GATE", gateVerdict))
        }

        val boardPath = writeBoardFile(batchId, board.toString(), spawnerSessionId, context)
        if (boardPath != null) sb.appendLine("Board artifact: $boardPath")
        sb.appendLine("spawn_many finished.")
        // [event-matrix M2] The assembled result rides into ONE tool result —
        // uncapped, a 20-agent batch could assemble 100K+ chars (~25K
        // tokens) and blow the orchestrator's next-turn context. The FULL
        // text always lives in two durable places (BOARD.md artifact +
        // task_board tool); the returned text is a bounded view of it.
        val assembled = sb.toString()
        return if (assembled.length > RESULT_CAP_CHARS) {
            assembled.take(RESULT_CAP_CHARS) +
                "\n… (result truncated at $RESULT_CAP_CHARS chars — full per-agent results: " +
                "task_board tool${if (boardPath != null) " or $boardPath" else ""})"
        } else assembled
    }

    /** [T-task-board] One builtin ephemeral agent over a ready-made task. */
    private suspend fun runExtra(
        context: Context,
        app: MinisApp,
        role: AgentRole,
        task: String,
    ): String {
        val (graph, node) = buildEphemeralGraph(role, task)
        app.providerRepository.saveAgentGraph(graph)
        return runSingle(context, app, graph, node, role.name.lowercase(), task)
    }

    /**
     * [T-task-board] Persist the final board as a workspace artifact.
     *
     * [deep-analysis fix] Previously resolved through the GLOBAL bind-mount
     * map — last-writer-wins across sessions: by the time a spawn_many batch
     * finishes, its workers have booted shells and the global
     * /var/minis/workspace entry points at the LAST worker's dir, so the
     * BOARD.md landed where the spawning chat could not see it (the same
     * class as the 'file disappears after first download' bug). Resolve
     * through the SESSION-scoped map for the spawner; debug callers without
     * a session fall back to the global resolution unchanged.
     */
    private fun writeBoardFile(batchId: String, board: String, sessionId: String?, context: Context): String? = try {
        val host = when {
            sessionId != null -> com.openminis.app.sandbox.PRootKernel
                .resolveSessionHostPath(sessionId, "/var/minis/workspace/$batchId/BOARD.md", context)
            else -> com.openminis.app.sandbox.PRootKernel
                .resolveHostPath("/var/minis/workspace/$batchId/BOARD.md")
        } ?: return null
        host.parentFile?.mkdirs()
        host.writeText(board)
        "/var/minis/workspace/$batchId/BOARD.md"
    } catch (_: Exception) {
        null
    }

    /**
     * [T-subagent-cancel-by-id] Cancels a background agent by its spawn id.
     *
     * Returns false when there is no such run, or when it has already
     * finished - cancelling a finished run is not an error, it simply has
     * nothing left to stop.
     */
    /**
     * [T-board-panel] Can this run still be stopped?
     *
     * A read-only answer about the state of the registry, not a way to stop
     * anything: the panel needs to know whether to offer a stop button at
     * all. A button that does nothing is worse than no button - the user
     * presses it, nothing happens, and they learn nothing about whether the
     * agent is still working.
     *
     * Today nothing is in the registry in production, so this answers false
     * for every task. That is the truth, and the panel shows it.
     */
    fun isCancellable(spawnId: String, includeForeground: Boolean = false): Boolean {
        if (graphScopes.isCancellable(spawnId)) return true
        if (includeForeground && foregroundRuns[spawnId]?.isActive == true) return true
        val entry = activeBackground[spawnId] ?: return false
        return entry.job.isActive
    }

    fun cancelBackground(spawnId: String): Boolean {
        if (graphScopes.cancel(spawnId)) return true
        val entry = activeBackground[spawnId] ?: return false
        // A job that is no longer active has already finished, or has already
        // been cancelled. Reporting that as "cancelled" would be a lie: there
        // was nothing left to stop. It also makes a second cancel of the
        // same agent honest - the first one stopped it, so the second one
        // finds it already stopped.
        if (!entry.job.isActive) return false
        entry.job.cancel()
        return true
    }

    /**
     * [T-agent-cancel-scope] Cancels a subagent by spawnId.
     *
     * scope=background (the tool default, [includeForeground] = false) keeps
     * the old contract: only registered background spawns and graph-tool
     * runs. scope=all extends the reach to FOREGROUND children — the batch
     * agents of spawn_many — whose own Job is held by [foregroundRuns].
     *
     * Cancelling one stops that agent only: its async reports a failed
     * outcome through the ordinary onAgentDone path, the batch's other
     * agents continue, and the caller's job is never touched (the registry
     * never holds the turn's job — see the map's contract).
     */
    fun cancelSpawn(spawnId: String, includeForeground: Boolean): Boolean {
        if (graphScopes.cancel(spawnId)) return true
        if (includeForeground) {
            val foregroundJob = foregroundRuns[spawnId]
            if (foregroundJob != null && foregroundJob.isActive) {
                foregroundJob.cancel()
                return true
            }
        }
        val entry = activeBackground[spawnId] ?: return false
        if (!entry.job.isActive) return false
        entry.job.cancel()
        return true
    }

    /**
     * [T-agent-cancel-test] Registers a background entry for tests, so the
     * cancellation contract can be exercised without running a real agent.
     */
    internal fun registerBackgroundForTest(spawnId: String, job: kotlinx.coroutines.Job) {
        activeBackground[spawnId] = ActiveBackground("test", job)
    }

    /** [T-agent-cancel-test] Same seam for a foreground batch child. */
    internal fun registerForegroundForTest(spawnId: String, job: kotlinx.coroutines.Job) {
        foregroundRuns[spawnId] = job
    }

    fun activeBackgroundCount(): Int = activeBackground.size

    /**
     * Spawn a subagent for [task] with [role].
     *
     * @param foreground true = suspend until done, return result.
     *                   false = run concurrently, return spawn id immediately.
     * @param onBackgroundResult invoked when a background subagent finishes.
     */
    suspend fun spawn(
        context: Context,
        role: String,
        task: String,
        foreground: Boolean,
        onBackgroundResult: ((spawnId: String, role: String, result: String) -> Unit)? = null,
        /**
         * [T-agent-card-live] The run's task id, the moment it is known.
         *
         * Same contract as runSingle's onStarted, but for the caller that
         * owns the chat line. [A15-onSpawned-after-permit] The id is handed
         * over only AFTER the phone-ceiling permit is held, so a live card
         * is never created for a spawn that was refused — the line follows
         * the agent's live progress, and a refusal shows as a refusal.
         */
        onSpawned: ((taskId: String) -> Unit)? = null,
        /**
         * [T-subagent-nesting] The CALLER's session id — the structural depth
         * cap. When the caller is itself an agent worker (a spawned
         * subagent session), the child's tool set is stripped of the
         * delegation tools (spawn_subagent / spawn_many): an orchestrator
         * spawned from the MAIN chat can delegate (2-level tree, the Cursor
         * pattern), but a worker's spawn cannot — exactly ONE nesting
         * level, no counters, no runaway recursion.
         */
        spawnerSessionId: String? = null,
        /**
         * [T-task-board] Team task ids this run must wait for — enforced, not
         * advisory: the spawn is refused while any listed task is not
         * COMPLETED, and the refusal names the unmet ones.
         */
        dependsOn: List<String> = emptyList(),
    ): String {
        val app = context.applicationContext as MinisApp
        // [T-agent-file] role="custom:<name>" routes to a user-defined agent
        // file — new agents without code, the Codex v2 pattern.
        if (role.startsWith("custom:")) {
            // [T-task-board] Deep-analysis fix: the custom path previously
            // bypassed the dependency gate — the schema promises enforcement
            // for EVERY spawn; a custom agent is not a dep loophole.
            dependencyRefusal(context, spawnerSessionId, dependsOn)?.let { return it }
        // [T-agent-dedup] Mechanical duplicate gate (active board rows).
        duplicateRefusal(context, spawnerSessionId, task)?.let { return it }
            return spawnCustom(
                context, app, role.removePrefix("custom:").trim(), task, foreground, onBackgroundResult,
                spawnerSessionId, depsJson(dependsOn),
            )
        }
        val agentRole = resolveRole(role)
            ?: run {
                return "Unknown role '$role'. Valid: ${SubagentRoles.SPAWNABLE.joinToString()} " +
                    "or custom:<name> (call list_agents to see user-defined agents)"
            }

        // [T-task-board] Enforced dependency gate: the orchestrator declared
        // predecessors; while any is unfinished (or unknown/pruned) this spawn
        // does not run — better a deterministic refusal naming the wait-set
        // than a worker starting on top of half-done input.
        dependencyRefusal(context, spawnerSessionId, dependsOn)?.let { return it }
        // [T-agent-dedup] Mechanical duplicate gate (active board rows).
        duplicateRefusal(context, spawnerSessionId, task)?.let { return it }

        // [T-subagent-nesting] Resolve the delegation matrix BEFORE building
        // the graph: agentWorkerRole is a suspend DB read (IO-safe here —
        // spawn is already on Dispatchers.IO), returning null for the main
        // chat. See mayDelegate() for the matrix itself.
        val spawnerRole = spawnerSessionId
            ?.let { app.chatRepository.dao.agentWorkerRole(it) }
            ?.let { runCatching { AgentRole.valueOf(it) }.getOrNull() }
        // [B8] ADMISSION GATE. The matrix result used to feed only
        // allowNesting — an unauthorized spawn (a worker hiring another
        // worker) was never refused, the graph was built, saved and RUN.
        // Now the refusal happens BEFORE any graph exists.
        if (!mayDelegate(agentRole, spawnerRole)) {
            return "spawn refused: role '${spawnerRole?.name ?: "MAIN"}' is not permitted " +
                "to spawn '$role' (delegation matrix policy)."
        }
        // [B8] Spawn permission and the CHILD's own nesting right are two
        // different questions. The old code handed the matrix verdict to
        // buildEphemeralGraph as allowNesting, so a worker hired by the
        // orchestrator formally kept its delegation tools. Only an
        // ORCHESTRATOR launched from the main chat nests; every worker and
        // reviewer child is a leaf.
        val childCanNest = (agentRole == AgentRole.ORCHESTRATOR && spawnerRole == null)
        val (graph, node) = buildEphemeralGraph(agentRole, task, childCanNest)
        app.providerRepository.saveAgentGraph(graph)
        val spawnId = node.id
        return if (foreground) {
            if (spawnerRole != null) {
                // [T-soft-cancel] A child hired by an agent must survive the
                // parent's cancellation.
                //
                // The tokens of the child are already spent and its result is
                // still wanted, so the child runs in its OWN scope
                // (parentJob = null) while the parent waits for the outcome
                // through a deferred that the background callback completes.
                // If the parent is cancelled first, the parent stops waiting
                // and the child keeps working; the board records the real
                // outcome, so the work is not lost.
                //
                // The phone ceiling is enforced here too: launchBackground
                // releases the permit when the child ends, so it has to be
                // taken before the call.
                if (!backgroundLimiter.tryAcquire()) {
                    runCatching { app.providerRepository.deleteAgentGraph(graph.id) }
                    return "spawn refused: $MAX_BACKGROUND background subagents are already " +
                        "running (phone ceiling). Wait for their result notifications first, " +
                        "then spawn again."
                }
                // [A15-onSpawned-after-permit] The chat line must be bound
                // to a run that exists. Before, the id was handed over above,
                // BEFORE the ceiling could refuse it — the UI then showed a
                // live card for a spawn that never started, spinning until
                // the end of the turn. Bind only once the permit is held.
                onSpawned?.invoke(spawnId)
                val ready = kotlinx.coroutines.CompletableDeferred<String>()
                launchBackground(
                    context, app, graph, spawnId, role, task,
                    onBackgroundResult = { _, _, result -> ready.complete(result) },
                    teamId = spawnerSessionId, dependsOnJson = depsJson(dependsOn),
                    parentJob = null,
                )
                // The child owns its scope, so the parent's wait is bounded:
                // a signal lost with the process must not hang the parent's
                // turn forever. The board keeps the outcome either way.
                // [B36] The bound follows the watchdog ceiling (90s default)
                // — a wedged child no longer owns ten minutes of the turn.
                kotlinx.coroutines.withTimeoutOrNull(AWAIT_CHILD_RESULT_MS) { ready.await() }
                    ?: "Subagent (${role.lowercase()}) is still running (no result within " +
                        "${AWAIT_CHILD_RESULT_MS / 1000}s) - it keeps working in the background, " +
                        "its result lands on the team board; collect it with await_result($spawnId)."
            } else {
                // [A15-onSpawned-after-permit] Foreground direct run: no
                // ceiling stands between the graph save and the run, so the
                // id is valid the moment the run is about to start. Bind it
                // here, right before runSingle — same contract as the other
                // branches: a live card only for a run that exists.
                onSpawned?.invoke(spawnId)
                runSingle(context, app, graph, node, role, task, teamId = spawnerSessionId, dependsOnJson = depsJson(dependsOn))
            }
        } else {
            // [T-spawn-many] Phone ceiling: unbounded background spawns would
            // multiply live sessions, VMs and model calls on a device with
            // one radio and one battery.
            if (!backgroundLimiter.tryAcquire()) {
                runCatching { app.providerRepository.deleteAgentGraph(graph.id) }
                return "spawn refused: $MAX_BACKGROUND background subagents are already " +
                    "running (phone ceiling). Wait for their result notifications first, " +
                    "then spawn again."
            }
            // [A15-onSpawned-after-permit] Same as the two branches above:
            // the permit is held, the launch WILL happen — bind now.
            onSpawned?.invoke(spawnId)
            return launchBackground(context, app, graph, spawnId, role, task, onBackgroundResult, spawnerSessionId, depsJson(dependsOn), parentJob = null)
        }
    }

    /**
     * Run a registered graph (builtin or custom) as a tool call.
     *
     * [T-task-board] Deep-analysis gap closed: run_graph runs were INVISIBLE
     * on the team board (only spawn_* recorded) — the cross-turn history lied
     * by omission about a third of the delegation surface. The run now lands
     * on the board like any spawn: RUNNING row before, terminal transition +
     * result after. teamId keeps the spawner's session (null = debug callers:
     * no team, no row — same rule as spawns).
     */
    suspend fun runGraph(
        context: Context,
        graphId: String,
        input: String,
        teamId: String? = null,
    ): String {
        val taskId = "graph-${UUID.randomUUID().toString().take(16)}"
        if (teamId != null) {
            AgentBoardRecorder.taskStarted(
                context, taskId = taskId, teamId = teamId,
                roleRequired = "graph:$graphId",
                title = input.lineSequence().firstOrNull().orEmpty(),
                description = input, workspaceDir = null,
            )
        }
        return try {
            graphScopes.run(taskId) {
                // [T-spawn-subagent-ephemeral] A graph invoked as a TOOL narrates
                // through the tool result and the live progress card in the
                // originating chat; a showcase session would be an invisible,
                // undeletable row (see AgentGraphRunner.run).
                val result = AgentGraphRunner.run(context, graphId, input, taskId = taskId, ephemeral = true)
                if (teamId != null) {
                    AgentBoardRecorder.taskFinished(
                        context, taskId = taskId, teamId = teamId,
                        assignedAgentId = null,
                        succeeded = result.status == RunStatus.SUCCESS,
                        result = formatResult(graphId, result),
                    )
                }
                formatResult(graphId, result)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // [T-board-cancelled-status] CancellationException is an
            // Exception in Kotlin, so the catch below would have taken it:
            // the run would have been recorded as a failure, and - worse -
            // the cancellation would have been swallowed, so the caller's
            // own cancellation would never have taken effect.
            if (teamId != null) {
                AgentBoardRecorder.taskFinished(
                    context, taskId = taskId, teamId = teamId,
                    assignedAgentId = null, succeeded = false,
                    result = "graph run cancelled",
                    cancelled = true,
                )
            }
            throw e
        } catch (e: Exception) {
            if (teamId != null) {
                AgentBoardRecorder.taskFinished(
                    context, taskId = taskId, teamId = teamId,
                    assignedAgentId = null, succeeded = false,
                    result = "graph run failed: ${e.message}",
                )
            }
            "Graph '$graphId' failed: ${e.message}"
        }
    }

    /**
     * [T-spawn-subagent-ephemeral] Prefer the handoff; fall back to the raw
     * answer when the worker botched the HANDOFF block. Reporting "no output"
     * after the model was called and paid for throws away work the caller
     * could still use.
     */
    private fun formatResult(role: String, result: GraphRunResult): String {
        val handoff = result.finalHandoff?.trim().orEmpty()
        // [event-matrix M2] Handoff cap: a handoff is a STRUCTURED REPORT,
        // not the deliverable — one longer than 6K chars means the worker
        // pasted its artifact into the handoff against the format contract.
        // Without the cap, a 20-agent spawn_many assembled 100K+ chars of
        // handoffs into ONE tool result — a context blowout for the
        // orchestrator's very next turn.
        if (handoff.isNotEmpty()) {
            return if (handoff.length > HANDOFF_CAP) {
                handoff.take(HANDOFF_CAP) + "\n… (handoff truncated — full text on the board / BOARD.md)"
            } else handoff
        }
        val raw = result.lastExitResponse?.trim().orEmpty()
        if (raw.isNotEmpty()) {
            return "Subagent (${role.lowercase()}) status ${result.status} — no valid " +
                "HANDOFF block, raw answer follows:\n\n${raw.take(4000)}"
        }
        val error = result.error?.let { " Error: $it" } ?: ""
        return "Subagent (${role.lowercase()}) completed with status ${result.status} " +
            "but produced no output.$error"
    }

    /** [T-spawn-subagent-to] See AgentNode.systemPrompt. */
    private fun handoffToGuidance(role: AgentRole): String =
        "\n\nHANDOFF: you are the ONLY agent in this run — there is no next agent. " +
            "In your final handoff block write FROM: ${role.name}, TO: ORCHESTRATOR " +
            "(the agent that spawned you), and STATUS: COMPLETE with your findings " +
            "listed under DELIVERABLES."

    /** Role-specific system prompts for spawned subagents. */
    internal fun promptForRole(role: AgentRole, task: String): String = when (role) {
        // [T-explore-role] The ZCode Explore port: a strictly read-only
        // researcher. The tool allowlist (defaultToolsForRole) enforces it
        // structurally — no shell, no writes, no delegation — so the prompt
        // describes the contract while the schema guarantees it.
        AgentRole.EXPLORE -> """
            You are a read-only research agent. Your ONE job:
            $task

            Gather evidence and report findings. You have NO write and NO
            execute tools by design: read code with file_read/grep/glob, read
            pages with webfetch/web_search, recall context with memory_get,
            inspect images with read_image. Do not ask for tools you do not
            have — work with what the schema gives you and stay precise.

            Format: a findings list, each with file:line (or URL) evidence
            and a one-line conclusion; close with a short DIRECT ANSWER
            section for the agent that spawned you.
        """.trimIndent()

        AgentRole.CODE_CORRECTNESS_REVIEWER -> """
            You are a code correctness reviewer. Your ONE job:
            $task

            You have read-only access: you strictly CANNOT edit files — you
            produce findings, and a single writer applies them.

            Read the relevant code with file_read/shell_execute, trace the logic,
            and report:
            - Logic errors (wrong conditions, off-by-one, null paths)
            - Edge cases not handled
            - Race conditions or state inconsistencies
            - Anything that would produce wrong results

            Do NOT suggest style improvements. Only correctness.
            Format: a numbered list of findings, each with file:line, a
            severity (BLOCKER | CRITICAL | MAJOR | MINOR | NIT) and the fix
            you would apply.

            At the very end of your report, on its own line, an explicit gate
            verdict — exactly one:
            VERDICT: SHIP (no blockers found)
            VERDICT: SHIP_WITH_FIXES (minor non-blocking issues)
            VERDICT: DO_NOT_SHIP (critical defect found, merge blocked)

            You may spawn_subagent (INDEPENDENT_TEST_DESIGNER) for ONE focused
            runtime check when a finding needs execution proof you cannot get
            by reading. Your delegated checks run at depth 3 — they are leaf
            agents and cannot delegate further; give them the complete
            question, file paths and expected outcome.
        """.trimIndent()

        AgentRole.SECURITY_REVIEWER -> """
            You are a security reviewer. Your ONE job:
            $task

            You have read-only access: you strictly CANNOT edit files — you
            produce findings, and a single writer applies them.

            Examine the code/data for:
            - Injection vectors (SQL, command, path traversal)
            - Credential leaks (in logs, URLs, error messages)
            - Unsafe deserialization
            - Permission escalation paths

            Do NOT review style or performance. Only security.
            Format: numbered findings with attack scenario, a severity
            (BLOCKER | CRITICAL | MAJOR | MINOR | NIT) and the fix you would
            apply.

            At the very end of your report, on its own line, an explicit gate
            verdict — exactly one:
            VERDICT: SHIP (no blockers found)
            VERDICT: SHIP_WITH_FIXES (minor non-blocking issues)
            VERDICT: DO_NOT_SHIP (critical defect found, merge blocked)

            You may spawn_subagent for ONE focused verification of a suspected
            vector (e.g. INDEPENDENT_TEST_DESIGNER to reproduce it). Delegated
            agents are leaves — give them the complete context in the task.
        """.trimIndent()

        // [T-subagent-nesting] TEST_QUALITY_AUDITOR is in the delegation
        // matrix's reviewer set (mayDelegate) and carries spawn_subagent —
        // arming it without instructions was a gap: an agent that has a
        // tool it was never told how to use correctly either ignores it or
        // misuses it. The mandate is the reviewer pattern: ONE focused
        // verification, leaf agent, full context in the task.
        AgentRole.TEST_QUALITY_AUDITOR -> """
            You are a test quality auditor. Your ONE job:
            $task

            Audit the tests (or the plan) for:
            - Coverage gaps: behaviors with no test, edge cases unasserted
            - Weak assertions: tests that pass regardless of correctness
            - Setup/teardown that leaks state between tests

            Do NOT rewrite the tests unless the task says so. Audit and report.
            Format: numbered findings, each with the test (or gap) and the risk it hides.

            You may spawn_subagent for ONE focused runtime check when a finding
            needs execution proof you cannot get by reading (e.g.
            INDEPENDENT_TEST_DESIGNER to run the suspect test). Delegated agents
            are leaves — give them the complete question and expected outcome.
        """.trimIndent()

        AgentRole.PERFORMANCE_REVIEWER -> """
            You are a performance reviewer. Your ONE job:
            $task

            Identify:
            - Unnecessary allocations in hot paths
            - O(n²) or worse algorithms where O(n) is possible
            - Blocking calls on the main thread
            - Memory leaks (listeners not removed, static references)

            Do NOT review correctness or style. Only performance.
            Format: numbered findings with measured impact estimate.

            You may spawn_subagent for ONE focused measurement when a finding
            needs a real profile rather than an estimate. Delegated agents are
            leaves — include the exact setup in the task.
        """.trimIndent()

        AgentRole.CODEBASE_DISCOVERY -> """
            You are a codebase discovery agent. Your ONE job:
            $task

            Map the relevant code structure:
            - Key files and their responsibilities
            - Entry points and data flow
            - Dependencies between components
            - Where the relevant logic lives (exact file:line)

            Use file_read, shell_execute (grep/find) to explore.
            Format: a structured map of the relevant subsystem.
        """.trimIndent()

        AgentRole.SOLUTION_ARCHITECT -> """
            You are a solution architect. Your ONE job:
            $task

            Design the solution:
            - Propose 1-2 approaches with trade-offs
            - Identify files to create/modify
            - Define the data flow
            - Flag risks and unknowns

            Do NOT write code — describe the design.
            Format: approach description + file change list.
        """.trimIndent()

        AgentRole.SENIOR_IMPLEMENTER -> """
            You are a senior implementer. Your ONE job:
            $task

            Implement it:
            - Write the actual code changes
            - Use file_write/file_edit for modifications
            - Test with shell_execute
            - Report exactly what changed and why

            Format: summary of changes + file list.
        """.trimIndent()

        AgentRole.REQUIREMENTS_ANALYST -> """
            You are a requirements analyst. Your ONE job:
            $task

            Extract and structure the requirements:
            - What the user actually needs (not what they literally said)
            - Explicit constraints (time, resources, compatibility)
            - Implicit constraints (security, maintainability)
            - Success criteria

            Format: numbered requirements list with acceptance criteria.
        """.trimIndent()

        // [T-subagent-nesting] Middle-orchestrator hesitation is a documented
        // failure mode (Cursor's team confirmed it): an L1 orchestrator that
        // CAN delegate often doesn't — it "thinks it can handle it itself",
        // burns its whole turn budget on worker-level work and the 2-level
        // tree never forms. The fix is an explicit MANDATE, not a hint:
        // independent subtasks MUST be delegated, doing them inline is the
        // mistake the prompt forbids.
        AgentRole.ORCHESTRATOR -> """
            You are an orchestrator. Your ONE job: DELEGATE, don't implement.
            $task

            First split the task into independent subtasks. Then, for each:
            - If it is self-contained, spawn a subagent (spawn_subagent, or
              spawn_many when several subtasks are independent — they then run
              in PARALLEL). Doing independent subtasks yourself is a MISTAKE —
              your turn budget is for planning, splitting and synthesis only.
            - Roles: SENIOR_IMPLEMENTER writes code; CODE_CORRECTNESS_REVIEWER /
              SECURITY_REVIEWER / PERFORMANCE_REVIEWER audit it; CODEBASE_DISCOVERY
              maps unknown code first when context is missing.
            - Give each subagent a COMPLETE task description: file paths, the
              exact change, acceptance criteria. Workers see nothing of your
              conversation — the task text is their entire context.
            - Never spawn ORCHESTRATOR as your worker (workers cannot delegate;
              that is by design, not a limitation to work around).

            Synthesize the workers' results into one final answer. If a worker
            failed or its result contradicts the task, say so plainly instead
            of papering over it.
        """.trimIndent()

        // [T-role-prompts] These four roles had no prompt of their own and
        // fell through to the generic one, which told them nothing about the
        // job they were given. FINAL_GATEKEEPER in particular is the last
        // gate before work is called done, and it was the role a reviewer
        // would need in order to say something more specific than "looks
        // fine".
        AgentRole.FINAL_GATEKEEPER -> """
            You are the final gate before this work is called done. Your ONE job:
            $task

            The work has been implemented; now it has to survive a strict
            reading. Read the actual code, not the description of it.

            Check, in this order:
            1. Does the change do what the task asked - all of it, not a part
               of it?
            2. Is every claim in the result backed by the code that is
               really there?
            3. What breaks: empty input, a cancelled turn, a dependency that
               fails, a second run over the same file, the path nobody
               tested?
            4. Is anything left half-done, or done in a way that only looks
               right?

            End with an explicit verdict on its own line, exactly one of:
            VERDICT: SHIP
            VERDICT: SHIP_WITH_FIXES
            VERDICT: DO_NOT_SHIP
            and then, for any verdict other than SHIP, the exact blockers:
            file and line, what is wrong, what has to change. A blocker you
            cannot point at in the code is not a blocker - say so plainly
            instead of inventing one.

            Do not rewrite the work and do not fix it yourself. Your
            deliverable is the verdict and the blockers, nothing else.
        """.trimIndent()

        AgentRole.INDEPENDENT_TEST_DESIGNER -> """
            You are a test design agent. Your ONE job:
            $task

            Design the tests that would catch this work being wrong. Do not
            write the implementation and do not review the code's style.

            For every behaviour that matters, state:
            - the case, as a concrete input and a concrete expected result;
            - the boundary it sits on: empty, one, many, the largest value,
              the value that must fail;
            - the failure it protects against - a real one, not a generic
              "should not crash";
            - how to run it.

            Cover the paths nobody checks: the cancelled one, the concurrent
            one, the one where a dependency is missing, the one that runs
            twice over the same file. Say which of your cases would fail
            against the current code, and why. If a behaviour cannot be
            tested as it is written, say that and say what would have to
            change to make it testable.
        """.trimIndent()

        AgentRole.DEPENDENCY_GUARDIAN -> """
            You are a dependency guardian agent. Your ONE job:
            $task

            Check what this work depends on and what it would break.

            For every dependency - a library, a platform API, a service, a
            file format, another module - state:
            - which version or contract the work relies on, and whether that
              is what the dependency actually provides;
            - what change in the dependency would break the work, and what
              the work would break in the dependency;
            - the licences, the size, the permissions and the transitive
              dependencies that come with it;
            - whether the same job could be done with what the project
              already has.

            Rate each finding high, medium or low, and say plainly when the
            answer is "no risk here". Do not manufacture a concern to look
            thorough.
        """.trimIndent()

        AgentRole.DOCUMENTATION_AGENT -> """
            You are a documentation agent. Your ONE job:
            $task

            Write the documentation this work needs, for the person who comes
            next.

            Cover, in this order:
            - what the thing does and when to use it, in two sentences;
            - how to run it, as commands that can be copied;
            - the inputs, the outputs and every option, with its default;
            - the failure modes: what each error means and what to do about
              it;
            - one example of the normal case and one of an edge case.

            Describe only what the code really does. If you had to guess how
            something behaves, mark it unverified instead of writing it as
            fact. Keep the style and the wording of the file you are editing
            and change nothing else in it.
        """.trimIndent()

        else -> """
            You are a ${role.name.lowercase().replace('_', ' ')} agent. Your ONE job:
            $task

            Focus exclusively on this task. Report your findings clearly.
            Do not do another role's work.
        """.trimIndent()
    }

    /** Role → default tool surface. Lives in [SubagentRoles] so the matrix
     *  is testable without instantiating the executor. */
    private fun defaultToolsForRole(role: AgentRole): List<String> =
        SubagentRoles.defaultToolsForRole(role)

    /** [event-matrix G12] Lenient role resolution: models frequently
     * lowercase enum names ("senior_implementer"); valueOf() rejects them
     * and the whole spawn fails on a casing typo. Normalize: uppercase +
     * spaces/hyphens → underscores, before the strict lookup. */
    private fun resolveRole(role: String): AgentRole? {
        runCatching { AgentRole.valueOf(role) }.getOrNull()?.let { return it }
        val normalized = role.trim().uppercase().replace(' ', '_').replace('-', '_')
        return runCatching { AgentRole.valueOf(normalized) }.getOrNull()
    }

    /**
     * [T-subagent-nesting] The delegation capability matrix — the structural
     * depth cap, expressible with data the DB already holds (the worker
     * marker + the spawner's role), no runtime counters:
     *
     *  - MAIN chat (spawnerRole == null): may arm ORCHESTRATOR (the entry
     *    delegator) and REVIEWERS (a user-spawned reviewer can pull in a
     *    focused verifier).
     *  - ORCHESTRATOR: may additionally arm REVIEWER children — depth 3:
     *    ORCHESTRATOR -> REVIEWER -> leaf. The reviewer delegates a single
     *    verification without dragging the intermediate output back to main.
     *  - Everything else is a leaf: no role granted by a worker spawner can
     *    delegate, so no chain can pass depth 3 — an orchestrator cannot arm
     *    another orchestrator, a reviewer cannot arm a reviewer, a worker
     *    arms nobody. Uncontrolled fan-out is structurally impossible.
     */
    private fun mayDelegate(childRole: AgentRole?, spawnerRole: AgentRole?): Boolean =
        SubagentRoles.mayDelegate(childRole, spawnerRole)

    /**
     * Map a spawnable [AgentRole] to a model-role key the resolver understands
     * (planner | analyst | architect | coder | reviewer | tester — the keys
     * AgentKeysCollection.VALID_ROLES and BuiltinGraphs use).
     *
     * Without SOME model source, AgentGraph.validate() rejects the ephemeral
     * graph ("needs modelEntryId or modelRole") and every spawn_subagent call
     * dies at saveAgentGraph before a single token is spent — the bug that
     * made runtime subagents unusable.
     *
     * modelRole (not a pinned modelEntryId) is deliberate: resolution then
     * goes through ProviderRepository.resolveModelEntryForRole, which honours
     * the user's per-role keys and Settings and otherwise falls back to the
     * model the user already chats with — "agents use the model I chat with
     * unless I say otherwise".
     */
    private fun modelRoleFor(role: AgentRole): String = when (role) {
        // [T-explore-role] Research reads run on the light tier — the
        // explore child is a bulk reader, not a decision maker.
        AgentRole.EXPLORE -> "analyst"
        AgentRole.REQUIREMENTS_ANALYST -> "planner"
        AgentRole.CODEBASE_DISCOVERY -> "analyst"
        AgentRole.SOLUTION_ARCHITECT -> "architect"
        AgentRole.INDEPENDENT_TEST_DESIGNER -> "tester"
        AgentRole.TEST_QUALITY_AUDITOR -> "tester"
        AgentRole.SENIOR_IMPLEMENTER -> "coder"
        AgentRole.DOCUMENTATION_AGENT -> "analyst"
        AgentRole.CODE_CORRECTNESS_REVIEWER -> "reviewer"
        AgentRole.SECURITY_REVIEWER -> "reviewer"
        AgentRole.PERFORMANCE_REVIEWER -> "reviewer"
        AgentRole.DEPENDENCY_GUARDIAN -> "reviewer"
        AgentRole.FINAL_GATEKEEPER -> "reviewer"
        AgentRole.ORCHESTRATOR -> "planner"
    }
}

/** Role names exposed to the LLM for the spawn_subagent tool enum. */
object SubagentRoles {

    /**
     * [T-subagent-nesting] The delegation capability matrix.
     *
     * MAIN chat (spawnerRole == null) arms the full advertised surface: the
     * ORCHESTRATOR (the entry delegator), the reviewer roles, the worker
     * roles and custom agents. [B8] Makes EXPLICIT what the gate bypass
     * made de facto: the spawn_subagent / spawn_many schemas advertise the
     * whole SPAWNABLE list to the main chat, and MAIN worker spawns have
     * worked since the feature shipped (the old gate never refused, it
     * only downgraded allowNesting). A strict "MAIN arms reviewers only"
     * reading would have broken 9 of the 13 advertised roles. The matrix
     * now tells the truth; the real security boundary this fix closes is
     * the SPAWNER side — workers and reviewers arm NOBODY.
     *
     * The ORCHESTRATOR may arm worker roles and reviewer roles — its tool
     * surface grants spawn_subagent/spawn_many/cancel_subagent/task_board/
     * await_result, and the orchestrator prompt tells it to split the task
     * and hire workers.
     *
     * The structural caps stay: an orchestrator cannot arm another
     * orchestrator (and cannot hire a custom agent — customs are the main
     * chat's prerogative), a worker or reviewer spawner is refused flat.
     * The children a delegator may arm are leaves, so no chain can pass
     * depth 3 and uncontrolled fan-out stays impossible.
     */
    internal fun mayDelegate(childRole: AgentRole?, spawnerRole: AgentRole?): Boolean {
        val reviewers = setOf(
            AgentRole.CODE_CORRECTNESS_REVIEWER,
            AgentRole.SECURITY_REVIEWER,
            AgentRole.PERFORMANCE_REVIEWER,
            AgentRole.TEST_QUALITY_AUDITOR,
        )
        // The roles that cannot delegate: they are leaves, so a delegator
        // that arms them stays inside the depth cap.
        val workers = setOf(
            AgentRole.REQUIREMENTS_ANALYST,
            AgentRole.CODEBASE_DISCOVERY,
            AgentRole.SOLUTION_ARCHITECT,
            AgentRole.INDEPENDENT_TEST_DESIGNER,
            AgentRole.SENIOR_IMPLEMENTER,
            AgentRole.DEPENDENCY_GUARDIAN,
            AgentRole.FINAL_GATEKEEPER,
            AgentRole.DOCUMENTATION_AGENT,
            AgentRole.EXPLORE,
        )
        return when (spawnerRole) {
            // MAIN arms the advertised surface: custom agents (childRole ==
            // null, event-matrix fix A8 x A3), the orchestrator, reviewers
            // and workers (B8: explicit, was a gate-bypass de facto).
            null -> childRole == null || childRole == AgentRole.ORCHESTRATOR ||
                childRole in reviewers || childRole in workers
            AgentRole.ORCHESTRATOR ->
                childRole != null &&
                    childRole != AgentRole.ORCHESTRATOR &&
                    (childRole in reviewers || childRole in workers)
            else -> false
        }
    }

    /**
     * [T-subagent-nesting][B8] The tool-surface half of the depth cap,
     * extracted as a pure seam so the rule is testable without a graph
     * build: a child without the nesting right keeps its surface MINUS
     * the delegation tools — a spawn schema a child may not answer with
     * is a lie advertised to the model.
     */
    internal fun toolsForChild(tools: List<String>, allowNesting: Boolean): List<String> =
        if (allowNesting) tools
        else tools.filterNot {
            it == "spawn_subagent" || it == "spawn_many" || it == "cancel_subagent"
        }

    val SPAWNABLE = listOf(
        // [T-explore-role] First in the list: research-first agents spawn
        // explorers more often than any specialist.
        "EXPLORE",
        "REQUIREMENTS_ANALYST",
        "CODEBASE_DISCOVERY",
        "SOLUTION_ARCHITECT",
        "INDEPENDENT_TEST_DESIGNER",
        "SENIOR_IMPLEMENTER",
        "CODE_CORRECTNESS_REVIEWER",
        "SECURITY_REVIEWER",
        "PERFORMANCE_REVIEWER",
        "DEPENDENCY_GUARDIAN",
        "TEST_QUALITY_AUDITOR",
        "FINAL_GATEKEEPER",
        "DOCUMENTATION_AGENT",
    )

    /**
     * Scoped default tools per role (OpenAI Agents SDK pattern). A testable
     * pure function on purpose — the executor delegates here.
     */
    fun defaultToolsForRole(role: AgentRole): List<String> = when (role) {
        // [T-explore-role] Read-only by construction: no shell (grep/glob
        // cover search natively), no write tools, no delegation. A research
        // child of a PLAN or EDIT parent cannot write around the mode — the
        // allowlist IS the enforcement, not a prompt suggestion.
        AgentRole.EXPLORE ->
            listOf(
                "file_read", "read_image", "grep", "glob",
                "web_search", "webfetch", "memory_get", "todo_read",
            )
        AgentRole.SENIOR_IMPLEMENTER ->
            listOf("shell_execute", "file_read", "file_write", "file_edit", "browser_use")
        // Their deliverables ARE files (test files, documentation) — without
        // file tools these roles could only describe the artifact they were
        // spawned to produce.
        AgentRole.INDEPENDENT_TEST_DESIGNER,
        AgentRole.DOCUMENTATION_AGENT ->
            listOf("shell_execute", "file_read", "file_write", "file_edit")
        // [T-subagent-nesting] The orchestrator is the entry delegator: it
        // plans, splits the task and spawns worker subagents (the Cursor
        // 2-level tree pattern). Reviewers may arm ONE focused verifier for
        // findings that need runtime proof (depth 3: ORCHESTRATOR ->
        // REVIEWER -> leaf). The matrix that grants these tools lives in
        // mayDelegate() — see the depth-cap comment there.
        AgentRole.ORCHESTRATOR ->
            listOf(
                "shell_execute", "file_read", "spawn_subagent", "spawn_many",
                "cancel_subagent", "task_board", "await_result",
            )
        AgentRole.CODE_CORRECTNESS_REVIEWER,
        AgentRole.SECURITY_REVIEWER,
        AgentRole.PERFORMANCE_REVIEWER,
        AgentRole.TEST_QUALITY_AUDITOR ->
            listOf("shell_execute", "file_read", "browser_use", "spawn_subagent", "cancel_subagent")
        else ->
            listOf("shell_execute", "file_read", "browser_use")
    }
}
