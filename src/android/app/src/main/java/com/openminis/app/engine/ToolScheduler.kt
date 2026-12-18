package com.openminis.app.engine

/**
 * [T-tool-scheduler] Wave-based, resource-keyed tool execution planner.
 *
 * Design (user spec 08.10): parallelism is a property of the ORCHESTRATOR,
 * not the model — the model proposes tool_calls, the engine decides what
 * runs concurrently. Rules:
 *
 *   read + read                -> parallel (same resource is fine)
 *   read + write on a resource -> serialize (model order preserved)
 *   write + write on a resource -> strict sequential (model order)
 *   write + write, disjoint resources -> parallel
 *   GLOBAL / UNKNOWN (hermetic) -> its own wave, always
 *   META (user/turn state) -> one per wave
 *
 * A call without declared resource keys or with an unknown class is
 * isolated (hermetic) — the conservative choice; a tool that declares
 * capability metadata joins the appropriate class instead of falling
 * through a hardcoded name table. [P-25] metadata in
 * [ToolCapabilitiesCatalog] is the single source for every class.
 *
 * Waves preserve the model's ordering intent for CONFLICTING pairs only;
 * independent calls may join an earlier wave (no ordering semantics
 * exists between independent calls — parallel is safe regardless of
 * position). Execution runs each wave under a maxConcurrent semaphore.
 */
