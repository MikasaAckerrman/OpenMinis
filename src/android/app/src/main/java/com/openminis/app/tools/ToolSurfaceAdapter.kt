package com.openminis.app.tools

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.engine.EngineTool
import com.openminis.app.engine.MutationKind
import com.openminis.app.engine.ToolContext
import com.openminis.app.engine.ToolRegistry
import com.openminis.app.engine.ToolTaxonomy

/**
 * [T-m6-adapter] The M6 thin adapter: one tool of the existing surface as
 * the engine sees it. Carries NO logic — the definition comes from the
 * existing tool objects, the mutation kind from the static taxonomy, and
 * execution is delegated straight back through [ToolContext.dispatch].
 * This is the seam that lets M7 move the loop into the engine without the
 * tools ever noticing.
 */
class EngineToolShell(
    override val name: String,
    private val def: AgentToolDefinition,
) : EngineTool {

    override val mutation: MutationKind =
        com.openminis.app.engine.ToolCapabilitiesCatalog.find(name)?.mutation
            ?: ToolTaxonomy.kindOf(name)

    override val capabilities: com.openminis.app.engine.ToolCapabilities
        get() = com.openminis.app.engine.ToolCapabilitiesCatalog.find(name)
            ?: com.openminis.app.engine.ToolCapabilitiesCatalog.fallback(name, mutation)

    override fun definition(): AgentToolDefinition = def

    override suspend fun execute(
        argsJson: String,
        ctx: ToolContext,
    ): ToolExecutionResult = ctx.dispatch(name, argsJson)
}

/**
 * [T-m6-registry] The engine registry built from the SAME feature gates as
 * [AgentTools.makeAgentTools] — registration logic kept verbatim (gates,
 * order, aliases) so the schema is byte-identical to the legacy list.
 * The mode filter then happens engine-side ([ToolRegistry.schemaFor]) —
 * the single place that decides what the model sees.
 */
object ToolSurfaceAdapter {

    @Suppress("LongParameterList", "CyclomaticComplexMethod")
    fun buildRegistry(
        supportsImageInput: Boolean = true,
        memoryEnabled: Boolean = true,
        allowedTools: List<String>? = null,
        subagentsEnabled: Boolean = com.openminis.app.data.SubagentPrefs.isEnabled(),
        coreMemoryEnabled: Boolean = com.openminis.app.data.CoreMemoryPrefs.isEnabled(),
        rootShellEnabled: Boolean = com.openminis.app.data.RootShellPrefs.isEnabled(),
        mcpSurface: com.openminis.app.engine.McpToolSurfacePlan? = null,
        toolSearchEnabled: Boolean = false,
        mcpWaitEnabled: Boolean = false,
    ): ToolRegistry {
        val allow = AgentTools.expandAllowlist(allowedTools)

        fun permitted(name: String): Boolean = allow == null || name in allow

        fun register(
            registry: ToolRegistry,
            name: String,
            def: AgentToolDefinition,
        ) {
            if (permitted(name)) registry.register(EngineToolShell(name, def))
        }

        return ToolRegistry().apply {
            // [T-ptrace-routing] The shell description points the model at
            // the native search tools, so it must only claim them when they
            // are actually registered below - an explicit allowlist can
            // exclude them, and a description naming an unavailable tool
            // costs the agent a turn on an unknown-tool error.
            val nativeSearchAvailable = SearchTools.definitions().any { permitted(it.name) }
            register(
                this,
                "shell_execute",
                AgentTools.shellExecuteDefinition(nativeSearchAvailable),
            )
            register(this, FileReadTool.NAME, FileReadTool.definition())
            register(this, FileWriteTool.NAME, FileWriteTool.definition())
            register(this, FileEditTool.NAME, FileEditTool.definition())
            if (supportsImageInput) {
                register(this, ReadImageTool.NAME, ReadImageTool.definition())
            }
            register(this, "browser_use", AgentTools.browserUseDefinition())
            // [T-web-search] Ungated like session_gc: read-only.
            register(this, WebSearchTool.NAME, WebSearchTool.definition())
            // [T-ask-user] Always available: it only ever waits for the user.
            register(this, AskUserTool.NAME, AskUserTool.definition())
            // [T-todo] Session checklist — rails + live progress.
            for (def in TodoTool.definitions()) {
                register(this, def.name, def)
            }
            // [T-mcp-first-class] ONE structured tool (list/tools/call).
            // [P-57] A PER_TOOL surface replaces the wrapper; deferred
            // per-tool definitions stay out of the schema until ToolSearch.
            if (mcpSurface?.mode != com.openminis.app.engine.McpExposureMode.PER_TOOL) {
                register(this, McpCallTool.NAME, McpCallTool.definition())
            }
            // [T-webfetch] The light "read THIS page" path.
            register(this, WebFetchTool.NAME, WebFetchTool.definition())
            // [T-embedded-search] Native grep/glob over the bundled ripgrep.
            for (def in SearchTools.definitions()) {
                register(this, def.name, def)
            }
            // [T-spawn-subagent] OPT-IN by the user; session-scoped value
            // resolved by the caller.
            if (subagentsEnabled) {
                registerSubagents(this) { name -> permitted(name) }
            }
            register(this, TurnTimerTool.NAME, TurnTimerTool.definition())
            if (memoryEnabled) {
                register(this, "memory_write", AgentTools.memoryWriteDefinition())
                register(this, "memory_get", AgentTools.memoryGetDefinition())
                // [T-supermemory-tool] Semantic tier over the local service.
                register(this, "supermemory_search", AgentTools.supermemorySearchDefinition())
            }
            // [T-session-gc] Ungated: read-only dry-run by default.
            register(this, "session_gc", AgentTools.sessionGcDefinition())
            // [T-bg-tasks] The executor re-applies the shell policy gates.
            for (def in BgTaskTools.definitions()) {
                register(this, def.name, def)
            }
            if (coreMemoryEnabled) {
                registerCoreMemory(this) { name -> permitted(name) }
            }
            // [T-root-shell] Master-gated, default OFF.
            if (rootShellEnabled) {
                register(this, "root_shell", AgentTools.rootShellDefinition())
            }
            registerMcpSurface(
                this, { name -> permitted(name) }, mcpSurface, toolSearchEnabled, mcpWaitEnabled,
            )
        }
    }

