package com.openminis.app.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** [W2-30] The shared blocking-call pool the three providers now run on. */
class BlockingCallExecutorTest {

    @Test
    fun `tasks run on pooled daemon threads`() {
        val latch = CountDownLatch(2)
        val seen = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
        repeat(2) {
            BlockingCallExecutor.execute {
                seen += Thread.currentThread().name to Thread.currentThread().isDaemon
                latch.countDown()
            }
        }
        assertTrue("pool did not run both tasks", latch.await(5, TimeUnit.SECONDS))
        assertEquals(2, seen.size)
        assertTrue("unexpected thread names: $seen", seen.all { it.first.startsWith("llm-blocking-call") })
        assertTrue("pool threads must be daemon: $seen", seen.all { it.second })
    }

    @Test
    fun `a throwing task does not wedge the pool`() {
        val failed = CountDownLatch(1)
        val after = CountDownLatch(1)
        BlockingCallExecutor.execute { failed.countDown(); throw IllegalStateException("boom") }
        assertTrue(failed.await(5, TimeUnit.SECONDS))
        // A cached pool replaces a dead worker; the next task must still run.
        BlockingCallExecutor.execute { after.countDown() }
        assertTrue("pool stopped accepting work after a failure", after.await(5, TimeUnit.SECONDS))
    }
}
