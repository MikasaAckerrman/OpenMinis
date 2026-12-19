package com.openminis.app.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-32 / ZC-RT-025] BG tracker backoff, event-first wait and restore. */
class BgTaskPolicyTest {

    @Test
    fun `backoff doubles from the base and caps at the maximum`() {
        assertEquals(250L, BgTaskPolicy.backoffDelayMs(0))
        assertEquals(500L, BgTaskPolicy.backoffDelayMs(1))
        assertEquals(1_000L, BgTaskPolicy.backoffDelayMs(2))
        assertEquals(2_000L, BgTaskPolicy.backoffDelayMs(3))
        assertEquals(4_000L, BgTaskPolicy.backoffDelayMs(4))
        assertEquals(8_000L, BgTaskPolicy.backoffDelayMs(5))
        assertEquals(8_000L, BgTaskPolicy.backoffDelayMs(50))
        assertEquals(250L, BgTaskPolicy.backoffDelayMs(-3))
    }

    @Test
    fun `terminal states are recognised`() {
        for (s in listOf("DONE", "FAILED", "TIMEOUT", "KILLED", "LOST")) {
            assertTrue(s, BgTaskPolicy.isTerminal(s))
        }
        assertFalse(BgTaskPolicy.isTerminal("RUNNING"))
    }

    @Test
    fun `awaitTerminal returns true immediately when already terminal`() = runTest {
        var awaited = false
        val ok = BgTaskPolicy.awaitTerminal(
            isTerminal = { true },
            awaitEvent = { awaited = true },
            timeoutMs = 5_000,
        )
        assertTrue(ok)
        assertFalse(awaited)
    }

    @Test
    fun `event-first wait wakes on the completion event`() = runTest {
        val event = CompletableDeferred<Unit>()
        var done = false
        val waiting = async {
            BgTaskPolicy.awaitTerminal(
                isTerminal = { done },
                awaitEvent = { event.await() },
                timeoutMs = 5_000,
            )
        }
        // Let the waiter suspend on the event, then fire it once.
        kotlinx.coroutines.yield()
        done = true
        event.complete(Unit)
        assertTrue(waiting.await())
    }

    @Test
    fun `missed event falls back to bounded backoff polling`() = runTest {
        var checks = 0
        var done = false
        val ok = BgTaskPolicy.awaitTerminal(
            isTerminal = {
                checks++
                if (checks >= 4) done = true
                done
            },
            awaitEvent = { CompletableDeferred<Unit>().await() },
            timeoutMs = 10_000,
        )
        assertTrue(ok)
        assertEquals(4, checks)
    }

    @Test
    fun `timeout returns false when the task never becomes terminal`() = runTest {
        val ok = BgTaskPolicy.awaitTerminal(
            isTerminal = { false },
            awaitEvent = { CompletableDeferred<Unit>().await() },
            timeoutMs = 100,
        )
        assertFalse(ok)
    }

    @Test
    fun `snapshots roundtrip through json`() {
        val snaps = listOf(
            BgTaskPolicy.Snapshot(
                id = "t1", sessionId = "s1", command = "sleep 1",
                startedAtMs = 123L, state = "RUNNING", exitCode = null,
                guestLogPath = "/var/minis/workspace/.bg/t1.log",
                hostLogPath = "/data/t1.log",
            ),
            BgTaskPolicy.Snapshot(
                id = "t2", sessionId = "s1", command = "echo hi",
                startedAtMs = 124L, state = "DONE", exitCode = 0,
                guestLogPath = "/var/minis/workspace/.bg/t2.log",
                hostLogPath = "/data/t2.log",
            ),
        )
        val decoded = BgTaskPolicy.decodeSnapshots(BgTaskPolicy.encodeSnapshots(snaps))
        assertEquals(snaps, decoded)
    }

    @Test
    fun `restore turns RUNNING into LOST and keeps terminal rows`() {
        val snaps = listOf(
            BgTaskPolicy.Snapshot("a", "s", "cmd-a", 1L, "RUNNING", null, "g", "h"),
            BgTaskPolicy.Snapshot("b", "s", "cmd-b", 2L, "DONE", 0, "g", "h"),
            BgTaskPolicy.Snapshot("c", "s", "cmd-c", 3L, "FAILED", 2, "g", "h"),
        )
        val restored = BgTaskPolicy.restoreSnapshots(snaps)
        assertEquals("LOST", restored[0].state)
        assertEquals(null, restored[0].exitCode)
        assertEquals("DONE", restored[1].state)
        assertEquals(0, restored[1].exitCode)
        assertEquals("FAILED", restored[2].state)
    }

    @Test
    fun `malformed snapshot json is ignored`() {
        assertTrue(BgTaskPolicy.decodeSnapshots(null).isEmpty())
        assertTrue(BgTaskPolicy.decodeSnapshots("{bad").isEmpty())
    }
}