    private fun registerCoreMemory(registry: ToolRegistry, permitted: (String) -> Boolean) {
        fun add(name: String, def: AgentToolDefinition) {
            if (permitted(name)) registry.register(EngineToolShell(name, def))
        }
        add("memory_blocks_view", AgentTools.memoryBlocksViewDefinition())
        add("memory_blocks_edit", AgentTools.memoryBlocksEditDefinition())
    }

    private fun registerSubagents(registry: ToolRegistry, permitted: (String) -> Boolean) {
        fun add(name: String, def: AgentToolDefinition) {
            if (permitted(name)) registry.register(EngineToolShell(name, def))
        }
        add(SubagentTools.SPAWN_TOOL_NAME, SubagentTools.spawnSubagentDefinition())
        add(SubagentTools.CANCEL_TOOL_NAME, SubagentTools.cancelSubagentDefinition())
        // [T-agent-await-result] Late pickup: the board already holds
        // finished runs' verdicts; the schema must offer reading them.
        add(SubagentTools.AWAIT_RESULT_TOOL_NAME, SubagentTools.awaitResultDefinition())
        add(SubagentTools.SPAWN_MANY_TOOL_NAME, SubagentTools.spawnManyDefinition())
        add(SubagentTools.LIST_AGENTS_TOOL_NAME, SubagentTools.listAgentsDefinition())
        add(SubagentTools.RUN_GRAPH_TOOL_NAME, SubagentTools.runGraphDefinition())
        // [T-task-board] Delegation needs sight of the team.
        add(SubagentTools.TASK_BOARD_TOOL_NAME, SubagentTools.taskBoardDefinition())
    }

    private fun registerMcpSurface(
        registry: ToolRegistry,
        permitted: (String) -> Boolean,
        surface: com.openminis.app.engine.McpToolSurfacePlan?,
        toolSearchEnabled: Boolean,
        mcpWaitEnabled: Boolean,
    ) {
        if (toolSearchEnabled && permitted(ToolSearchTool.NAME)) {
            com.openminis.app.engine.ToolCapabilitiesCatalog.register(
                com.openminis.app.engine.McpToolCapabilities.toolSearch(),
            )
            registry.register(EngineToolShell(ToolSearchTool.NAME, ToolSearchTool.definition()))
        }
        if (mcpWaitEnabled && permitted(WaitForMcpServersTool.NAME)) {
            com.openminis.app.engine.ToolCapabilitiesCatalog.register(
                com.openminis.app.engine.McpToolCapabilities.waitForMcpServers(),
            )
            registry.register(
                EngineToolShell(WaitForMcpServersTool.NAME, WaitForMcpServersTool.definition()),
            )
        }
        if (surface?.mode != com.openminis.app.engine.McpExposureMode.PER_TOOL) return
        com.openminis.app.engine.McpToolSurfacePlanner.registerCapabilities(surface.tools)
        val resident = surface.resident.mapTo(HashSet()) { it.modelName }
        for (tool in surface.tools) {
            if (!permitted(tool.modelName)) continue
            val def = com.openminis.app.engine.McpToolSurfacePlanner.buildDefinition(tool)
            val shell = EngineToolShell(tool.modelName, def)
            if (!toolSearchEnabled || tool.modelName in resident) {
                registry.register(shell)
            } else {
                registry.registerDeferred(shell)
            }
        }
    }
}
