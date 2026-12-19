package com.openminis.app.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [P-33 / ZC-PP-026] Durable journal two-phase recovery and bounded live
 * event log.
 */
class DurableTranscriptTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `pendingOrphans reads without deleting and commit deletes after success`() {
        val dir = tmp.newFolder()
        StreamHeartbeat.appendDelta(dir, "stream-1", "recovered answer")
        val pending = DurableTranscript.pendingOrphans(dir, minChars = 1)
        assertEquals(1, pending.size)
        assertEquals("recovered answer", pending[0].text)
        assertNotNull("pending read must keep the journal", StreamHeartbeat.readText(dir, "stream-1"))

        var commits = 0
        val report = DurableTranscript.commitOrphans(dir, minChars = 1) {
            commits++
            true
        }
        assertEquals(1, commits)
        assertEquals(listOf("stream-1"), report.committed)
        assertTrue(report.complete)
        assertNull("journal deleted only after commit", StreamHeartbeat.readText(dir, "stream-1"))
    }

    @Test
    fun `commit failure keeps journal for retry and preserves data`() {
        val dir = tmp.newFolder()
        StreamHeartbeat.appendDelta(dir, "stream-fail", "precious text")
        val first = DurableTranscript.commitOrphans(dir, minChars = 1) {
            throw IllegalStateException("simulated write failure")
        }
        assertFalse(first.complete)
        assertEquals(listOf("stream-fail"), first.retained)
        assertEquals("simulated write failure", first.failures["stream-fail"])
        assertEquals("precious text", StreamHeartbeat.readText(dir, "stream-fail"))

        val second = DurableTranscript.commitOrphans(dir, minChars = 1) { true }
        assertTrue(second.complete)
        assertEquals(listOf("stream-fail"), second.committed)
        assertNull(StreamHeartbeat.readText(dir, "stream-fail"))
    }

    @Test
    fun `commit returning false retains journal without a failure entry`() {
        val dir = tmp.newFolder()
        StreamHeartbeat.appendDelta(dir, "stream-false", "still here")
        val report = DurableTranscript.commitOrphans(dir, minChars = 1) { false }
        assertFalse(report.complete)
        assertEquals(listOf("stream-false"), report.retained)
        assertTrue(report.failures.isEmpty())
        assertNotNull(StreamHeartbeat.readText(dir, "stream-false"))
    }

    @Test
    fun `delete failure is not success and leaves journal for retry`() {
        val dir = tmp.newFolder()
        StreamHeartbeat.appendDelta(dir, "stream-delete", "committed but not cleaned")
        val report = DurableTranscript.commitOrphans(
            dir,
            minChars = 1,
            deleteJournal = { _, _ -> false },
        ) { true }
        assertFalse("delete failure must keep the report incomplete", report.complete)
        assertTrue(report.committed.isEmpty())
        assertEquals(listOf("stream-delete"), report.retained)
        assertEquals("journal delete failed", report.cleanupFailures["stream-delete"])
        assertNotNull(StreamHeartbeat.readText(dir, "stream-delete"))

        val retry = DurableTranscript.commitOrphans(dir, minChars = 1) { true }
        assertTrue(retry.complete)
        assertEquals(listOf("stream-delete"), retry.committed)
        assertNull(StreamHeartbeat.readText(dir, "stream-delete"))
    }

    @Test
    fun `delete exception is captured as cleanup failure`() {
        val dir = tmp.newFolder()
        StreamHeartbeat.appendDelta(dir, "stream-delete-error", "still here")
        val report = DurableTranscript.commitOrphans(
            dir,
            minChars = 1,
            deleteJournal = { _, _ -> error("disk unavailable") },
        ) { true }
        assertFalse(report.complete)
        assertEquals(listOf("stream-delete-error"), report.retained)
        assertEquals("disk unavailable", report.cleanupFailures["stream-delete-error"])
        assertNotNull(StreamHeartbeat.readText(dir, "stream-delete-error"))
    }

    @Test
    fun `messageIdFor is deterministic per stream id`() {
        val first = DurableTranscript.messageIdFor("stream-a")
        assertEquals(first, DurableTranscript.messageIdFor("stream-a"))
        assertFalse(first == DurableTranscript.messageIdFor("stream-b"))
        assertEquals(36, first.length)
    }

    @Test
    fun `durable journal drops only a truncated final line`() {
        val dir = tmp.newFolder()
        val file = File(dir, "kill9" + StreamHeartbeat.FILE_SUFFIX)
        file.writeText(
            StreamHeartbeat.escape("complete line\n") + "\n" +
                "partial line without terminator",
        )
        val pending = DurableTranscript.pendingOrphans(dir, minChars = 1)
        assertEquals(1, pending.size)
        assertEquals("complete line\n", pending[0].text)
    }

    @Test
    fun `shouldAppend delegates to StreamDurability cadence`() {
        assertFalse(DurableTranscript.shouldAppend(1_000, 0, 511, 0))
        assertTrue(DurableTranscript.shouldAppend(1_000, 0, 512, 0))
        assertFalse(DurableTranscript.shouldAppend(6_000, 3_000, 20_000, 15_000))
        assertTrue(DurableTranscript.shouldAppend(10_000, 3_000, 20_000, 15_000))
    }

    @Test
    fun `transient deltas coalesce and finishTurn evicts them keeping durable events`() {
        val log = TranscriptEventLog(maxEvents = 100, maxTransientChars = 1_000)
        log.appendDurable("t1", "message-row")
        log.appendTransient("t1", "hel")
        log.appendTransient("t1", "lo")
        val before = log.metrics()
        assertEquals(1, before.durableCount)
        assertEquals(1, before.transientCount)
        assertEquals(5, before.transientChars)
        assertEquals("hello", log.snapshot().last().payload)

        log.finishTurn("t1")
        val after = log.metrics()
        assertEquals(1, after.durableCount)
        assertEquals(0, after.transientCount)
        assertEquals(0, after.transientChars)
        assertEquals(listOf("message-row"), log.snapshot().map { it.payload })
    }

    @Test
    fun `transient budget bounds memory for a long stream`() {
        val log = TranscriptEventLog(maxEvents = 1_000, maxTransientChars = 100)
        for (i in 0 until 10_000) {
            log.appendTransient("long-turn", "0123456789")
        }
        val metrics = log.metrics()
        assertTrue("transient chars must stay bounded", metrics.transientChars <= 100)
        assertTrue("event count must stay bounded", metrics.eventCount <= 1_000)
        val transientChars = log.snapshot()
            .filter { it.kind == TranscriptEventLog.Kind.TRANSIENT }
            .sumOf { it.payload.length }
        assertTrue(transientChars <= 100)
    }

    @Test
    fun `maxEvents is a hard ceiling and evicts the oldest events`() {
        val log = TranscriptEventLog(maxEvents = 5, maxTransientChars = 1_000)
        for (i in 1..10) log.appendDurable("t", "durable-$i")
        val snapshot = log.snapshot()
        assertEquals(5, snapshot.size)
        assertEquals(listOf("durable-6", "durable-7", "durable-8", "durable-9", "durable-10"),
            snapshot.map { it.payload })
    }

    @Test
    fun `evictTransient drops only transient events and clear resets`() {
        val log = TranscriptEventLog()
        log.appendDurable("t", "row")
        log.appendTransient("t", "delta")
        log.evictTransient()
        assertEquals(1, log.metrics().eventCount)
        assertEquals(0, log.metrics().transientCount)
        log.clear()
        assertEquals(0, log.metrics().eventCount)
        assertEquals(0, log.metrics().durableCount)
    }
}
