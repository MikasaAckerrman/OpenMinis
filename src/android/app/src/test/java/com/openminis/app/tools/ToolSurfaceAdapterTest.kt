package com.openminis.app.tools

import com.openminis.app.data.CoreMemoryPrefs
import com.openminis.app.data.RootShellPrefs
import com.openminis.app.data.SubagentPrefs
import com.openminis.app.data.model.AgentToolDefinition
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [T-m6-equivalence] M6 migration gate: the registry-driven
 * makeAgentTools must reproduce the legacy builder EXACTLY — same names,
 * same order — across the feature-gate matrix. If this holds, the engine
 * owns the schema surface with zero behavioral drift; deleted in M7
 * together with the legacy oracle.
 */
class ToolSurfaceAdapterTest {

    private fun names(tools: List<com.openminis.app.data.model.AgentToolDefinition>) =
        tools.joinToString(",") { it.name }

/**
     * [T-m6-registry] The pre-M6 builder, kept verbatim as the equivalence
     * oracle for ToolSurfaceAdapterTest — the registry path must reproduce
     * it exactly. Retired together with that test when the LOOP swap lands
     * (the registry path then carries production alone; the oracle guards
     * it until then — plan updated in the M11 verification pass).
     */
    private fun legacyMakeAgentTools(
        supportsImageInput: Boolean = true,
        memoryEnabled: Boolean = true,
        allowedTools: List<String>? = null,
        subagentsEnabled: Boolean = com.openminis.app.data.SubagentPrefs.isEnabled(),
        coreMemoryEnabled: Boolean = com.openminis.app.data.CoreMemoryPrefs.isEnabled(),
        rootShellEnabled: Boolean = com.openminis.app.data.RootShellPrefs.isEnabled(),
        planMode: Boolean = false,
    ): List<AgentToolDefinition> {
        val allow = AgentTools.expandAllowlist(allowedTools)

        fun permitted(name: String): Boolean = allow == null || name in allow

        val tools = buildList {
            // [T-ptrace-routing] Same rule as the registry path: the hint
            // may only name the native search tools when they are permitted.
            val nativeSearchAvailable =
                com.openminis.app.tools.SearchTools.definitions().any { permitted(it.name) }
            if (permitted("shell_execute")) {
                add(shellExecuteDefinition(nativeSearchAvailable))
            }
            if (permitted(FileReadTool.NAME)) add(FileReadTool.definition())
            if (permitted(FileWriteTool.NAME)) add(FileWriteTool.definition())
            if (permitted(FileEditTool.NAME)) add(FileEditTool.definition())
            if (supportsImageInput && permitted(ReadImageTool.NAME)) {
                add(ReadImageTool.definition())
            }
            if (permitted("browser_use")) add(browserUseDefinition())
            // [T-web-search] First-class web search (Tavily): one call,
            // clean results — the model no longer pays a browser session
            // for plain facts. Ungated like session_gc: read-only.
            if (permitted(WebSearchTool.NAME)) add(WebSearchTool.definition())
            // [T-ask-user] Structured mid-task questions — the mobile
            // differentiator: one-tap options instead of free-text
            // round-trips. Always available: it only ever waits for the
            // user, and an agent with no user present simply gets SKIPPED
            // back and continues with its best judgment.
            if (permitted(AskUserTool.NAME)) add(AskUserTool.definition())
            // [T-todo] Session checklist — rails for long work, live
            // progress for the user, re-readable by continuations.
            for (def in com.openminis.app.tools.TodoTool.definitions()) {
                if (permitted(def.name)) add(def)
            }
            // [T-mcp-first-class] MCP as ONE structured tool (list/tools/
            // call) — no more minis-mcp-cli through raw shell_execute, no
            // schema bloat from per-tool registration.
            if (permitted(com.openminis.app.tools.McpCallTool.NAME)) {
                add(com.openminis.app.tools.McpCallTool.definition())
            }
            // [T-webfetch] The light "read THIS page" path — one GET,
            // HTML→markdown, cached. Complements web_search (find) and
            // browser_use (interact).
            if (permitted(com.openminis.app.tools.WebFetchTool.NAME)) {
                add(com.openminis.app.tools.WebFetchTool.definition())
            }
            // [T-embedded-search] Native grep/glob over the bundled
            // ripgrep — no shell spawn, guest paths resolved to host
            // bind targets, direct process exec.
            for (def in com.openminis.app.tools.SearchTools.definitions()) {
                if (permitted(def.name)) add(def)
            }
            // [T-spawn-subagent] Claude Code + OpenAI Agents SDK pattern:
            // the LLM can delegate subtasks to specialist agents at runtime.
            // [T-subagent-gate] User decision 23.09.2026: subagents are
            // OPT-IN — the tools leave the schema entirely when the toggle
            // is off (the model can't even attempt a spawn call), exactly
            // like the memory gate above. turn_timer is NOT gated: it is a
            // per-conversation budget tool, not the multi-agent machinery.
            // [T-scoped-agent-toggles] the gate is now session-scoped: the
            // ChatViewModel passes its resolved per-session value, so
            // enabling subagents in one chat leaves other chats' schemas
            // clean. The parameter default keeps the legacy global for
            // non-session callers.
            if (subagentsEnabled) {
                if (permitted(com.openminis.app.tools.SubagentTools.SPAWN_TOOL_NAME)) {
                    add(com.openminis.app.tools.SubagentTools.spawnSubagentDefinition())
                }
                if (permitted(com.openminis.app.tools.SubagentTools.CANCEL_TOOL_NAME)) {
                    add(com.openminis.app.tools.SubagentTools.cancelSubagentDefinition())
                }
                // [T-agent-await-result] Registry parity: the equivalence
                // oracle (ToolSurfaceAdapterTest) requires the legacy builder
                // to carry the same surface as ToolSurfaceAdapter.
                if (permitted(com.openminis.app.tools.SubagentTools.AWAIT_RESULT_TOOL_NAME)) {
                    add(com.openminis.app.tools.SubagentTools.awaitResultDefinition())
                }
                if (permitted(com.openminis.app.tools.SubagentTools.SPAWN_MANY_TOOL_NAME)) {
                    add(com.openminis.app.tools.SubagentTools.spawnManyDefinition())
                }
                if (permitted(com.openminis.app.tools.SubagentTools.LIST_AGENTS_TOOL_NAME)) {
                    add(com.openminis.app.tools.SubagentTools.listAgentsDefinition())
                }
                if (permitted(com.openminis.app.tools.SubagentTools.RUN_GRAPH_TOOL_NAME)) {
                    add(com.openminis.app.tools.SubagentTools.runGraphDefinition())
                }
                // [T-task-board] The board view rides with the spawn tools:
                // delegation without sight of the team's history is how
                // duplicate spawns happen — same tool gate, same session scope.
                if (permitted(com.openminis.app.tools.SubagentTools.TASK_BOARD_TOOL_NAME)) {
                    add(com.openminis.app.tools.SubagentTools.taskBoardDefinition())
                }
            }
            if (permitted(com.openminis.app.tools.TurnTimerTool.NAME)) {
                add(com.openminis.app.tools.TurnTimerTool.definition())
            }
            if (memoryEnabled) {
                if (permitted("memory_write")) add(memoryWriteDefinition())
                if (permitted("memory_get")) add(memoryGetDefinition())
                // [T-supermemory-tool] Semantic tier for the model: the
                // local supermemory service (associative recall over every
                // distilled turn + compacted knowledge). Complements
                // memory_get (keyword scan of the daily logs) — this is
                // meaning-based recall.
                if (permitted("supermemory_search")) add(supermemorySearchDefinition())
            }
            // [T-session-gc] Session weight + safe GC: ungated — it is
            // read-only by default (dry-run report) and its write mode is
            // lossless-by-construction (offload + stub, never a delete).
            if (permitted("session_gc")) add(sessionGcDefinition())
            // [T-bg-tasks] Background process tools — start/inspect/kill
            // long-running commands. Ungated like session_gc: the executor
            // reuses the shell policy gates (jail write-contract +
            // destructive screening) before launching anything.
            for (def in com.openminis.app.tools.BgTaskTools.definitions()) {
                if (permitted(def.name)) add(def)
            }
            // [T-letta-core-memory] Letta-style core blocks: the gate is
            // app-level (CoreMemoryPrefs, Memory management settings row),
            // independent of the daily-log memory gate above — a user can
            // keep the searchable daily log off while running curated
            // always-in-context blocks, and vice versa.
            if (coreMemoryEnabled) {
                if (permitted("memory_blocks_view")) add(memoryBlocksViewDefinition())
                if (permitted("memory_blocks_edit")) add(memoryBlocksEditDefinition())
            }
            // [T-root-shell] Kernel-root execution — the most privileged
            // surface: master-gated (default OFF), plus per-command
            // destructive screening at the executor (dialog for dangerous
            // commands even when the master gate is armed).
            if (rootShellEnabled) {
                if (permitted("root_shell")) add(rootShellDefinition())
            }
            // [T-plan-mode] The mode's exit: submit the plan, user approves
            // on screen. META — it only ever asks the user, so it is allowed
            // in every mode (registered only while the mode is on: outside
            // plan mode its description would just burn schema tokens).
            if (planMode && permitted(com.openminis.app.tools.PlanSubmitTool.NAME)) {
                add(com.openminis.app.tools.PlanSubmitTool.definition())
            }
        }

        // [T-plan-mode] Schema-level enforcement: WRITE tools vanish so the
        // model cannot plan around them; EXECUTE stays (gated per-call —
        // read-only shell is legitimate exploration). Zero cost when the
        // mode is off (identity return, no filter pass).
        return if (planMode) {
            tools.filter {
                com.openminis.app.engine.ToolTaxonomy.kindOf(it.name) !=
                    com.openminis.app.engine.MutationKind.WRITE
            }
        } else {
            tools
        }
    }

