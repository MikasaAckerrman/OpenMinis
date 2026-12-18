package com.openminis.app.engine

/**
 * [B16] Functional categories of the agent tool surface — the UI-facing
 * grouping that [ToolTaxonomy] deliberately does not provide (taxonomy =
 * PERMISSION axis READ/NETWORK/WRITE/META/EXECUTE, categories = DOMAIN axis
 * File/Shell/Web/Memory/Subagent/System, per the synced B16 spec).
 *
 * [P-25] Every tool list below is derived from [ToolCapabilities.categoryKey]
 * in the central metadata catalogue — this object keeps only the category
 * keys/titles and display order. Adding a tool with metadata automatically
 * places it in its category.
 */
object ToolCategories {

    /** A functional group: stable [key], UI [title], canonical tool [tools]. */
    data class ToolCategory(
        val key: String,
        val title: String,
        val tools: List<String>,
    )

    /** Filesystem surface: reads, writes, edits and the native search pair. */
    val FILE = ToolCategory("file", "File", ToolCapabilitiesCatalog.forCategory("file"))

    /**
     * Shell surface incl. the background family (bg_* are shells detached
     * from the turn — they belong with their synchronous sibling, not with
     * "System") and the master-gated root shell.
     */
    val SHELL = ToolCategory("shell", "Shell", ToolCapabilitiesCatalog.forCategory("shell"))

    /** Network surface: search, the light single-page fetch, the browser. */
    val WEB = ToolCategory("web", "Web", ToolCapabilitiesCatalog.forCategory("web"))

    /** Memory surface: daily log, semantic tier and the Letta-style blocks. */
    val MEMORY = ToolCategory("memory", "Memory", ToolCapabilitiesCatalog.forCategory("memory"))

    /** Delegation surface: spawning, orchestration and team observation. */
    val SUBAGENT = ToolCategory(
        "subagent", "Subagent", ToolCapabilitiesCatalog.forCategory("subagent"),
    )

    /** Session machinery: checklists, user interaction, timers, MCP, GC. */
    val SYSTEM = ToolCategory("system", "System", ToolCapabilitiesCatalog.forCategory("system"))

    /** Display order — File first (the most common allowlists start there). */
    val CATEGORIES: List<ToolCategory> = listOf(FILE, SHELL, WEB, MEMORY, SUBAGENT, SYSTEM)

    /** The full canonical set: the union, materialised once. */
    val ALL_TOOLS: Set<String> = CATEGORIES.flatMapTo(LinkedHashSet()) { it.tools }

    /** The category a canonical tool belongs to; null = not a known tool. */
    fun categoryOf(toolName: String): ToolCategory? =
        CATEGORIES.firstOrNull { toolName in it.tools }
}
