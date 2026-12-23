package com.openminis.app.memory

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-44] FtsMemoryIndex.init became lazy: storing the context must touch no
 * file/DB, and the first concurrent use binds the engine exactly once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FtsLazyInitTest {

    private class FakeEngine : FtsMemoryIndex.SqliteEngine {
        @Volatile var closed = false

        override fun exec(sql: String, vararg binds: Any?) = Unit

        override fun <T> query(
            sql: String,
            binds: Array<out Any?>,
            map: (Array<Any?>) -> T,
        ): List<T> = emptyList()

        override fun close() {
            closed = true
        }
    }

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        FtsMemoryIndex.resetEngineForTest()
        File(File(context.filesDir, "minis-global"), "memory-fts").deleteRecursively()
    }

    @After
    fun tearDown() {
        FtsMemoryIndex.resetEngineForTest()
        File(File(context.filesDir, "minis-global"), "memory-fts").deleteRecursively()
    }

    @Test
    fun `init stores context only and concurrent first use binds once`() {
        val engine = FakeEngine()
        val calls = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val binderThread = AtomicReference<String?>()
        FtsMemoryIndex.binderForTest = {
            calls.incrementAndGet()
            binderThread.set(Thread.currentThread().name)
            entered.countDown()
            release.await(2, TimeUnit.SECONDS)
            engine
        }
        try {
            FtsMemoryIndex.init(context)
            assertEquals(0, calls.get())
            assertNull(FtsMemoryIndex.engineBound())
            val dbDir = File(File(context.filesDir, "minis-global"), "memory-fts")
            assertFalse("init must not create the FTS directory", dbDir.exists())

            val pool = Executors.newFixedThreadPool(8)
            val start = CountDownLatch(1)
            val done = CountDownLatch(8)
            val results = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
            repeat(8) {
                pool.execute {
                    try {
                        start.await()
                        results += FtsMemoryIndex.warmUp()
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue("first binder must start", entered.await(2, TimeUnit.SECONDS))
            release.countDown()
            assertTrue("all warmUp callers must finish", done.await(5, TimeUnit.SECONDS))
            pool.shutdownNow()
            assertEquals("engine cascade must run exactly once", 1, calls.get())
            assertEquals(8, results.size)
            assertTrue("every caller must observe a bound engine", results.all { it })
            assertNotNull(FtsMemoryIndex.engineBound())
            assertNotNull(binderThread.get())
        } finally {
            release.countDown()
            FtsMemoryIndex.resetEngineForTest()
        }
    }
}
