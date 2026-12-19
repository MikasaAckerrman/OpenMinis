package com.openminis.app.data.model

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
enum class AgentRole {
    ORCHESTRATOR,
    REQUIREMENTS_ANALYST,
    CODEBASE_DISCOVERY,
    SOLUTION_ARCHITECT,
    INDEPENDENT_TEST_DESIGNER,
    SENIOR_IMPLEMENTER,
    CODE_CORRECTNESS_REVIEWER,
    SECURITY_REVIEWER,
    PERFORMANCE_REVIEWER,
    DEPENDENCY_GUARDIAN,
    TEST_QUALITY_AUDITOR,
    FINAL_GATEKEEPER,
    DOCUMENTATION_AGENT,
    // [T-explore-role] The ZCode Explore port: a strictly read-only
    // researcher. Serializable-by-name — appending is backward-compatible
    // with graphs persisted by older builds.
    EXPLORE,
}

@Serializable
enum class EdgeType {
    SEQUENTIAL,
    PARALLEL,
    RACE,
    BEST_OF_N,
    FALLBACK,
    CONDITIONAL,
}

@Serializable
data class AgentNode(
    val id: String = UUID.randomUUID().toString(),
    val role: AgentRole,
    val systemPrompt: String,
    val allowedTools: List<String> = emptyList(),
    /** [B16-stage2b] Server-scoped allowlist for MCP tools; null = unrestricted. */
    val mcpServers: List<String>? = null,
    val modelEntryId: String = "",
    val modelRole: String = "",  // Alternative to modelEntryId: "planner" | "analyst" | "architect" | "coder" | "reviewer" | "tester"
    val maxTurns: Int = 10,
    val thinkingLevel: ThinkingLevel? = null,
    val temperature: Float? = null,

    /**
     * [T-agent-graph-scope] The ONE artifact type this node is allowed to
     * produce. Surfaced verbatim in the system prompt and used by the scope
     * guard: if the handoff's deliverables do not look like this artifact,
     * the run is stopped instead of letting the node quietly do a neighbour's
     * job. Free-form on purpose — a closed enum would need a code change for
     * every new pipeline shape.
     *
     * Example: "architecture design document", "production code diff",
     * "test files", "review findings list".
     */
    val ownedArtifact: String = "",

    /**
     * Roles this node may address in `TO:`. Empty = anyone (the graph's edges
     * still decide the actual route; this only constrains what the node is
     * told it may request). Keeping it explicit is what stops a thinker from
     * inventing a handoff to an agent that does not exist in the graph.
     */
    val mayDelegateTo: List<AgentRole> = emptyList(),

    /**
     * [T-worker-write-roots] Extra write roots granted to this node's worker
     * session ON TOP of the default jail (own dirs + /tmp). The motivating
     * case is the CI-fixer: it must edit files and run mutating git inside
     * the repo it owns — the blanket jailed-worker git ban and the
     * file-tool jail would both refuse, correctly for parallel batches,
     * wrongly for a lone sequenced worker that owns the repo.
     *
     * Deliberately per-node and explicit: a node that declares a repo root
     * is a design statement that it runs alone with exclusive rights to it
     * (the graph's own sequencing enforces the aloneness). Paths must be
     * absolute and exist at run time — they are canonicalized and merged
     * into the session's write jail, so file tools AND roots-aware git both
     * honor them. Serialization: JSON blob, defaults on old rows.
     */
    val writeRoots: List<String> = emptyList(),

    /**
     * [T-agent-graph-parallel] How many independent instances of this node to
     * run at once. >1 spawns `id#1`, `id#2`, … each with its OWN session, so
     * their contexts never mix. Combined with [shardHint] this is how two
     * implementers split the work instead of duplicating it.
     *
     * Sessions being separate is also why per-role API keys matter: N replicas
     * of a coder node hit N independent provider instances, spreading spend.
     */
    val replicas: Int = 1,

    /**
     * Per-replica scope, injected as "YOUR SHARD" in the prompt. Index i gets
     * `shardHint[i]`. Without this two replicas receive identical prompts and
     * write the same file twice.
     *
     * Example for replicas=2:
     *   ["modules listed FIRST in the ownership map",
     *    "modules listed SECOND in the ownership map"]
     */
    val shardHint: List<String> = emptyList(),

    /**
     * [T-agent-graph-role-session] Nodes sharing a `sessionGroup` run in ONE
     * chat session, so their history accumulates.
     *
     * This is what makes a staged plan work: `implementer_step1`..`step5` all set
     * `sessionGroup = "impl"`, so step 3 remembers what steps 1-2 already wrote
     * instead of rediscovering it from a handoff summary. Roles NOT in the group
     * keep their own session, which preserves the isolation the pipeline depends
     * on — the reviewer must not watch the code being written.
     *
     * Empty (default) = this node gets its own session, as before.
     */
    val sessionGroup: String = "",

    /** [P-32 / ZC-RT-018] Optional requested permission mode ("PLAN"/"EDIT"/"AUTO");
     *  the child snapshot clamps it to the parent's mode (restrict-only). */
    val permissionMode: String = "",

    /** [P-32 / ZC-RT-018] True for custom-agent files (user plugins) — provenance
     *  recorded in the child snapshot; can only restrict, never elevate. */
    val plugin: Boolean = false,

    /** [P-32 / ZC-RT-021] Opt-in compact persistent-memory section (capped, measured). */
    val memory: Boolean = false,
) {
    val isValid: Boolean
        get() = role != AgentRole.ORCHESTRATOR || id == "orchestrator"

    /** Replica ids this node expands to. Single-replica nodes keep their id. */
    fun replicaIds(): List<String> =
        if (replicas <= 1) listOf(id) else (1..replicas).map { "$id#$it" }

    /** Shard text for replica [index] (0-based), or "" when unsharded. */
    fun shardFor(index: Int): String = shardHint.getOrElse(index) { "" }
}

