package com.openminis.app.engine

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-31][ZC-PP-035] Descriptor sanitization and bounded catalog cache. */
class McpToolCatalogCacheTest {

    private fun descriptorJson(configure: JSONObject.() -> Unit = {}): JSONObject =
        JSONObject().apply {
            put("name", "search")
            put("description", "search tool")
            put("inputSchema", JSONObject().put("type", "object"))
            configure()
        }

    private fun snapshot(vararg tools: JSONObject): McpToolsSnapshot {
        val output = JSONObject().apply {
            put("server", "srv")
            put("tools", JSONArray(tools.toList()))
        }.toString()
        val parsed = McpLiveRecheck.parseToolsOutput(output)
        return (parsed as McpToolsParseResult.Ok).snapshot
    }

    @Test
    fun `sanitizer bounds names descriptions metadata and timeouts`() {
        val snap = snapshot(
            descriptorJson {
                put("name", "bad name/with:chars")
                put("description", "line\u0007one " + "x".repeat(2000))
                put("timeoutMs", 9_999_999L)
                put("visibility", "ALWAYS")
                put("alwaysLoad", true)
                put("searchHint", "h".repeat(400))
            },
            descriptorJson {
                put("name", "short")
                put("timeoutSeconds", 400L)
                put("visibility", "weird")
            },
            descriptorJson {
                put("name", "negative")
                put("timeoutMs", -5L)
            },
        )
        val sanitized = McpDescriptorSanitizer.sanitize(snap)
        val dirty = sanitized.getValue("bad name/with:chars")
        assertTrue(dirty.safeName.all { it.isLetterOrDigit() || it in "_.-" })
        assertEquals(McpDescriptorSanitizer.MAX_TIMEOUT_MS, dirty.timeoutMs)
        assertEquals("always", dirty.visibility)
        assertTrue(dirty.alwaysLoad)
        assertEquals(McpDescriptorSanitizer.MAX_DESCRIPTION_CHARS, dirty.description.length)
        assertFalse(dirty.description.contains('\u0007'))
        assertEquals(McpDescriptorSanitizer.MAX_SEARCH_HINT_CHARS, dirty.searchHint!!.length)

        val second = sanitized.getValue("short")
        assertEquals(400_000L, second.timeoutMs)
        assertNull(second.visibility)
        assertNull(sanitized.getValue("negative").timeoutMs)
    }

    @Test
    fun `cache returns cloned snapshot and expires by ttl`() {
        var now = 10_000L
        val cache = McpToolCatalogCache(clock = { now }, ttlMs = 1_000L)
        val key = McpPoolKey("s1", "/work")
        val mutableTools = LinkedHashMap<String, McpToolDescriptor>()
        val snap = snapshot(descriptorJson())
        mutableTools.putAll(snap.tools)
        val copy = McpToolsSnapshot(mutableTools, snap.digest)
        cache.put(key, "srv", copy, "raw-output", nowMs = now)
        mutableTools.clear()

        val hit = cache.get(key, "srv", nowMs = now)
        assertNotNull(hit)
        assertEquals("raw-output", hit!!.rawOutput)
        assertNotNull(hit.snapshot.tool("search"))
        assertNotNull(hit.sanitized["search"])
        assertEquals(1, cache.size())
        assertTrue(cache.totalBytes() > 0)

        @Suppress("UNCHECKED_CAST")
        val delivered = hit.snapshot.tools as MutableMap<String, McpToolDescriptor>
        delivered.clear()
        assertNotNull(cache.get(key, "srv", nowMs = now)?.snapshot?.tool("search"))
        assertNotNull(cache.get(key, "srv", nowMs = now + 1_000L))
        assertNull(cache.get(key, "srv", nowMs = now + 1_001L))
        assertEquals(0, cache.size())
    }

    @Test
    fun `cache isolates pool keys and evicts stale entries`() {
        var now = 1_000L
        val cache = McpToolCatalogCache(clock = { now }, maxEntries = 2)
        val snap = snapshot(descriptorJson())
        val a = McpPoolKey("s1", "w1")
        val b = McpPoolKey("s1", "w2")
        cache.put(a, "srv", snap, "a")
        cache.put(b, "srv", snap, "b")
        assertNotNull(cache.get(a, "srv"))
        assertNotNull(cache.get(b, "srv"))
        assertNull(cache.get(McpPoolKey("s2", "w1"), "srv"))

        cache.put(McpPoolKey("s3", "w1"), "srv", snap, "c")
        assertNotNull(cache.get(b, "srv"))
        assertNotNull(cache.get(McpPoolKey("s3", "w1"), "srv"))
        assertNull(cache.get(a, "srv"))
        cache.invalidate(b, "srv")
        assertNull(cache.get(b, "srv"))
    }

    @Test
    fun `cache skips entries over byte budget and clears a session`() {
        val cache = McpToolCatalogCache(maxBytes = 150)
        val big = snapshot(descriptorJson { put("description", "d".repeat(300)) })
        cache.put(McpPoolKey("s1", "w"), "srv", big, "large")
        assertEquals(0, cache.size())
        cache.put(McpPoolKey("s1", "w"), "srv", snapshot(descriptorJson()), "")
        assertEquals(1, cache.size())
        cache.clearSession("s1")
        assertEquals(0, cache.size())
    }
}
