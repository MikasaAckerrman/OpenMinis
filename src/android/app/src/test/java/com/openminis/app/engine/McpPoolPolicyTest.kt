package com.openminis.app.engine

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-31] Pool identity, recovery budget/terminal errors and bounded wait. */
class McpPoolPolicyTest {

    @Test
    fun `pool key separates sessions and workspaces safely`() {
        val base = McpPoolKey("session/one", "/var/minis/workspace")
        assertTrue(base.wireKey().all { it.isLetterOrDigit() || it in "._-" })
        assertEquals(base.wireKey(), McpPoolKey("session/one", "/var/minis/workspace").wireKey())
        assertNotEquals(base.wireKey(), McpPoolKey("session/two", "/var/minis/workspace").wireKey())
        assertNotEquals(base.wireKey(), McpPoolKey("session/one", "/other/workspace").wireKey())
        assertNotEquals(McpPoolKey("s1").wireKey(), McpPoolKey("s1", "w").wireKey())
    }

    @Test
    fun `recovery retries only reconnectable errors within the budget`() {
        val expired = McpRecoveryPolicy.parseCliError(
            """{"error":"session expired","code":"SESSION_EXPIRED"}""",
        )!!
        assertTrue(expired.retryable)
        assertFalse(expired.terminal)
        assertTrue(McpRecoveryPolicy.shouldRetry(expired, attempt = 1, codeAttempts = 0))
        assertFalse(McpRecoveryPolicy.shouldRetry(expired, attempt = 1, codeAttempts = 1))
        assertFalse(McpRecoveryPolicy.shouldRetry(expired, attempt = 5, codeAttempts = 0))

        for (code in listOf("TIMEOUT", "AUTH_REQUIRED", "CONNECTION_ERROR", "MCP_ERROR")) {
            val terminal = McpRecoveryPolicy.parseCliError(
                """{"error":"failed","code":"$code"}""",
            )!!
            assertFalse(code, terminal.retryable)
            assertTrue(code, terminal.terminal)
            assertFalse(code, McpRecoveryPolicy.shouldRetry(terminal, attempt = 1))
        }
        assertEquals(ToolErrorCode.TIMEOUT, McpRecoveryPolicy.toolErrorCode(
            McpRecoveryPolicy.parseCliError("""{"error":"slow","code":"TIMEOUT"}"""),
        ))
        assertNull(McpRecoveryPolicy.parseCliError("not json"))
    }

    @Test
    fun `connection closed retries twice and then stops`() {
        val error = McpRecoveryPolicy.parseCliError(
            """{"error":"socket closed","code":"CONNECTION_CLOSED"}""",
        )!!
        assertTrue(McpRecoveryPolicy.shouldRetry(error, attempt = 1, codeAttempts = 0))
        assertTrue(McpRecoveryPolicy.shouldRetry(error, attempt = 2, codeAttempts = 1))
        assertFalse(McpRecoveryPolicy.shouldRetry(error, attempt = 3, codeAttempts = 2))
    }

    @Test
    fun `bounded wait returns timed out while first caller runs`() = runBlocking {
        val latch = McpWaitLatch()
        val first = async {
            latch.run("k", timeoutMs = 500) {
                delay(120)
                "first"
            }
        }
        delay(20)
        val second = latch.run("k", timeoutMs = 20) { "second" }
        assertEquals(McpLatchResult.TimedOut, second)
        assertEquals("first", (first.await() as McpLatchResult.Done).value)
        val third = latch.run("k", timeoutMs = 100) { "third" }
        assertEquals("third", (third as McpLatchResult.Done).value)
    }

    @Test
    fun `failed first caller releases waiters and waiter runs afterwards`() = runBlocking {
        val latch = McpWaitLatch()
        val first = async {
            runCatching {
                latch.run<Unit>("k", timeoutMs = 500) { throw IllegalStateException("boom") }
            }
        }
        delay(20)
        val second = latch.run("k", timeoutMs = 500) { "after" }
        assertTrue(first.await().isFailure)
        assertEquals("after", (second as McpLatchResult.Done).value)
    }

    @Test
    fun `concurrent waiters share the owners in-flight result`() = runBlocking {
        val latch = McpWaitLatch()
        var runs = 0
        val first = async {
            latch.run("k", timeoutMs = 500) {
                runs += 1
                delay(80)
                "shared"
            }
        }
        delay(20)
        val second = latch.run("k", timeoutMs = 500) {
            runs += 1
            "second"
        }
        assertEquals("shared", (first.await() as McpLatchResult.Done).value)
        assertEquals("shared", (second as McpLatchResult.Done).value)
        assertEquals(1, runs)
    }

    @Test
    fun `owner call is bounded by its timeout`() = runBlocking {
        val latch = McpWaitLatch()
        var finished = false
        val result = latch.run("k", timeoutMs = 20) {
            delay(300)
            finished = true
            "late"
        }
        assertEquals(McpLatchResult.TimedOut, result)
        assertFalse(finished)
    }
}