@Serializable
data class AgentEdge(
    val from: String,
    val to: String,
    val type: EdgeType = EdgeType.SEQUENTIAL,
    val condition: String? = null,
    val config: EdgeConfig = EdgeConfig(),
)

@Serializable
data class EdgeConfig(
    val raceTimeoutMs: Long = 30_000,
    val bestOfNCount: Int = 3,
    val fallbackMaxRetries: Int = 1,
)

@Serializable
data class AgentGraph(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val version: Int = 1,
    val nodes: List<AgentNode> = emptyList(),
    val edges: List<AgentEdge> = emptyList(),
    val entryNodeId: String,
    val exitNodeIds: List<String> = emptyList(),
    val config: GraphConfig = GraphConfig(),
) {
    fun validate(): List<String> {
        val errors = mutableListOf<String>()
        val nodeIds = nodes.map { it.id }.toSet()
        
        if (entryNodeId !in nodeIds) {
            errors.add("entryNodeId '$entryNodeId' not found in nodes")
        }
        for (exitId in exitNodeIds) {
            if (exitId !in nodeIds) {
                errors.add("exitNodeId '$exitId' not found in nodes")
            }
        }
        for (edge in edges) {
            if (edge.from !in nodeIds) errors.add("Edge from '${edge.from}' not found in nodes")
            if (edge.to !in nodeIds) errors.add("Edge to '${edge.to}' not found in nodes")
        }
        // Check for cycles (simple DFS)
        val visited = mutableSetOf<String>()
        val recStack = mutableSetOf<String>()
        fun dfs(nodeId: String): Boolean {
            if (nodeId in recStack) return true
            if (nodeId in visited) return false
            visited.add(nodeId)
            recStack.add(nodeId)
            for (edge in edges.filter { it.from == nodeId }) {
                if (dfs(edge.to)) return true
            }
            recStack.remove(nodeId)
            return false
        }
        if (dfs(entryNodeId)) {
            errors.add("Graph contains cycles (not allowed for SEQUENTIAL/PARALLEL edges)")
        }

        // Duplicate ids would make status/session maps collide silently.
        nodes.groupBy { it.id }.filterValues { it.size > 1 }.keys.forEach {
            errors.add("Duplicate node id '$it'")
        }

        // A '#' in a config id collides with the replica suffix scheme
        // (`implementer#1`), which would make runtime ids ambiguous.
        nodes.filter { it.id.contains('#') }.forEach {
            errors.add("Node id '${it.id}' must not contain '#' — reserved for replica suffixes")
        }

        if (config.defaultMaxOutputTokens <= 0) {
            errors.add(
                "Graph config: defaultMaxOutputTokens must be > 0, got " +
                    config.defaultMaxOutputTokens
            )
        }

        for (node in nodes) {
            if (node.replicas < 1) {
                errors.add("Node '${node.id}': replicas must be >= 1, got ${node.replicas}")
            }
            // Replicas without shards get identical prompts and duplicate work.
            if (node.replicas > 1 && node.shardHint.size < node.replicas) {
                errors.add(
                    "Node '${node.id}': replicas=${node.replicas} needs ${node.replicas} " +
                        "shardHint entries (has ${node.shardHint.size}) — otherwise every " +
                        "replica receives the same prompt and duplicates the work"
                )
            }
            // A node must declare either an explicit entry or a role to resolve.
            if (node.modelEntryId.isBlank() && node.modelRole.isBlank()) {
                errors.add("Node '${node.id}': needs modelEntryId or modelRole")
            }
            // replicas + sessionGroup is a contradiction: replicas exist to run
            // in ISOLATED sessions on disjoint shards, a sessionGroup exists to
            // SHARE one session. Together, N replicas would interleave turns in
            // one history and each would see the others' partial work — exactly
            // the confusion sharding is meant to prevent.
            if (node.replicas > 1 && node.sessionGroup.isNotBlank()) {
                errors.add(
                    "Node '${node.id}': replicas=${node.replicas} cannot be combined with " +
                        "sessionGroup='${node.sessionGroup}' — replicas need isolated sessions. " +
                        "For a staged plan use several nodes sharing a sessionGroup instead."
                )
            }
            // mayDelegateTo pointing at a role no node implements is a dead end.
            val presentRoles = nodes.map { it.role }.toSet()
            node.mayDelegateTo.filterNot { it in presentRoles }.forEach { missing ->
                errors.add(
                    "Node '${node.id}': mayDelegateTo lists $missing, but no node in " +
                        "this graph has that role"
                )
            }
        }

        return errors
    }
}

