package com.openminis.app.engine


/**
 * [T-m7-batch-planner] The conflict-aware parallel-batch DECISION, lifted
 * out of ChatViewModel's inline block (M7 slice 1).
 *
 * Rule (unchanged semantics, now declarative and unit-tested):
 *  - a batch goes parallel ONLY IF every call is in the batch-safe set
 *    (no shared mutable state, per-file scoping verified per tool) AND
 *    no two calls target the SAME path;
 *  - a read+write or write+write on one path depends on order — the
 *    model's sequencing intent must be preserved, so a duplicate path
 *    demotes the whole batch to sequential;
 *  - calls without a target path (memory_get) cannot conflict;
 *  - shell/browser/bg/subagent tools NEVER join: shared session state,
 *    ordered side effects — mixed batches stay sequential.
 *
 * The engine stays pure Kotlin: the path extraction for one tool call is
 * INJECTED by the platform (the real JSONObject parse lives in the
 * adapter); tests inject fakes.
 */
class ToolBatchPlanner(
    /** Target path of one call ("" when the tool takes no path). */
    private val pathOf: (toolName: String, argsJson: String) -> String = { _, _ -> "" },
) {

    data class PendingToolCall(
        val id: String,
        val name: String,
        val argsJson: String,
    )

    companion object {
        /**
         * [P-25] Batch-safe tools come from [ToolCapabilities.batchSafe] in
         * the central metadata catalogue — no second hardcoded name table.
         */
        val BATCH_SAFE_TOOLS: Set<String>
            get() = ToolCapabilitiesCatalog.allRegistered()
                .filter { it.batchSafe }
                .map { it.name }
                .toSet()
    }

    /** The conflict key of one call: its target path ("" = cannot conflict). */
    fun conflictKeyOf(call: PendingToolCall): String =
        if (ToolCapabilitiesCatalog.find(call.name)?.resourceKeys == ResourceKeyKind.MEMORY_STORE) {
            ""
        } else {
            pathOf(call.name, call.argsJson)
        }

    /**
     * May the batch run concurrently? Single calls never enter the
     * parallel path (nothing to gain); the sequential branch is the
     * universal fallback.
     */
    fun canParallelize(calls: List<PendingToolCall>): Boolean {
        if (calls.size <= 1) return false
        if (calls.any { it.name !in BATCH_SAFE_TOOLS }) return false
        val keys = calls.map { conflictKeyOf(it) }.filter { it.isNotEmpty() }
        return keys.size == keys.distinct().size
    }

    /**
     * [P2-prefix-batches] Mixed batches no longer fall all-or-nothing to
     * sequential: the maximal PREFIX of batch-safe, pairwise
     * non-conflicting calls still runs parallel; the first barrier tool
     * (shell/browser/spawn/...) and everything after it stay sequential
     * in model order. A prefix — not scattered groups — is what preserves
     * the model's sequencing intent: calls BEFORE the barrier may run
     * together (no ordering semantics exists between independent calls —
     * the same basis the full-parallel batches rest on), but nothing may
     * jump OVER the barrier tool.
     *
     * Returns the prefix LENGTH: 0 = fully sequential (single calls
     * included — nothing to gain). The caller runs calls.take(size)
     * parallel when size > 1 and the drop(size) remainder sequentially.
     */
    fun parallelPrefixSize(calls: List<PendingToolCall>): Int {
        if (calls.size <= 1) return 0
        var idx = 0
        val seenKeys = HashSet<String>()
        while (idx < calls.size && calls[idx].name in BATCH_SAFE_TOOLS) {
            val key = conflictKeyOf(calls[idx])
            if (key.isNotEmpty() && !seenKeys.add(key)) break
            idx++
        }
        return idx
    }
}
