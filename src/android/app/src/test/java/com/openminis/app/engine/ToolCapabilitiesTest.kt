package com.openminis.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-25] Capability metadata is the single source for permission, Plan
 * matrix, scheduler effect, concurrency class, resource keys and batch
 * safety. New tools declare metadata once; unknown names get UNKNOWN rather
 * than a silent GLOBAL scheduling class.
 */
class ToolCapabilitiesTest {

    @Test
    fun `every built-in has complete metadata and category tools derive from it`() {
        val builtins = ToolCapabilitiesCatalog.allBuiltins()
        assertTrue(builtins.isNotEmpty())
        for (cap in builtins) {
            assertTrue("blank name", cap.name.isNotBlank())
            assertTrue("readOnly+destructive: ${cap.name}", !(cap.readOnly && cap.destructive))
            assertNotNull("risk: ${cap.name}", cap.risk)
        }
        assertEquals(
            ToolCapabilitiesCatalog.allBuiltins()
                .filter { it.categoryKey != null }
                .map { it.name }
                .toSet(),
            ToolCategories.ALL_TOOLS,
        )
        assertEquals(34, ToolCategories.ALL_TOOLS.size)
    }

    @Test
    fun `known tools carry the expected policy flags`() {
        val shell = ToolCapabilitiesCatalog.find("shell_execute")!!
        assertFalse(shell.readOnly)
        assertTrue(shell.destructive)
        assertTrue(shell.needsApproval)
        assertEquals(RiskLevel.HIGH, shell.risk)
        assertEquals(ToolScheduler.Effect.WRITE, shell.effect)
        assertEquals(PlanModePolicy.SHELL_READ_ONLY, shell.planPolicy)
        assertFalse(ToolConcurrencyClass.isIo("shell_execute"))

        val browser = ToolCapabilitiesCatalog.find("browser_use")!!
        assertFalse(browser.readOnly)
        assertEquals(PlanModePolicy.DENY, browser.planPolicy)
        assertTrue(browser.needsApproval)

        val todoWrite = ToolCapabilitiesCatalog.find("todo_write")!!
        assertFalse(todoWrite.readOnly)
        assertEquals(PlanModePolicy.DENY, todoWrite.planPolicy)
        assertEquals(ToolScheduler.Effect.WRITE, todoWrite.effect)

        for (readOnly in listOf("file_read", "grep", "web_search", "webfetch", "todo_read", "task_board")) {
            val cap = ToolCapabilitiesCatalog.find(readOnly)!!
            assertTrue(readOnly, cap.readOnly)
            assertEquals(readOnly, PlanModePolicy.ALLOW, cap.planPolicy)
        }

        assertTrue(ToolCapabilitiesCatalog.find("root_shell")!!.alwaysAsk)
        assertTrue(ToolCapabilitiesCatalog.find("shizuku_exec")!!.alwaysAsk)
        assertTrue(ToolCapabilitiesCatalog.find("ask_user")!!.planPolicy == PlanModePolicy.ALLOW)
        assertTrue(ToolCapabilitiesCatalog.find("plan_submit")!!.planPolicy == PlanModePolicy.ALLOW)
    }

    @Test
    fun `aliases resolve through the catalogue`() {
        assertEquals("shell_execute", ToolCapabilitiesCatalog.canonicalName("shell"))
        assertEquals("file_read", ToolCapabilitiesCatalog.canonicalName("read"))
        assertEquals("file_edit", ToolCapabilitiesCatalog.canonicalName("file-edit"))
        assertEquals("browser_use", ToolCapabilitiesCatalog.canonicalName("browser-use"))
        assertEquals("shell_execute", ToolCapabilitiesCatalog.find("shell")!!.name)
        assertEquals(MutationKind.READ, ToolTaxonomy.kindOf("read"))
    }

    @Test
    fun `dynamic tg tools resolve as read-only io tools`() {
        val tg = ToolCapabilitiesCatalog.find("tg_read")
        assertNotNull(tg)
        assertTrue(tg!!.readOnly)
        assertEquals(ToolScheduler.Effect.READ, tg.effect)
        assertTrue(tg.io)
        assertEquals(ResourceKeyKind.TELEGRAM, tg.resourceKeys)
        assertTrue(ToolConcurrencyClass.isIo("tg_read"))
    }

