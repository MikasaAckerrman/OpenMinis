package com.openminis.app.engine

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [B20-followup] The dynamic permit gate: the ceiling is re-read on every
 * acquire, DeviceGuard's shrink stops NEW admissions immediately, permits
 * already held are never revoked, and waiters are woken by release/ceiling
 * changes (no polling, no lost wakeup).
 */
class DynamicGateTest {

    @Test
    fun `under ceiling tryAcquire passes and releases cleanly`() {
        var ceiling = 2
        val gate = DynamicGate({ ceiling })
        assertTrue(gate.tryAcquire())
        assertTrue(gate.tryAcquire())
        assertFalse(gate.tryAcquire())
        gate.release()
        assertTrue(gate.tryAcquire())
        gate.release()
        gate.release()
        assertEquals(0, gate.activeCount())
    }

    @Test
    fun `shrinking the ceiling blocks new admissions but keeps holders`() {
        var ceiling = 2
        val gate = DynamicGate({ ceiling })
        assertTrue(gate.tryAcquire())
        assertTrue(gate.tryAcquire())
        // DeviceGuard clamps: the ceiling drops BELOW the active count.
        ceiling = 1
        assertFalse(
            "over-ceiling admission must be refused while holders run",
            gate.tryAcquire(),
        )
        assertEquals("holders are never revoked", 2, gate.activeCount())
        gate.release() // 2 -> 1 active; ceiling=1 so gate is still full
        assertFalse("still full at ceiling=1", gate.tryAcquire())
        gate.release() // 1 -> 0 active; ceiling=1 now has room
        assertTrue(gate.tryAcquire())
    }

    @Test
    fun `withPermit waits for the ceiling to open`() = runTest {
        val ceiling = 1
        val gate = DynamicGate({ ceiling })
        val done = mutableListOf<Int>()
        val jobs = listOf(
            async { gate.withPermit { delay(10); done.add(1) } },
            async { gate.withPermit { done.add(2) } },
        )
        // With ceiling=1, the second waiter completes only after the first releases.
        jobs.forEach { it.join() }
        assertEquals(listOf(1, 2), done)
    }

    @Test
    fun `ceiling increase wakes blocked waiters without polling`() = runTest {
        var ceiling = 1
        val gate = DynamicGate({ ceiling })
        assertTrue(gate.tryAcquire())
        val done = AtomicInteger(0)
        val releaseWaiters = CompletableDeferred<Unit>()
        val waiters = List(3) {
            launch {
                gate.withPermit {
                    done.incrementAndGet()
                    releaseWaiters.await()
                }
            }
        }
        delay(10) // virtual time: no polling ticks, waiters stay parked
        assertEquals("no waiter may pass the full ceiling", 0, done.get())

        ceiling = 3
        gate.notifyCeilingChanged()
        delay(10)
        assertEquals("two free slots admit two waiters immediately", 2, done.get())

        gate.release()
        delay(10)
        assertEquals("releasing the holder admits the third waiter", 3, done.get())
        releaseWaiters.complete(Unit)
        waiters.joinAll()
        assertEquals(0, gate.activeCount())
    }

    @Test
    fun `concurrent acquire release has no lost wakeup`() = runTest {
        val gate = DynamicGate({ 3 })
        val done = AtomicInteger(0)
        val workers = List(64) {
            launch {
                gate.withPermit {
                    done.incrementAndGet()
                    yield()
                }
            }
        }
        withTimeout(5_000) { workers.joinAll() }
        assertEquals(64, done.get())
        assertEquals(0, gate.activeCount())
    }

    @Test
    fun `over-ceiling waiter is cancellable`() = runTest {
        val gate = DynamicGate({ 1 })
        assertTrue(gate.tryAcquire())
        val job = launch { gate.withPermit { } }
        delay(20) // waiter parked on the signal
        job.cancel()
        job.join()
        assertEquals(
            "cancelled waiter holds no permit (the test's own one remains)",
            1, gate.activeCount(),
        )
        gate.release()
        assertEquals(0, gate.activeCount())
    }

    @Test
    fun `withPermit returns the block result`() = runTest {
        val gate = DynamicGate({ 2 })
        assertEquals("x", gate.withPermit { "x" })
    }
}
