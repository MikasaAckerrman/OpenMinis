@file:Suppress("MagicNumber")

package com.openminis.app.engine

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-57] Safety hints, catalog staleness and per-server isolation helpers. */
class McpCatalogSafetyTest {

    private fun descriptor(name: String, annotations: JSONObject? = null): JSONObject =
        JSONObject().apply {
            put("name", name)
            put("description", "desc")
            put("inputSchema", JSONObject().put("type", "object"))
            annotations?.let { put("annotations", it) }
        }

    private fun snapshot(vararg tools: JSONObject): McpToolsSnapshot {
        val output = JSONObject().put("tools", JSONArray(tools.toList())).toString()
        return (McpLiveRecheck.parseToolsOutput(output) as McpToolsParseResult.Ok).snapshot
    }

    @Test
    fun `sanitized descriptors carry concurrentSafe from readOnly or idempotent`() {
        val snap = snapshot(
            descriptor("read", JSONObject().put("readOnlyHint", true)),
            descriptor("idem", JSONObject().put("idempotentHint", true)),
            descriptor("plain"),
        )
        val sanitized = McpDescriptorSanitizer.sanitize(snap)
        assertTrue(sanitized.getValue("read").concurrentSafe)
        assertTrue(sanitized.getValue("idem").concurrentSafe)
        assertTrue(sanitized.getValue("idem").idempotentHint == true)
        assertFalse(sanitized.getValue("plain").concurrentSafe)
    }

    @Test
    fun `idempotentHint changes descriptor digest`() {
        val plain = snapshot(descriptor("x")).tool("x")!!
        val idem = snapshot(
            descriptor("x", JSONObject().put("idempotentHint", true)),
        ).tool("x")!!
        assertNotEquals(plain.descriptorDigest, idem.descriptorDigest)
        assertEquals(true, idem.idempotentHint)
    }

    @Test
    fun `catalog staleness and entriesFor isolate pool keys`() {
        var now = 10_000L
        val cache = McpToolCatalogCache(clock = { now }, ttlMs = 60_000L)
        val key = McpPoolKey("s1", "/work")
        val other = McpPoolKey("s2", "/work")
        cache.put(key, "srv", snapshot(descriptor("a")), "raw", nowMs = now)
        assertEquals(setOf("srv"), cache.entriesFor(key).keys)
        assertTrue(cache.entriesFor(other).isEmpty())

        assertFalse(cache.isStale(key, "srv", nowMs = now, maxAgeMs = 1_000L))
        assertTrue(cache.isStale(key, "other", nowMs = now, maxAgeMs = 1_000L))
        now += 1_001L
        assertTrue(cache.isStale(key, "srv", nowMs = now, maxAgeMs = 1_000L))
        assertEquals(setOf("srv"), cache.staleServers(key, nowMs = now, maxAgeMs = 1_000L))
        assertNotNull(cache.get(key, "srv", nowMs = now))
        assertNull(cache.get(key, "srv", nowMs = now + 60_000L))
    }

    @Test
    fun `catalogOnly descriptor is destructive and not concurrent safe`() {
        val tool = snapshot(
            JSONObject().apply {
                put("name", "catalog")
                put("description", "desc")
                put("inputSchema", JSONObject().put("type", "object"))
                put("catalogOnly", true)
                put("annotations", JSONObject().put("readOnlyHint", true))
            },
        ).tool("catalog")!!
        assertTrue(tool.catalogOnly)
        assertEquals(McpToolClassification.DESTRUCTIVE, tool.classification)
        val sanitized = McpDescriptorSanitizer.sanitize(tool)
        assertTrue(sanitized.catalogOnly)
        assertEquals(McpToolClassification.DESTRUCTIVE, sanitized.classification)
        assertFalse(sanitized.concurrentSafe)
    }

    @Test
    fun `pool key forServer supports session and workspace isolation`() {
        val session = McpPoolKey.forServer("s1", "/work", "session")
        val workspace = McpPoolKey.forServer("s1", "/work", "workspace")
        val legacy = McpPoolKey.forServer("s1", "/work", null)
        assertEquals("s1", session.wireKey())
        assertTrue(workspace.wireKey().startsWith("s1-"))
        assertNotEquals(session.wireKey(), workspace.wireKey())
        assertEquals(McpPoolKey("s1", "/work").wireKey(), legacy.wireKey())
    }
}
