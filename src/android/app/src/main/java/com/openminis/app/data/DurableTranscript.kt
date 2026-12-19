package com.openminis.app.data

import java.io.File
import java.util.UUID

/**
 * [P-33 / ZC-PP-026] Durable transcript / journal recovery API.
 *
 * The SQLite `messages` table is the durable transcript; [StreamHeartbeat]
 * files are the in-flight crash journal. Two-phase recovery closes the loss
 * window of the legacy one-phase `recoverOrphans`: files are read without
 * deletion, every orphan is handed to a commit callback that writes the
 * durable row, and the journal file is deleted only after that commit
 * succeeded. A process death before the commit leaves the journal on disk for
 * the next start; a failed commit keeps it for retry. The cadence policy is
 * [StreamDurability.shouldHeartbeat], shared with the streaming path.
 */
object DurableTranscript {

    data class RecoveryReport(
        val committed: List<String>,
        val retained: List<String>,
        val failures: Map<String, String>,
        val cleanupFailures: Map<String, String> = emptyMap(),
    ) {
        val complete: Boolean
            get() = retained.isEmpty() && failures.isEmpty() && cleanupFailures.isEmpty()
    }

    /** Deterministic durable-row id for a journal stream (idempotent replay). */
    fun messageIdFor(streamId: String): String =
        UUID.nameUUIDFromBytes(
            "openminis.durable-transcript:$streamId".toByteArray(Charsets.UTF_8),
        ).toString()

    /** Read surviving orphans without consuming them. */
    fun pendingOrphans(
        dir: File,
        minChars: Int = StreamDurability.FIRST_WRITE_CHARS,
    ): List<StreamHeartbeat.Orphan> = StreamHeartbeat.readOrphans(dir, minChars)

    /** Cadence gate shared with the live streaming path (StreamDurability). */
    fun shouldAppend(nowMs: Long, lastMs: Long, len: Int, lastLen: Int): Boolean =
        StreamDurability.shouldHeartbeat(nowMs, lastMs, len, lastLen)

    /**
     * Two-phase recovery: invoke [commit] for each surviving orphan; delete
     * its journal only when [commit] returns true AND the deletion actually
     * succeeded. A process death after the durable insert but before deletion
     * leaves the journal for an idempotent replay (callers build the row with
     * [messageIdFor]); a failed delete is reported in
     * [RecoveryReport.cleanupFailures] and is not counted as complete.
     */
    @Suppress("TooGenericExceptionCaught")
    fun commitOrphans(
        dir: File,
        minChars: Int = StreamDurability.FIRST_WRITE_CHARS,
        deleteJournal: (File, String) -> Boolean = StreamHeartbeat::deleteJournal,
        commit: (StreamHeartbeat.Orphan) -> Boolean,
    ): RecoveryReport {
        val committed = ArrayList<String>()
        val retained = ArrayList<String>()
        val failures = LinkedHashMap<String, String>()
        val cleanupFailures = LinkedHashMap<String, String>()
        for (orphan in StreamHeartbeat.readOrphans(dir, minChars)) {
            val ok = try {
                commit(orphan)
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                failures[orphan.streamId] = e.message ?: e.javaClass.simpleName
                false
            }
            if (!ok) {
                retained.add(orphan.streamId)
                continue
            }
            val deleted = try {
                deleteJournal(dir, orphan.streamId)
            } catch (e: RuntimeException) {
                cleanupFailures[orphan.streamId] = e.message ?: e.javaClass.simpleName
                false
            }
            if (deleted) {
                committed.add(orphan.streamId)
            } else {
                retained.add(orphan.streamId)
                cleanupFailures.putIfAbsent(orphan.streamId, "journal delete failed")
            }
        }
        return RecoveryReport(committed, retained, failures, cleanupFailures)
    }
}

/**
 * [P-33 / ZC-PP-026] Bounded in-memory live event log for a streaming turn.
 *
 * Durable transcript rows live in SQLite; this log only holds the live UI /
 * event tail. Transient deltas (reasoning/text chunks) are coalesced per turn
 * and evicted at turn end or when the transient character budget is exceeded,
 * so a long session cannot balloon memory with token-by-token events. Durable
 * events are kept as a bounded window as well; [maxEvents] is a hard ceiling.
 */