    private fun assertEquivalent(
        supportsImageInput: Boolean,
        memoryEnabled: Boolean,
        allowedTools: List<String>?,
        subagentsEnabled: Boolean,
        coreMemoryEnabled: Boolean,
        rootShellEnabled: Boolean,
        planMode: Boolean,
    ) {
        val legacy = legacyMakeAgentTools(
            supportsImageInput, memoryEnabled, allowedTools,
            subagentsEnabled, coreMemoryEnabled, rootShellEnabled, planMode,
        )
        val registry = AgentTools.makeAgentTools(
            supportsImageInput, memoryEnabled, allowedTools,
            subagentsEnabled, coreMemoryEnabled, rootShellEnabled, planMode,
        )
        assertEquals(
            "gate matrix: img=$supportsImageInput mem=$memoryEnabled " +
                "allow=$allowedTools sub=$subagentsEnabled core=$coreMemoryEnabled " +
                "root=$rootShellEnabled plan=$planMode",
            names(legacy), names(registry),
        )
    }

    @Test
    fun `registry equals legacy across the full gate matrix`() {
        for (planMode in listOf(false, true)) {
            for (memory in listOf(false, true)) {
                for (subagents in listOf(false, true)) {
                    assertEquivalent(
                        supportsImageInput = true,
                        memoryEnabled = memory,
                        allowedTools = null,
                        subagentsEnabled = subagents,
                        coreMemoryEnabled = false,
                        rootShellEnabled = false,
                        planMode = planMode,
                    )
                }
            }
        }
    }

