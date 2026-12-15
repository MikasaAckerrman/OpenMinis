package com.openminis.app.engine

import com.openminis.app.data.LiveDietMode
import org.json.JSONObject

/**
 * [P1-context-live-diet] In-turn microcompact: a VIEW of the working history,
 * never a mutation of it.
 *
 * ## The gap this closes
 *
 * The turn-start diet (ReasoningElider + ToolResultCompressor inside
 * `ChatViewModel.effectiveAgentHistory`) runs ONCE per turn; after that the
 * engine loop appends every round's full tool outputs to its working history
 * and re-sends the whole growing list each round
 * ([EngineAgentLoop.runTurn] appends the assistant round + one TOOL message
 * per result; the next round re-sends the whole working history).
 * Device traces of the pre-engine loop hit 1.26–1.28 MB mid-turn for exactly
 * this reason, and the engine migration carried the gap over instead of the
 * rule. This view restores the rule inside the turn.
 *
 * ## What it does
 *
 * A "group" is one assistant message with tool calls plus the TOOL messages
 * that answer it (one model round's batch). The last
 * [DEFAULT_KEEP_RECENT_GROUPS] groups ride verbatim — the model's live
 * working set. Older TOOL bodies longer than
 * [DEFAULT_MIN_CHARS_TO_CLEAR] are replaced by a short stub that names the
 * tool's path when the paired call carries one, so the model can re-read the
 * source if an old result suddenly matters.
 *
 * ## Invariants (the reason this is a view)
 *
 *  - NOTHING is removed or reordered: every tool_call id still has its
 *    tool_result message, same position, same id — the protocol pairing a
 *    provider validates on the wire survives untouched;
 *  - assistant messages (text, tool calls, reasoning) are untouched — the
 *    reasoning economy is a separate gate (P1b);
 *  - failed tool results are never cleared ([EngineMessage.toolFailed]): an
 *    error body is exactly the context a later round needs to avoid
 *    repeating a failed approach;
 *  - the input list and its members are not mutated — callers may keep the
 *    original for persistence/UI.
 *
 * ## Gate and modes
 *
 * `files/context_live_diet` = `off` | `shadow` | `on`
 * ([com.openminis.app.data.ContextLiveDietFlag]). `shadow` computes and logs
 * the view ([report]) but the legacy list goes on the wire; `on` sends the
 * view. Everything defaults to off, so arm-time behaviour is unchanged.
 */
object ContextLiveDiet {

    /** Tool-result groups at the tail that always ride verbatim. */
    const val DEFAULT_KEEP_RECENT_GROUPS = 5

    /** Older bodies at or below this size are not worth a stub (churn). */
    const val DEFAULT_MIN_CHARS_TO_CLEAR = 1_500

    /** First words of every stub this module writes. */
    const val MARKER_PREFIX = "[old tool result content cleared"

    /** Armed by [com.openminis.app.data.ContextLiveDietFlag] at process start. */
    @Volatile
    var mode: LiveDietMode = LiveDietMode.OFF

    /** Log seam: null -> AppLogger; tests install a recorder or a no-op. */
    @Volatile
    var sink: ((String) -> Unit)? = null

    data class View(
        /** Messages for the wire. Same size/order as the input; TOOL copies carry stubs. */
        val messages: List<EngineMessage>,
        val groupsTotal: Int,
        val groupsKept: Int,
        /** Old, fat results replaced by a stub in this view. */
        val cleared: Int,
        /** Old results left verbatim: small, failed, or already a stub. */
        val keptOld: Int,
        val resultCharsBefore: Int,
        val resultCharsAfter: Int,
    ) {
        val charsSaved: Int get() = resultCharsBefore - resultCharsAfter
    }

