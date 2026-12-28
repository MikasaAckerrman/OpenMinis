@file:Suppress("MagicNumber")

package com.openminis.app.engine

import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [P-54] Live catalog: watcher debounce, rescan/flush, probe-on-miss, registry. */
@OptIn(ExperimentalCoroutinesApi::class)
class SkillCatalogLiveTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeWatcher : SkillCatalogWatcher {
        @Volatile
        var listener: (() -> Unit)? = null
        var starts = 0
        var closes = 0

        override fun start(onChange: () -> Unit): AutoCloseable {
            starts++
            listener = onChange
            return AutoCloseable { closes++ }
        }

        fun fire() {
            listener?.invoke()
        }
    }

    private fun writeSkill(root: File, id: String, name: String): File {
        val dir = File(root, id).also { it.mkdirs() }
        val file = File(dir, "SKILL.md")
        file.writeText("---\nname: $name\ndescription: $name desc\n---\nbody of $name")
        return file
    }

    private fun root(dir: File): SkillRoot = SkillRoot(
        path = dir.absolutePath,
        scope = SkillScope.USER,
        source = SkillSource.MINIS,
        priority = 5,
        guestPath = "/var/minis/skills",
    )

    private fun metadata(name: String): SkillMetadata = SkillMetadata(
        name = name,
        id = name.lowercase(Locale.ROOT),
        description = "$name desc",
        path = "/var/minis/skills/${name.lowercase(Locale.ROOT)}/SKILL.md",
        directory = "/var/minis/skills/${name.lowercase(Locale.ROOT)}",
        rootPath = "/var/minis/skills",
        hostPath = "/host/$name/SKILL.md",
        hostDirectory = "/host/$name",
        scope = SkillScope.USER,
        source = SkillSource.MINIS,
    )

    @Test
    fun `late initial scan does not overwrite newer refresh`() = runBlocking {
        val dir = File(tmp.root, "skills").also { it.mkdirs() }
        val initialStarted = CountDownLatch(1)
        val refreshStarted = CountDownLatch(1)
        val releaseInitial = CountDownLatch(1)
        val calls = AtomicInteger()
        val watcher = FakeWatcher()
        val catalogRef = AtomicReference<LiveSkillCatalog?>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val builder = thread {
            catalogRef.set(
                LiveSkillCatalog(
                    roots = listOf(root(dir)),
                    watcher = watcher,
                    debounceMs = 0,
                    scanner = { _, _ ->
                        if (calls.incrementAndGet() == 1) {
                            initialStarted.countDown()
                            releaseInitial.await(5, TimeUnit.SECONDS)
                            SkillLoadOutcome(listOf(metadata("Old")), emptyList(), 1)
                        } else {
                            refreshStarted.countDown()
                            SkillLoadOutcome(listOf(metadata("New")), emptyList(), 1)
                        }
                    },
                    scope = scope,
                    ioDispatcher = Dispatchers.Default,
                ),
            )
        }
        try {
            assertTrue(initialStarted.await(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (watcher.listener == null && System.nanoTime() < deadline) delay(1)
            watcher.fire()
            assertTrue(refreshStarted.await(5, TimeUnit.SECONDS))
            delay(200)
            releaseInitial.countDown()
            builder.join(5_000)
            val catalog = catalogRef.get() ?: error("catalog was not constructed")
            assertEquals(listOf("New"), catalog.currentCatalog().skills.map { it.name })
            assertEquals(1, catalog.scanCount)
            catalog.close()
        } finally {
            releaseInitial.countDown()
            builder.join(1_000)
            catalogRef.get()?.close()
        }
    }

    @Test
    fun `failed initial scan keeps empty snapshot and is not counted`() = runTest {
        val dir = File(tmp.root, "skills").also { it.mkdirs() }
        val catalog = LiveSkillCatalog(
            roots = listOf(root(dir)),
            watcher = FakeWatcher(),
            scanner = { _, _ -> throw IllegalStateException("boom") },
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        assertTrue(catalog.currentCatalog().skills.isEmpty())
        assertEquals(0, catalog.scanCount)
        catalog.close()
    }

    @Test
    fun `cancelled flush returns promptly and background scan updates snapshot`() = runBlocking {
        val dir = File(tmp.root, "skills").also { it.mkdirs() }
        writeSkill(dir, "alpha", "Alpha")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val catalog = LiveSkillCatalog(
            roots = listOf(root(dir)),
            watcher = FakeWatcher(),
            scanner = { roots, disabled ->
                if (calls.incrementAndGet() == 1) {
                    SkillCatalogScanner.discover(roots, disabled)
                } else {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    SkillLoadOutcome(listOf(metadata("Beta")), emptyList(), 1)
                }
            },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            ioDispatcher = Dispatchers.IO,
        )
        val fallback = thread {
            try {
                if (!release.await(1, TimeUnit.SECONDS)) release.countDown()
            } catch (_: InterruptedException) {
                release.countDown()
            }
        }
        try {
            assertEquals(listOf("Alpha"), catalog.currentCatalog().skills.map { it.name })
            val startedAt = System.nanoTime()
            val result = withTimeoutOrNull(100) { catalog.flush() }
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            assertNull(result)
            assertTrue("cancelled flush returned after $elapsedMs ms", elapsedMs < 500)
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("Alpha"), catalog.currentCatalog().skills.map { it.name })
            release.countDown()
            withTimeout(2_000) {
                while (catalog.currentCatalog().skills.map { it.name } != listOf("Beta")) {
                    delay(10)
                }
            }
            assertEquals(2, catalog.scanCount)
        } finally {
            release.countDown()
            fallback.interrupt()
            catalog.close()
        }
    }

    @Test
    fun `initial snapshot loads synchronously and watcher closes once`() = runTest {
        val dir = File(tmp.root, "skills").also { it.mkdirs() }
        writeSkill(dir, "alpha", "Alpha")
        val scans = AtomicInteger()
        val watcher = FakeWatcher()
        val catalog = LiveSkillCatalog(
            roots = listOf(root(dir)),
            watcher = watcher,
            scanner = { roots, disabled ->
                scans.incrementAndGet()
                SkillCatalogScanner.discover(roots, disabled)
            },
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        assertEquals(listOf("Alpha"), catalog.currentCatalog().skills.map { it.name })
        assertEquals(1, scans.get())
        assertEquals(1, catalog.scanCount)
        assertEquals(1, watcher.starts)
        catalog.close()
        catalog.close()
        assertEquals(1, watcher.closes)
    }

    @Test
    fun `watcher events tail debounce at 300 ms and burst collapses to one scan`() = runTest {
        val dir = File(tmp.root, "skills").also { it.mkdirs() }
        writeSkill(dir, "alpha", "Alpha")
        val scans = AtomicInteger()
        val watcher = FakeWatcher()
        val catalog = LiveSkillCatalog(
            roots = listOf(root(dir)),
            watcher = watcher,
            scanner = { roots, disabled ->
                scans.incrementAndGet()
                SkillCatalogScanner.discover(roots, disabled)
            },
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        writeSkill(dir, "beta", "Beta")
        watcher.fire()
        advanceTimeBy(100)
        watcher.fire()
        advanceTimeBy(299)
        runCurrent()
        assertEquals("debounce must wait until 300 ms after the last event",
            listOf("Alpha"), catalog.currentCatalog().skills.map { it.name })
        assertEquals(1, scans.get())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("Alpha", "Beta"), catalog.currentCatalog().skills.map { it.name })
        assertEquals(2, scans.get())

        repeat(5) { watcher.fire() }
        advanceTimeBy(300)
        runCurrent()
        assertEquals("a burst collapses to one scan", 3, scans.get())
        catalog.close()
    }

    @Test
    fun `flush bypasses debounce and probe on miss loads a skill written in the window`() = runTest {
        val dir = File(tmp.root, "skills").also { it.mkdirs() }
        writeSkill(dir, "alpha", "Alpha")
        val scans = AtomicInteger()
        val catalog = LiveSkillCatalog(
            roots = listOf(root(dir)),
            watcher = FakeWatcher(),
            scanner = { roots, disabled ->
                scans.incrementAndGet()
                SkillCatalogScanner.discover(roots, disabled)
            },
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        writeSkill(dir, "beta", "Beta")
        val beta = catalog.loadSkill("Beta")
        assertEquals("body of Beta", beta.content)
        assertEquals("/var/minis/skills/beta", beta.baseDirectory)
        assertEquals(listOf("Alpha", "Beta"), catalog.currentCatalog().skills.map { it.name })
        assertEquals(2, scans.get())

        val gammaFile = writeSkill(dir, "gamma", "Gamma")
        val flushed = catalog.flush()
        assertEquals(3, flushed.skills.size)
        assertTrue(flushed.skills.any { it.name == "Gamma" })
        assertTrue(gammaFile.exists())
        catalog.close()
    }

    @Test
    fun `deleted skill is reported as not found after flush and removed from snapshot`() = runTest {
        val dir = File(tmp.root, "skills").also { it.mkdirs() }
        val alphaDir = File(dir, "alpha")
        writeSkill(dir, "alpha", "Alpha")
        val catalog = LiveSkillCatalog(
            roots = listOf(root(dir)),
            watcher = FakeWatcher(),
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        alphaDir.deleteRecursively()
        var thrown: SkillNotFoundError? = null
        try {
            catalog.loadSkill("Alpha")
        } catch (error: SkillNotFoundError) {
            thrown = error
        }
        assertEquals("Alpha", thrown?.skillName)
        assertTrue(catalog.currentCatalog().skills.isEmpty())
        catalog.close()
    }

    @Test
    fun `concurrent flushes and snapshot reads stay consistent`() = runTest {
        val dir = File(tmp.root, "skills").also { it.mkdirs() }
        writeSkill(dir, "alpha", "Alpha")
        val scans = AtomicInteger()
        val catalog = LiveSkillCatalog(
            roots = listOf(root(dir)),
            watcher = FakeWatcher(),
            scanner = { roots, disabled ->
                scans.incrementAndGet()
                Thread.sleep(1)
                SkillCatalogScanner.discover(roots, disabled)
            },
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        val outcomes = (1..8).map {
            async {
                catalog.flush()
            }
        }.awaitAll()
        assertTrue(outcomes.all { it.skills.map { skill -> skill.name } == listOf("Alpha") })
        assertTrue(catalog.currentCatalog().skills.map { it.name } == listOf("Alpha"))
        assertEquals(9, scans.get())
        catalog.close()
    }

    @Test
    fun `cancelled load does not start a flush scan`() = runTest {
        val dir = File(tmp.root, "skills").also { it.mkdirs() }
        writeSkill(dir, "alpha", "Alpha")
        val scans = AtomicInteger()
        val catalog = LiveSkillCatalog(
            roots = listOf(root(dir)),
            watcher = FakeWatcher(),
            scanner = { roots, disabled ->
                scans.incrementAndGet()
                SkillCatalogScanner.discover(roots, disabled)
            },
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        val cancelled = Job().apply { cancel() }
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            kotlinx.coroutines.withContext(cancelled) {
                catalog.loadSkill("Missing")
            }
        }
        advanceUntilIdle()
        assertTrue(job.isCancelled)
        assertEquals(1, scans.get())
        catalog.close()
    }

    @Test
    fun `real threads hammer notify flush and reads without torn snapshots`() = runBlocking {
        val dir = File(tmp.root, "skills").also { it.mkdirs() }
        writeSkill(dir, "alpha", "Alpha")
        val watcher = FakeWatcher()
        val catalog = LiveSkillCatalog(
            roots = listOf(root(dir)),
            watcher = watcher,
            debounceMs = 5,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
        try {
            val workers = (1..6).map { worker ->
                async(Dispatchers.Default) {
                    repeat(30) { iteration ->
                        if ((worker + iteration) % 3 == 0) watcher.fire()
                        if ((worker + iteration) % 4 == 0) catalog.flush()
                        val snapshot = catalog.currentCatalog()
                        assertEquals(
                            listOf("Alpha"),
                            snapshot.skills.map { it.name },
                        )
                    }
                }
            }
            workers.awaitAll()
            assertEquals(listOf("Alpha"), catalog.currentCatalog().skills.map { it.name })
        } finally {
            catalog.close()
        }
    }

    @Test
    fun `cancelled registry acquire releases its reference and closes after last view`() = runTest {
        val dir = File(tmp.root, "skills").also { it.mkdirs() }
        writeSkill(dir, "alpha", "Alpha")
        val starts = AtomicInteger()
        val closes = AtomicInteger()
        val registry = SkillCatalogRegistry(
            watcherFactory = {
                SkillCatalogWatcher {
                    starts.incrementAndGet()
                    AutoCloseable { closes.incrementAndGet() }
                }
            },
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        val roots = listOf(root(dir))
        val first = registry.acquire(roots)
        assertEquals(1, starts.get())
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            registry.acquire(roots)
        }
        cancelled.cancel()
        advanceUntilIdle()
        assertTrue(cancelled.isCancelled)
        first.close()
        assertEquals(1, closes.get())
        registry.close()
        assertEquals(1, closes.get())
    }

    @Test
    fun `registry close during reused flush rejects acquire without leaking view`() = runTest {
        val dir = File(tmp.root, "skills").also { it.mkdirs() }
        writeSkill(dir, "alpha", "Alpha")
        val calls = AtomicInteger()
        val starts = AtomicInteger()
        val closes = AtomicInteger()
        lateinit var registry: SkillCatalogRegistry
        registry = SkillCatalogRegistry(
            scanner = { roots, disabled ->
                if (calls.incrementAndGet() >= 2) registry.close()
                SkillCatalogScanner.discover(roots, disabled)
            },
            watcherFactory = {
                SkillCatalogWatcher {
                    starts.incrementAndGet()
                    AutoCloseable { closes.incrementAndGet() }
                }
            },
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        val roots = listOf(root(dir))
        val first = registry.acquire(roots)
        assertEquals(1, starts.get())
        var thrown: IllegalStateException? = null
        val job = launch {
            try {
                registry.acquire(roots)
            } catch (error: IllegalStateException) {
                thrown = error
            }
        }
        advanceUntilIdle()
        repeat(10) {
            if (!job.isCompleted) runCurrent()
        }
        assertTrue(job.isCompleted)
        assertEquals("Skill catalog registry is closed", thrown?.message)
        assertEquals(listOf("Alpha"), first.currentCatalog().skills.map { it.name })
        assertEquals(1, closes.get())
        first.close()
        registry.close()
        assertEquals(1, closes.get())
    }

    @Test
    fun `registry shares watcher per key and closes after the last view`() = runTest {
        val dir = File(tmp.root, "skills").also { it.mkdirs() }
        writeSkill(dir, "alpha", "Alpha")
        val starts = AtomicInteger()
        val closes = AtomicInteger()
        val registry = SkillCatalogRegistry(
            watcherFactory = {
                SkillCatalogWatcher {
                    starts.incrementAndGet()
                    AutoCloseable { closes.incrementAndGet() }
                }
            },
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        val roots = listOf(root(dir))
        val first = registry.acquire(roots)
        val second = registry.acquire(roots)
        assertEquals(1, starts.get())
        assertEquals(listOf("Alpha"), first.currentCatalog().skills.map { it.name })
        assertFalse(second.currentCatalog().skills.isEmpty())
        first.close()
        first.close()
        assertEquals(0, closes.get())
        second.close()
        assertEquals(1, closes.get())
        val third = registry.acquire(roots)
        assertEquals(2, starts.get())
        third.close()
        assertEquals(2, closes.get())
        val closedView = registry.acquire(roots)
        closedView.close()
        var closedError = false
        try {
            closedView.loadSkill("Alpha")
        } catch (_: IllegalStateException) {
            closedError = true
        }
        assertTrue(closedError)
        registry.close()
        var registryError = false
        try {
            registry.acquire(roots)
        } catch (_: IllegalStateException) {
            registryError = true
        }
        assertTrue(registryError)
    }
}
