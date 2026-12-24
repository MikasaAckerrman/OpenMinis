package com.openminis.app.engine

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [P-26][ZC-RT-022] MCP live descriptor guard: schema/classification
 * comparison, per-session baseline, and argument validation without a guest.
 */
class McpLiveRecheckTest {

    @Before
    fun setUp() {
        McpLiveRecheck.clearAllForTests()
    }

    @After
    fun tearDown() {
        McpLiveRecheck.clearAllForTests()
    }

    private fun schema(extra: String = ""): JSONObject = JSONObject(
        """{"type":"object","properties":{"q":{"type":"string"},"limit":{"type":"integer"}}$extra,"required":["q"]}""",
    )

    private fun descriptor(
        name: String = "search",
        inputSchema: JSONObject = schema(),
        readOnlyHint: Boolean? = null,
        destructiveHint: Boolean? = null,
    ): JSONObject {
        val annotations = JSONObject()
        if (readOnlyHint != null) annotations.put("readOnlyHint", readOnlyHint)
        if (destructiveHint != null) annotations.put("destructiveHint", destructiveHint)
        return JSONObject().apply {
            put("name", name)
            put("description", "tool $name")
            put("inputSchema", inputSchema)
            if (annotations.length() > 0) put("annotations", annotations)
        }
    }

    private fun output(vararg tools: JSONObject): String = JSONObject().apply {
        put("server", "srv")
        put("tools", JSONArray(tools.toList()))
        put("count", tools.size)
    }.toString()

    private fun parse(output: String): McpToolsSnapshot {
        val result = McpLiveRecheck.parseToolsOutput(output)
        assertTrue("expected parse ok, got $result", result is McpToolsParseResult.Ok)
        return (result as McpToolsParseResult.Ok).snapshot
    }

    @Test
    fun `descriptor digest tracks schema and classification changes`() {
        val a = parse(output(descriptor(readOnlyHint = true))).tool("search")!!
        val same = parse(output(descriptor(readOnlyHint = true))).tool("search")!!
        assertEquals(McpToolClassification.READ_ONLY, a.classification)
        assertEquals(a.schemaDigest, same.schemaDigest)
        assertEquals(a.descriptorDigest, same.descriptorDigest)

        val changedSchema = parse(
            output(descriptor(inputSchema = schema(""","additionalProperties":false"""), readOnlyHint = true)),
        ).tool("search")!!
        assertNotEquals(a.schemaDigest, changedSchema.schemaDigest)
        assertNotEquals(a.descriptorDigest, changedSchema.descriptorDigest)

        val changedClass = parse(output(descriptor(destructiveHint = true))).tool("search")!!
        assertEquals(McpToolClassification.DESTRUCTIVE, changedClass.classification)
        assertEquals(a.schemaDigest, changedClass.schemaDigest)
        assertNotEquals(a.descriptorDigest, changedClass.descriptorDigest)
    }

    @Test
    fun `first live call records baseline and unchanged call is allowed`() {
        val live = output(descriptor())
        val first = McpLiveRecheck.verifyCall("s1", "srv", "search", live, """{"q":"hi"}""")
        assertTrue(first is McpRecheckDecision.Allowed)
        assertTrue((first as McpRecheckDecision.Allowed).baselineCreated)
        assertEquals(parse(live).digest, McpLiveRecheck.recordedDigest("s1", "srv"))

        val second = McpLiveRecheck.verifyCall("s1", "srv", "search", live, """{"q":"hi"}""")
        assertTrue(second is McpRecheckDecision.Allowed)
        assertFalse((second as McpRecheckDecision.Allowed).baselineCreated)
    }

    @Test
    fun `changed schema blocks call until tools action refreshes snapshot`() {
        val baseline = parse(output(descriptor()))
        McpLiveRecheck.recordTools("s1", "srv", baseline)
        val changed = output(descriptor(inputSchema = schema(""","additionalProperties":false""")))
        val blocked = McpLiveRecheck.verifyCall("s1", "srv", "search", changed, """{"q":"hi"}""")
        assertTrue(blocked is McpRecheckDecision.Blocked)
        val reason = (blocked as McpRecheckDecision.Blocked).reason
        assertTrue(reason.contains("input schema changed"))
        assertTrue(reason.contains("was not called"))
        assertEquals(baseline.digest, McpLiveRecheck.recordedDigest("s1", "srv"))

        McpLiveRecheck.recordTools("s1", "srv", parse(changed))
        val allowed = McpLiveRecheck.verifyCall("s1", "srv", "search", changed, """{"q":"hi"}""")
        assertTrue(allowed is McpRecheckDecision.Allowed)
    }

    @Test
    fun `changed classification blocks call with the same schema`() {
        val baseline = parse(output(descriptor()))
        McpLiveRecheck.recordTools("s1", "srv", baseline)
        val live = output(descriptor(readOnlyHint = true))
        val decision = McpLiveRecheck.verifyCall("s1", "srv", "search", live, """{"q":"hi"}""")
        assertTrue(decision is McpRecheckDecision.Blocked)
        assertTrue((decision as McpRecheckDecision.Blocked).reason.contains("classification"))
    }

