package com.openminis.app.offload

import com.openminis.app.data.db.AgentTaskEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [P-48] Orphan sweep scheduling contract: one startup one-shot, an immediate
 * event sweep on terminal task events, and a fallback tick that exists ONLY
 * while the board has active rows (zero DB queries in idle).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentBoardOrphanSweepTest {

    @Before
    fun setUp() {
        AgentBoardLogic.markProcessStart(0L)
    }

    @After
    fun tearDown() {
        AgentBoardLogic.markProcessStart(0L)
    }

    private fun task(
        id: String,
        status: String = AgentBoardLogic.STATUS_RUNNING,
        updatedAt: Long = 100_000L,
    ) = AgentTaskEntity(
        id = id,
        teamId = "team-1",
        title = "task $id",
        description = "task $id",
        roleRequired = "SENIOR_IMPLEMENTER",
        status = status,
        dependsOnTaskIds = "[]",
        createdAt = updatedAt,
        updatedAt = updatedAt,
    )

    @Test
    fun `empty board does startup one-shot only and never queries active tasks`() = runTest {
        var startupCalls = 0
        var activeCalls = 0
        val logs = mutableListOf<String>()
        val sweeper = AgentBoardOrphanSweeper(
            activeTasks = { activeCalls++; emptyList() },
            cancelOrphans = { _, _, _, _ -> error("empty board must not cancel rows") },
            cancelOrphansBefore = { cutoff, _ ->
                startupCalls++
                assertEquals("startup sweep must use the process-start cutoff", 1_234L, cutoff)
                1
            },
            processStartMs = { 1_234L },
            clock = { 100_000L },
            intervalMs = 60_000L,
            logInfo = { logs += it },
        )
        sweeper.start(this)
        advanceUntilIdle()
        assertEquals(1, startupCalls)
        assertEquals(0, activeCalls)
        assertFalse(sweeper.isFallbackArmedForTest())
        assertTrue(logs.single().contains("left behind by a dead process"))

        advanceTimeBy(600_000L)
        runCurrent()
        assertEquals("idle must not query the board", 0, activeCalls)
        assertFalse(sweeper.isFallbackArmedForTest())
    }

    @Test
    fun `normal completion runs event sweep and disarms the fallback`() = runTest {
        var rows = listOf(task("t1"))
        var activeCalls = 0
        var cancelCalls = 0
        val sweeper = AgentBoardOrphanSweeper(
            activeTasks = { activeCalls++; rows },
            cancelOrphans = { _, _, _, _ -> cancelCalls++; 0 },
            cancelOrphansBefore = { _, _ -> 0 },
            processStartMs = { 1_000L },
            clock = { 100_000L },
            intervalMs = 60_000L,
        )
        sweeper.start(this)
        runCurrent()
        sweeper.onTaskStarted()
        assertTrue(sweeper.isFallbackArmedForTest())

        // The task reached COMPLETED: its row is no longer active.
        rows = emptyList()
        sweeper.onTaskFinished()
        assertEquals(1, activeCalls)
        assertEquals(0, cancelCalls)
        assertFalse("an empty board stops the fallback", sweeper.isFallbackArmedForTest())

        advanceTimeBy(600_000L)
        runCurrent()
        assertEquals("no idle fallback queries after completion", 1, activeCalls)
    }

    @Test
    fun `terminal event closes an orphan whose executor failed`() = runTest {
        AgentBoardLogic.markProcessStart(1_000L)
        val orphan = task("t-orphan", status = AgentBoardLogic.STATUS_RUNNING, updatedAt = 1L)
        val closed = mutableListOf<List<String>>()
        var activeCalls = 0
        var isStillOrphanResult: Boolean? = null
        val logs = mutableListOf<String>()
        val sweeper = AgentBoardOrphanSweeper(
            activeTasks = { activeCalls++; listOf(orphan) },
            cancelOrphans = { rows, _, reason, isStillOrphan ->
                closed += rows.map { it.id }
                assertEquals("the executor of this run is gone", reason)
                isStillOrphanResult = isStillOrphan(orphan)
                1
            },
            cancelOrphansBefore = { _, _ -> 0 },
            liveTaskIds = { emptySet() },
            processStartMs = { 1_000L },
            clock = { 100_000L },
            intervalMs = 60_000L,
            logInfo = { logs += it },
        )
        sweeper.start(this)
        runCurrent()
        sweeper.onTaskFinished()

        assertEquals(1, activeCalls)
        assertEquals(listOf(listOf("t-orphan")), closed)
        assertEquals(true, isStillOrphanResult)
        assertTrue(logs.any { it.contains("closed 1 row(s) without an executor") })
        assertFalse("no active rows remain after closing the orphan", sweeper.isFallbackArmedForTest())
    }

    @Test
    fun `fallback tick runs only while active rows remain`() = runTest {
        var rows = listOf(task("t-running"))
        var activeCalls = 0
        val sweeper = AgentBoardOrphanSweeper(
            activeTasks = { activeCalls++; rows },
            cancelOrphans = { _, _, _, _ -> 0 },
            cancelOrphansBefore = { _, _ -> 0 },
            liveTaskIds = { setOf("t-running") },
            processStartMs = { 1_000L },
            clock = { 100_000L },
            intervalMs = 60_000L,
        )
        sweeper.start(this)
        runCurrent()
        sweeper.onTaskStarted()
        assertTrue(sweeper.isFallbackArmedForTest())

        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals("first fallback tick queries once", 1, activeCalls)
        assertTrue("an active row keeps the fallback armed", sweeper.isFallbackArmedForTest())

        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(2, activeCalls)
        assertTrue(sweeper.isFallbackArmedForTest())

        rows = emptyList()
        sweeper.onTaskFinished()
        assertEquals("terminal event still sweeps immediately", 3, activeCalls)
        assertFalse(sweeper.isFallbackArmedForTest())

        advanceTimeBy(600_000L)
        runCurrent()
        assertEquals("no fallback queries after the board is empty", 3, activeCalls)
    }

    @Test
    fun `fallback tick closes an executor-less row when no terminal event arrived`() = runTest {
        AgentBoardLogic.markProcessStart(1_000L)
        var rows = listOf(task("t-hung", updatedAt = 1L))
        var activeCalls = 0
        val closed = mutableListOf<List<String>>()
        val sweeper = AgentBoardOrphanSweeper(
            activeTasks = { activeCalls++; rows },
            cancelOrphans = { orphans, _, reason, _ ->
                closed += orphans.map { it.id }
                assertEquals("the executor of this run is gone", reason)
                rows = emptyList()
                1
            },
            cancelOrphansBefore = { _, _ -> 0 },
            liveTaskIds = { emptySet() },
            processStartMs = { 1_000L },
            clock = { 100_000L },
            intervalMs = 60_000L,
        )
        sweeper.start(this)
        runCurrent()
        sweeper.onTaskStarted()
        assertTrue(sweeper.isFallbackArmedForTest())

        advanceTimeBy(60_000L)
        runCurrent()

        assertEquals(1, activeCalls)
        assertEquals(listOf(listOf("t-hung")), closed)
        assertFalse(
            "no active rows remain after the fallback closes the orphan",
            sweeper.isFallbackArmedForTest(),
        )
        advanceTimeBy(600_000L)
        runCurrent()
        assertEquals("idle after the fallback closed the only row", 1, activeCalls)
    }

    @Test
    fun `task started while a sweep is deciding keeps its fallback armed`() = runTest {
        var activeCalls = 0
        var sweeperRef: AgentBoardOrphanSweeper? = null
        val sweeper = AgentBoardOrphanSweeper(
            activeTasks = {
                activeCalls++
                // A new task starts after this snapshot was taken but before
                // the terminal sweep decides whether to disarm the fallback.
                if (activeCalls == 1) sweeperRef?.onTaskStarted()
                emptyList()
            },
            cancelOrphans = { _, _, _, _ -> 0 },
            cancelOrphansBefore = { _, _ -> 0 },
            processStartMs = { 1_000L },
            clock = { 100_000L },
            intervalMs = 60_000L,
        )
        sweeperRef = sweeper
        sweeper.start(this)
        runCurrent()
        sweeper.onTaskFinished()

        assertTrue(
            "a task that started during the sweep must keep its fallback",
            sweeper.isFallbackArmedForTest(),
        )
        advanceTimeBy(60_000L)
        runCurrent()
        assertFalse("the tick stops once the board is empty", sweeper.isFallbackArmedForTest())
        assertEquals(2, activeCalls)
    }
}
