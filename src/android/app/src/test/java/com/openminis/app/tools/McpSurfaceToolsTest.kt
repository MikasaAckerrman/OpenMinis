@file:Suppress("MagicNumber")

package com.openminis.app.tools

import com.openminis.app.engine.DefaultPermissionGate
import com.openminis.app.engine.McpExposureMode
import com.openminis.app.engine.McpLiveRecheck
import com.openminis.app.engine.McpPoolKey
import com.openminis.app.engine.McpSearchCandidate
import com.openminis.app.engine.McpSearchFailure
import com.openminis.app.engine.McpServerState
import com.openminis.app.engine.McpServerStatusRegistry
import com.openminis.app.engine.McpToolSurfacePlan
import com.openminis.app.engine.McpToolSurfacePlanner
import com.openminis.app.engine.McpToolCatalogCache
import com.openminis.app.engine.McpToolsParseResult
import com.openminis.app.engine.McpToolsSnapshot
import com.openminis.app.engine.PermissionMode
import com.openminis.app.engine.PreflightValue
import com.openminis.app.engine.ToolCapabilitiesCatalog
import com.openminis.app.engine.ToolErrorCode
import com.openminis.app.engine.ToolPreflight
import com.openminis.app.engine.ToolScheduler
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-57] ToolSearch/WaitForMcpServers adapters and opt-in per-tool surface wiring. */
class McpSurfaceToolsTest {

    private fun snapshot(vararg tools: JSONObject): McpToolsSnapshot {
        val output = JSONObject().apply {
            put("tools", JSONArray(tools.toList()))
        }.toString()
        return (McpLiveRecheck.parseToolsOutput(output) as McpToolsParseResult.Ok).snapshot
    }

