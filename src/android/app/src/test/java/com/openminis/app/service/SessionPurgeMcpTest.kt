package com.openminis.app.service

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.engine.McpLiveRecheck
import com.openminis.app.engine.McpPoolKey
import com.openminis.app.engine.McpToolCatalogCache
import com.openminis.app.engine.McpToolsParseResult
import com.openminis.app.engine.McpToolsSnapshot
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-48] Deleting a session must drop its MCP live-descriptor baseline and
 * catalog cache entries; another session's entries must survive.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SessionPurgeMcpTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        McpLiveRecheck.clearAllForTests()
        McpToolCatalogCache.clearAllForTests()
    }

    @After
    fun tearDown() {
        McpLiveRecheck.clearAllForTests()
        McpToolCatalogCache.clearAllForTests()
    }

    private fun snapshot(): McpToolsSnapshot {
        val output = JSONObject().apply {
            put("server", "srv")
            put(
                "tools",
                JSONArray(
                    listOf(
                        JSONObject().apply {
                            put("name", "search")
                            put("description", "search tool")
                            put("inputSchema", JSONObject().put("type", "object"))
                        },
                    ),
                ),
            )
        }.toString()
        val parsed = McpLiveRecheck.parseToolsOutput(output)
        return (parsed as McpToolsParseResult.Ok).snapshot
    }

    @Test
    fun `purge clears live recheck and catalog cache for that session only`() {
        val snap = snapshot()
        McpLiveRecheck.recordTools("s1", "srv", snap)
        McpLiveRecheck.recordTools("s2", "srv", snap)
        val key1 = McpPoolKey("s1", "/work")
        val key2 = McpPoolKey("s2", "/work")
        McpToolCatalogCache.DEFAULT.put(key1, "srv", snap, "raw-s1")
        McpToolCatalogCache.DEFAULT.put(key2, "srv", snap, "raw-s2")

        SessionPurge.purge(context, "s1")

        assertNull(McpLiveRecheck.recordedDigest("s1", "srv"))
        assertEquals(snap.digest, McpLiveRecheck.recordedDigest("s2", "srv"))
        assertNull(McpToolCatalogCache.DEFAULT.get(key1, "srv"))
        assertNotNull(McpToolCatalogCache.DEFAULT.get(key2, "srv"))
    }
}