    @Test
    fun `argument validation blocks missing required or wrong type`() {
        val snapshot = parse(output(descriptor()))
        McpLiveRecheck.recordTools("s1", "srv", snapshot)
        val live = output(descriptor())
        val missing = McpLiveRecheck.verifyCall("s1", "srv", "search", live, "{}")
        assertTrue(missing is McpRecheckDecision.Blocked)
        assertTrue((missing as McpRecheckDecision.Blocked).reason.contains("missing required"))

        val wrongType = McpLiveRecheck.verifyCall("s1", "srv", "search", live, """{"q":5}""")
        assertTrue(wrongType is McpRecheckDecision.Blocked)
        assertTrue((wrongType as McpRecheckDecision.Blocked).reason.contains("must be string"))
    }

    @Test
    fun `missing tool or malformed live output blocks call`() {
        val snapshot = parse(output(descriptor()))
        McpLiveRecheck.recordTools("s1", "srv", snapshot)
        val removed = McpLiveRecheck.verifyCall(
            "s1", "srv", "search", output(descriptor(name = "other")), """{"q":"hi"}""",
        )
        assertTrue(removed is McpRecheckDecision.Blocked)
        assertTrue((removed as McpRecheckDecision.Blocked).reason.contains("no longer advertised"))

        val malformed = McpLiveRecheck.verifyCall("s1", "srv", "search", "not json", """{"q":"hi"}""")
        assertTrue(malformed is McpRecheckDecision.Blocked)
        assertTrue((malformed as McpRecheckDecision.Blocked).reason.contains("live descriptor check failed"))
    }

    @Test
    fun `sessions keep independent baselines`() {
        val a = parse(output(descriptor()))
        val b = parse(output(descriptor(readOnlyHint = true)))
        McpLiveRecheck.recordTools("s1", "srv", a)
        McpLiveRecheck.recordTools("s2", "srv", b)
        assertTrue(
            McpLiveRecheck.verifyCall("s1", "srv", "search", output(descriptor()), """{"q":"x"}""")
                is McpRecheckDecision.Allowed,
        )
        assertTrue(
            McpLiveRecheck.verifyCall("s2", "srv", "search", output(descriptor(readOnlyHint = true)), """{"q":"x"}""")
                is McpRecheckDecision.Allowed,
        )
    }

    @Test
    fun `clearSession removes only that session`() {
        val snapshot = parse(output(descriptor()))
        McpLiveRecheck.recordTools("s1", "srv", snapshot)
        McpLiveRecheck.recordTools("s2", "srv", snapshot)
        McpLiveRecheck.clearSession("s1")
        assertNull(McpLiveRecheck.recordedDigest("s1", "srv"))
        assertEquals(snapshot.digest, McpLiveRecheck.recordedDigest("s2", "srv"))
    }

    @Test
    fun `baselines expire by ttl and lazily recreate on verify`() {
        var now = 1_000L
        McpLiveRecheck.clockForTest = { now }
        val snapshot = parse(output(descriptor()))
        McpLiveRecheck.recordTools("s1", "srv", snapshot)
        assertEquals(snapshot.digest, McpLiveRecheck.recordedDigest("s1", "srv"))

        now += McpLiveRecheck.TTL_MS + 1
        assertNull(McpLiveRecheck.recordedDigest("s1", "srv"))
        val decision = McpLiveRecheck.verifyCall(
            "s1", "srv", "search", output(descriptor()), """{"q":"x"}""",
        )
        assertTrue(decision is McpRecheckDecision.Allowed)
        assertTrue("expired baseline must be recreated", (decision as McpRecheckDecision.Allowed).baselineCreated)
    }

    @Test
    fun `session map is bounded with lru eviction`() {
        var now = 1_000L
        McpLiveRecheck.clockForTest = { now }
        val snapshot = parse(output(descriptor()))
        for (i in 0 until McpLiveRecheck.MAX_SESSIONS) {
            now += 10L
            McpLiveRecheck.recordTools("s$i", "srv", snapshot)
        }
        // Touch s0 so s1 becomes the least-recently-used session.
        assertEquals(snapshot.digest, McpLiveRecheck.recordedDigest("s0", "srv"))
        now += 10L
        McpLiveRecheck.recordTools("new", "srv", snapshot)
        assertEquals(McpLiveRecheck.MAX_SESSIONS, McpLiveRecheck.sessionCountForTest())
        assertNull("least-recently-used session must be evicted", McpLiveRecheck.recordedDigest("s1", "srv"))
        assertEquals(snapshot.digest, McpLiveRecheck.recordedDigest("s0", "srv"))
    }

    @Test
    fun `per-session server map is bounded with lru eviction`() {
        val snapshot = parse(output(descriptor()))
        for (i in 0..McpLiveRecheck.MAX_SERVERS_PER_SESSION) {
            McpLiveRecheck.recordTools("s1", "srv$i", snapshot)
        }
        assertEquals(
            McpLiveRecheck.MAX_SERVERS_PER_SESSION,
            McpLiveRecheck.serverCountForTest("s1"),
        )
        assertNull(McpLiveRecheck.recordedDigest("s1", "srv0"))
        assertEquals(snapshot.digest, McpLiveRecheck.recordedDigest("s1", "srv16"))
    }
}
