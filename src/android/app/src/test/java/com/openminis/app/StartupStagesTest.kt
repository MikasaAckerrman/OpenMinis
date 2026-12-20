package com.openminis.app

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-38 / ZC-UP-025] Ordering and isolation contract for staged startup:
 * critical work is already done when [StagedStartup.schedule] is called,
 * deferred stages wait for the first frame (bounded fallback), run in
 * declaration order, and one failed stage cannot cancel the rest.
 */
class StartupStagesTest {

    @Test
    fun `deferred stages wait for the first frame and run in order`() {
        val frameSeen = CountDownLatch(1)
        val waitStarted = CountDownLatch(1)
        val complete = CountDownLatch(1)
        val order = CopyOnWriteArrayList<String>()
        val taskRef = AtomicReference<Runnable?>()
        val staged = StagedStartup(
            awaitFirstFrame = { _ ->
                waitStarted.countDown()
                frameSeen.await(2, TimeUnit.SECONDS)
            },
            execute = { task -> taskRef.set(task) },
            onStageDone = { name, _ -> order.add("done:$name") },
            onComplete = { complete.countDown() },
        )
        staged.schedule(
            listOf(
                StartupStage("first") { order.add("run:first") },
                StartupStage("second") { order.add("run:second") },
            ),
        )
        val task = taskRef.get()
        assertTrue("scheduler must submit a background task", task != null)
        val worker = Thread { task!!.run() }.apply { start() }
        assertTrue("awaitFirstFrame must be entered", waitStarted.await(1, TimeUnit.SECONDS))
        assertTrue("stages must not run before the first frame", order.isEmpty())

        frameSeen.countDown()
        assertTrue("deferred stages must complete", complete.await(2, TimeUnit.SECONDS))
        worker.join(1_000)
        assertEquals(
            listOf("run:first", "done:first", "run:second", "done:second"),
            order,
        )
    }

    @Test
    fun `stage failure is isolated and remaining stages still run`() {
        val order = CopyOnWriteArrayList<String>()
        val failures = CopyOnWriteArrayList<String>()
        var completed = false
        val staged = StagedStartup(
            awaitFirstFrame = { true },
            execute = { task -> task() },
            onStageDone = { name, _ -> order.add("done:$name") },
            onStageFailure = { name, error -> failures.add("$name:${error.message}") },
            onComplete = { completed = true },
        )
        staged.schedule(
            listOf(
                StartupStage("ok1") { order.add("run:ok1") },
                StartupStage("broken") { throw IllegalStateException("boom") },
                StartupStage("ok2") { order.add("run:ok2") },
            ),
        )
        assertEquals(listOf("run:ok1", "done:ok1", "run:ok2", "done:ok2"), order)
        assertEquals(listOf("broken:boom"), failures)
        assertTrue("completion callback must still fire", completed)
    }

    @Test
    fun `first frame timeout still runs deferred stages and reports the miss`() {
        val frameWaitResults = CopyOnWriteArrayList<Boolean>()
        var ran = false
        var completed = false
        val staged = StagedStartup(
            awaitFirstFrame = { false },
            execute = { task -> task() },
            onFirstFrameWait = { seen -> frameWaitResults.add(seen) },
            onComplete = { completed = true },
        )
        staged.schedule(listOf(StartupStage("late") { ran = true }))
        assertEquals(listOf(false), frameWaitResults)
        assertTrue("a headless process must not stay uninitialised forever", ran)
        assertTrue(completed)
    }

    @Test
    fun `schedule is idempotent`() {
        val executions = AtomicInteger()
        var stagesRun = 0
        val staged = StagedStartup(
            awaitFirstFrame = { true },
            execute = { task ->
                executions.incrementAndGet()
                task()
            },
        )
        val stages = listOf(StartupStage("only") { stagesRun++ })
        staged.schedule(stages)
        staged.schedule(stages)
        assertEquals(1, executions.get())
        assertEquals(1, stagesRun)
    }

    @Test
    fun `safe mode and acra reporter never schedule deferred startup`() {
        assertTrue(StartupModePolicy.shouldScheduleDeferred(isAcraReporter = false, isSafeMode = false))
        assertFalse(StartupModePolicy.shouldScheduleDeferred(isAcraReporter = true, isSafeMode = false))
        assertFalse(StartupModePolicy.shouldScheduleDeferred(isAcraReporter = false, isSafeMode = true))
        assertFalse(StartupModePolicy.shouldScheduleDeferred(isAcraReporter = true, isSafeMode = true))
    }
}
