package com.openminis.app.engine

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-44] DeviceGuard.start registers the listener and reads initial thermal /
 * low-RAM state on a background thread. Permit gates and subagent spawns wait
 * via awaitInitialized/DeviceGuard before admitting the first worker.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DeviceGuardStartupTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() = DeviceGuard.resetForTest()

    @After
    fun tearDown() = DeviceGuard.resetForTest()

    @Test
    fun `initial thermal read runs off-main and awaitInitialized applies it first`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val readerThread = AtomicReference<String?>()
        DeviceGuard.stateReaderForTest = {
            readerThread.set(Thread.currentThread().name)
            entered.countDown()
            release.await(2, TimeUnit.SECONDS)
            4 to false // SEVERE, not low-RAM
        }
        DeviceGuard.start(context)
        assertTrue("background reader must start", entered.await(2, TimeUnit.SECONDS))
        assertNotEquals(Thread.currentThread().name, readerThread.get())
        assertTrue(readerThread.get()!!.startsWith("minis-device-guard"))
        assertEquals(
            "start must return before the initial read is applied",
            0,
            AgentConcurrency.thermalStatus,
        )
        val awaited = CountDownLatch(1)
        Thread {
            DeviceGuard.awaitInitialized()
            awaited.countDown()
        }.start()
        assertFalse(
            "awaitInitialized must wait for the background read",
            awaited.await(100, TimeUnit.MILLISECONDS),
        )
        release.countDown()
        assertTrue("awaitInitialized must finish after the read", awaited.await(2, TimeUnit.SECONDS))
        assertEquals(4, AgentConcurrency.thermalStatus)
        assertEquals(3, AgentConcurrency.thermalDivider)
    }

    @Test
    fun `permit gate waits for the initial clamp before admitting a worker`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        DeviceGuard.stateReaderForTest = {
            entered.countDown()
            release.await(2, TimeUnit.SECONDS)
            4 to false
        }
        DeviceGuard.start(context)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val gate = DynamicGate({ AgentConcurrency.parallel }, pollMs = 1L)
        val acquired = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        Thread {
            ok.set(gate.tryAcquire())
            acquired.countDown()
        }.start()
        assertFalse(
            "gate must not admit a worker before the thermal clamp is applied",
            acquired.await(100, TimeUnit.MILLISECONDS),
        )
        release.countDown()
        assertTrue(acquired.await(2, TimeUnit.SECONDS))
        assertTrue(ok.get())
        assertEquals(1, AgentConcurrency.parallel)
        assertFalse("SEVERE ceiling is one worker", gate.tryAcquire())
        gate.release()
    }
}
