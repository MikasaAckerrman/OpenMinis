package com.openminis.app.sandbox

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [T-ask-user][P-26] Structured mid-task questions and permission prompts.
 *
 * Every request gets a unique [Request.id]. Requests are queued per session
 * ([pendingBySession], [active]) and every answer carries the request id:
 * a late tap from an old dialog can never resolve a newer request.
 *
 * A request has an explicit lifecycle ([RequestState]):
 *   PENDING -> APPROVED / DENIED / EXPIRED
 * [outcome] exposes the terminal state and the text returned to the caller.
 * TTL is mandatory: a caller-supplied non-positive TTL falls back to
 * [DEFAULT_TTL_MS], and an expired request is removed before its late answer
 * can arrive.
 *
 * UI contract (wired in P-29): collect [pendingBySession] (or [active]) and
 * pass `request.id` to [answerOption], [answerText], [skip] or [deny].
 * The id-less overloads stay for the legacy single-dialog UI until P-29.
 */
@Suppress("TooManyFunctions")
object AskUserGate {

    const val DEFAULT_TTL_MS = 300_000L
    private const val MAX_OUTCOMES = 256
    private const val INITIAL_OUTCOME_CAPACITY = 16
    private const val OUTCOME_LOAD_FACTOR = 0.75f

    enum class RequestState { PENDING, APPROVED, DENIED, EXPIRED }

    data class Option(
        val label: String,
        val description: String = "",
    )

    data class Request(
        val id: Long,
        val sessionId: String,
        val question: String,
        val options: List<Option>,
        val allowFreeText: Boolean,
        val createdAtMs: Long = 0L,
        val expiresAtMs: Long = 0L,
        val state: RequestState = RequestState.PENDING,
    )

    data class Outcome(
        val requestId: Long,
        val sessionId: String,
        val state: RequestState,
        val answer: String,
        val resolvedAtMs: Long,
    )

    private class Entry(
        val request: Request,
        val deferred: CompletableDeferred<String>,
    ) {
        var resolved: Boolean = false
    }

    /** Kept for source compatibility; same-session requests now queue. */
    const val OCCUPIED = "REFUSED: another question is already on screen — continue with your best judgment."

    private const val SKIPPED_ANSWER =
        "SKIPPED: the user closed the question — continue with your best judgment."
    private const val CANCELLED_ANSWER =
        "CANCELLED: the question was interrupted (turn stopped)."
    private const val DENIED_ANSWER = "DENIED: the user denied the request."

    @Volatile internal var clock: () -> Long = System::currentTimeMillis

