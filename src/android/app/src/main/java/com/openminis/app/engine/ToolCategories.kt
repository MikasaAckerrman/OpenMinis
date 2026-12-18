package com.openminis.app.engine

/**
 * [B16] Functional categories of the agent tool surface — the UI-facing
 * grouping that [ToolTaxonomy] deliberately does not provide (taxonomy =
 * PERMISSION axis READ/NETWORK/WRITE/META/EXECUTE, categories = DOMAIN axis
 * File/Shell/Web/Memory/Subagent/System, per the synced B16 spec).
 *
 * [P-25] Every tool list is derived dynamically from
 * [ToolCapabilities.categoryKey] in the central metadata catalogue — this
 * object keeps only the category keys/titles and display order. Adding a
 * tool with metadata (via catalogue `register` or an [EngineTool] override
 * published by [ToolRegistry.register]) automatically places it in its
 * category and in [ALL_TOOLS].
 */
object ToolCategories {

    /** A functional group: stable [key], UI [title], dynamically derived [tools]. */
    data class ToolCategory(
        val key: String,
        val title: String,
    ) {
        /** Current canonical tools in this category, read from the catalogue. */
        val tools: List<String> get() = ToolCapabilitiesCatalog.forCategory(key)
    }

    /** Filesystem surface: reads, writes, edits and the native search pair. */
    val FILE = ToolCategory("file", "File")

    /**
     * Shell surface incl. the background family (bg_* are shells detached
     * from the turn — they belong with their synchronous sibling, not with
     * "System") and the master-gated root shell.
     */
    val SHELL = ToolCategory("shell", "Shell")

    /** Network surface: search, the light single-page fetch, the browser. */
    val WEB = ToolCategory("web", "Web")

    /** Memory surface: daily log, semantic tier and the Letta-style blocks. */
    val MEMORY = ToolCategory("memory", "Memory")

    /** Delegation surface: spawning, orchestration and team observation. */
    val SUBAGENT = ToolCategory("subagent", "Subagent")

    /** Session machinery: checklists, user interaction, timers, MCP, GC. */
    val SYSTEM = ToolCategory("system", "System")

    /** Display order — File first (the most common allowlists start there). */
    val CATEGORIES: List<ToolCategory> = listOf(FILE, SHELL, WEB, MEMORY, SUBAGENT, SYSTEM)

    /** The full canonical set, derived live from the categories above. */
    val ALL_TOOLS: Set<String>
        get() = CATEGORIES.flatMapTo(LinkedHashSet()) { it.tools }

    /** The category a canonical tool belongs to; null = not a known tool. */
    fun categoryOf(toolName: String): ToolCategory? {
        val categoryKey = ToolCapabilitiesCatalog.find(toolName)?.categoryKey ?: return null
        return CATEGORIES.firstOrNull { it.key == categoryKey }
    }
}
