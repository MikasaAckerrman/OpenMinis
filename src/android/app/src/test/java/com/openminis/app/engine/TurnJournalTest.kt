package com.openminis.app.engine

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [P-27] Durable journal round-trip, block order, torn-line survival. */
class TurnJournalTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `journal round trips snapshot round intents and results`() {
        val dir = tmp.newFolder("journal")
        val journal = FileTurnJournal(dir)
        journal.saveSnapshot(
            TurnSnapshot("t1", "s1", TurnPhase.EXECUTING_TOOLS, 2, 9_000L),
        )
        journal.recordAssistantRound(
            "t1",
            AssistantRoundRecord(
                round = 2,
                text = "calling tools",
                reasoning = "thinking",
                calls = listOf(
                    EngineToolCall("c2", "file_write", """{"path":"/b"}""", blockIndex = 1),
                    EngineToolCall("c1", "file_read", """{"path":"/a"}""", blockIndex = 0),
                ),
            ),
        )
        journal.recordIntent(
            "t1",
            ToolIntentRecord("c2", "file_write", """{"path":"/b"}""", 1, true),
        )
        journal.recordResult(
            "t1",
            ToolIntentRecord(
                "c2", "file_write", """{"path":"/b"}""", 1, true,
                state = ToolIntentState.COMPLETED,
                success = true,
                output = "written",
                artifactPath = "/var/minis/offloads/tools/w.txt",
            ),
        )

        // A fresh instance simulates process restart reading the same file.
        val recovery = FileTurnJournal(dir).read("t1")
        assertEquals(TurnPhase.EXECUTING_TOOLS, recovery.snapshot?.phase)
        assertEquals(2, recovery.snapshot?.round)
        assertEquals(9_000L, recovery.snapshot?.updatedAtMs)
        assertEquals("calling tools", recovery.assistantRound?.text)
        assertEquals("thinking", recovery.assistantRound?.reasoning)
        assertEquals(listOf("c1", "c2"), recovery.callsInBlockOrder().map { it.id })
        assertEquals(listOf(0, 1), recovery.callsInBlockOrder().map { it.blockIndex })
        val intent = requireNotNull(recovery.intentFor("c2"))
        assertEquals(ToolIntentState.COMPLETED, intent.state)
        assertTrue(intent.success == true)
        assertTrue(intent.sideEffect)
        assertEquals("written", intent.output)
        assertEquals("/var/minis/offloads/tools/w.txt", intent.artifactPath)
        assertEquals(1, recovery.intents.size)
    }

    @Test
    fun `torn final line is ignored and earlier records survive`() {
        val dir = tmp.newFolder("torn")
        val journal = FileTurnJournal(dir)
        journal.recordIntent(
            "torn",
            ToolIntentRecord("c1", "file_write", "{}", 0, sideEffect = true),
        )
        val file = File(dir, FileTurnJournal.journalFileName("torn"))
        file.appendText("{\"type\":\"result\",\"callId\":\"c1\"")
        val recovery = journal.read("torn")
        assertEquals(1, recovery.intents.size)
        assertEquals(ToolIntentState.PREPARED, recovery.intents.single().state)
    }

    @Test
    fun `record appended after a torn line stays readable`() {
        val dir = tmp.newFolder("torn-append")
        val journal = FileTurnJournal(dir)
        journal.recordIntent(
            "torn-append",
            ToolIntentRecord("c1", "file_write", "{}", 0, sideEffect = true),
        )
        val file = File(dir, FileTurnJournal.journalFileName("torn-append"))
        file.appendText("{\"type\":\"result\",\"callId\":\"c1\"")
        journal.recordResult(
            "torn-append",
            ToolIntentRecord(
                "c1", "file_write", "{}", 0, sideEffect = true,
                state = ToolIntentState.COMPLETED,
                success = true,
                output = "written",
            ),
        )
        val recovery = journal.read("torn-append")
        assertEquals(1, recovery.intents.size)
        assertEquals(ToolIntentState.COMPLETED, recovery.intents.single().state)
        assertEquals("written", recovery.intents.single().output)
    }

    @Test
    fun `malformed lines are skipped without losing valid records`() {
        val dir = tmp.newFolder("badlines")
        val journal = FileTurnJournal(dir)
        journal.saveSnapshot(TurnSnapshot("bad", "s", TurnPhase.AWAITING_MODEL, 1, 5L))
        val file = File(dir, FileTurnJournal.journalFileName("bad"))
        file.appendText("{not json}\n")
        file.appendText("{\"type\":\"snapshot\",\"phase\":\"NO_SUCH_PHASE\"}\n")
        val recovery = journal.read("bad")
        assertEquals(TurnPhase.AWAITING_MODEL, recovery.snapshot?.phase)
    }

    @Test
    fun `clear removes the journal and noop journal has no recovery`() {
        val dir = tmp.newFolder("clear")
        val journal = FileTurnJournal(dir)
        journal.recordIntent(
            "gone",
            ToolIntentRecord("c1", "file_read", "{}", 0, sideEffect = false),
        )
        assertTrue(fileExists(dir, "gone"))
        journal.clear("gone")
        assertFalse(fileExists(dir, "gone"))
        assertNull(journal.read("gone").snapshot)

        TurnJournal.NONE.saveSnapshot(TurnSnapshot("x", "s", TurnPhase.IDLE, 0, 1L))
        TurnJournal.NONE.recordIntent(
            "x",
            ToolIntentRecord("c1", "file_read", "{}", 0, sideEffect = false),
        )
        assertTrue(TurnJournal.NONE.read("x").intents.isEmpty())
        assertNull(TurnJournal.NONE.loadSnapshot("x"))
    }

    private fun fileExists(dir: File, turnId: String): Boolean =
        File(dir, FileTurnJournal.journalFileName(turnId)).exists()
}
