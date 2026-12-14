package com.openminis.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** [W2-62] The shared thread-local journal timestamp. */
class JournalTimestampTest {

    private val iso = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}""")
    private val clock = Regex("""\d{2}:\d{2}:\d{2}""")

    @Test
    fun `the record timestamp keeps the journal pattern`() {
        assertTrue(JournalTimestamp.now().matches(iso))
        assertTrue(JournalTimestamp.clockNow().matches(clock))
    }

    @Test
    fun `many threads format concurrently without corruption`() {
        val threads = 8
        val perThread = 200
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val bad = java.util.Collections.synchronizedList(mutableListOf<String>())
        repeat(threads) {
            Thread {
                start.await()
                repeat(perThread) {
                    val record = JournalTimestamp.now()
                    val time = JournalTimestamp.clockNow()
                    if (!record.matches(iso)) bad += record
                    if (!time.matches(clock)) bad += time
                }
                done.countDown()
            }.start()
        }
        start.countDown()
        assertTrue("threads did not finish", done.await(10, TimeUnit.SECONDS))
        assertEquals(emptyList<String>(), bad)
    }
}