    /**
     * Build the outbound view. Pure: no clock, no I/O, no mutation.
     *
     * @param keepRecentGroups newest result groups that stay verbatim.
     * @param minCharsToClear only results strictly longer than this are stubbed.
     */
    fun view(
        messages: List<EngineMessage>,
        keepRecentGroups: Int = DEFAULT_KEEP_RECENT_GROUPS,
        minCharsToClear: Int = DEFAULT_MIN_CHARS_TO_CLEAR,
    ): View {
        // Group starts: assistant rounds that carry tool calls.
        val groupStarts = ArrayList<Int>()
        for (i in messages.indices) {
            val m = messages[i]
            if (m.role == EngineRole.ASSISTANT && m.toolCalls.isNotEmpty()) groupStarts.add(i)
        }
        val groupsTotal = groupStarts.size
        val groupsKept = minOf(groupsTotal, keepRecentGroups)
        // Everything before the OLDEST kept group is old. With no more groups
        // than the window there is nothing old to clear.
        val boundary = if (groupsTotal <= keepRecentGroups) {
            0
        } else {
            groupStarts[groupsTotal - keepRecentGroups]
        }

        // Pair each result id with the tool call that produced it, so a stub
        // can name the path the model should re-read.
        val argsById = HashMap<String, String>(groupsTotal * 2)
        for (m in messages) {
            for (call in m.toolCalls) argsById[call.id] = call.argsJson
        }

        var cleared = 0
        var keptOld = 0
        var before = 0
        var after = 0
        val out = ArrayList<EngineMessage>(messages.size)
        for ((idx, m) in messages.withIndex()) {
            if (m.role != EngineRole.TOOL) {
                out.add(m)
                continue
            }
            val n = m.text.length
            before += n
            val clearable = idx < boundary &&
                !m.toolFailed &&
                n > minCharsToClear &&
                !m.text.startsWith(MARKER_PREFIX)
            if (clearable) {
                val stub = stubFor(m, argsById[m.toolCallId])
                cleared++
                after += stub.length
                out.add(m.copy(text = stub))
            } else {
                // [review-minor] "keptOld" means an OLD result left verbatim
                // (small/failed/already a stub). The fresh tail is not old —
                // counting it made the log read keptOld=10 at steady state.
                if (idx < boundary) keptOld++
                after += n
                out.add(m)
            }
        }
        return View(
            messages = out,
            groupsTotal = groupsTotal,
            groupsKept = groupsKept,
            cleared = cleared,
            keptOld = keptOld,
            resultCharsBefore = before,
            resultCharsAfter = after,
        )
    }

    /** One log line per request when the gate is armed; silent when off. */
    fun report(view: View, appliedMode: LiveDietMode) {
        if (appliedMode == LiveDietMode.OFF) return
        val wire = if (appliedMode == LiveDietMode.ON) "dieted" else "legacy"
        val line = "[LiveDiet] mode=${appliedMode.name.lowercase()} wire=$wire " +
            "groups=${view.groupsKept}/${view.groupsTotal} cleared=${view.cleared} " +
            "keptOld=${view.keptOld} " +
            "toolResult=${view.resultCharsBefore}->${view.resultCharsAfter} " +
            "saved=${view.charsSaved}"
        val recorder = sink
        if (recorder != null) {
            recorder(line)
        } else {
            com.openminis.app.logging.AppLogger.info("ContextLiveDiet", line)
        }
    }

    private fun stubFor(result: EngineMessage, argsJson: String?): String {
        val path = pathFrom(argsJson)
        return if (path != null) {
            "$MARKER_PREFIX — ${result.text.length} chars; re-read $path]"
        } else {
            // [review-minor] Never invite a blind re-run: for shell/edit/gen
            // tools that can be destructive. The arguments live in the paired
            // assistant tool call, so the model knows what ran.
            "$MARKER_PREFIX — ${result.text.length} chars; re-run only if idempotent]"
        }
    }

    /**
     * Best-effort path of the paired call; no path means "re-run", never a guess.
     * [P5-context-native] Also used by `ContextCodec.liveDietInput` to resolve
     * the candidate Kotlin-side before the native protocol: org.json's lenient
     * parser (single quotes, unquoted keys, trailing commas) then never has to
     * be mirrored in Rust.
     */
    internal fun pathFrom(argsJson: String?): String? {
        if (argsJson.isNullOrBlank()) return null
        val obj = runCatching { JSONObject(argsJson) }.getOrNull() ?: return null
        val raw = obj.optString("path").ifBlank { obj.optString("file_path") }
            .ifBlank { obj.optString("filePath") }
        val path = raw.trim()
        if (path.isEmpty() || path.length > 300 || path.any { it == '\n' || it == '\r' }) return null
        return path
    }
}
