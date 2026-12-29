@file:Suppress("MagicNumber")

package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-57] Per-tool MCP naming, exposure planner, budget and safety metadata. */
class McpToolSurfaceTest {

    private fun tool(
        name: String = "search",
        annotations: JSONObject? = null,
        extra: JSONObject.() -> Unit = {},
    ): JSONObject = JSONObject().apply {
        put("name", name)
        put("description", "tool $name")
        put("inputSchema", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().put("q", JSONObject().put("type", "string")))
            put("required", JSONArray(listOf("q")))
        })
        annotations?.let { put("annotations", it) }
        extra()
    }

    private fun snapshot(vararg tools: JSONObject): McpToolsSnapshot {
        val output = JSONObject().apply {
            put("server", "srv")
            put("tools", JSONArray(tools.toList()))
        }.toString()
        return (McpLiveRecheck.parseToolsOutput(output) as McpToolsParseResult.Ok).snapshot
    }

    @Test
    fun `naming sanitizes parts like ZCode`() {
        assertEquals("bad_name_with_chars", McpToolNaming.sanitizePart("bad name/with:chars"))
        assertEquals("a_b", McpToolNaming.sanitizePart("a  b"))
        assertEquals("unknown", McpToolNaming.sanitizePart(""))
        assertEquals("mcp__my_srv__my_tool", McpToolNaming.modelName("my srv", "my.tool"))
        assertTrue(McpToolNaming.isMcpToolName("mcp__srv__tool"))
        assertFalse(McpToolNaming.isMcpToolName("mcp"))
    }

    @Test
    fun `annotations drive readOnly destructive idempotent and concurrentSafe`() {
        val snap = snapshot(
            tool("read", JSONObject().put("readOnlyHint", true)),
            tool("idem", JSONObject().put("idempotentHint", true)),
            tool("unknown"),
            tool("destructive", JSONObject().put("destructiveHint", true)),
        )
        val tools = McpToolSurfacePlanner.exposedTools("srv", snap).associateBy { it.toolName }
        val read = tools.getValue("read")
        assertTrue(read.readOnly)
        assertFalse(read.destructive)
        assertTrue(read.concurrentSafe)
        assertEquals(McpToolClassification.READ_ONLY, read.classification)

        val idem = tools.getValue("idem")
        assertFalse(idem.readOnly)
        assertTrue(idem.idempotent)
        assertTrue(idem.concurrentSafe)
        assertFalse(idem.destructive)

        val unknown = tools.getValue("unknown")
        assertFalse(unknown.readOnly)
        assertFalse(unknown.concurrentSafe)
        assertTrue("missing annotations fail closed as destructive", unknown.destructive)

        val destructive = tools.getValue("destructive")
        assertTrue(destructive.destructive)
        assertFalse(destructive.readOnly)
    }

    @Test
    fun `alwaysLoad visibility and filters shape resident and deferred lists`() {
        val snap = snapshot(
            tool("pinned", extra = { put("alwaysLoad", true) }),
            tool("hidden", extra = { put("visibility", "hidden") }),
            tool("normal"),
        )
        val plan = McpToolSurfacePlanner.plan(mapOf("srv" to snap))
        assertEquals(listOf("pinned"), plan.resident.map { it.toolName })
        assertEquals(listOf("normal"), plan.deferred.map { it.toolName })
        assertTrue(plan.tools.none { it.toolName == "hidden" })

        val serverPinned = McpToolSurfacePlanner.plan(
            mapOf("srv" to snapshot(tool("normal"))),
            McpSurfaceOptions(serverAlwaysLoad = mapOf("SRV" to true)),
        )
        assertEquals(listOf("normal"), serverPinned.resident.map { it.toolName })
        assertTrue(serverPinned.deferred.isEmpty())

        val filtered = McpToolSurfacePlanner.exposedTools(
            "srv",
            snapshot(tool("one"), tool("two")),
            McpSurfaceOptions(
                allowedTools = listOf("srv/one"),
                disallowedTools = listOf("mcp__srv__two"),
            ),
        )
        assertEquals(listOf("one"), filtered.map { it.toolName })
    }

    @Test
    fun `budget comparison falls back to wrapper`() {
        val snap = snapshot(tool("one"), tool("two"))
        val roomy = McpToolSurfacePlanner.plan(
            mapOf("srv" to snap),
            McpSurfaceOptions(maxResidentTokens = 10_000, wrapperTokens = 300),
        )
        assertEquals(McpExposureMode.PER_TOOL, roomy.mode)
        assertTrue(roomy.estimatedFullCatalogTokens > 0)
        assertTrue(roomy.wrapperTokens == 300)

        val tight = McpToolSurfacePlanner.plan(
            mapOf("srv" to snap),
            McpSurfaceOptions(maxResidentTokens = 1, wrapperTokens = 300),
        )
        assertEquals(McpExposureMode.WRAPPER, tight.mode)
        assertNotNull(tight.reason)
        assertTrue(tight.reason!!.contains("budget"))

        val disabled = McpToolSurfacePlanner.plan(
            mapOf("srv" to snap),
            McpSurfaceOptions(perToolEnabled = false),
        )
        assertEquals(McpExposureMode.WRAPPER, disabled.mode)
    }

    @Test
    fun `definition carries raw schema and provider serializers keep nested shape`() {
        val schema = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("q", JSONObject().apply {
                    put("type", "string")
                    put("description", "query")
                    put("enum", JSONArray(listOf("a", "b")))
                })
                put("filter", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().put("limit", JSONObject().put("type", "integer")))
                })
            })
            put("required", JSONArray(listOf("q")))
            put("additionalProperties", false)
        }
        val descriptor = org.json.JSONObject().apply {
            put("name", "search")
            put("description", "desc")
            put("inputSchema", schema)
        }
        val snap = (McpLiveRecheck.parseToolsOutput(
            JSONObject().put("tools", JSONArray(listOf(descriptor))).toString(),
        ) as McpToolsParseResult.Ok).snapshot
        val exposed = McpToolSurfacePlanner.exposedTools("srv", snap).single()
        val def = McpToolSurfacePlanner.buildDefinition(exposed)

        assertEquals("mcp__srv__search", def.name)
        assertEquals(listOf("q"), def.required)
        assertEquals("string", def.parameters.getValue("q").type)
        assertEquals(listOf("a", "b"), def.parameters.getValue("q").enumValues)
        assertEquals("object", def.parameters.getValue("filter").type)
        val storedSchema = JSONObject(def.inputSchemaJson!!)
        assertFalse(storedSchema.getBoolean("additionalProperties"))
        assertEquals(
            "object",
            storedSchema.getJSONObject("properties").getJSONObject("filter").getString("type"),
        )

        val openAi = def.toOpenAIJson().getJSONObject("function").getJSONObject("parameters")
        assertFalse(openAi.getBoolean("additionalProperties"))
        assertEquals(
            "integer",
            openAi.getJSONObject("properties").getJSONObject("filter")
                .getJSONObject("properties").getJSONObject("limit").getString("type"),
        )
        val anthropic = def.toAnthropicJson().getJSONObject("input_schema")
        assertFalse(anthropic.getBoolean("additionalProperties"))
        val gemini = def.toGeminiJson().getJSONObject("parameters")
        assertEquals(
            "STRING",
            gemini.getJSONObject("properties").getJSONObject("q").getString("type"),
        )
        assertEquals(
            "OBJECT",
            gemini.getJSONObject("properties").getJSONObject("filter").getString("type"),
        )
    }

    @Test
    fun `default definition serialization is unchanged without raw schema`() {
        val def = AgentToolDefinition(
            name = "plain",
            description = "d",
            parameters = mapOf("x" to com.openminis.app.data.model.AgentToolParam("string", "x")),
            required = listOf("x"),
        )
        val params = def.toOpenAIJson().getJSONObject("function").getJSONObject("parameters")
        assertEquals("object", params.getString("type"))
        assertEquals("string", params.getJSONObject("properties").getJSONObject("x").getString("type"))
    }

    @Test
    fun `capabilities and scheduler honor annotations without blind parallelism`() {
        val snap = snapshot(
            tool("read", JSONObject().put("readOnlyHint", true)),
            tool("idem", JSONObject().put("idempotentHint", true)),
            tool("unknown"),
        )
        val tools = McpToolSurfacePlanner.exposedTools("srv", snap)
        val byName = tools.associateBy { it.toolName }
        val readCap = McpToolSurfacePlanner.capabilities(byName.getValue("read"))
        assertEquals(MutationKind.READ, readCap.mutation)
        assertEquals(ToolScheduler.Effect.READ, readCap.effect)
        assertTrue(readCap.readOnly)
        assertTrue(readCap.needsApproval)
        assertTrue(readCap.concurrentSafe)

        val idemCap = McpToolSurfacePlanner.capabilities(byName.getValue("idem"))
        assertEquals(ToolScheduler.Effect.WRITE, idemCap.effect)
        assertTrue(idemCap.concurrentSafe)
        assertTrue(idemCap.uniqueKeyPerCall)
        assertFalse(idemCap.destructive)

        val unknownCap = McpToolSurfacePlanner.capabilities(byName.getValue("unknown"))
        assertEquals(ToolScheduler.Effect.GLOBAL, unknownCap.effect)
        assertTrue(unknownCap.destructive)
        assertFalse(unknownCap.concurrentSafe)

        McpToolSurfacePlanner.registerCapabilities(tools)
        try {
            val scheduler = ToolScheduler()
            val calls = listOf(
                ToolScheduler.SchedCall("1", readCap.name, "{}"),
                ToolScheduler.SchedCall("2", readCap.name, "{}"),
                ToolScheduler.SchedCall("3", unknownCap.name, "{}"),
                ToolScheduler.SchedCall("4", idemCap.name, "{}"),
                ToolScheduler.SchedCall("5", idemCap.name, "{}"),
            )
            val waves = scheduler.plan(calls).map { wave -> wave.calls.map { it.id } }
            assertEquals(listOf("1", "2", "4", "5"), waves[0])
            assertEquals(listOf("3"), waves[1])
        } finally {
            ToolCapabilitiesCatalog.unregister(readCap.name)
            ToolCapabilitiesCatalog.unregister(idemCap.name)
            ToolCapabilitiesCatalog.unregister(unknownCap.name)
        }
    }

    @Test
    fun `wrapper call json routes a per-tool call through the mcp wrapper`() {
        val snap = snapshot(tool("search"))
        val exposed = McpToolSurfacePlanner.exposedTools("srv", snap).single()
        val wrapped = JSONObject(McpToolSurfacePlanner.wrapperCallJson(exposed, """{"q":"hi"}"""))
        assertEquals("call", wrapped.getString("action"))
        assertEquals("srv", wrapped.getString("server"))
        assertEquals("search", wrapped.getString("tool"))
        assertEquals("""{"q":"hi"}""", wrapped.getString("args"))
        val blank = JSONObject(McpToolSurfacePlanner.wrapperCallJson(exposed, "  "))
        assertEquals("{}", blank.getString("args"))
    }
}
