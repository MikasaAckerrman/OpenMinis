package com.openminis.app.data.repository

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [P-57] MCP server config knobs: isolation/protocol/timeout/alwaysLoad. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MCPRepositoryConfigTest {

    @Test
    fun `isolation protocol timeout alwaysLoad round-trip through servers json`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val dir = File(context.filesDir, "minis-global/mcp-servers")
        dir.mkdirs()
        val root = JSONObject().put(
            "mcpServers",
            JSONObject().put(
                "srv",
                JSONObject().apply {
                    put("url", "https://mcp.example.com")
                    put("enabled", true)
                    put("isolation", "session")
                    put("protocolVersion", "2025-06-18")
                    put("timeoutMs", 45_000L)
                    put("alwaysLoad", true)
                    put("oauth", JSONObject().put("mode", "dynamic"))
                },
            ).put(
                "legacy",
                JSONObject().apply {
                    put("url", "https://legacy.example.com")
                    put("isolation", "bogus")
                },
            ),
        )
        File(dir, "servers.json").writeText(root.toString())

        val repo = MCPRepository(context)
        val server = repo.servers.value.single { it.id == "srv" }
        assertEquals("session", server.isolation)
        assertEquals("2025-06-18", server.protocolVersion)
        assertEquals(45_000L, server.timeoutMs)
        assertEquals(true, server.alwaysLoad)
        assertEquals("dynamic", server.oauth?.mode)

        val exported = JSONObject(repo.exportServerJSON(server))
            .getJSONObject("mcpServers").getJSONObject("srv")
        assertEquals("session", exported.getString("isolation"))
        assertEquals("2025-06-18", exported.getString("protocolVersion"))
        assertEquals(45_000L, exported.getLong("timeoutMs"))
        assertTrue(exported.getBoolean("alwaysLoad"))
        assertEquals("dynamic", exported.getJSONObject("oauth").getString("mode"))

        val legacy = repo.servers.value.single { it.id == "legacy" }
        assertNull(legacy.isolation)
        assertNull(legacy.timeoutMs)
        assertNull(legacy.alwaysLoad)
    }
}
