package com.openminis.app.engine

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-31] Pool identity, recovery budget/terminal errors and bounded wait. */
@OptIn(ExperimentalCoroutinesApi::class)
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
    fun `bounded wait returns timed out while first caller runs`() = runTest {
        val scheduler = testScheduler
        val latch = McpWaitLatch(clock = { scheduler.currentTime })
        val first = async {
            latch.run("k", timeoutMs = 500) {
                delay(120)
                "first"
            }
        }
        delay(20)
        val second = latch.run("k", timeoutMs = 20) { "second" }
        assertEquals(McpLatchResult.TimedOut, second)
        assertTrue(first.isActive)
        assertEquals("first", (first.await() as McpLatchResult.Done).value)
        val third = latch.run("k", timeoutMs = 100) { "third" }
        assertEquals("third", (third as McpLatchResult.Done).value)
    }

    @Test
    fun `failed owner releases waiter and waiter runs its own block`() = runTest {
        val scheduler = testScheduler
        val latch = McpWaitLatch(clock = { scheduler.currentTime })
        val order = mutableListOf<String>()
        val first = async {
            runCatching {
                latch.run<Unit>("k", timeoutMs = 500) {
                    order += "owner"
                    delay(60)
                    error("boom")
                }
            }
        }
        delay(20)
        val second = async {
            latch.run("k", timeoutMs = 500) {
                order += "waiter"
                "after"
            }
        }
        delay(20)
        assertTrue(first.await().isFailure)
        assertEquals("after", (second.await() as McpLatchResult.Done).value)
        assertEquals(listOf("owner", "waiter"), order)
    }

    @Test
    fun `concurrent callers serialize and each runs its own block`() = runTest {
        val scheduler = testScheduler
        val latch = McpWaitLatch(clock = { scheduler.currentTime })
        val order = mutableListOf<String>()
        val first = async {
            latch.run("k", timeoutMs = 500) {
                order += "first-start"
                delay(60)
                order += "first-end"
                "first"
            }
        }
        delay(20)
        val second = async {
            latch.run("k", timeoutMs = 500) {
                order += "second"
                "second"
            }
        }
        assertEquals("first", (first.await() as McpLatchResult.Done).value)
        assertEquals("second", (second.await() as McpLatchResult.Done).value)
        assertEquals(listOf("first-start", "first-end", "second"), order)
    }

    @Test
    fun `cancelled owner releases waiter and waiter runs its own block`() = runTest {
        val scheduler = testScheduler
        val latch = McpWaitLatch(clock = { scheduler.currentTime })
        val owner = async {
            latch.run("k", timeoutMs = 500) {
                awaitCancellation()
            }
        }
        delay(20)
        val waiter = async {
            latch.run("k", timeoutMs = 500) { "waiter-result" }
        }
        delay(20)
        owner.cancelAndJoin()
        assertTrue(owner.isCancelled)
        assertEquals("waiter-result", (waiter.await() as McpLatchResult.Done).value)
    }

    @Test
    fun `waiter runs its own block past its wait deadline once it acquires the gate`() = runTest {
        val scheduler = testScheduler
        val latch = McpWaitLatch(clock = { scheduler.currentTime })
        val order = mutableListOf<String>()
        val owner = async {
            latch.run("k", timeoutMs = 500) {
                order += "owner-start"
                delay(200)
                order += "owner-end"
                "owner"
            }
        }
        delay(20)
        val waiter = async {
            latch.run("k", timeoutMs = 300) {
                order += "waiter"
                delay(1_000)
                "waiter"
            }
        }
        assertEquals("owner", (owner.await() as McpLatchResult.Done).value)
        assertEquals("waiter", (waiter.await() as McpLatchResult.Done).value)
        assertEquals(listOf("owner-start", "owner-end", "waiter"), order)
        assertEquals(1_200L, scheduler.currentTime)
    }

    @Test
    fun `owner block is not cut by the wait timeout`() = runTest {
        val scheduler = testScheduler
        val latch = McpWaitLatch(clock = { scheduler.currentTime })
        var finished = false
        val result = latch.run("k", timeoutMs = 20) {
            delay(300)
            finished = true
            "late"
        }
        assertEquals("late", (result as McpLatchResult.Done).value)
        assertTrue(finished)
        assertEquals(300L, scheduler.currentTime)
    }
}
