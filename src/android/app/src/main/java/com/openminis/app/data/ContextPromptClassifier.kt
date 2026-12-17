package com.openminis.app.data

/**
 * [P-14] Attribute the assembled system prompt to the breakdown categories
 * without changing the prompt itself.
 *
 * The production prompt is assembled in `ChatViewModel.buildSystemPrompt()`
 * from the base system instructions plus optional fragments (skills, MCP,
 * memory, plan state, env names, runtime context, worker addendum). The
 * engine receives one string, so the runtime classifier partitions that
 * string at the exact fragment headers the prompt builder appends (in its
 * fixed append order). Every character belongs to exactly one category, so
 * `Parts.totalChars` always equals `prompt.length`; unmatched text stays in
 * [ContextCategory.SYSTEM].
 *
 * Marker matching is deliberate and order-sensitive: a fragment header is
 * only recognised after the preceding header (or from the start for the
 * first one). P-15 can pass explicit section lengths when the UI wires the
 * breakdown into its display; until then this classifier gives the engine a
 * deterministic, testable attribution without touching the UI files.
 */
object ContextPromptClassifier {

    /** Prompt characters attributed to each system-prompt category. */
    data class Parts(
        val systemChars: Int,
        val memoryChars: Int,
        val skillsChars: Int,
        val mcpChars: Int,
        val runtimeChars: Int,
    ) {
        /** Sum of all attributed prompt slices; equals the prompt length. */
        val totalChars: Int
            get() = systemChars + memoryChars + skillsChars + mcpChars + runtimeChars
    }

    private data class Marker(val prefix: String, val category: ContextCategory)

    // Exact headers from ChatViewModel.buildSystemPrompt()/repository fragment
    // builders, in append order. Keep in sync with those builders.
    private val MARKERS: List<Marker> = listOf(
        Marker(
            "\n\nSkills:\nReusable instruction sets stored at /var/minis/skills/",
            ContextCategory.SKILLS,
        ),
        Marker(
            "\n\nAvailable MCP Servers (use minis-mcp-cli to discover and call):\n",
            ContextCategory.MCP,
        ),
        Marker(
            "\n\nGlobal memory (GLOBAL.md — read-only, user-maintained).",
            ContextCategory.MEMORY,
        ),
        Marker(
            "\n\nPinned canon (CANON.md — user-confirmed standing rules and facts).",
            ContextCategory.MEMORY,
        ),
        Marker(
            "\n\nRelevant memories (keyword-matched to this message):\n",
            ContextCategory.MEMORY,
        ),
        Marker(
            "\n\nРелевантные долгосрочные воспоминания (supermemory):\n",
            ContextCategory.MEMORY,
        ),
        Marker(
            "\n\nRecent memories (auto-injected from daily logs):\n",
            ContextCategory.MEMORY,
        ),
        Marker(
            "\n\n=== PLAN STATE (snapshot at session open) ===\n",
            ContextCategory.MEMORY,
        ),
        Marker(
            "\n\nConfigured environment variables (NAMES only — values are secret and NOT shown):\n",
            ContextCategory.RUNTIME,
        ),
        Marker("\n\nRuntime context:\n", ContextCategory.RUNTIME),
    )

    private val CATEGORY_COUNT = ContextCategory.values().size

    /**
     * Partition [prompt] into the system-prompt categories. The returned
     * slices always cover the whole string and sum to `prompt.length`.
     */
    fun classify(prompt: String): Parts {
        if (prompt.isEmpty()) return Parts(0, 0, 0, 0, 0)
        val lengths = IntArray(CATEGORY_COUNT)
        var current = ContextCategory.SYSTEM
        var cursor = 0
        for (marker in MARKERS) {
            val at = prompt.indexOf(marker.prefix, cursor)
            if (at >= 0) {
                lengths[current.ordinal] += at - cursor
                current = marker.category
                cursor = at
            }
        }
        lengths[current.ordinal] += prompt.length - cursor
        return Parts(
            systemChars = lengths[ContextCategory.SYSTEM.ordinal],
            memoryChars = lengths[ContextCategory.MEMORY.ordinal],
            skillsChars = lengths[ContextCategory.SKILLS.ordinal],
            mcpChars = lengths[ContextCategory.MCP.ordinal],
            runtimeChars = lengths[ContextCategory.RUNTIME.ordinal],
        )
    }
}