    @Test
    fun `unknown tool without metadata is UNKNOWN not GLOBAL and fails closed in policy`() {
        assertNull(ToolCapabilitiesCatalog.find("mystery_tool"))
        assertEquals(ToolScheduler.Effect.UNKNOWN, ToolScheduler.effectOf("mystery_tool"))
        assertFalse(ToolConcurrencyClass.isIo("mystery_tool"))
        for (kind in listOf(MutationKind.READ, MutationKind.EXECUTE)) {
            val fallback = ToolCapabilitiesCatalog.fallback("mystery_tool", kind)
            assertEquals(ToolScheduler.Effect.UNKNOWN, fallback.effect)
            assertFalse(fallback.readOnly)
            assertTrue(fallback.destructive)
            assertTrue(fallback.needsApproval)
            assertEquals(RiskLevel.HIGH, fallback.risk)
            assertEquals(PlanModePolicy.DENY, fallback.planPolicy)
        }
        val planGate = DefaultPermissionGate(
            mode = PermissionMode.PLAN,
            writePolicy = WritePolicy { false },
        )
        assertTrue(
            planGate.check("mystery_tool", MutationKind.READ, "{}") is GateDecision.Deny,
        )
        val editGate = DefaultPermissionGate(
            mode = PermissionMode.EDIT,
            writePolicy = WritePolicy { false },
        )
        assertEquals(
            GateDecision.Ask,
            editGate.check("mystery_tool", MutationKind.READ, "{}"),
        )
    }

    private fun customOverrideCapabilities(toolName: String) = ToolCapabilities(
        name = toolName,
        mutation = MutationKind.READ,
        readOnly = true,
        destructive = false,
        needsApproval = false,
        alwaysAsk = false,
        risk = RiskLevel.LOW,
        effect = ToolScheduler.Effect.READ,
        io = true,
        resourceKeys = ResourceKeyKind.FILE_PATH,
        planPolicy = PlanModePolicy.ALLOW,
        categoryKey = "system",
        argAliases = mapOf("filepath" to "path"),
        emptyStringFields = setOf("empty_ok"),
        batchSafe = true,
    )

    private fun customOverrideTool(toolName: String, capability: ToolCapabilities): EngineTool =
        object : EngineTool {
            override val name = toolName
            override val mutation = MutationKind.READ
            override val capabilities = capability
            override fun definition() = com.openminis.app.data.model.AgentToolDefinition(
                name = toolName,
                description = "custom override",
                parameters = emptyMap(),
                required = emptyList(),
            )
            override suspend fun execute(
                argsJson: String,
                ctx: ToolContext,
            ) = com.openminis.app.tools.ToolExecutionResult("ok", true)
        }

    private fun assertCustomPlanGateAllows(toolName: String) {
        val planGate = DefaultPermissionGate(
            mode = PermissionMode.PLAN,
            writePolicy = WritePolicy { false },
        )
        assertEquals(
            GateDecision.Allow,
            planGate.check(toolName, MutationKind.READ, """{"filepath":"/a.kt"}"""),
        )
        val outcome = kotlinx.coroutines.runBlocking {
            ToolPolicyPipeline(planGate).run(toolName, """{"filepath":"/a.kt"}""") {
                com.openminis.app.tools.ToolExecutionResult("ran", true)
            }
        }
        assertTrue(outcome is ToolPolicyOutcome.Allowed)
    }

