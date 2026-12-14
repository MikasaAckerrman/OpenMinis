package com.openminis.app.engine

import com.openminis.app.data.SessionPlanStore

/**
 * [T-todo-store] Per-session working checklist, engine-side.
 *
 * [W3-plan-state] The checklist and the approved `plan_submit` text are
 * SESSION STATE, not conversation content: they are persisted through
 * [SessionPlanStore] (SharedPreferences, keyed by session id) and reloaded
 * on demand, so they survive `/compact` (which rewrites the transcript)
 * and process death (which used to erase the in-memory map). The host
 * re-injects them per request through [planBlock] — see the directive for
 * the one-line host wiring.
 *
 * Write semantics: a write REPLACES the session's whole list (send the
 * complete state, not a delta) — idempotent, no merge logic, no drift
 * between what the model believes and what the user sees. A write never
 * touches the approved plan; the two are independent session facts.
 */
enum class TodoStatus {
    PENDING, IN_PROGRESS, DONE;

    companion object {
        /** Lenient normalization — providers emit creative status strings. */
        fun fromString(raw: String): TodoStatus = when (raw.trim().lowercase()) {
            "in_progress", "active", "doing" -> IN_PROGRESS
            "done", "complete", "completed" -> DONE
            else -> PENDING
        }
    }
}

data class TodoItem(val content: String, val status: TodoStatus)

class TodoStore(val maxItems: Int = 50) {

    /** The approved plan as stored: full markdown + the submit-time one-liner. */
    data class ApprovedPlan(val text: String, val summary: String)

    private val bySession = java.util.concurrent.ConcurrentHashMap<String, List<TodoItem>>()
    private val approved = java.util.concurrent.ConcurrentHashMap<String, ApprovedPlan>()

    /**
     * Sessions already consulted in the backing store — absent from
     * [bySession]/[approved] after this means "no saved state", so a read
     * does not hit the preferences file twice.
     */
    private val loadedSessions = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var persistence: SessionPlanStore.Persistence? = null

    /**
     * Wire the durable backing store. Called once from `MinisApp.onCreate`;
     * JVM tests pass an in-memory [SessionPlanStore.Persistence]. Without it
     * the store is the old process-memory map (unit tests, headless runs).
     */
    fun attach(persistence: SessionPlanStore.Persistence?) {
        this.persistence = persistence
        // An attach after a session was already touched must not keep it
        // permanently "loaded but empty" — re-consult the backing store.
        loadedSessions.clear()
    }

    /** Load the session's persisted state once, before the first read/write. */
    @Synchronized
    private fun ensureLoaded(sessionId: String) {
        if (sessionId.isEmpty()) return
        if (!loadedSessions.add(sessionId)) return
        val saved = runCatching { persistence?.load(sessionId) }.getOrNull() ?: return
        if (saved.todos.isNotEmpty()) {
            bySession[sessionId] = saved.todos.map {
                TodoItem(it.content, TodoStatus.fromString(it.status))
            }
        }
        if (saved.plan.isNotEmpty()) {
            approved[sessionId] = ApprovedPlan(saved.plan, saved.summary)
        }
    }

    /**
     * Replace the session's list. Over-long input is truncated to
     * [maxItems] and the stored list is returned (adapters that want a hard
     * error on overflow check size before calling). An empty list clears.
     */
    @Synchronized
    fun write(sessionId: String, items: List<TodoItem>): List<TodoItem> {
        ensureLoaded(sessionId)
        val bounded = items.take(maxItems)
        if (bounded.isEmpty()) bySession.remove(sessionId) else bySession[sessionId] = bounded
        persist(sessionId)
        notifyObservers(sessionId)
        return bounded
    }

    @Synchronized
    fun read(sessionId: String): List<TodoItem> {
        ensureLoaded(sessionId)
        return bySession[sessionId] ?: emptyList()
    }

    @Synchronized
    fun clear(sessionId: String) {
        bySession.remove(sessionId)
        approved.remove(sessionId)
        loadedSessions.add(sessionId) // a cleared session must not reload stale prefs
        runCatching { persistence?.clear(sessionId) }
        notifyObservers(sessionId)
    }

    // ── [W3-plan-state] The approved plan ───────────────────────────────

    /**
     * Persist [plan] as the session's approved plan (called by
     * tools/PlanSubmitTool on approval). A blank plan clears it; a second
     * approval replaces the first.
     */
    @Synchronized
    fun saveApprovedPlan(sessionId: String, plan: String, summary: String = "") {
        if (sessionId.isEmpty()) return
        ensureLoaded(sessionId)
        if (plan.isBlank()) {
            approved.remove(sessionId)
        } else {
            approved[sessionId] = ApprovedPlan(plan, summary.trim())
        }
        persist(sessionId)
        notifyObservers(sessionId)
    }

    @Synchronized
    fun approvedPlan(sessionId: String): String {
        ensureLoaded(sessionId)
        return approved[sessionId]?.text ?: ""
    }

    @Synchronized
    fun approvedSummary(sessionId: String): String {
        ensureLoaded(sessionId)
        return approved[sessionId]?.summary ?: ""
    }

