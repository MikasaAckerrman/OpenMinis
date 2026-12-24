package com.openminis.app.offload

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.data.db.AgentBoardDao
import com.openminis.app.data.db.AgentTaskEntity
import com.openminis.app.data.db.ProviderDatabase
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-48] The orphan sweep against a real Room database: the startup cutoff
 * closes rows a dead process left behind, and the event sweep closes a row
 * whose executor disappeared inside this process without touching a live run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AgentBoardOrphanSweepDaoTest {

    private lateinit var db: ProviderDatabase
    private lateinit var dao: AgentBoardDao

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, ProviderDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.agentBoardDao()
        AgentBoardLiveness.clearAll()
        AgentBoardLogic.markProcessStart(0L)
    }

    @After
    fun tearDown() = runBlocking {
        db.close()
        AgentBoardLiveness.clearAll()
        AgentBoardLogic.markProcessStart(0L)
    }

    private fun task(id: String, status: String, updatedAt: Long) = AgentTaskEntity(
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
    fun `startup cutoff closes rows left behind by a dead process`() = runBlocking {
        dao.upsertTask(task("running-old", AgentBoardLogic.STATUS_RUNNING, 10L))
        dao.upsertTask(task("pending-old", AgentBoardLogic.STATUS_PENDING, 10L))
        dao.upsertTask(task("running-fresh", AgentBoardLogic.STATUS_RUNNING, 1_000L))

        val closed = dao.cancelOrphansBefore(cutoff = 100L, now = 200L)

        assertEquals(2, closed)
        assertEquals(
            listOf("running-fresh"),
            dao.activeTasks().map { it.id },
        )
        val history = dao.historyForTask("running-old")
        assertEquals(1, history.size)
        assertEquals(AgentBoardLogic.STATUS_CANCELLED, history.single().toStatus)
        assertEquals("the process that owned this run is gone", history.single().reason)
    }

    @Test
    fun `event sweep closes a dead in-process executor and keeps a live run`() = runBlocking {
        AgentBoardLogic.markProcessStart(1_000L)
        dao.upsertTask(task("orphan", AgentBoardLogic.STATUS_RUNNING, 1L))
        dao.upsertTask(task("live", AgentBoardLogic.STATUS_RUNNING, 100_000L))
        AgentBoardLiveness.markLive("live")

        val sweeper = AgentBoardOrphanSweeper(
            activeTasks = { dao.activeTasks() },
            cancelOrphans = { rows, now, reason, isStillOrphan ->
                dao.cancelOrphans(rows, now, reason, isStillOrphan)
            },
            cancelOrphansBefore = { cutoff, now -> dao.cancelOrphansBefore(cutoff, now) },
            processStartMs = { 1_000L },
            clock = { 100_000L },
        )

        sweeper.onTaskFinished()

        val active = dao.activeTasks()
        assertEquals(listOf("live"), active.map { it.id })
        assertTrue("live run must remain untouched", active.single().status == AgentBoardLogic.STATUS_RUNNING)
        val history = dao.historyForTask("orphan")
        assertEquals(AgentBoardLogic.STATUS_CANCELLED, history.single().toStatus)
        assertEquals("the executor of this run is gone", history.single().reason)
    }

    @Test
    fun `taskFinished in a cancelled coroutine still runs the event sweep`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AgentBoardLogic.markProcessStart(1_000L)
        dao.upsertTask(task("orphan", AgentBoardLogic.STATUS_RUNNING, 1L))
        val sweeper = AgentBoardOrphanSweeper(
            activeTasks = { dao.activeTasks() },
            cancelOrphans = { rows, now, reason, isStillOrphan ->
                dao.cancelOrphans(rows, now, reason, isStillOrphan)
            },
            cancelOrphansBefore = { cutoff, now -> dao.cancelOrphansBefore(cutoff, now) },
            processStartMs = { 1_000L },
            clock = { 100_000L },
        )
        AgentBoardOrphanWatch.setForTest(sweeper)
        try {
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                cancel()
                AgentBoardRecorder.taskFinished(
                    context = context,
                    taskId = "cancelled-run",
                    teamId = "team-1",
                    assignedAgentId = null,
                    succeeded = false,
                    result = "run cancelled",
                    cancelled = true,
                )
            }
            job.join()

            val history = dao.historyForTask("orphan")
            assertEquals(
                "the terminal event must close the orphan even from a cancelled coroutine",
                AgentBoardLogic.STATUS_CANCELLED,
                history.single().toStatus,
            )
            assertEquals("the executor of this run is gone", history.single().reason)
        } finally {
            AgentBoardOrphanWatch.resetForTest()
        }
    }
}