class ToolScheduler(
    /**
     * Resource keys of one call (e.g. {"fs:/data/x.txt"}, {"memory:journal"}).
     * null = the tool did not declare keys -> GLOBAL lock (conservative).
     */
    private val resourceKeysOf: (toolName: String, argsJson: String) -> Set<String>? = { _, _ -> null },
    /** Hard cap on concurrently running tools inside one wave. */
    private val maxConcurrent: Int = 4,
    /**
     * [P1-io-concurrency] Separate cap for disk/network tools
     * ([ToolConcurrencyClass.IO_TOOLS]): EngineAgentLoop acquires from
     * this gate for I/O tools and from [maxConcurrent] for the rest — a
     * 10-way file_write batch to 10 distinct paths must not wait behind
     * the subagent ceiling.
     */
    private val ioMaxConcurrent: Int = 4,
    /**
     * [P-25] Capability metadata lookup for [SchedCall.name]. Built-ins
     * come from [ToolCapabilitiesCatalog]; a caller may inject a lookup to
     * test or override tool metadata without touching this class.
     */
    private val capabilitiesOf: (String) -> ToolCapabilities? =
        { ToolCapabilitiesCatalog.find(it) },
) {

    enum class Effect { READ, WRITE, META, GLOBAL, UNKNOWN }

    data class SchedCall(
        val id: String,
        val name: String,
        val argsJson: String,
    )

    data class Wave(val calls: List<SchedCall>)

    companion object {
        /**
         * [P-25] Effect class from capability metadata, never from a
         * hardcoded tool-name table. A name without metadata reports
         * [Effect.UNKNOWN] (isolated conservatively by the planner) — a new
         * tool must supply metadata to participate in scheduling; it does
         * not fall through to a silent GLOBAL default.
         */
        fun effectOf(toolName: String): Effect =
            ToolCapabilitiesCatalog.find(toolName)?.effect ?: Effect.UNKNOWN

        /**
         * [P-25] Tools whose capability metadata declares resource keys or
         * per-call unique keys; derived from the same catalogue the
         * extractor reads. The dynamic `tg_*` surface is resolved by the
         * catalogue resolver rather than a static entry.
         */
        val KEY_DECLARING_TOOLS: Set<String>
            get() = ToolCapabilitiesCatalog.allRegistered()
                .filter {
                    it.resourceKeys != ResourceKeyKind.NONE ||
                        it.uniqueKeyPerCall ||
                        it.customResourceKeys != null
                }
                .map { it.name }
                .toSet()

        /**
         * [PARALLEL_TOOL_ENGINE_SPEC §3.1] The ONE cross-key conflict
         * rule: a filesystem tree key overlaps a file key when the file
         * lives inside the tree. Everything outside the fs/fs_tree pair
         * (net, mcp, mem, agent-spawn) collides only on exact equality.
         * Reads never conflict through this predicate among themselves —
         * it is applied against the held WRITE side for readers and
         * against BOTH held sides for writers.
         */
        fun keysOverlap(a: String, b: String): Boolean {
            if (a == b) return true
            val aTree = a.startsWith("fs_tree:")
            val bTree = b.startsWith("fs_tree:")
            if (!aTree && !bTree) return false
            val (dir, file) = when {
                aTree && !bTree -> {
                    if (!b.startsWith("fs:")) return false
                    a.removePrefix("fs_tree:") to b.removePrefix("fs:")
                }
                bTree && !aTree -> {
                    if (!a.startsWith("fs:")) return false
                    b.removePrefix("fs_tree:") to a.removePrefix("fs:")
                }
                else -> return false // two trees, different roots: reads coexist
            }
            val dirNorm = dir.trimEnd('/')
            if (dirNorm.isEmpty() || dirNorm == ".") {
                return if (dirNorm == ".") !file.startsWith("/")
                else file.startsWith("/") || dir.isEmpty()
            }
            return file.startsWith(dirNorm) &&
                (file.length == dirNorm.length || file[dirNorm.length] == '/')
        }
    }

    /**
     * Plan the batch into execution waves. Single-call batches collapse to
     * one wave (nothing to gain). Conflict order is the model order: a
     * conflicting pair keeps its relative list order across waves.
     */
    fun plan(calls: List<SchedCall>): List<Wave> {
        if (calls.isEmpty()) return emptyList()
        val waves = mutableListOf<MutableList<SchedCall>>()
        // Per open wave: keys currently held by reads, keys held by writes,
        // whether a META sits in it, and whether it is SEALED (a GLOBAL
        // call's wave accepts no further members: an undeclared write may
        // touch any resource, so nothing may ride alongside it).
        val waveReadKeys = mutableListOf<MutableSet<String>>()
        val waveWriteKeys = mutableListOf<MutableSet<String>>()
        val waveHasMeta = mutableListOf<Boolean>()
        val waveSealed = mutableListOf<Boolean>()

        fun openWave(): Int {
            waves.add(mutableListOf())
            waveReadKeys.add(mutableSetOf())
            waveWriteKeys.add(mutableSetOf())
            waveHasMeta.add(false)
            waveSealed.add(false)
            return waves.size - 1
        }

        for ((index, call) in calls.withIndex()) {
            val capability = capabilitiesOf(call.name)
            val effect: Effect = capability?.effect ?: effectOf(call.name)
            // [P-25] Spawns are metadata-driven now: uniqueKeyPerCall gives
            // each call its own key so several spawns share a wave; any
            // other tool's keys come from the injected extractor.
            val keys: Set<String>? = if (capability?.uniqueKeyPerCall == true) {
                setOf("agent-spawn:$index")
            } else {
                resourceKeysOf(call.name, call.argsJson)
            }
            if (keys == null || effect == Effect.GLOBAL || effect == Effect.UNKNOWN) {
                // Undeclared/GLOBAL/UNKNOWN: a fresh, SEALED wave alone.
                val w = openWave()
                waves[w].add(call)
                waveSealed[w] = true
                continue
            }
            var placed = false
            for (w in waves.indices) {
                if (waveSealed[w]) continue
                if (waveHasMeta[w] && effect == Effect.META) continue
                val wRead = waveReadKeys[w]
                val wWrite = waveWriteKeys[w]
                // [PARALLEL_TOOL_ENGINE_SPEC §3.2] Hierarchical conflict:
                // a tree READ blocks only a WRITE under that tree, a file
                // WRITE blocks every tree READ of its ancestors — exact
                // equality stays the rule outside the fs/fs_tree pair.
                val conflict = when (effect) {
                    Effect.READ -> keys.any { k -> wWrite.any { keysOverlap(k, it) } }
                    Effect.WRITE -> keys.any { k ->
                        wWrite.any { keysOverlap(k, it) } || wRead.any { keysOverlap(k, it) }
                    }
                    Effect.META -> waveHasMeta[w]
                    Effect.GLOBAL, Effect.UNKNOWN -> true // unreachable: handled above
                }
                if (conflict) continue
                waves[w].add(call)
                when (effect) {
                    Effect.READ -> wRead.addAll(keys)
                    Effect.WRITE -> wWrite.addAll(keys)
                    Effect.META -> waveHasMeta[w] = true
                    Effect.GLOBAL, Effect.UNKNOWN -> Unit
                }
                placed = true
                break
            }
            if (!placed) {
                val w = openWave()
                waves[w].add(call)
                when (effect) {
                    Effect.READ -> waveReadKeys[w].addAll(keys)
                    Effect.WRITE -> waveWriteKeys[w].addAll(keys)
                    Effect.META -> waveHasMeta[w] = true
                    Effect.GLOBAL, Effect.UNKNOWN -> waveSealed[w] = true
                }
            }
        }
        return waves.filter { it.isNotEmpty() }.map { Wave(it) }
    }

    /** Concurrency cap for wave execution (>= 1). */
    fun cap(): Int = maxConcurrent.coerceAtLeast(1)

    /** [P1-io-concurrency] Concurrency cap for I/O-class tools (>= 1). */
    fun ioCap(): Int = ioMaxConcurrent.coerceAtLeast(1)

    /**
     * [T-tool-scheduler-reactive] Dependency DAG for BARRIER-FREE execution
     * (the turbo path): a call starts the moment its conflicting
     * predecessors finish instead of waiting for a whole wave — the wave
     * plan is correct, but a wave BARRIER idles fast calls behind the
     * slowest member of the previous wave.
     *
     * Semantics are exactly plan()'s, expressed as per-call dependencies
     * ([PARALLEL_TOOL_ENGINE_SPEC §4.2]):
     *   - a WRITE waits for EVERY earlier overlapping use (read or write —
     *     the WAR/WAW rules; parallel readers all finish-before the write,
     *     not just the last one by model order);
     *   - a READ waits only for earlier overlapping WRITES (RAW; reads run
     *     in parallel among themselves, including overlapping tree reads);
     *   - overlap = exact equality outside the fs/fs_tree pair,
     *     [keysOverlap]'s prefix rule inside it;
     *   - GLOBAL / UNKNOWN (or undeclared) is hermetic in BOTH directions:
     *     it depends on all earlier calls and every later call depends on it;
     *   - metadata `uniqueKeyPerCall` (spawn_*) declares a unique key, so
     *     those calls stay parallel.
     *
     * Dependencies point BACKWARD only (model order), which lets the
     * executor launch every coroutine up front in list order and let each
     * one await just its own dependencies — no wave barrier, no idle time,
     * maxConcurrent enforced by a semaphore acquired AFTER the waits (a
     * waiting call holds no slot). The per-key scan is O(N) per call —
     * N <= ~20 calls per turn makes the whole DAG build microseconds.
     */
    data class ReactiveNode(val call: SchedCall, val dependsOn: Set<String>)

    /** One recorded key use: which call touched which key, and whether
     *  the touch was a write. The WAR rule needs ALL earlier readers of
     *  a resource, so a flat append-only log beats per-key "last" maps. */
    private data class KeyUse(val key: String, val id: String, val wrote: Boolean)

    /**
     * [PARALLEL_TOOL_ENGINE_SPEC Опора 1] The DAG builder as an ONLINE
     * object: one call in, its node out. planReactive() folds a finished
     * list through this; the streaming dispatch in EngineAgentLoop adds
     * calls the moment the provider's ToolCall event lands (the args
     * JSON closed) and launches each node while the model is still
     * generating. ONE dependency algorithm for both paths — a semantic
     * divergence between batch and streaming planning would be a race
     * in waiting.
     */
    inner class ReactiveDagBuilder internal constructor() {
        private val uses = mutableListOf<KeyUse>()
        private var globalBarrier: String? = null
        private var lastMeta: String? = null
        private val nodes = mutableListOf<ReactiveNode>()

        val size: Int get() = nodes.size

        fun add(call: SchedCall): ReactiveNode {
            val capability = capabilitiesOf(call.name)
            val effect = capability?.effect ?: effectOf(call.name)
            val keys: Set<String>? = if (capability?.uniqueKeyPerCall == true) {
                setOf("agent-spawn:${nodes.size}")
            } else {
                resourceKeysOf(call.name, call.argsJson)
            }

            val deps = mutableSetOf<String>()
            if (keys == null || effect == Effect.GLOBAL || effect == Effect.UNKNOWN) {
                // GLOBAL/UNKNOWN/undeclared: hermetic — waits for EVERYTHING
                // earlier, and every later call waits for it (runs alone).
                for (earlier in nodes) deps.add(earlier.call.id)
                globalBarrier = call.id
            } else {
                globalBarrier?.let { deps.add(it) }
                if (effect == Effect.META) {
                    lastMeta?.let { deps.add(it) }
                    lastMeta = call.id
                } else {
                    for (k in keys) {
                        when {
                            effect == Effect.WRITE ->
                                uses.filter { keysOverlap(k, it.key) }.forEach { deps.add(it.id) }
                            else ->
                                uses.filter { it.wrote && keysOverlap(k, it.key) }
                                    .forEach { deps.add(it.id) }
                        }
                    }
                    for (k in keys) uses.add(KeyUse(k, call.id, effect == Effect.WRITE))
                }
            }
            val node = ReactiveNode(call, deps)
            nodes.add(node)
            return node
        }

        fun build(): List<ReactiveNode> = nodes.toList()
    }

    fun planReactive(calls: List<SchedCall>): List<ReactiveNode> {
        val builder = ReactiveDagBuilder()
        calls.forEach { builder.add(it) }
        return builder.build()
    }
}
