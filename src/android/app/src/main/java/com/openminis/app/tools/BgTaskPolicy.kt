package com.openminis.app.tools

import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * [P-32 / ZC-RT-025] Pure policy for the background-task tracker:
 * event-first waiting with an exponential backoff fallback, plus the
 * persisted snapshot shape that survives process death.
 *
 * The old tracker only had a synchronous poll (`bg_check`). Waiting for a
 * task meant busy-polling the log/shell; this policy lets the tracker wake
 * on an event and use bounded exponential backoff only when the event is
 * missed (e.g. a race or a restored process row).
 */
object BgTaskPolicy {

    const val DEFAULT_BACKOFF_BASE_MS = 250L
    const val DEFAULT_BACKOFF_MAX_MS = 8_000L
    const val DEFAULT_BACKOFF_ATTEMPTS = 12

    const val STATE_RUNNING = "RUNNING"
    const val STATE_LOST = "LOST"

    private val TERMINAL_STATES = setOf("DONE", "FAILED", "TIMEOUT", "KILLED", STATE_LOST)

    fun isTerminal(state: String): Boolean = state in TERMINAL_STATES

    /** Exponential backoff: base, 2*base, 4*base, … capped at [maxMs]. */
    fun backoffDelayMs(
        attempt: Int,
        baseMs: Long = DEFAULT_BACKOFF_BASE_MS,
        maxMs: Long = DEFAULT_BACKOFF_MAX_MS,
    ): Long {
        val base = baseMs.coerceAtLeast(1L)
        val cap = maxMs.coerceAtLeast(base)
        var delay = base
        var i = attempt.coerceAtLeast(0)
        while (i > 0 && delay < cap) {
            delay *= 2
            i--
        }
        return delay.coerceAtMost(cap)
    }

    /**
     * Event-first wait: suspends on [awaitEvent] (a CompletableDeferred in
     * the tracker) and wakes the instant the terminal signal fires. If the
     * event does not fire within the current backoff slice, the state is
     * re-checked and the next slice is twice as long — polling never runs
     * unbounded and never at a fixed 1s battery cost.
     */
    suspend fun awaitTerminal(
        isTerminal: () -> Boolean,
        awaitEvent: suspend () -> Unit,
        timeoutMs: Long,
    ): Boolean = when {
        isTerminal() -> true
        timeoutMs <= 0L -> false
        else -> withTimeoutOrNull(timeoutMs) {
            var attempt = 0
            while (!isTerminal()) {
                withTimeoutOrNull(backoffDelayMs(attempt++)) { awaitEvent() }
            }
            true
        } ?: isTerminal()
    }

    /** One persisted background task row (metadata + log location). */
    data class Snapshot(
        val id: String,
        val sessionId: String,
        val command: String,
        val startedAtMs: Long,
        val state: String,
        val exitCode: Int? = null,
        val guestLogPath: String,
        val hostLogPath: String,
    )

    fun snapshotToJson(s: Snapshot): JSONObject = JSONObject().apply {
        put("id", s.id)
        put("sessionId", s.sessionId)
        put("command", s.command)
        put("startedAtMs", s.startedAtMs)
        put("state", s.state)
        if (s.exitCode != null) put("exitCode", s.exitCode)
        put("guestLogPath", s.guestLogPath)
        put("hostLogPath", s.hostLogPath)
    }

    fun snapshotFromJson(o: JSONObject): Snapshot? {
        val id = o.optString("id", "").trim()
        if (id.isEmpty()) return null
        return Snapshot(
            id = id,
            sessionId = o.optString("sessionId", ""),
            command = o.optString("command", ""),
            startedAtMs = o.optLong("startedAtMs", 0L),
            state = o.optString("state", STATE_LOST),
            exitCode = if (o.has("exitCode")) o.optInt("exitCode") else null,
            guestLogPath = o.optString("guestLogPath", ""),
            hostLogPath = o.optString("hostLogPath", ""),
        )
    }

    fun encodeSnapshots(snapshots: List<Snapshot>): String {
        val arr = JSONArray()
        snapshots.forEach { arr.put(snapshotToJson(it)) }
        return JSONObject().put("version", 1).put("tasks", arr).toString()
    }

    fun decodeSnapshots(raw: String?): List<Snapshot> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = ArrayList<Snapshot>()
        try {
            val arr = JSONObject(raw).optJSONArray("tasks") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                snapshotFromJson(o)?.let { out.add(it) }
            }
        } catch (_: Exception) {
            // Malformed persisted JSON is ignored; the log files remain on disk.
        }
        return out
    }

    /**
     * Restore after process death: every task still marked RUNNING belonged
     * to the dead process, so it becomes LOST. Terminal rows keep their
     * state; the log file remains readable.
     */
    fun restoreSnapshots(snapshots: List<Snapshot>): List<Snapshot> =
        snapshots.map { s ->
            if (s.state == STATE_RUNNING) s.copy(state = STATE_LOST, exitCode = null) else s
        }
}
