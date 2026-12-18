package com.openminis.app.tools

import com.openminis.app.engine.McpLiveRecheck
import com.openminis.app.engine.McpToolCatalogCache
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [P-26] End-to-end McpCallTool ordering: action=call must run a live
 * tools/list recheck and never invoke the tool when schema/classification
 * changed, the live check fails, or arguments no longer match the schema.
 */
class McpCallToolLiveRecheckTest {

    @Before
    fun setUp() {
        McpLiveRecheck.clearAllForTests()
        McpToolCatalogCache.clearAllForTests()
        AgentMcpPolicyStore.clearAll()
    }

    @After
    fun tearDown() {
        McpLiveRecheck.clearAllForTests()
        McpToolCatalogCache.clearAllForTests()
        AgentMcpPolicyStore.clearAll()
    }

    private fun tool(
        name: String = "search",
        additionalProperty: Boolean = false,
        readOnlyHint: Boolean? = null,
    ): JSONObject {
        val schema = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().put("q", JSONObject().put("type", "string")))
            put("required", JSONArray(listOf("q")))
            if (additionalProperty) put("additionalProperties", false)
        }
        val o = JSONObject().apply {
            put("name", name)
            put("description", "tool $name")
            put("inputSchema", schema)
        }
        if (readOnlyHint != null) {
            o.put("annotations", JSONObject().put("readOnlyHint", readOnlyHint))
        }
        return o
    }

    private fun toolsOutput(vararg tools: JSONObject): String = JSONObject().apply {
        put("server", "srv")
        put("tools", JSONArray(tools.toList()))
        put("count", tools.size)
    }.toString()

    private class FakeCli(private val responses: ArrayDeque<ToolExecutionResult>) {
        val calls = mutableListOf<List<String>>()

        suspend fun run(argv: List<String>, @Suppress("UNUSED_PARAMETER") timeoutSec: Int): ToolExecutionResult {
            calls += argv
            return responses.removeFirst()
        }
    }

    private fun result(output: String, success: Boolean = true) = ToolExecutionResult(output, success)

    @Test
    fun `call re-fetches tools list immediately before invoking the tool`() = runBlocking {
        val live = toolsOutput(tool())
        val cli = FakeCli(
            ArrayDeque(listOf(result(live), result(live), result("tool result"))),
        )
        val list = McpCallTool.executeCore(
            """{"action":"tools","server":"srv"}""", "s1", null, cli::run,
        )
        assertTrue(list.success)
        val call = McpCallTool.executeCore(
            """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"hi\"}"}""",
            "s1", null, cli::run,
        )
        assertTrue(call.output, call.success)
        assertEquals("tool result", call.output)
        assertNull(call.errorCode)
        assertNull(call.toEngineOutcome().errorCode)
        assertEquals(
            listOf(
                listOf("tools", "srv"),
                listOf("tools", "srv", "--live"),
                listOf("call", "srv", "search", "--input", "{\"q\":\"hi\"}"),
            ),
            cli.calls,
        )
    }

    @Test
    fun `schema change after listing blocks call and never invokes tool`() = runBlocking {
        val listed = toolsOutput(tool())
        val changed = toolsOutput(tool(additionalProperty = true))
        val cli = FakeCli(ArrayDeque(listOf(result(listed), result(changed), result("never"))))
        McpCallTool.executeCore("""{"action":"tools","server":"srv"}""", "s1", null, cli::run)
        val call = McpCallTool.executeCore(
            """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"hi\"}"}""",
            "s1", null, cli::run,
        )
        assertFalse(call.success)
        assertTrue(call.output.contains("input schema changed"))
        assertTrue(call.output.contains("was not called"))
        assertFalse(cli.calls.any { it.firstOrNull() == "call" })
    }

    @Test
    fun `classification change blocks call with unchanged schema`() = runBlocking {
        val listed = toolsOutput(tool())
        val changed = toolsOutput(tool(readOnlyHint = true))
        val cli = FakeCli(ArrayDeque(listOf(result(listed), result(changed), result("never"))))
        McpCallTool.executeCore("""{"action":"tools","server":"srv"}""", "s1", null, cli::run)
        val call = McpCallTool.executeCore(
            """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"hi\"}"}""",
            "s1", null, cli::run,
        )
        assertFalse(call.success)
        assertTrue(call.output.contains("classification"))
        assertFalse(cli.calls.any { it.firstOrNull() == "call" })
    }

    @Test
    fun `first direct call records live baseline and validates arguments`() = runBlocking {
        val live = toolsOutput(tool())
        val cli = FakeCli(ArrayDeque(listOf(result(live), result("ok"))))
        val call = McpCallTool.executeCore(
            """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"hi\"}"}""",
            "s1", null, cli::run,
        )
        assertTrue(call.success)
        assertEquals("ok", call.output)
        assertEquals(
            listOf(
                listOf("tools", "srv", "--live"),
                listOf("call", "srv", "search", "--input", "{\"q\":\"hi\"}"),
            ),
            cli.calls,
        )

        val badCli = FakeCli(ArrayDeque(listOf(result(live), result("never"))))
        val bad = McpCallTool.executeCore(
            """{"action":"call","server":"srv2","tool":"search","args":"{}"}""",
            "s2", null, badCli::run,
        )
        assertFalse(bad.success)
        assertTrue(bad.output.contains("missing required"))
        assertFalse(badCli.calls.any { it.firstOrNull() == "call" })
    }

    @Test
    fun `failed live tools check blocks call`() = runBlocking {
        val cli = FakeCli(ArrayDeque(listOf(result("MCP error: boom", success = false), result("never"))))
        val call = McpCallTool.executeCore(
            """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"hi\"}"}""",
            "s1", null, cli::run,
        )
        assertFalse(call.success)
        assertTrue(call.output.contains("live descriptor check failed"))
        assertEquals(1, cli.calls.size)
        assertEquals("tools", cli.calls.single().first())
    }
}