    @Synchronized
    private fun persist(sessionId: String) {
        if (sessionId.isEmpty()) return
        val p = persistence ?: return
        val plan = approved[sessionId]
        val snapshot = SessionPlanStore.Snapshot(
            todos = (bySession[sessionId] ?: emptyList()).map {
                SessionPlanStore.Todo(it.content, it.status.name.lowercase())
            },
            plan = plan?.text ?: "",
            summary = plan?.summary ?: "",
        )
        runCatching { p.save(sessionId, snapshot) }
    }

    // ── [W3-plan-state] The host-facing block ───────────────────────────

    /**
     * Ready-to-inject "current plan" block for every request, or null when
     * the session has neither a checklist nor an approved plan (ordinary
     * chats pay nothing).
     *
     * The host appends this to its system prompt on EVERY request (see
     * U8 in the UI directive) — it is deliberately not stored in the
     * history, so `/compact` can neither summarize nor duplicate it. The
     * block is built from session state each call, so the next request
     * after `todo_write`/`plan_submit` already carries the update.
     *
     * Bounds: at most [maxItems] todo lines (an IN_PROGRESS item is never
     * dropped — it is selected first) and [inlinePlanChars] characters of
     * the approved plan, with a pointer at `todo_read` for the whole text.
     */
    @Synchronized
    fun planBlock(
        sessionId: String,
        inlinePlanChars: Int = 2_000,
        maxItems: Int = 20,
    ): String? {
        if (sessionId.isEmpty()) return null
        ensureLoaded(sessionId)
        val items = bySession[sessionId] ?: emptyList()
        val plan = approved[sessionId]?.text ?: ""
        if (items.isEmpty() && plan.isEmpty()) return null

        return buildString {
            append(HEADER)
            if (items.isNotEmpty()) {
                append("\nTODO [").append(items.count { it.status == TodoStatus.DONE })
                    .append('/').append(items.size).append(']')
                val shown = selectItems(items, maxItems)
                shown.forEach { item ->
                    append('\n').append(marker(item.status)).append(' ').append(item.content)
                }
                val hidden = items.size - shown.size
                if (hidden > 0) {
                    append("\n…(+").append(hidden).append(" more — todo_read shows all)")
                }
            }
            if (plan.isNotEmpty()) {
                if (plan.length <= inlinePlanChars) {
                    append("\nAPPROVED PLAN:\n").append(plan)
                } else {
                    append("\nAPPROVED PLAN (").append(plan.length).append(" chars):\n")
                    val head = safePrefix(plan, inlinePlanChars)
                    append(head)
                    append("\n…(").append(plan.length - head.length)
                        .append(" more chars — todo_read returns the full plan)")
                }
            }
        }
    }

    // ── [B46-plan-sheet] Reactive view for the UI ───────────────────────

    /**
     * Compose-facing view of a session's checklist: the top-bar chip and
     * the plan sheet collect this, so an agent's `todo_write` updates the
     * UI on the fly. The engine keeps using [read] — the plain map path.
     * A flow is created on first observe and STAYS (write to an empty
     * list on clear), so an observer never freezes on a stale list.
     */
    private val observers =
        java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.flow.MutableStateFlow<List<TodoItem>>>()

    fun observe(sessionId: String): kotlinx.coroutines.flow.StateFlow<List<TodoItem>> =
        observers.getOrPut(sessionId) {
            kotlinx.coroutines.flow.MutableStateFlow(read(sessionId))
        }

    fun notifyObservers(sessionId: String) {
        observers[sessionId]?.value = read(sessionId)
    }

    companion object {
        private const val HEADER = "CURRENT PLAN (session state — survives /compact and restarts)"

        /**
         * Process-wide default instance. Adapters (tools/TodoTool) hang off
         * this until the tool-dispatch migration (M6) injects the store
         * through ToolContext.
         */
        val shared: TodoStore by lazy { TodoStore() }

        /** The user-visible rendering — ✓ done, ▸ active, ○ pending. */
        fun render(items: List<TodoItem>): String {
            val done = items.count { it.status == TodoStatus.DONE }
            return buildString {
                append("TODO [").append(done).append('/').append(items.size).append("]\n")
                items.forEach { item ->
                    append(marker(item.status)).append(' ').append(item.content).append('\n')
                }
            }.trim()
        }

        private fun marker(status: TodoStatus): String = when (status) {
            TodoStatus.DONE -> "✓"
            TodoStatus.IN_PROGRESS -> "▸"
            TodoStatus.PENDING -> "○"
        }

        /**
         * At most [max] items for the request block: every IN_PROGRESS row
         * first (the model must never lose the step it is working on), then
         * the rest in list order; output keeps the original order.
         */
        private fun selectItems(items: List<TodoItem>, max: Int): List<TodoItem> {
            if (max <= 0) return emptyList()
            if (items.size <= max) return items
            val keep = mutableListOf<Int>()
            items.forEachIndexed { i, item ->
                if (item.status == TodoStatus.IN_PROGRESS && keep.size < max) keep += i
            }
            items.indices.forEach { i ->
                if (keep.size < max && i !in keep) keep += i
            }
            keep.sort()
            return keep.map { items[it] }
        }

        /** [inlinePlanChars] may not split a surrogate pair. */
        private fun safePrefix(text: String, max: Int): String {
            if (max <= 0) return ""
            if (text.length <= max) return text
            var end = max
            if (text[end - 1].isHighSurrogate()) end--
            return text.substring(0, end)
        }
    }
}