    @Test
    fun `custom EngineTool capabilities propagate through registry and dynamic sets`() {
        val toolName = "custom_override_tool"
        val capability = customOverrideCapabilities(toolName)
        val registry = ToolRegistry().apply {
            register(customOverrideTool(toolName, capability))
        }
        try {
            assertEquals(
                listOf(toolName),
                registry.schemaFor(DefaultPermissionGate(PermissionMode.PLAN)).map { it.name },
            )
            assertEquals(ToolScheduler.Effect.READ, ToolScheduler.effectOf(toolName))
            assertTrue(ToolConcurrencyClass.isIo(toolName))
            assertEquals(MutationKind.READ, ToolTaxonomy.kindOf(toolName))
            assertTrue(toolName in ToolBatchPlanner.BATCH_SAFE_TOOLS)
            assertTrue(ToolPreflight.emptyStringAllowed(toolName, "empty_ok"))
            assertTrue(toolName in ToolScheduler.KEY_DECLARING_TOOLS)
            assertTrue(toolName in ToolCategories.ALL_TOOLS)
            assertEquals(ToolCategories.SYSTEM, ToolCategories.categoryOf(toolName))
            assertTrue(toolName in com.openminis.app.tools.AgentTools.ALL_TOOL_NAMES)
            assertTrue(
                com.openminis.app.offload.ToolAllowlistEnforcer
                    .unknownTools(listOf(toolName))
                    .isEmpty(),
            )
            assertEquals(
                setOf("fs:/a.kt"),
                com.openminis.app.tools.jsonObjectResourceKeys(
                    toolName,
                    """{"filepath":"/a.kt"}""",
                ),
            )
            val scheduler = ToolScheduler(
                resourceKeysOf = { name, args ->
                    com.openminis.app.tools.jsonObjectResourceKeys(name, args)
                },
            )
            val waves = scheduler.plan(
                listOf(
                    ToolScheduler.SchedCall("1", toolName, """{"path":"/a.kt"}"""),
                    ToolScheduler.SchedCall("2", toolName, """{"path":"/b.kt"}"""),
                ),
            )
            assertEquals("custom READ metadata permits parallel scheduling", 1, waves.size)
            assertCustomPlanGateAllows(toolName)
        } finally {
            ToolCapabilitiesCatalog.unregister(toolName)
        }
        assertNull(ToolCapabilitiesCatalog.find(toolName))
        assertFalse(toolName in ToolCategories.ALL_TOOLS)
        assertFalse(toolName in com.openminis.app.tools.AgentTools.ALL_TOOL_NAMES)
    }

    @Test
    fun `a new tool with metadata gets its scheduler concurrency and batch classes`() {
        val custom = ToolCapabilities(
            name = "custom_index_tool",
            mutation = MutationKind.READ,
            readOnly = true,
            destructive = false,
            needsApproval = false,
            alwaysAsk = false,
            risk = RiskLevel.LOW,
            effect = ToolScheduler.Effect.READ,
            io = true,
            resourceKeys = ResourceKeyKind.SEARCH,
            planPolicy = PlanModePolicy.ALLOW,
            categoryKey = "system",
            argAliases = mapOf("q_text" to "query"),
            batchSafe = true,
            customResourceKeys = { args -> setOf("net:" + args.optString("query")) },
        )
        ToolCapabilitiesCatalog.register(custom)
        try {
            assertEquals(ToolScheduler.Effect.READ, ToolScheduler.effectOf("custom_index_tool"))
            assertTrue(ToolConcurrencyClass.isIo("custom_index_tool"))
            assertEquals(MutationKind.READ, ToolTaxonomy.kindOf("custom_index_tool"))
            assertTrue("custom_index_tool" in ToolBatchPlanner.BATCH_SAFE_TOOLS)
            assertTrue("custom_index_tool" in ToolCategories.ALL_TOOLS)
            assertEquals(ToolCategories.SYSTEM, ToolCategories.categoryOf("custom_index_tool"))
            assertTrue("custom_index_tool" in com.openminis.app.tools.AgentTools.ALL_TOOL_NAMES)
            assertEquals(
                setOf("net:x"),
                com.openminis.app.tools.jsonObjectResourceKeys(
                    "custom_index_tool",
                    """{"q_text":"x"}""",
                ),
            )

            val scheduler = ToolScheduler(
                resourceKeysOf = { name, _ ->
                    if (name == "custom_index_tool") setOf("net:custom") else null
                },
            )
            val waves = scheduler.plan(
                listOf(
                    ToolScheduler.SchedCall("1", "custom_index_tool", """{"q_text":"a"}"""),
                    ToolScheduler.SchedCall("2", "custom_index_tool", """{"q_text":"b"}"""),
                ),
            )
            assertEquals("metadata READ classification permits one parallel wave", 1, waves.size)

            val gate = DefaultPermissionGate(PermissionMode.PLAN)
            assertEquals(GateDecision.Allow, gate.check("custom_index_tool", MutationKind.READ, "{}"))
            assertTrue(gate.visibleInSchema(custom))
            val normalized = ToolArgsNormalizer.normalize("custom_index_tool", """{"q_text":"x"}""")
            assertEquals("""{"query":"x"}""", normalized.argsJson)
        } finally {
            ToolCapabilitiesCatalog.unregister("custom_index_tool")
        }
        assertNull(ToolCapabilitiesCatalog.find("custom_index_tool"))
        assertFalse("custom_index_tool" in ToolCategories.ALL_TOOLS)
        assertFalse("custom_index_tool" in com.openminis.app.tools.AgentTools.ALL_TOOL_NAMES)
    }
}
