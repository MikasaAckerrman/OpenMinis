package com.openminis.app.engine

import com.openminis.app.data.ToolResultCompressor

/**
 * [T-wire-stats] What one round puts on the wire, by category.
 *
 * The between-turns diet (reasoning elider, tool-result compressor — see
 * ChatViewModel.effectiveAgentHistory) is computed ONCE at turn start by the
 * driver. Inside the turn nothing diets: every round appends its full tool
 * outputs and reasoning to the working history, and all of it rides each later
 * round. The measurements that motivated the between-turns diet ("1.28 MB
 * mid-turn — 15+ tool outputs re-uploaded verbatim every round",
 * ToolResultCompressor) predate the engine becoming the only turn runner, so
 * nobody knows what a round costs now. This is the instrument, not a fix: one
 * line per round, no behaviour change.
 *
 * [olderToolChars] weighs the trimmable class the legacy per-round rule used
 * to head-trim — tool results before the last fresh results of the current
 * turn, over the compressor's minimum. The thresholds are the compressor's
 * own, so a later fix cites one rule.
 */
data class TurnWireStats(
    val messages: Int,
    val systemChars: Int,
    val userChars: Int,
    val assistantChars: Int,
    val reasoningChars: Int,
    val toolCallChars: Int,
    val toolResultChars: Int,
    val olderToolChars: Int,
) {
    /**
     * [F1-context-wire] Everything this list would put on the wire, in chars.
     * One number for the token estimate so `[Context]`, `[Wire]` and
     * `[Pressure]` all read the SAME pass over the SAME (dieted) list.
     */
    val totalChars: Int
        get() = systemChars + userChars + assistantChars +
            reasoningChars + toolCallChars + toolResultChars

    /**
     * One grep-able line: `msgs=.. system=.. user=.. asst=.. reasoning=.. toolCall=.. toolResult=.. olderTool=..`.
     * [systemPromptChars] is the [P-14] system prompt length riding outside
     * the engine history; it is folded into `system=` (which is otherwise 0
     * for engine turns) without changing [totalChars], the history-only wire
     * estimate used by [TurnPressure].
     */
    fun describe(systemPromptChars: Int = 0): String =
        "msgs=$messages system=${systemChars + systemPromptChars} user=$userChars asst=$assistantChars " +
            "reasoning=$reasoningChars toolCall=$toolCallChars toolResult=$toolResultChars " +
            "olderTool=$olderToolChars"

    companion object {
        /** Fresh results of the current turn (ToolResultCompressor.DEFAULT_FRESH_TOOLS_IN_TURN). */
        const val FRESH_TOOL_RESULTS = ToolResultCompressor.DEFAULT_FRESH_TOOLS_IN_TURN

        /** Only fat results are trimmable (ToolResultCompressor.DEFAULT_MIN_CHARS_TO_COMPRESS). */
        const val MIN_TRIMMABLE_CHARS = ToolResultCompressor.DEFAULT_MIN_CHARS_TO_COMPRESS

        fun measure(history: List<EngineMessage>): TurnWireStats {
            var system = 0
            var user = 0
            var assistant = 0
            var reasoning = 0
            var toolCall = 0
            var toolResult = 0
            for (m in history) {
                when (m.role) {
                    EngineRole.SYSTEM -> system += m.text.length
                    EngineRole.USER -> user += m.text.length
                    EngineRole.ASSISTANT -> {
                        assistant += m.text.length
                        reasoning += m.reasoningContent?.length ?: 0
                    }
                    EngineRole.TOOL -> toolResult += m.text.length
                }
                for (call in m.toolCalls) toolCall += call.argsJson.length
            }
            return TurnWireStats(
                messages = history.size,
                systemChars = system,
                userChars = user,
                assistantChars = assistant,
                reasoningChars = reasoning,
                toolCallChars = toolCall,
                toolResultChars = toolResult,
                olderToolChars = olderToolChars(history),
            )
        }

        /**
         * Characters of tool results outside the fresh window of the current
         * turn. The walk is the compressor's, from the END: the budget belongs
         * to the newest results. The current turn opens at the last user
         * message that carries text; with no such message nothing is fresh.
         */
        fun olderToolChars(history: List<EngineMessage>): Int {
            var turnStart = history.size
            for (i in history.indices.reversed()) {
                val m = history[i]
                if (m.role == EngineRole.USER && m.text.isNotBlank()) {
                    turnStart = i
                    break
                }
            }
            var freshLeft = FRESH_TOOL_RESULTS
            var i = history.size - 1
            while (i >= turnStart) {
                if (history[i].role == EngineRole.TOOL) {
                    if (freshLeft <= 0) break
                    freshLeft--
                }
                i--
            }
            val freshBoundary = i + 1
            var older = 0
            for (j in 0 until freshBoundary) {
                val m = history[j]
                if (m.role == EngineRole.TOOL && m.text.length > MIN_TRIMMABLE_CHARS) older += m.text.length
            }
            return older
        }
    }
}
