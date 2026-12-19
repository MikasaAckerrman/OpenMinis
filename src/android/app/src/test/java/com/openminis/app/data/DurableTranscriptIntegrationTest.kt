package com.openminis.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.data.db.AppDatabase
import com.openminis.app.data.db.ChatSessionEntity
import com.openminis.app.data.repository.ChatRepository
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-33 / ZC-PP-026] Durable journal commit into the Room transcript with
 * fault injection: failed commit keeps the journal; retry writes exactly one
 * durable row and only then deletes the journal.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class DurableTranscriptIntegrationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var db: AppDatabase
    private lateinit var repo: ChatRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        repo = ChatRepository(db.chatDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `recovery writes durable row after retry and deletes journal only on success`() = runBlocking {
        val sid = "recover-session"
        db.chatDao().insertSession(
            ChatSessionEntity(id = sid, modelId = "m", createdAt = 1L, updatedAt = 1L),
        )
        val dir = tmp.newFolder()
        StreamHeartbeat.appendDelta(dir, "stream-x", "surviving answer")
        StreamHeartbeat.appendThinking(dir, "stream-x", "surviving thinking")

        val failed = DurableTranscript.commitOrphans(dir, minChars = 1) {
            throw IllegalStateException("simulated crash before durable insert")
        }
        assertFalse(failed.complete)
        assertEquals(0, repo.loadMessages(sid).size)
        assertNotNull(StreamHeartbeat.readText(dir, "stream-x"))

        val recovered = DurableTranscript.commitOrphans(dir, minChars = 1) { orphan ->
            runBlocking {
                repo.appendMessage(
                    sid,
                    "assistant",
                    """[{"type":"text","value":${org.json.JSONObject.quote(orphan.text)}}]""",
                    reasoningContent = orphan.thinking.ifEmpty { null },
                    messageId = DurableTranscript.messageIdFor(orphan.streamId),
                )
                true
            }
        }
        assertTrue(recovered.complete)
        assertNull(StreamHeartbeat.readText(dir, "stream-x"))
        val rows = repo.loadMessages(sid)
        assertEquals(1, rows.size)
        assertEquals("assistant", rows[0].role)
        assertTrue(rows[0].partsJson.contains("surviving answer"))
        assertEquals("surviving thinking", rows[0].reasoningContent)

        // Restart/replay: journal is gone, so recovery adds no duplicate.
        val replay = DurableTranscript.commitOrphans(dir, minChars = 1) { true }
        assertTrue(replay.committed.isEmpty())
        assertEquals(1, repo.loadMessages(sid).size)
    }

    @Test
    fun `journal left after successful commit replays idempotently without duplicate`() = runBlocking {
        val sid = "crash-window-session"
        db.chatDao().insertSession(
            ChatSessionEntity(id = sid, modelId = "m", createdAt = 1L, updatedAt = 1L),
        )
        val dir = tmp.newFolder()
        StreamHeartbeat.appendDelta(dir, "window-stream", "only once")

        fun commit(orphan: StreamHeartbeat.Orphan): Boolean {
            runBlocking {
                repo.appendMessage(
                    sid,
                    "assistant",
                    """[{"type":"text","value":${org.json.JSONObject.quote(orphan.text)}}]""",
                    reasoningContent = orphan.thinking.ifEmpty { null },
                    messageId = DurableTranscript.messageIdFor(orphan.streamId),
                )
            }
            return true
        }

        // Simulated death after durable insert, before journal deletion.
        val first = DurableTranscript.commitOrphans(
            dir,
            minChars = 1,
            deleteJournal = { _, _ -> false },
            commit = ::commit,
        )
        assertFalse(first.complete)
        assertEquals(1, repo.loadMessages(sid).size)
        assertNotNull(StreamHeartbeat.readText(dir, "window-stream"))

        // Restart: same deterministic id makes replay an idempotent no-op.
        val second = DurableTranscript.commitOrphans(dir, minChars = 1, commit = ::commit)
        assertTrue(second.complete)
        assertEquals(listOf("window-stream"), second.committed)
        val rows = repo.loadMessages(sid)
        assertEquals(1, rows.size)
        assertTrue(rows[0].partsJson.contains("only once"))
        assertNull(StreamHeartbeat.readText(dir, "window-stream"))
    }

    @Test
    fun `after simulated restart UI reload sees durable transcript not transient log`() = runBlocking {
        val sid = "restart-session"
        db.chatDao().insertSession(
            ChatSessionEntity(id = sid, modelId = "m", createdAt = 1L, updatedAt = 1L),
        )
        repo.appendMessage(sid, "user", """[{"type":"text","value":"question"}]""")
        repo.appendMessage(sid, "assistant", """[{"type":"text","value":"answer"}]""")

        val liveLog = TranscriptEventLog()
        liveLog.appendDurable("turn-1", "answer")
        liveLog.appendTransient("turn-1", "partial delta")
        liveLog.finishTurn("turn-1")

        // A new process has no live event log, only the durable transcript.
        val restarted = TranscriptEventLog()
        for (row in repo.loadMessageIndex(sid)) {
            restarted.appendDurable("restored", row.role)
        }
        assertEquals(2, restarted.metrics().durableCount)
        assertEquals(0, restarted.metrics().transientCount)
        val messages = repo.loadMessages(sid)
        assertEquals(listOf("user", "assistant"), messages.map { it.role })
    }
}