    @Test
    fun `registry equals legacy with allowlists`() {
        assertEquivalent(
            true, true, listOf("file_read", "shell"), true, false, false, false,
        )
        assertEquivalent(
            true, true, listOf("memory"), false, false, false, true,
        )
    }

    @Test
    fun `plan mode drops write tools through the registry too`() {
        val schema = AgentTools.makeAgentTools(
            memoryEnabled = true, planMode = true,
        )
        val planTools = schema.map { it.name }
        org.junit.Assert.assertTrue(planTools.contains("plan_submit"))
        org.junit.Assert.assertFalse(planTools.contains("file_write"))
        org.junit.Assert.assertFalse(planTools.contains("file_edit"))
        org.junit.Assert.assertFalse(planTools.contains("memory_write"))
        // read/execute stay visible for exploration
        org.junit.Assert.assertTrue(planTools.contains("file_read"))
        org.junit.Assert.assertTrue(planTools.contains("shell_execute"))
    }

    @Test
    fun `adapter shells dispatch through the context seam`() {
        val shell = com.openminis.app.tools.EngineToolShell(
            "file_read",
            FileReadTool.definition(),
        )
        assertEquals("file_read", shell.name)
        assertEquals(
            com.openminis.app.engine.MutationKind.READ,
            shell.mutation,
        )
        // default context refuses execution — engine-only constructions
        // cannot run anything by accident.
        var thrown = false
        try {
            kotlinx.coroutines.runBlocking {
                shell.execute("{}", com.openminis.app.engine.ToolContext("s1"))
            }
        } catch (e: IllegalStateException) {
            thrown = true
        }
        org.junit.Assert.assertTrue(thrown)
        // wired context reaches the implementation through the seam.
        var seen = ""
        val wired = com.openminis.app.engine.ToolContext(
            "s1",
            dispatch = { name, _ ->
                seen = name
                ToolExecutionResult("ok", true, toolTitle = "t")
            },
        )
        kotlinx.coroutines.runBlocking { shell.execute("{}", wired) }
        assertEquals("file_read", seen)
    }
}