@Serializable
data class GraphConfig(
    val maxParallelNodes: Int = 4,
    val defaultTimeoutMs: Long = 120_000,
    /**
     * Hard per-request output ceiling for worker sessions in this graph.
     * Kept below large catalog caps (64K/128K) so an unconfigured implicit
     * fallback cannot trigger a gateway's large quota pre-authorisation.
     */
    val defaultMaxOutputTokens: Int = 16_384,
    val retryPolicy: RetryPolicy = RetryPolicy(),
    val artifactDir: String = "/var/minis/workspace",
    val enableTracing: Boolean = true,

    /**
     * [T-agent-graph-memory] Token budget for the DIGESTED upstream context a
     * node receives (its direct predecessors' handoffs are always included in
     * full on top of this).
     *
     * Without a budget, context grows quadratically with pipeline length — the
     * last node would receive every earlier handoff verbatim. 4000 is roughly
     * 16 KB of digest, which comfortably holds one line per node for graphs far
     * larger than this one, while capping the worst case.
     */
    val contextBudgetTokens: Int = 4000,
)

@Serializable
data class RetryPolicy(
    val maxRetries: Int = 2,
    val backoffMs: Long = 2000,
    val retryOn: List<String> = listOf("Timeout", "Error"),
)

@Serializable
data class Handoff(
    val from: AgentRole,
    // [T-handoff-multi-to] Fan-out graphs (Parallel Research: research-entry
    // routes to researcher-a AND researcher-b) make the model address MULTIPLE
    // targets — node ids the AgentRole enum cannot express, or a comma/and
    // list of roles. Nothing consumes `to` (routing is edge-driven in
    // AgentGraphRunner), so it is informational and OPTIONAL: parseHandoff
    // keeps the first resolvable role when it can, null otherwise, and a
    // handoff without a resolvable TO is still VALID.
    val to: AgentRole?,
    val taskId: String,
    val status: HandoffStatus,
    val deliverables: List<String> = emptyList(),
    val successCriteria: List<String> = emptyList(),
    val risks: List<String> = emptyList(),
    val nextAction: String = "",
)

@Serializable
enum class HandoffStatus {
    COMPLETE,
    BLOCKED,
    NEEDS_CLARIFICATION,
}

@Serializable
data class GraphRunResult(
    val taskId: String,
    val status: RunStatus,
    val artifacts: Map<String, String> = emptyMap(),
    val trace: List<TraceEvent> = emptyList(),
    val error: String? = null,
    /**
     * The exit node's handoff, rendered as text — the run's answer.
     *
     * Callers that surface a run to a human (the chat turn) need exactly one
     * block of prose, and picking it out of [artifacts] by filename is guesswork
     * once nodes run in parallel: map order is insertion order, and the last
     * handoff written is not necessarily the exit node's. The runner knows which
     * node is the exit, so it resolves this here. Null when no exit node
     * produced a handoff (failed, blocked, or deadlocked run).
     */
    val finalHandoff: String? = null,
    /**
     * [T-spawn-subagent-ephemeral] The exit node's LAST raw model response,
     * captured before handoff validation. When [finalHandoff] is null (the
     * worker answered but botched the HANDOFF block), this carries the actual
     * work product so a caller can fall back to it instead of discarding a
     * paid-for answer as "no output".
     */
    val lastExitResponse: String? = null,
)

@Serializable
enum class RunStatus {
    SUCCESS,
    FAILED,
    PARTIAL,
    ESCALATED,
}

@Serializable
data class TraceEvent(
    val timestamp: Long,
    val nodeId: String,
    val role: AgentRole,
    val action: String,
    val details: String,
)

// Extend ProviderConfig with agent graphs
// (Add this field to ProviderConfig in ProviderConfig.kt)
// val agentGraphs: MutableList<AgentGraph> = mutableListOf()