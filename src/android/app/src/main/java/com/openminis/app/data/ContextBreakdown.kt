package com.openminis.app.data

/** [P-14] Request context categories shared by the engine, UI and P-22. */
enum class ContextCategory {
    SYSTEM,
    TOOLS,
    HISTORY,
    MEMORY,
    SKILLS,
    MCP,
    RUNTIME,
    ATTACHMENTS,
}

/**
 * [P-14] One category's measured share of the request estimate.
 *
 * [chars] is the exact measured text/byte count (0 for binary attachments).
 * [tokens] is the allocated part of the request's aggregate
 * [TokenEstimator] estimate; the token values of all categories sum exactly
 * to [ContextBreakdown.totalTokens].
 */
data class ContextBreakdown(
    val parts: Map<ContextCategory, ContextPart>,
) {
    /** One category slice: exact chars plus allocated tokens. */
    data class ContextPart(val chars: Int, val tokens: Int)

    /** Missing entries (only constructible from malformed test maps) read as zero. */
    fun part(category: ContextCategory): ContextPart = parts[category] ?: ZERO_PART

    operator fun get(category: ContextCategory): ContextPart = part(category)

    val system: ContextPart get() = part(ContextCategory.SYSTEM)
    val tools: ContextPart get() = part(ContextCategory.TOOLS)
    val history: ContextPart get() = part(ContextCategory.HISTORY)
    val memory: ContextPart get() = part(ContextCategory.MEMORY)
    val skills: ContextPart get() = part(ContextCategory.SKILLS)
    val mcp: ContextPart get() = part(ContextCategory.MCP)
    val runtime: ContextPart get() = part(ContextCategory.RUNTIME)
    val attachments: ContextPart get() = part(ContextCategory.ATTACHMENTS)

    /** System prompt text length: system + memory + skills + MCP + runtime. */
    val promptChars: Int
        get() = system.chars + memory.chars + skills.chars + mcp.chars + runtime.chars

    /** The system prompt's share of the request estimate (tokens). */
    val promptTokens: Int
        get() = system.tokens + memory.tokens + skills.tokens + mcp.tokens + runtime.tokens

    /** Exact text/byte chars across all categories (attachments have no chars). */
    val totalChars: Int get() = parts.values.sumOf { it.chars }

    /** Total request estimate; equals history + prompt + tools + attachments. */
    val totalTokens: Int get() = parts.values.sumOf { it.tokens }

    /** Everything outside the history: system/tools/memory/skills/MCP/runtime/attachments. */
    val overheadTokens: Int get() = totalTokens - history.tokens

    /** Stable one-line log form: `system:1,tools:2,...,total:9`. */
    fun describe(): String {
        val slices = ContextCategory.values().joinToString(",") { category ->
            "${category.name.lowercase()}:${part(category).tokens}"
        }
        return "$slices,total:$totalTokens"
    }

    companion object {
        private val ZERO_PART = ContextPart(0, 0)

        /** Zero breakdown for headless callers and guards. */
        val EMPTY: ContextBreakdown = ContextBreakdown(
            ContextCategory.values().associateWith { ZERO_PART },
        )

        /**
         * Build the request breakdown from its four measurable inputs:
         *  - [systemPrompt]: the complete system prompt string (classified by
         *    [ContextPromptClassifier]); may be null/empty;
         *  - [toolsChars]: serialized tool-schema bytes put on the wire;
         *  - [historyChars]: history chars measured by `TurnWireStats`;
         *  - [attachmentTokens]: provider image-grid tokens for turn images.
         *
         * [estimator] is the single wire/budget estimator ([TokenEstimator] by
         * default; [ProviderModelGateway] can pass the context-native gate so
         * the breakdown matches its `[Context]` estimate exactly).
         *
         * Invariants: for every category, chars/tokens are non-negative; the
         * prompt categories' chars sum to `systemPrompt.length`; all category
         * chars sum to `totalChars`; all category tokens sum to `totalTokens`;
         * `totalTokens == estimator(historyChars) + estimator(prompt + tools) +
         * attachmentTokens`, which is the aggregate request estimate already
         * used by `[Context]`/`ProviderModelGateway`.
         */
        fun of(
            systemPrompt: String?,
            toolsChars: Int,
            historyChars: Int,
            attachmentTokens: Int = 0,
            estimator: (Long) -> Int = TokenEstimator::ofChars,
        ): ContextBreakdown {
            val promptParts = ContextPromptClassifier.classify(systemPrompt.orEmpty())
            val safeTools = toolsChars.coerceAtLeast(0)
            val safeHistory = historyChars.coerceAtLeast(0)
            val safeAttachments = attachmentTokens.coerceAtLeast(0)
            val historyTokens = estimateChars(safeHistory.toLong(), estimator)
            val overheadChars = promptParts.totalChars.toLong() + safeTools
            val overheadTokens = estimateChars(overheadChars, estimator)
            val textChars = IntArray(ContextCategory.values().size)
            textChars[ContextCategory.SYSTEM.ordinal] = promptParts.systemChars
            textChars[ContextCategory.TOOLS.ordinal] = safeTools
            textChars[ContextCategory.MEMORY.ordinal] = promptParts.memoryChars
            textChars[ContextCategory.SKILLS.ordinal] = promptParts.skillsChars
            textChars[ContextCategory.MCP.ordinal] = promptParts.mcpChars
            textChars[ContextCategory.RUNTIME.ordinal] = promptParts.runtimeChars
            val allocated = apportion(textChars, overheadTokens)
            return ContextBreakdown(
                mapOf(
                    ContextCategory.SYSTEM to ContextPart(
                        promptParts.systemChars,
                        allocated[ContextCategory.SYSTEM.ordinal],
                    ),
                    ContextCategory.TOOLS to ContextPart(
                        safeTools,
                        allocated[ContextCategory.TOOLS.ordinal],
                    ),
                    ContextCategory.HISTORY to
                        ContextPart(safeHistory, historyTokens),
                    ContextCategory.MEMORY to ContextPart(
                        promptParts.memoryChars,
                        allocated[ContextCategory.MEMORY.ordinal],
                    ),
                    ContextCategory.SKILLS to ContextPart(
                        promptParts.skillsChars,
                        allocated[ContextCategory.SKILLS.ordinal],
                    ),
                    ContextCategory.MCP to ContextPart(
                        promptParts.mcpChars,
                        allocated[ContextCategory.MCP.ordinal],
                    ),
                    ContextCategory.RUNTIME to ContextPart(
                        promptParts.runtimeChars,
                        allocated[ContextCategory.RUNTIME.ordinal],
                    ),
                    ContextCategory.ATTACHMENTS to ContextPart(0, safeAttachments),
                ),
            )
        }

        private fun estimateChars(chars: Long, estimator: (Long) -> Int): Int =
            if (chars <= 0L) 0 else estimator(chars)

        /**
         * Split [total] tokens proportionally to [chars] with largest-remainder
         * rounding, so the per-category tokens add up to [total] exactly
         * instead of accumulating one rounding error per category.
         */
        private fun apportion(chars: IntArray, total: Int): IntArray {
            val result = IntArray(chars.size)
            val sum = chars.sum()
            if (total <= 0 || sum <= 0) return result
            val remainders = LongArray(chars.size)
            var assigned = 0
            for (index in chars.indices) {
                val scaled = chars[index].toLong() * total
                result[index] = (scaled / sum).toInt()
                remainders[index] = scaled % sum
                assigned += result[index]
            }
            var left = total - assigned
            if (left > 0) {
                val order = chars.indices.sortedWith(
                    compareByDescending<Int> { remainders[it] }.thenBy { it },
                )
                var turn = 0
                while (left > 0) {
                    result[order[turn % order.size]]++
                    left--
                    turn++
                }
            }
            return result
        }
    }
}