@Suppress("TooManyFunctions")
class TranscriptEventLog(
    private val maxEvents: Int = DEFAULT_MAX_EVENTS,
    private val maxTransientChars: Int = DEFAULT_MAX_TRANSIENT_CHARS,
) {

    enum class Kind { DURABLE, TRANSIENT }

    data class Event(
        val seq: Long,
        val kind: Kind,
        val turnId: String,
        val payload: String,
    )

    data class Metrics(
        val eventCount: Int,
        val durableCount: Int,
        val transientCount: Int,
        val transientChars: Int,
    )

    private val events = ArrayDeque<Event>()
    private var nextSeq = 1L
    private var transientChars = 0
    private var transientCount = 0

    init {
        require(maxEvents > 0) { "maxEvents must be positive" }
        require(maxTransientChars >= 0) { "maxTransientChars must be non-negative" }
    }

    @Synchronized
    fun appendDurable(turnId: String, payload: String): Long {
        val event = Event(nextSeq++, Kind.DURABLE, turnId, payload)
        events.addLast(event)
        enforceLimits()
        return event.seq
    }

    @Synchronized
    fun appendTransient(turnId: String, delta: String): Long {
        if (delta.isEmpty()) return 0L
        val last = events.lastOrNull()
        val merged = if (last != null && canMerge(last, turnId, delta)) merge(last, delta) else null
        return merged?.seq ?: appendNewTransient(turnId, delta)
    }

    private fun canMerge(last: Event, turnId: String, delta: String): Boolean =
        last.kind == Kind.TRANSIENT && last.turnId == turnId &&
            last.payload.length + delta.length <= maxTransientChars

    private fun merge(last: Event, delta: String): Event {
        events.removeLast()
        val merged = last.copy(payload = last.payload + delta)
        events.addLast(merged)
        transientChars += delta.length
        enforceLimits()
        return merged
    }

    private fun appendNewTransient(turnId: String, delta: String): Long {
        val event = Event(nextSeq++, Kind.TRANSIENT, turnId, delta)
        events.addLast(event)
        transientChars += delta.length
        transientCount++
        enforceLimits()
        return event.seq
    }

    /** Turn window ended: drop every transient delta belonging to [turnId]. */
    @Synchronized
    fun finishTurn(turnId: String) {
        val kept = ArrayList<Event>(events.size)
        for (event in events) {
            if (event.kind == Kind.TRANSIENT && event.turnId == turnId) {
                transientChars -= event.payload.length
                transientCount--
            } else {
                kept.add(event)
            }
        }
        events.clear()
        events.addAll(kept)
    }

    /** Drop all transient events (e.g. after commit/restart boundary). */
    @Synchronized
    fun evictTransient() {
        val kept = ArrayList<Event>(events.size)
        for (event in events) {
            if (event.kind != Kind.TRANSIENT) kept.add(event)
        }
        events.clear()
        events.addAll(kept)
        transientChars = 0
        transientCount = 0
    }

    @Synchronized
    fun snapshot(): List<Event> = events.toList()

    @Synchronized
    fun metrics(): Metrics = Metrics(
        eventCount = events.size,
        durableCount = events.size - transientCount,
        transientCount = transientCount,
        transientChars = transientChars,
    )

    @Synchronized
    fun clear() {
        events.clear()
        transientChars = 0
        transientCount = 0
    }

    private fun enforceLimits() {
        while (transientChars > maxTransientChars && transientCount > 0) {
            val oldestTransient = events.firstOrNull { it.kind == Kind.TRANSIENT } ?: break
            events.remove(oldestTransient)
            transientChars -= oldestTransient.payload.length
            transientCount--
        }
        while (events.size > maxEvents) {
            val oldest = events.removeFirst()
            if (oldest.kind == Kind.TRANSIENT) {
                transientChars -= oldest.payload.length
                transientCount--
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_EVENTS = 2_000
        const val DEFAULT_MAX_TRANSIENT_CHARS = 64_000
    }
}
