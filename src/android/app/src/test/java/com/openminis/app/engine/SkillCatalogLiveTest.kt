@file:Suppress("MagicNumber")

package com.openminis.app.engine

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
