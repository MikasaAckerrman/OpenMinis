package com.openminis.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.data.db.AppDatabase
import com.openminis.app.data.db.ChatSessionEntity
import com.openminis.app.data.db.MessageContentProfile
import com.openminis.app.data.db.StorageOpenHelperFactory
import com.openminis.app.data.repository.ChatRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
 * [P-33 / ZC-PP-024] sort_order is allocated inside the insert transaction
 * (parallel writers cannot collide), a failed preview stamp rolls back the
 * inserted row, and contentProfile="index" reads only a bounded SQL prefix.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class MessageContentProfileTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var repo: ChatRepository
    private lateinit var dbName: String

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbName = "p33-profile-${System.nanoTime()}.db"
        db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .openHelperFactory(StorageOpenHelperFactory())
            .allowMainThreadQueries()
            .build()
        repo = ChatRepository(db.chatDao())
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
    }

    private fun parts(text: String) = """[{"type":"text","value":"$text"}]"""

    private fun createSession(id: String) = runBlocking {
        db.chatDao().insertSession(
            ChatSessionEntity(
                id = id,
                modelId = "test-model",
                createdAt = 1_000L,
                updatedAt = 1_000L,
            ),
        )
    }

    @Test
    fun `parallel appendMessage calls allocate unique ordered sort_order values`() = runBlocking {
        val sid = "parallel-session"
        createSession(sid)
        val count = 30
        val results = coroutineScope {
            (0 until count).map { index ->
                async(Dispatchers.IO) {
                    repo.appendMessage(sid, if (index % 2 == 0) "user" else "assistant", parts("m$index"))
                }
            }.awaitAll()
        }
        assertEquals(count, results.map { it.id }.distinct().size)
        assertEquals((0 until count).toList(), results.map { it.sortOrder }.sorted())
        val rows = db.chatDao().loadMessages(sid)
        assertEquals(count, rows.size)
        assertEquals((0 until count).toList(), rows.map { it.sortOrder })
    }

    @Test
    fun `fault during preview stamp rolls back the message insert`() = runBlocking {
        val sid = "fault-session"
        createSession(sid)
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER p33_fail_preview BEFORE UPDATE OF last_message ON sessions " +
                "BEGIN SELECT RAISE(ABORT, 'injected preview fault'); END",
        )
        var failed = false
        try {
            repo.appendMessage(sid, "user", parts("must roll back"))
        } catch (e: RuntimeException) {
            failed = true
            assertTrue(e.message?.contains("injected preview fault") == true)
        }
        assertTrue("the injected fault must abort the transaction", failed)
        assertEquals(0, db.chatDao().messageCountForSession(sid))
        assertTrue(db.chatDao().loadMessages(sid).isEmpty())
    }

    @Test
    fun `contentProfile index returns metadata only through the covering index`() = runBlocking {
        val sid = "profile-session"
        createSession(sid)
        val hugeOutput = "x".repeat(100_000)
        val heavyParts =
            """[{"type":"text","value":"prefix"},{"type":"toolResult","value":{"output":"$hugeOutput"}}]"""
        repo.appendMessage(
            sid,
            "assistant",
            heavyParts,
            reasoningContent = "r".repeat(10_000),
        )
        repo.appendMessage(sid, "user", parts("second"))

        val profile = repo.loadMessageIndex(sid)
        assertEquals(2, profile.size)
        val first = profile[0]
        assertEquals(sid, first.sessionId)
        assertEquals("assistant", first.role)
        assertEquals(0, first.sortOrder)
        assertEquals(1, profile[1].sortOrder)
        assertEquals("user", profile[1].role)

        // The SQL query uses the covering index and never reads table rows
        // (where the 100k tool output / reasoning live).
        val plan = ArrayList<String>()
        db.openHelper.writableDatabase.query(
            "EXPLAIN QUERY PLAN SELECT id, session_id, role, sort_order, created_at, updated_at " +
                "FROM messages WHERE session_id = ? ORDER BY sort_order ASC",
            arrayOf<Any>(sid),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                plan.add(cursor.getString(cursor.columnCount - 1))
            }
        }
        val detail = plan.joinToString(" | ")
        assertTrue("plan must use index_messages_content_profile: $detail",
            detail.contains("index_messages_content_profile"))
        assertTrue("plan must be covering (no table read): $detail",
            detail.contains("COVERING", ignoreCase = true))
    }

    @Test
    fun `contentProfile full still returns complete payload and reasoning`() = runBlocking {
        val sid = "full-session"
        createSession(sid)
        val hugeOutput = "x".repeat(100_000)
        repo.appendMessage(
            sid,
            "assistant",
            """[{"type":"text","value":"full"},{"type":"toolResult","value":{"output":"$hugeOutput"}}]""",
            reasoningContent = "r".repeat(5_000),
        )
        val full = repo.loadMessages(sid).single()
        assertTrue(full.partsJson.length > 100_000)
        assertEquals(5_000, full.reasoningContent?.length)
    }

    @Test
    fun `contentProfile wire names parse leniently`() {
        assertEquals(MessageContentProfile.INDEX, MessageContentProfile.fromWire("index"))
        assertEquals(MessageContentProfile.INDEX, MessageContentProfile.fromWire(" INDEX "))
        assertEquals(MessageContentProfile.FULL, MessageContentProfile.fromWire("full"))
        assertEquals(MessageContentProfile.FULL, MessageContentProfile.fromWire("unknown"))
        assertEquals(MessageContentProfile.FULL, MessageContentProfile.fromWire(null))
    }
}
