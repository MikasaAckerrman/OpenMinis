@file:Suppress("MagicNumber")

package com.openminis.app.engine

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-57] WaitForMcpServers classification and bounded wait registry. */
class McpServerWaitTest {

    private fun status(name: String, state: McpServerState) = McpServerStatus(name, state)

    @Test
    fun `classify groups states and ready requires no pending failed auth or disabled`() {
        val statuses = listOf(
            status("ok", McpServerState.CONNECTED),
            status("wait", McpServerState.PENDING),
            status("bad", McpServerState.FAILED),
            status("auth", McpServerState.NEEDS_AUTH),
            status("off", McpServerState.DISABLED),
        )
        val outcome = McpServerWaitEngine.classify(statuses, null)
        assertFalse(outcome.ready)
        assertEquals(listOf("ok"), outcome.connected)
        assertEquals(listOf("wait"), outcome.stillPending)
        assertEquals(listOf("bad"), outcome.failed)
        assertEquals(listOf("auth"), outcome.needsAuth)
        assertEquals(listOf("off"), outcome.disabled)

        val ready = McpServerWaitEngine.classify(
            listOf(status("ok", McpServerState.CONNECTED)),
            listOf("OK"),
        )
        assertTrue(ready.ready)
        assertEquals(listOf("ok"), ready.connected)

        val unknown = McpServerWaitEngine.classify(statuses, listOf("ghost"))
        assertEquals(listOf("ghost"), unknown.unknown)
        assertFalse(unknown.ready)
    }

    @Test
    fun `wait returns when pending server connects`() = runBlocking {
        val registry = McpServerStatusRegistry()
        registry.setStatus("slow", McpServerState.PENDING)
        val waiter = async { registry.waitFor(listOf("slow"), 2_000) }
        yield()
        registry.setStatus("slow", McpServerState.CONNECTED)
        val outcome = waiter.await()
        assertTrue(outcome.ready)
        assertEquals(listOf("slow"), outcome.connected)
        assertTrue(outcome.stillPending.isEmpty())
    }

    @Test
    fun `wait times out and reports still pending without creating connections`() = runBlocking {
        val registry = McpServerStatusRegistry()
        registry.setStatus("slow", McpServerState.PENDING)
        val outcome = registry.waitFor(listOf("slow"), 25)
        assertFalse(outcome.ready)
        assertEquals(listOf("slow"), outcome.stillPending)
        assertEquals(McpServerState.PENDING, registry.status("slow")?.state)
    }

    @Test
    fun `registry maps runner outcomes to auth failure and connected`() {
        val registry = McpServerStatusRegistry()
        registry.recordResult("srv", true, "ok")
        assertEquals(McpServerState.CONNECTED, registry.status("srv")?.state)
        registry.recordResult("srv", false, "HTTP 401 unauthorized")
        assertEquals(McpServerState.NEEDS_AUTH, registry.status("srv")?.state)
        registry.recordResult("srv", false, "connection closed")
        assertEquals(McpServerState.FAILED, registry.status("srv")?.state)
        registry.setStatus("off", McpServerState.DISABLED)
        registry.recordResult("off", false, "Server 'off' is disabled in the MCP settings")
        assertEquals(McpServerState.DISABLED, registry.status("off")?.state)
        registry.clearForTests()
        assertTrue(registry.snapshot().isEmpty())
    }

    @Test
    fun `wait with no requested servers waits for every pending server`() = runBlocking {
        val registry = McpServerStatusRegistry()
        registry.setStatus("a", McpServerState.PENDING)
        registry.setStatus("b", McpServerState.CONNECTED)
        val waiter = async { registry.waitFor(null, 2_000) }
        yield()
        delay(5)
        registry.setStatus("a", McpServerState.CONNECTED)
        val outcome = waiter.await()
        assertTrue(outcome.ready)
        assertEquals(listOf("a", "b"), outcome.connected.sorted())
    }
}
