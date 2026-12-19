package com.openminis.app.tools

import com.openminis.app.engine.McpApprovalPolicy
import com.openminis.app.engine.McpLiveRecheck
import com.openminis.app.engine.McpPoolKey
import com.openminis.app.engine.McpToolCatalogCache
import com.openminis.app.engine.ToolErrorCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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

/** [P-31] McpCallTool pool/cache, approval envelope and bounded-wait coverage. */
class McpCallToolPoolTest {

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
        timeoutMs: Long? = null,
    ): JSONObject {
        val schema = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().put("q", JSONObject().put("type", "string")))
            put("required", JSONArray(listOf("q")))
            if (additionalProperty) put("additionalProperties", false)
        }
        return JSONObject().apply {
            put("name", name)
            put("description", "tool $name")
            put("inputSchema", schema)
            timeoutMs?.let { put("timeoutMs", it) }
        }
    }

    private fun toolsOutput(vararg tools: JSONObject): String = JSONObject().apply {
        put("server", "srv")
        put("tools", JSONArray(tools.toList()))
        put("count", tools.size)
    }.toString()

    private class FakeCli(private val responses: ArrayDeque<ToolExecutionResult>) {
        val calls = ArrayList<List<String>>()

        suspend fun run(argv: List<String>, @Suppress("UNUSED_PARAMETER") timeoutSec: Int): ToolExecutionResult {
            calls += argv
            return responses.removeFirst()
        }
    }

    private fun result(output: String, success: Boolean = true) = ToolExecutionResult(output, success)

    @Test
    fun `tools action uses cache until refresh or invalidation`() = runBlocking {
        val live = toolsOutput(tool())
        val cli = FakeCli(ArrayDeque(listOf(result(live), result(live), result(live))))
        val args = """{"action":"tools","server":"srv"}"""
        val first = McpCallTool.executeCore(args, "s1", null, cli::run, options = McpCallOptions(workspaceKey = "/w"))
        val second = McpCallTool.executeCore(args, "s1", null, cli::run, options = McpCallOptions(workspaceKey = "/w"))
        assertTrue(first.success && second.success)
        assertEquals(1, cli.calls.size)

        val refreshed = McpCallTool.executeCore(
            """{"action":"tools","server":"srv","refresh":true}""",
            "s1", null, cli::run, options = McpCallOptions(workspaceKey = "/w"),
        )
        assertTrue(refreshed.success)
        assertEquals(listOf("tools", "srv", "--refresh"), cli.calls.last())

        McpToolCatalogCache.DEFAULT.invalidate(McpPoolKey("s1", "/w"), "srv")
        McpCallTool.executeCore(args, "s1", null, cli::run, options = McpCallOptions(workspaceKey = "/w"))
        assertEquals(3, cli.calls.size)
    }

    @Test
    fun `cache keys isolate sessions and workspaces`() = runBlocking {
        val live = toolsOutput(tool())
        val cli = FakeCli(ArrayDeque(listOf(result(live), result(live), result(live))))
        val args = """{"action":"tools","server":"srv"}"""
        McpCallTool.executeCore(args, "s1", null, cli::run, options = McpCallOptions(workspaceKey = "/w1"))
        McpCallTool.executeCore(args, "s1", null, cli::run, options = McpCallOptions(workspaceKey = "/w2"))
        McpCallTool.executeCore(args, "s2", null, cli::run, options = McpCallOptions(workspaceKey = "/w1"))
        assertEquals(3, cli.calls.size)
        McpCallTool.executeCore(args, "s1", null, cli::run, options = McpCallOptions(workspaceKey = "/w1"))
        assertEquals(3, cli.calls.size)
    }

    @Test
    fun `call live recheck invalidates cache when descriptor changes`() = runBlocking {
        val listed = toolsOutput(tool())
        val changed = toolsOutput(tool(additionalProperty = true))
        val cli = FakeCli(
            ArrayDeque(listOf(result(listed), result(changed), result(listed))),
        )
        McpCallTool.executeCore("""{"action":"tools","server":"srv"}""", "s1", null, cli::run)
        val blocked = McpCallTool.executeCore(
            """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"hi\"}"}""",
            "s1", null, cli::run,
        )
        assertFalse(blocked.success)
        assertTrue(blocked.output.contains("input schema changed"))
        assertEquals(listOf("tools", "srv", "--live"), cli.calls[1])
        McpCallTool.executeCore("""{"action":"tools","server":"srv"}""", "s1", null, cli::run)
        assertEquals(3, cli.calls.size)
    }

    @Test
    fun `auth and timeout failures map to structured codes and invalidate cache`() = runBlocking {
        val live = toolsOutput(tool())
        val cli = FakeCli(
            ArrayDeque(
                listOf(
                    result(live),
                    result("""{"error":"401 unauthorized","code":"AUTH_REQUIRED"}""", false),
                    result(live),
                    result(live),
                    result("""{"error":"request timed out","code":"TIMEOUT"}""", false),
                ),
            ),
        )
        val toolsArgs = """{"action":"tools","server":"srv"}"""
        McpCallTool.executeCore(toolsArgs, "s1", null, cli::run)
        val auth = McpCallTool.executeCore(
            """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"hi\"}"}""",
            "s1", null, cli::run,
        )
        assertFalse(auth.success)
        assertEquals(ToolErrorCode.MCP_ERROR, auth.errorCode)
        McpCallTool.executeCore(toolsArgs, "s1", null, cli::run)
        assertEquals(3, cli.calls.size)

        McpCallTool.executeCore(
            """{"action":"tools","server":"srv","refresh":true}""", "s1", null, cli::run,
        )
        val timeout = McpCallTool.executeCore(
            """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"hi\"}"}""",
            "s1", null, cli::run,
        )
        assertFalse(timeout.success)
        assertEquals(ToolErrorCode.TIMEOUT, timeout.errorCode)
    }

    @Test
    fun `approval envelope defers without running runner and requires explicit grant`() = runBlocking {
        val live = toolsOutput(tool())
        val deferredCli = FakeCli(ArrayDeque(listOf(result(live), result("ok"))))
        val deferred = McpApprovalPolicy.envelope(
            "call", com.openminis.app.engine.McpToolClassification.DESTRUCTIVE,
            approvalAvailable = false,
        )
        val callArgs = """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"hi\"}"}"""
        val refused = McpCallTool.executeCore(
            callArgs, "s1", null, deferredCli::run, options = McpCallOptions(approvalEnvelope = deferred),
        )
        assertFalse(refused.success)
        assertEquals(ToolErrorCode.APPROVAL_REQUIRED, refused.errorCode)
        assertTrue(refused.output.contains("deferred"))
        assertTrue(deferredCli.calls.isEmpty())

        val cli = FakeCli(ArrayDeque(listOf(result(live), result("ok"))))
        val required = McpApprovalPolicy.envelope(
            "call", com.openminis.app.engine.McpToolClassification.DESTRUCTIVE,
        )
        val notGranted = McpCallTool.executeCore(
            callArgs, "s1", null, cli::run, options = McpCallOptions(approvalEnvelope = required),
        )
        assertFalse(notGranted.success)
        assertTrue(cli.calls.isEmpty())
        val granted = McpCallTool.executeCore(
            callArgs, "s1", null, cli::run,
            options = McpCallOptions(approvalEnvelope = required, approvalGranted = true),
        )
        assertTrue(granted.output, granted.success)
        assertEquals("ok", granted.output)
        assertNull(granted.errorCode)
        assertNull(granted.toEngineOutcome().errorCode)
    }

    @Test
    fun `descriptor timeout metadata bounds the call timeout`() = runBlocking {
        val live = toolsOutput(tool(timeoutMs = 4_000L))
        val timeouts = ArrayList<Int>()
        val responses = ArrayDeque(listOf(result(live), result("ok")))
        val runner: suspend (List<String>, Int) -> ToolExecutionResult = { _, timeoutSec ->
            timeouts += timeoutSec
            responses.removeFirst()
        }
        val call = McpCallTool.executeCore(
            """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"hi\"}"}""",
            "s1", null, runner,
        )
        assertTrue(call.output, call.success)
        assertNull(call.errorCode)
        assertEquals(listOf(60, 5), timeouts)
    }

    @Test
    fun `bounded wait refuses a concurrent cold connect instead of hanging`() = runBlocking {
        val live = toolsOutput(tool())
        var calls = 0
        val runner: suspend (List<String>, Int) -> ToolExecutionResult = { _, _ ->
            calls += 1
            if (calls == 1) delay(120)
            result(live)
        }
        val args = """{"action":"tools","server":"srv","refresh":true}"""
        val first = async {
            McpCallTool.executeCore(
                args, "s1", null, runner,
                options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 500),
            )
        }
        delay(20)
        val second = McpCallTool.executeCore(
            args, "s1", null, runner, options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 20),
        )
        assertFalse(second.success)
        assertEquals(ToolErrorCode.TIMEOUT, second.errorCode)
        assertTrue(second.output.contains("wait timed out"))
        assertTrue(second.output.contains("was not executed"))
        assertTrue(first.await().success)
    }

    @Test
    fun `call longer than wait timeout uses its own execution timeout`() = runBlocking {
        val live = toolsOutput(tool())
        val calls = mutableListOf<List<String>>()
        val timeouts = mutableListOf<Int>()
        val runner: suspend (List<String>, Int) -> ToolExecutionResult = { argv, timeoutSec ->
            calls += argv
            timeouts += timeoutSec
            if (argv.first() == "tools") {
                result(live)
            } else {
                delay(120)
                result("slow but ok")
            }
        }
        val res = McpCallTool.executeCore(
            """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"hi\"}","timeout":5}""",
            "s1", null, runner,
            options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 20),
        )
        assertTrue(res.output, res.success)
        assertEquals("slow but ok", res.output)
        assertNull(res.errorCode)
        assertEquals(listOf("tools", "call"), calls.map { it.first() })
        assertEquals(listOf(5, 5), timeouts)
    }

    @Test
    fun `tools refresh longer than wait timeout succeeds`() = runBlocking {
        val live = toolsOutput(tool())
        var calls = 0
        var seenTimeout = -1
        val runner: suspend (List<String>, Int) -> ToolExecutionResult = { _, timeoutSec ->
            calls += 1
            seenTimeout = timeoutSec
            delay(120)
            result(live)
        }
        val res = McpCallTool.executeCore(
            """{"action":"tools","server":"srv","refresh":true,"timeout":5}""",
            "s1", null, runner,
            options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 20),
        )
        assertTrue(res.output, res.success)
        assertEquals(1, calls)
        assertEquals(5, seenTimeout)
    }

    @Test
    fun `parallel call waiter times out while owner keeps running`() = runBlocking {
        val live = toolsOutput(tool())
        val ownerStarted = CompletableDeferred<Unit>()
        val releaseOwner = CompletableDeferred<Unit>()
        val calls = mutableListOf<List<String>>()
        val runner: suspend (List<String>, Int) -> ToolExecutionResult = { argv, _ ->
            calls += argv
            if (argv.first() == "tools") {
                result(live)
            } else {
                ownerStarted.complete(Unit)
                releaseOwner.await()
                result("owner call result")
            }
        }
        val args = """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"hi\"}"}"""
        val owner = async {
            McpCallTool.executeCore(
                args, "s1", null, runner,
                options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 500),
            )
        }
        ownerStarted.await()
        val waiter = McpCallTool.executeCore(
            args, "s1", null, runner,
            options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 20),
        )
        assertFalse(waiter.success)
        assertEquals(ToolErrorCode.TIMEOUT, waiter.errorCode)
        assertTrue(waiter.output.contains("wait timed out"))
        assertTrue(waiter.output.contains("call was not executed"))
        assertFalse(owner.isCompleted)
        releaseOwner.complete(Unit)
        val ownerResult = owner.await()
        assertTrue(ownerResult.output, ownerResult.success)
        assertEquals("owner call result", ownerResult.output)
        assertEquals(2, calls.size)
        assertEquals(1, calls.count { it.firstOrNull() == "call" })
    }

    @Test
    fun `call timeout after start reports started execution and does not retry`() = runBlocking {
        val live = toolsOutput(tool())
        val calls = mutableListOf<List<String>>()
        val runner: suspend (List<String>, Int) -> ToolExecutionResult = { argv, timeoutSec ->
            calls += argv
            if (argv.first() == "tools") {
                result(live)
            } else {
                assertEquals(5, timeoutSec)
                delay(120)
                result("[Command timed out after 5s]", false)
            }
        }
        val res = McpCallTool.executeCore(
            """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"hi\"}","timeout":5}""",
            "s1", null, runner,
            options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 20),
        )
        assertFalse(res.success)
        assertEquals(ToolErrorCode.TIMEOUT, res.errorCode)
        assertEquals(ToolErrorCode.TIMEOUT, res.toEngineOutcome().errorCode)
        assertTrue(res.timedOut)
        assertTrue(res.output.contains("MCP call for server 'srv' timed out after it started"))
        assertTrue(res.output.contains("may still finish"))
        assertFalse(res.output.contains("was not executed"))
        assertFalse(res.output.contains("was not called"))
        assertEquals(1, calls.count { it.firstOrNull() == "call" })
        assertEquals(2, calls.size)
    }

    @Test
    fun `tools refresh timeout after start reports started execution and does not retry`() = runBlocking {
        var calls = 0
        var seenTimeout = -1
        val runner: suspend (List<String>, Int) -> ToolExecutionResult = { _, timeoutSec ->
            calls += 1
            seenTimeout = timeoutSec
            delay(120)
            result("[Command timed out after 5s]", false)
        }
        val res = McpCallTool.executeCore(
            """{"action":"tools","server":"srv","refresh":true,"timeout":5}""",
            "s1", null, runner,
            options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 20),
        )
        assertFalse(res.success)
        assertEquals(ToolErrorCode.TIMEOUT, res.errorCode)
        assertEquals(ToolErrorCode.TIMEOUT, res.toEngineOutcome().errorCode)
        assertTrue(res.timedOut)
        assertTrue(res.output.contains("MCP tools refresh for server 'srv' timed out after it started"))
        assertTrue(res.output.contains("may still finish"))
        assertFalse(res.output.contains("was not executed"))
        assertEquals(1, calls)
        assertEquals(5, seenTimeout)
    }

    @Test
    fun `live descriptor check timeout blocks the call without running it`() = runBlocking {
        val calls = mutableListOf<List<String>>()
        val runner: suspend (List<String>, Int) -> ToolExecutionResult = { argv, timeoutSec ->
            calls += argv
            assertEquals(5, timeoutSec)
            delay(120)
            result("[Command timed out after 5s]", false)
        }
        val res = McpCallTool.executeCore(
            """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"hi\"}","timeout":5}""",
            "s1", null, runner,
            options = McpCallOptions(workspaceKey = "/w", waitTimeoutMs = 20),
        )
        assertFalse(res.success)
        assertEquals(ToolErrorCode.TIMEOUT, res.errorCode)
        assertTrue(res.timedOut)
        assertTrue(res.output.contains("live descriptor check timed out"))
        assertTrue(res.output.contains("tool 'search' was not called"))
        assertEquals(1, calls.size)
        assertEquals(listOf("tools", "srv", "--live"), calls.single())
    }
}
