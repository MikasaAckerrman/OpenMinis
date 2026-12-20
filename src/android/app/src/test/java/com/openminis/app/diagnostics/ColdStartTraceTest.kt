package com.openminis.app.diagnostics

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [P-38 / ZC-UP-029] Cold-start stage marks and the first-frame gate. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ColdStartTraceTest {

    @Before
    fun setUp() {
        ColdStartTrace.resetForTest()
    }

    @After
    fun tearDown() {
        ColdStartTrace.resetForTest()
    }

    @Test
    fun `stage marks are recorded with elapsed time from process start`() {
        ColdStartTrace.appCreateStart()
        ColdStartTrace.mark("monitors")
        ColdStartTrace.mark("coreRepos")
        ColdStartTrace.appCreateDone()
        val stages = ColdStartTrace.stageSnapshot()
        assertTrue(stages.containsKey("monitors"))
        assertTrue(stages.containsKey("coreRepos"))
        assertTrue(stages.containsKey("appInit"))
        assertTrue("mark order must be retained", stages.keys.indexOf("monitors") < stages.keys.indexOf("coreRepos"))
    }

    @Test
    fun `stage map is bounded`() {
        ColdStartTrace.appCreateStart()
        for (i in 0 until 64) {
            ColdStartTrace.mark("stage-$i")
        }
        assertTrue("stage map must stay bounded", ColdStartTrace.stageSnapshot().size <= 32)
    }

    @Test
    fun `first frame gate blocks until signalled and wakes waiters`() {
        val gate = ColdStartTrace.FirstFrameGate()
        assertFalse(gate.isSignalled())
        assertFalse("gate must time out before signal", gate.await(50))
        val waiterDone = CountDownLatch(1)
        val result = arrayOf(false)
        val waiter = Thread {
            result[0] = gate.await(2_000)
            waiterDone.countDown()
        }.apply { start() }
        Thread.sleep(20)
        assertFalse("waiter must still be blocked", waiterDone.await(20, TimeUnit.MILLISECONDS))
        gate.signal()
        assertTrue(waiterDone.await(1, TimeUnit.SECONDS))
        waiter.join(1_000)
        assertTrue("waiter must observe the signal", result[0])
        assertTrue(gate.isSignalled())
        assertTrue("later callers pass immediately", gate.await(0))
    }

    @Test
    fun `reset clears stages and gate state`() {
        ColdStartTrace.appCreateStart()
        ColdStartTrace.mark("stage")
        ColdStartTrace.resetForTest()
        assertEquals(emptyMap<String, Long>(), ColdStartTrace.stageSnapshot())
        assertFalse(ColdStartTrace.firstFrameObserved())
    }
}
