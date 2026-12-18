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
        val fallback = ToolCapabilitiesCatalog.fallback("mystery_tool", MutationKind.EXECUTE)
        assertEquals(ToolScheduler.Effect.UNKNOWN, fallback.effect)
        assertEquals(PlanModePolicy.DENY, fallback.planPolicy)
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
    }
}