    private val lock = Any()
    private val counter = AtomicLong(0)
    private val allById = mutableMapOf<Long, Entry>()
    private val activeById = mutableMapOf<Long, Entry>()
    private val activeBySession = mutableMapOf<String, Entry>()
    private val queues = mutableMapOf<String, ArrayDeque<Entry>>()
    private val outcomes = object : LinkedHashMap<Long, Outcome>(
        INITIAL_OUTCOME_CAPACITY,
        OUTCOME_LOAD_FACTOR,
        true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Outcome>?): Boolean =
            size > MAX_OUTCOMES
    }

    private val _pending = MutableStateFlow<Request?>(null)

    /** Legacy global view (oldest active request). */
    val pending: StateFlow<Request?> = _pending.asStateFlow()

    private val _active = MutableStateFlow<List<Request>>(emptyList())

    /** Published UI contract: every currently displayed request, oldest first. */
    val active: StateFlow<List<Request>> = _active.asStateFlow()

    private val _pendingBySession = MutableStateFlow<Map<String, Request>>(emptyMap())

    /** Published UI contract: the active request per session. */
    val pendingBySession: StateFlow<Map<String, Request>> = _pendingBySession.asStateFlow()

    /**
     * Queue and wait for the user's answer. Returns the answer text with the
     * legacy prefix (`USER ANSWER:`, `USER TEXT:`, `SKIPPED:`, `CANCELLED:`,
     * `TIMEOUT:`) so existing tools keep parsing it unchanged.
     */
    suspend fun ask(
        sessionId: String,
        question: String,
        options: List<Option>,
        allowFreeText: Boolean = true,
        ttlMs: Long = DEFAULT_TTL_MS,
    ): String {
        // [P-32 / ZC-RT-018] A subagent child is headless: there is no UI
        // attached to its session, so waiting here would hang until TTL.
        // Answer immediately with a denial the model can act on.
        if (com.openminis.app.tools.SubagentPermissionStore.isChildSession(sessionId)) {
            return "DENIED: subagent sessions run headless and cannot ask the user — " +
                "continue within your current permissions or report the blocker."
        }
        val effectiveTtl = if (ttlMs > 0L) ttlMs else DEFAULT_TTL_MS
        val entry = createEntry(sessionId, question, options, allowFreeText, effectiveTtl)
        val id = entry.request.id
        val timeout = askTimeoutAnswer(effectiveTtl)
        return try {
            val remaining = (entry.request.expiresAtMs - clock()).coerceAtLeast(0L)
            val answer = if (remaining > 0L) {
                withTimeoutOrNull(remaining) { entry.deferred.await() }
            } else {
                null
            }
            when {
                answer != null -> answer
                expire(id, timeout) -> timeout
                else -> entry.deferred.await()
            }
        } finally {
            // Normal resolution/expiry is already flagged resolved (no-op);
            // cancellation (turn STOP) lands here and stores DENIED.
            resolve(id, onlyActive = false, state = RequestState.DENIED, answer = CANCELLED_ANSWER)
        }
    }

    /** Answer a specific active request with an option chip label. */
    fun answerOption(requestId: Long, label: String): Boolean = resolve(
        requestId,
        onlyActive = true,
        state = if (isDenialLabel(label)) RequestState.DENIED else RequestState.APPROVED,
        answer = "USER ANSWER: $label",
    )

    /** Answer a specific active request with free text. */
    fun answerText(requestId: Long, text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        return resolve(
            requestId,
            onlyActive = true,
            state = RequestState.APPROVED,
            answer = "USER TEXT: $trimmed",
        )
    }

    /** Dismiss a specific active request — an honest no-answer verdict. */
    fun skip(requestId: Long): Boolean =
        resolve(requestId, onlyActive = true, state = RequestState.DENIED, answer = SKIPPED_ANSWER)

    /** Explicit permission denial for a specific active request. */
    fun deny(requestId: Long, reason: String = DENIED_ANSWER): Boolean =
        resolve(
            requestId,
            onlyActive = true,
            state = RequestState.DENIED,
            answer = if (reason.startsWith("DENIED")) reason else "DENIED: $reason",
        )

    /** Legacy id-less overloads for the pre-P-29 dialog. */
    fun answerOption(label: String): Boolean =
        _pending.value?.let { answerOption(it.id, label) } ?: false

    fun answerText(text: String): Boolean =
        _pending.value?.let { answerText(it.id, text) } ?: false

    fun skip(): Boolean = _pending.value?.let { skip(it.id) } ?: false

    /** Cancel every pending request for one session (session teardown). */
    fun cancelSession(sessionId: String) {
        cancelWhere { it.request.sessionId == sessionId }
    }

    /** Session teardown / turn cancelled: unblock every waiting coroutine. */
    fun cancelAll() {
        cancelWhere { true }
    }

    /** Terminal state of a request, or PENDING while queued/active; null if unknown. */
    fun stateOf(requestId: Long): RequestState? = synchronized(lock) {
        outcomes[requestId]?.state ?: if (allById.containsKey(requestId)) {
            RequestState.PENDING
        } else {
            null
        }
    }

    /** Terminal answer record for a resolved request. */
    fun outcome(requestId: Long): Outcome? = synchronized(lock) { outcomes[requestId] }

    /** Active request for one session (UI contract). */
    fun pendingFor(sessionId: String): Request? = _pendingBySession.value[sessionId]

    /** Full per-session queue, active first; useful for diagnostics and P-29 UI. */
    fun queuedFor(sessionId: String): List<Request> = synchronized(lock) {
        queues[sessionId]?.map { it.request } ?: emptyList()
    }

    internal fun resetForTests() {
        val entries = synchronized(lock) {
            val snapshot = allById.values.toList()
            snapshot.forEach { it.resolved = true }
            allById.clear()
            activeById.clear()
            activeBySession.clear()
            queues.clear()
            outcomes.clear()
            publishLocked()
            snapshot
        }
        entries.forEach { it.deferred.complete(CANCELLED_ANSWER) }
    }

    private fun createEntry(
        sessionId: String,
        question: String,
        options: List<Option>,
        allowFreeText: Boolean,
        ttlMs: Long,
    ): Entry {
        val entry = synchronized(lock) {
            val now = clock()
            val id = counter.incrementAndGet()
            val request = Request(
                id = id,
                sessionId = sessionId,
                question = question,
                options = options,
                allowFreeText = allowFreeText,
                createdAtMs = now,
                expiresAtMs = now + ttlMs,
            )
            val created = Entry(request, CompletableDeferred())
            allById[id] = created
            queues.getOrPut(sessionId) { ArrayDeque() }.addLast(created)
            promoteLocked(sessionId)
            publishLocked()
            created
        }
        return entry
    }

    private fun expire(requestId: Long, answer: String): Boolean =
        resolve(requestId, onlyActive = false, state = RequestState.EXPIRED, answer = answer)

    private fun resolve(
        requestId: Long,
        onlyActive: Boolean,
        state: RequestState,
        answer: String,
    ): Boolean {
        val entry = synchronized(lock) {
            val candidate = if (onlyActive) activeById[requestId] else allById[requestId]
            if (candidate == null || !resolveLocked(candidate, state, answer, clock())) {
                null
            } else {
                candidate
            }
        } ?: return false
        entry.deferred.complete(answer)
        return true
    }

    private fun resolveLocked(
        entry: Entry,
        state: RequestState,
        answer: String,
        now: Long,
    ): Boolean {
        if (entry.resolved) return false
        entry.resolved = true
        val id = entry.request.id
        val session = entry.request.sessionId
        allById.remove(id)
        activeById.remove(id)
        if (activeBySession[session] === entry) activeBySession.remove(session)
        queues[session]?.let { queue ->
            queue.remove(entry)
            if (queue.isEmpty()) queues.remove(session)
        }
        outcomes[id] = Outcome(id, session, state, answer, now)
        promoteLocked(session)
        publishLocked()
        return true
    }

    private fun promoteLocked(sessionId: String) {
        val queue = queues[sessionId]
        if (queue == null) {
            activeBySession.remove(sessionId)
            return
        }
        while (queue.isNotEmpty() && queue.first().resolved) queue.removeFirst()
        val head = queue.firstOrNull()
        val previous = activeBySession[sessionId]
        if (previous != null && previous !== head) activeById.remove(previous.request.id)
        if (head == null) {
            queues.remove(sessionId)
            activeBySession.remove(sessionId)
        } else {
            activeBySession[sessionId] = head
            activeById[head.request.id] = head
        }
    }

    private fun publishLocked() {
        val activeList = activeBySession.values
            .sortedBy { it.request.id }
            .map { it.request }
        _active.value = activeList
        _pendingBySession.value = activeList.associateBy { it.sessionId }
        _pending.value = activeList.firstOrNull()
    }

    private fun cancelWhere(predicate: (Entry) -> Boolean) {
        val entries = synchronized(lock) {
            val targets = allById.values.filter(predicate)
            val now = clock()
            targets.forEach {
                resolveLocked(it, RequestState.DENIED, CANCELLED_ANSWER, now)
            }
            targets
        }
        entries.forEach { it.deferred.complete(CANCELLED_ANSWER) }
    }

    private fun isDenialLabel(label: String): Boolean = askIsDenialLabel(label)
}

private const val MILLIS_PER_SECOND = 1000L
private const val MILLIS_CEIL_OFFSET = 999L

private fun askIsDenialLabel(label: String): Boolean {
    val normalized = label.trim().lowercase()
    return normalized in setOf("cancel", "deny", "skip", "reject", "no")
}

private fun askTimeoutAnswer(ttlMs: Long): String {
    val secs = ((ttlMs + MILLIS_CEIL_OFFSET) / MILLIS_PER_SECOND).coerceAtLeast(1L)
    return "TIMEOUT: the user did not answer within ${secs}s — continue with your best judgment."
}