    private fun descriptor(
        name: String,
        annotations: JSONObject? = null,
        alwaysLoad: Boolean = false,
        catalogOnly: Boolean = false,
        timeoutMs: Long? = null,
    ): JSONObject = JSONObject().apply {
        put("name", name)
        put("description", "tool $name")
        put("inputSchema", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().put("q", JSONObject().put("type", "string")))
            put("required", JSONArray(listOf("q")))
        })
        annotations?.let { put("annotations", it) }
        if (alwaysLoad) put("alwaysLoad", true)
        if (catalogOnly) put("catalogOnly", true)
        timeoutMs?.let { put("timeoutMs", it) }
    }

    private fun surfacePlan(maxTokens: Int): McpToolSurfacePlan {
        val snap = snapshot(
            descriptor("read", JSONObject().put("readOnlyHint", true), alwaysLoad = true),
            descriptor("mut"),
            descriptor("idem", JSONObject().put("idempotentHint", true)),
        )
        return McpToolSurfacePlanner.plan(
            mapOf("srv" to snap),
            com.openminis.app.engine.McpSurfaceOptions(maxResidentTokens = maxTokens),
        )
    }

    @After
    fun tearDown() {
        listOf(
            "mcp__srv__read", "mcp__srv__mut", "mcp__srv__idem", "mcp__srv__catalog",
            "mcp__srv__slow",
        ).forEach { ToolCapabilitiesCatalog.unregister(it) }
        McpServerStatusRegistry.DEFAULT.clearForTests()
        McpLiveRecheck.clearAllForTests()
        McpToolCatalogCache.DEFAULT.clearAllForTests()
    }

    @Test
    fun `tool search core returns matches misses and invalid argument errors`() = runBlocking {
        val catalog = ToolSearchTool.Catalog(
            candidates = listOf(
                McpSearchCandidate("mcp__github__create_issue", "github", "create_issue", "open", null, true),
                McpSearchCandidate("mcp__slack__post", "slack", "post", "message", "chat", true),
            ),
            pendingServers = listOf("linear"),
            failedServers = listOf(McpSearchFailure("jira", "401")),
        )
        val hit = ToolSearchTool.executeCore("""{"query":"github"}""") { catalog }
        assertTrue(hit.success)
        assertTrue(hit.output.contains("mcp__github__create_issue"))
        val miss = ToolSearchTool.executeCore("""{"query":"nothing"}""") { catalog }
        assertTrue(miss.output.contains("Pending MCP servers: linear"))
        assertTrue(miss.output.contains("jira (401)"))
        val missing = ToolSearchTool.executeCore("""{}""") { catalog }
        assertEquals(ToolErrorCode.INVALID_ARGUMENTS, missing.errorCode)
        val malformed = ToolSearchTool.executeCore("not-json") { catalog }
        assertEquals(ToolErrorCode.INVALID_ARGUMENTS, malformed.errorCode)
    }

    @Test
    fun `wait for mcp servers core renders groups and validates arguments`() = runBlocking {
        val registry = McpServerStatusRegistry()
        registry.setStatus("ok", McpServerState.CONNECTED)
        registry.setStatus("bad", McpServerState.FAILED)
        registry.setStatus("off", McpServerState.DISABLED)
        val all = WaitForMcpServersTool.executeCore("{}", registry, timeoutMs = 10)
        assertTrue(all.output.startsWith("ready: false"))
        assertTrue(all.output.contains("Failed to connect: bad"))
        assertTrue(all.output.contains("Disabled"))
        val ready = WaitForMcpServersTool.executeCore("""{"servers":["ok"]}""", registry, timeoutMs = 10)
        assertTrue(ready.output.startsWith("ready: true"))
        val invalid = WaitForMcpServersTool.executeCore("""{"servers":"ok"}""", registry)
        assertEquals(ToolErrorCode.INVALID_ARGUMENTS, invalid.errorCode)
        val malformed = WaitForMcpServersTool.executeCore("[]", registry)
        assertEquals(ToolErrorCode.INVALID_ARGUMENTS, malformed.errorCode)
    }

    @Test
    fun `per tool surface registers resident and deferred tools without wrapper`() {
        val plan = surfacePlan(10_000)
        assertEquals(McpExposureMode.PER_TOOL, plan.mode)
        val registry = ToolSurfaceAdapter.buildRegistry(
            memoryEnabled = true,
            subagentsEnabled = false,
            coreMemoryEnabled = false,
            rootShellEnabled = false,
            mcpSurface = plan,
            toolSearchEnabled = true,
            mcpWaitEnabled = true,
        )
        val gate = DefaultPermissionGate(PermissionMode.AUTO)
        val names = registry.schemaFor(gate).map { it.name }
        assertTrue(names.contains("mcp__srv__read"))
        assertTrue(names.contains("ToolSearch"))
        assertTrue(names.contains("WaitForMcpServers"))
        assertFalse(names.contains("mcp"))
        assertFalse(names.contains("mcp__srv__mut"))
        assertFalse(names.contains("mcp__srv__idem"))
        assertEquals(setOf("mcp__srv__mut", "mcp__srv__idem"), registry.deferredNames())
        assertNotNull(registry.find("mcp__srv__mut"))

        val loaded = registry.schemaFor(gate, loadedDeferred = setOf("mcp__srv__idem"))
            .map { it.name }
        assertTrue(loaded.contains("mcp__srv__idem"))
        assertFalse(loaded.contains("mcp__srv__mut"))

        assertEquals(true, ToolCapabilitiesCatalog.find("mcp__srv__read")?.readOnly)
        assertEquals(true, ToolCapabilitiesCatalog.find("mcp__srv__mut")?.destructive)
        assertEquals(true, ToolCapabilitiesCatalog.find("mcp__srv__idem")?.concurrentSafe)
        val idemCap = ToolCapabilitiesCatalog.find("mcp__srv__idem")!!
        assertEquals(ToolScheduler.Effect.WRITE, idemCap.effect)
        assertTrue(idemCap.uniqueKeyPerCall)
    }

    @Test
    fun `tight budget keeps wrapper and skips per tool tools`() {
        val tight = surfacePlan(1)
        assertEquals(McpExposureMode.WRAPPER, tight.mode)
        val registry = ToolSurfaceAdapter.buildRegistry(
            memoryEnabled = true,
            subagentsEnabled = false,
            coreMemoryEnabled = false,
            rootShellEnabled = false,
            mcpSurface = tight,
        )
        val names = registry.schemaFor(DefaultPermissionGate(PermissionMode.AUTO)).map { it.name }
        assertTrue(names.contains("mcp"))
        assertFalse(names.any { it.startsWith("mcp__") })
        assertFalse(names.contains("ToolSearch"))
    }

    @Test
    fun `preflight uses flat view of raw mcp schema`() {
        val plan = surfacePlan(10_000)
        val read = plan.tools.first { it.toolName == "read" }
        val def = McpToolSurfacePlanner.buildDefinition(read)
        assertNull(
            ToolPreflight.validate(
                read.modelName,
                mapOf("q" to PreflightValue.Text("hi")),
                def,
            ),
        )
        val missing = ToolPreflight.validate(read.modelName, emptyMap(), def)
        assertNotNull(missing)
        assertTrue(missing!!.contains("requires: q"))
        val wrong = ToolPreflight.validate(
            read.modelName,
            mapOf("q" to PreflightValue.IntNum(1)),
            def,
        )
        assertNotNull(wrong)
        assertTrue(wrong!!.contains("must be a string"))
    }

    @Test
    fun `per tool call core uses wrapper live recheck and server timeout default`() = runBlocking {
        McpLiveRecheck.clearAllForTests()
        McpToolCatalogCache.clearAllForTests()
        val read = surfacePlan(10_000).tools.first { it.toolName == "read" }
        val live = JSONObject().apply {
            put("tools", JSONArray(listOf(descriptor("read", JSONObject().put("readOnlyHint", true)))))
        }.toString()
        val calls = mutableListOf<List<String>>()
        val timeouts = mutableListOf<Int>()
        val responses = ArrayDeque(
            listOf(ToolExecutionResult(live, true), ToolExecutionResult("ok", true)),
        )
        val result = McpCallTool.executePerToolCore(
            exposed = read,
            argsJson = """{"q":"hi"}""",
            sessionId = "s1",
            allowedServers = null,
            runner = { argv, timeout ->
                calls += argv
                timeouts += timeout
                responses.removeFirst()
            },
            options = McpCallOptions(serverTimeoutSec = 42),
        )
        assertTrue(result.output, result.success)
        assertEquals("ok", result.output)
        assertEquals(listOf("tools", "srv", "--live"), calls[0])
        assertEquals(listOf("call", "srv", "read", "--input", """{"q":"hi"}"""), calls[1])
        assertEquals(listOf(42, 42), timeouts)
    }

    @Test
    fun `toolSearch disabled registers deferred tools as resident`() {
        val plan = surfacePlan(10_000)
        val registry = ToolSurfaceAdapter.buildRegistry(
            memoryEnabled = true,
            subagentsEnabled = false,
            coreMemoryEnabled = false,
            rootShellEnabled = false,
            mcpSurface = plan,
            toolSearchEnabled = false,
        )
        val names = registry.schemaFor(DefaultPermissionGate(PermissionMode.AUTO)).map { it.name }
        assertTrue(names.contains("mcp__srv__mut"))
        assertTrue(names.contains("mcp__srv__idem"))
        assertFalse(names.contains("ToolSearch"))
        assertTrue(registry.deferredNames().isEmpty())
    }

    @Test
    fun `catalogOnly tool is destructive and blocked from calls`() = runBlocking {
        McpLiveRecheck.clearAllForTests()
        val snap = snapshot(
            descriptor("catalog", JSONObject().put("readOnlyHint", true), catalogOnly = true),
        )
        val tool = McpToolSurfacePlanner.plan(
            mapOf("srv" to snap),
            com.openminis.app.engine.McpSurfaceOptions(maxResidentTokens = 10_000),
        ).tools.single()
        assertTrue(tool.catalogOnly)
        assertTrue(tool.destructive)
        assertFalse(tool.readOnly)
        assertFalse(tool.concurrentSafe)

        val guardCalls = mutableListOf<List<String>>()
        val guarded = McpCallTool.executePerToolCore(
            exposed = tool,
            argsJson = "{}",
            sessionId = "s1",
            allowedServers = null,
            runner = { argv, _ ->
                guardCalls += argv
                ToolExecutionResult("called", true)
            },
        )
        assertFalse(guarded.success)
        assertTrue(guarded.output.contains("catalog-only"))
        assertTrue(guardCalls.isEmpty())

        val live = JSONObject().apply {
            put(
                "tools",
                JSONArray(listOf(descriptor("catalog", JSONObject().put("readOnlyHint", true), catalogOnly = true))),
            )
        }.toString()
        val calls = mutableListOf<List<String>>()
        val wrapper = McpCallTool.executeCore(
            """{"action":"call","server":"srv","tool":"catalog","args":"{}"}""",
            "s1",
            null,
            runner = { argv, _ ->
                calls += argv
                if (argv.contains("--live")) ToolExecutionResult(live, true) else ToolExecutionResult("called", true)
            },
        )
        assertFalse(wrapper.success)
        assertTrue(wrapper.output.contains("catalog-only"))
        assertEquals(1, calls.size)
    }

    @Test
    fun `per tool timeout flows into wrapper call and effective runner timeout`() = runBlocking {
        McpLiveRecheck.clearAllForTests()
        val snap = snapshot(descriptor("slow", timeoutMs = 120_000L))
        val exposed = McpToolSurfacePlanner.plan(
            mapOf("srv" to snap),
            com.openminis.app.engine.McpSurfaceOptions(maxResidentTokens = 10_000),
        ).tools.single()
        assertEquals(120_000L, exposed.timeoutMs)
        assertEquals(120, JSONObject(McpToolSurfacePlanner.wrapperCallJson(exposed, "{}")).getInt("timeout"))
        val live = JSONObject().apply {
            put("tools", JSONArray(listOf(descriptor("slow"))))
        }.toString()
        val timeouts = mutableListOf<Int>()
        val responses = ArrayDeque(
            listOf(ToolExecutionResult(live, true), ToolExecutionResult("ok", true)),
        )
        val result = McpCallTool.executePerToolCore(
            exposed = exposed,
            argsJson = """{"q":"hi"}""",
            sessionId = "s1",
            allowedServers = null,
            runner = { _, timeout ->
                timeouts += timeout
                responses.removeFirst()
            },
        )
        assertTrue(result.output, result.success)
        assertEquals(listOf(120, 120), timeouts)
    }

    @Test
    fun `isolation session uses session pool key for cache`() = runBlocking {
        McpToolCatalogCache.clearAllForTests()
        val snap = snapshot(descriptor("a"))
        val raw = JSONObject().apply {
            put("tools", JSONArray(listOf(descriptor("a"))))
        }.toString()
        val sessionKey = McpPoolKey.forServer("s1", "/work", "session")
        McpToolCatalogCache.DEFAULT.put(sessionKey, "srv", snap, raw)
        var runnerCalls = 0
        val result = McpCallTool.executeCore(
            """{"action":"tools","server":"srv"}""",
            "s1",
            null,
            { _, _ ->
                runnerCalls++
                ToolExecutionResult("fresh", true)
            },
            McpCallOptions(workspaceKey = "/work", isolation = "session"),
        )
        assertTrue(result.output, result.success)
        assertEquals(raw, result.output)
        assertEquals(0, runnerCalls)
    }

    @Test
    fun `tool search waits for pending servers on miss and re-searches`() = runBlocking {
        val registry = McpServerStatusRegistry()
        registry.setStatus("srv", McpServerState.PENDING)
        var ready = false
        val catalog = {
            if (ready) {
                ToolSearchTool.Catalog(
                    candidates = listOf(
                        McpSearchCandidate("mcp__srv__tool", "srv", "tool", "d", null, true),
                    ),
                )
            } else {
                ToolSearchTool.Catalog(pendingServers = listOf("srv"))
            }
        }
        val updater = launch {
            delay(60)
            ready = true
            registry.setStatus("srv", McpServerState.CONNECTED)
        }
        val result = ToolSearchTool.executeCore(
            """{"query":"tool"}""",
            registry = registry,
            waitTimeoutMs = 2_000,
            catalog = catalog,
        )
        updater.join()
        assertTrue(result.output, result.output.contains("mcp__srv__tool"))

        registry.setStatus("srv", McpServerState.PENDING)
        val timedOut = ToolSearchTool.executeCore(
            """{"query":"tool"}""",
            registry = registry,
            waitTimeoutMs = 20,
            catalog = { ToolSearchTool.Catalog(pendingServers = listOf("srv")) },
        )
        assertTrue(timedOut.output.contains("Pending MCP servers: srv"))
    }

    @Test
    fun `mcp call tool records server status transitions`() = runBlocking {
        McpServerStatusRegistry.DEFAULT.clearForTests()
        val live = JSONObject().apply {
            put("tools", JSONArray(listOf(descriptor("search"))))
        }.toString()
        val seenStates = mutableListOf<McpServerState?>()
        val cli = object {
            var calls = 0
            suspend fun run(
                @Suppress("UNUSED_PARAMETER") argv: List<String>,
                @Suppress("UNUSED_PARAMETER") timeoutSec: Int,
            ): ToolExecutionResult {
                seenStates += McpServerStatusRegistry.DEFAULT.status("srv")?.state
                calls++
                return if (calls == 1) {
                    ToolExecutionResult(live, true)
                } else {
                    ToolExecutionResult("HTTP 401 unauthorized", false)
                }
            }
        }
        McpCallTool.executeCore("""{"action":"tools","server":"srv"}""", "s1", null, cli::run)
        assertEquals(McpServerState.CONNECTED, McpServerStatusRegistry.DEFAULT.status("srv")?.state)
        McpToolCatalogCache.DEFAULT.clearAllForTests()
        McpCallTool.executeCore("""{"action":"tools","server":"srv"}""", "s1", null, cli::run)
        assertEquals(McpServerState.NEEDS_AUTH, McpServerStatusRegistry.DEFAULT.status("srv")?.state)
        assertEquals(listOf(McpServerState.PENDING, McpServerState.PENDING), seenStates)
    }
}
