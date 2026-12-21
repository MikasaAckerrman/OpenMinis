package com.openminis.app.data.db

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.data.model.LLMUsage
import com.openminis.app.data.model.UsageAttemptContext
import com.openminis.app.data.model.UsageAttemptFactory
import com.openminis.app.data.model.UsageAttemptSpec
import com.openminis.app.data.model.UsageFailure
import com.openminis.app.data.model.UsageKind
import com.openminis.app.data.model.UsageOutcome
import com.openminis.app.data.model.UsageSource
import com.openminis.app.data.summarizeAttempts
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-22] Append-only usage attempt ledger: retries preserve every row,
 * domain/entity mapping round-trips metadata, and rows cascade with session.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UsageAttemptDaoTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: UsageAttemptDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.usageAttemptDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun seedAttempts() {
        db.chatDao().insertSession(
            ChatSessionEntity(id = "s1", modelId = "model-a", createdAt = 1L, updatedAt = 1L),
        )
        val context = UsageAttemptContext(
            sessionId = "s1",
            modelId = "model-a",
            turnId = "turn-1",
            messageId = "msg-1",
            providerInstanceId = "inst-1",
        )
        val first = UsageAttemptFactory.create(
            UsageAttemptSpec(
                context = context,
                attempt = 1,
                outcome = UsageOutcome.RETRY,
                failure = UsageFailure(
                    outcome = UsageOutcome.RETRY,
                    retryReason = "network_error",
                    errorCode = "NETWORK",
                    errorMessage = "reset",
                ),
                ttftMs = 10L,
                durationMs = 50L,
                createdAt = 10L,
            ),
        )
        val second = UsageAttemptFactory.create(
            UsageAttemptSpec(
                context = context,
                attempt = 2,
                usage = LLMUsage(
                    inputTokens = 60,
                    outputTokens = 10,
                    cacheCreationInputTokens = 5,
                    cacheReadInputTokens = 40,
                    latestContextTokens = 105,
                    reasoningTokens = 7,
                    source = UsageSource.PROVIDER,
                ),
                ttftMs = 120L,
                durationMs = 500L,
                createdAt = 20L,
            ),
        )
        val sidecar = UsageAttemptFactory.create(
            UsageAttemptSpec(
                context = context.copy(kind = UsageKind.SIDECAR, messageId = "msg-2"),
                attempt = 1,
                usage = LLMUsage(inputTokens = 300, outputTokens = 30, latestContextTokens = 300),
                createdAt = 30L,
            ),
        )
        dao.insertAll(listOf(first.toEntity(), second.toEntity(), sidecar.toEntity()))
    }

    @Test
    fun `retry attempts append and map every metadata field`() = runBlocking {
        seedAttempts()
        assertEquals(3, dao.countForSession("s1"))
        val rows = dao.attemptsForMessage("msg-1")
        assertEquals(listOf(1, 2), rows.map { it.attempt })
        val restoreFirst = rows[0].toModel()
        assertEquals(UsageOutcome.RETRY, restoreFirst.outcome)
        assertEquals("NETWORK", restoreFirst.errorCode)
        assertEquals("reset", restoreFirst.errorMessage)
        assertEquals("network_error", restoreFirst.retryReason)
        assertEquals(10L, restoreFirst.ttftMs)
        assertEquals(50L, restoreFirst.durationMs)
        assertNull(restoreFirst.usage)
        assertTrue(restoreFirst.rawFlags.containsAll(listOf("retry", "usage=failed")))
        assertEquals("inst-1", restoreFirst.providerInstanceId)
        val restoreSecond = rows[1].toModel()
        assertEquals(UsageOutcome.SUCCESS, restoreSecond.outcome)
        assertEquals(60, restoreSecond.usage?.inputTokens)
        assertEquals(10, restoreSecond.usage?.outputTokens)
        assertEquals(40, restoreSecond.cacheReadTokens)
        assertEquals(5, restoreSecond.cacheWriteTokens)
        assertEquals(7, restoreSecond.reasoningTokens)
        assertEquals(105, restoreSecond.latestContextTokens)
        assertEquals(UsageSource.PROVIDER, restoreSecond.usage?.source)
        assertEquals(120L, restoreSecond.ttftMs)
        assertEquals(500L, restoreSecond.durationMs)
        assertEquals(
            UsageKind.SIDECAR,
            dao.attemptsForMessage("msg-2").single().toModel().kind,
        )
    }

    @Test
    fun `session summary splits main and sidecar attempts`() = runBlocking {
        seedAttempts()
        val summary = summarizeAttempts(dao.attemptsForSession("s1").map { it.toModel() })
        assertEquals(2, summary.main.requestCount)
        assertEquals(1, summary.main.failedCount)
        assertEquals(60L, summary.main.inputTokens)
        assertEquals(40L, summary.main.cacheReadTokens)
        assertEquals(5L, summary.main.cacheWriteTokens)
        assertEquals(7L, summary.main.reasoningTokens)
        assertEquals(105, summary.latestMainContextTokens)
        assertEquals(1, summary.sidecar.requestCount)
        assertEquals(300L, summary.sidecar.inputTokens)
    }

    @Test
    fun `deleting a session cascades its usage attempts`() = runBlocking {
        db.chatDao().insertSession(
            ChatSessionEntity(id = "s2", modelId = "model-b", createdAt = 1L, updatedAt = 1L),
        )
        val attempt = UsageAttemptFactory.create(
            UsageAttemptSpec(
                context = UsageAttemptContext(sessionId = "s2", modelId = "model-b"),
                attempt = 1,
                usage = LLMUsage(inputTokens = 10, outputTokens = 5),
                createdAt = 1L,
            ),
        )
        dao.insert(attempt.toEntity())
        assertEquals(1, dao.countForSession("s2"))
        db.chatDao().deleteSession("s2")
        assertEquals(0, dao.countForSession("s2"))
        assertTrue(dao.attemptsForSession("s2").isEmpty())
    }
}
