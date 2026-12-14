package com.openminis.app.data

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * [W2-62] One formatter per thread for the append-only journals.
 *
 * MutationJournal and NetworkJournal each built a fresh
 * `SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS")` for EVERY record — the
 * constructor, pattern parse and Locale/TimeZone setup on paths that write
 * on every tool mutation and every network call. SimpleDateFormat is not
 * thread-safe, so the reused instance is thread-local rather than shared.
 */
internal object JournalTimestamp {

    private const val PATTERN = "yyyy-MM-dd'T'HH:mm:ss.SSS"
    private const val CLOCK_PATTERN = "HH:mm:ss"

    private val formatter = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat(PATTERN, Locale.US).apply { timeZone = TimeZone.getDefault() }
    }

    private val clock = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat(CLOCK_PATTERN, Locale.US)
    }

    fun now(): String = formatter.get()!!.format(Date())

    /** Wall-clock time for a record line ("HH:mm:ss"). */
    fun clockNow(): String = clock.get()!!.format(Date())
}
