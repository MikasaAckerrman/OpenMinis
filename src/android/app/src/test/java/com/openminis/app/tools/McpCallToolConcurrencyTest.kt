package com.openminis.app.tools

import com.openminis.app.engine.McpLiveRecheck
import com.openminis.app.engine.McpToolCatalogCache
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** [P-31] Concurrent MCP callers serialize without sharing final results. */
class McpCallToolConcurrencyTest {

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

    private fun tool(name: String = "search", mutating: Boolean = false): JSONObject {
        val schema = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().put("q", JSONObject().put("type", "string")))
            put("required", JSONArray(listOf("q")))
        }
        return JSONObject().apply {
            put("name", name)
            put("description", "tool $name")
            put("inputSchema", schema)
            if (mutating) {
                put("annotations", JSONObject().apply {
                    put("readOnlyHint", false)
                    put("destructiveHint", false)
                })
            }
        }
    }

    private fun toolsOutput(vararg tools: JSONObject): String = JSONObject().apply {
        put("server", "srv")
        put("tools", JSONArray(tools.toList()))
        put("count", tools.size)
    }.toString()

    private fun result(output: String, success: Boolean = true) = ToolExecutionResult(output, success)

    @Test
    fun `parallel different tool calls each run their own runner`() = runBlocking {
        val live = toolsOutput(tool("search"), tool("delete"))
        val calls = mutableListOf<List<String>>()
        val runner: suspend (List<String>, Int) -> ToolExecutionResult = { argv, _ ->
            calls += argv
            when {
                argv.first() == "tools" -> result(live)
                argv.getOrNull(2) == "search" -> {
                    delay(60)
                    result("search result")
                }
                else -> result("delete result")
            }
        }
        val first = async {
            McpCallTool.executeCore(
                """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"first\"}"}""",
                "s1", null, runner,
                options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 500),
            )
        }
        delay(10)
        val second = async {
            McpCallTool.executeCore(
                """{"action":"call","server":"srv","tool":"delete","args":"{\"q\":\"second\"}"}""",
                "s1", null, runner,
                options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 500),
            )
        }
        val firstResult = first.await()
        val secondResult = second.await()
        assertTrue(firstResult.success)
        assertTrue(secondResult.success)
        assertNull(firstResult.errorCode)
        assertNull(secondResult.errorCode)
        assertEquals("search result", firstResult.output)
        assertEquals("delete result", secondResult.output)
        val toolCalls = calls.filter { it.firstOrNull() == "call" }
        assertEquals(2, toolCalls.size)
        assertTrue(
            toolCalls.any { call ->
                call.getOrNull(2) == "search" && call.any { it.contains("first") }
            },
        )
        assertTrue(
            toolCalls.any { call ->
                call.getOrNull(2) == "delete" && call.any { it.contains("second") }
            },
        )
    }

    @Test
    fun `parallel identical mutating calls execute twice with own results`() = runBlocking {
        val live = toolsOutput(tool("search", mutating = true))
        val calls = mutableListOf<List<String>>()
        var executed = 0
        val runner: suspend (List<String>, Int) -> ToolExecutionResult = { argv, _ ->
            calls += argv
            if (argv.first() == "tools") {
                result(live)
            } else {
                executed += 1
                val attempt = executed
                if (attempt == 1) delay(60)
                result("mutated-$attempt")
            }
        }
        val args = """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"same\"}"}"""
        val first = async {
            McpCallTool.executeCore(
                args, "s1", null, runner,
                options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 500),
            )
        }
        delay(10)
        val second = async {
            McpCallTool.executeCore(
                args, "s1", null, runner,
                options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 500),
            )
        }
        val results = listOf(first.await(), second.await())
        assertTrue(results.all { it.success })
        assertEquals(listOf("mutated-1", "mutated-2"), results.map { it.output })
        assertEquals(2, calls.count { it.firstOrNull() == "call" })
    }

    @Test
    fun `parallel refresh and plain tools calls do not share results`() = runBlocking {
        val refreshOut = toolsOutput(tool("refreshed"))
        val plainOut = toolsOutput(tool("regular"))
        val calls = mutableListOf<List<String>>()
        val runner: suspend (List<String>, Int) -> ToolExecutionResult = { argv, _ ->
            calls += argv
            if (argv.contains("--refresh")) {
                delay(60)
                result(refreshOut)
            } else {
                result(plainOut)
            }
        }
        val refresh = async {
            McpCallTool.executeCore(
                """{"action":"tools","server":"srv","refresh":true}""",
                "s1", null, runner,
                options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 500),
            )
        }
        delay(10)
        val plain = async {
            McpCallTool.executeCore(
                """{"action":"tools","server":"srv"}""",
                "s1", null, runner,
                options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 500),
            )
        }
        val refreshResult = refresh.await()
        val plainResult = plain.await()
        assertTrue(refreshResult.success)
        assertTrue(plainResult.success)
        assertTrue(refreshResult.output.contains("refreshed"))
        assertTrue(plainResult.output.contains("regular"))
        assertEquals(
            listOf(listOf("tools", "srv", "--refresh"), listOf("tools", "srv")),
            calls,
        )
    }

    @Test
    fun `cancelled owner releases parallel call to run its own runner`() = runBlocking {
        val live = toolsOutput(tool("search"), tool("delete"))
        val calls = mutableListOf<List<String>>()
        val runner: suspend (List<String>, Int) -> ToolExecutionResult = { argv, _ ->
            calls += argv
            when {
                argv.first() == "tools" -> result(live)
                argv.getOrNull(2) == "search" -> {
                    delay(500)
                    result("never")
                }
                else -> result("delete result")
            }
        }
        val first = async {
            McpCallTool.executeCore(
                """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"first\"}"}""",
                "s1", null, runner,
                options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 500),
            )
        }
        delay(20)
        val second = async {
            McpCallTool.executeCore(
                """{"action":"call","server":"srv","tool":"delete","args":"{\"q\":\"second\"}"}""",
                "s1", null, runner,
                options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 500),
            )
        }
        delay(20)
        first.cancelAndJoin()
        val secondResult = second.await()
        assertTrue(secondResult.output, secondResult.success)
        assertEquals("delete result", secondResult.output)
        assertTrue(calls.any { it.getOrNull(2) == "delete" })
    }
}
