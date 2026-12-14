package com.openminis.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * [W3-plan-state] Durable per-session plan state: the agent's checklist
 * (`todo_write`) and the approved `plan_submit` text.
 *
 * Why this exists: both used to live only inside the conversation —
 * `TodoStore` was process memory (`engine/TodoStore.kt:5–9`: "intentionally
 * don't outlive it [the process]"), and the approved plan existed only as a
 * tool result inside the transcript. So a `/compact` summarized the plan
 * away and a process death erased the checklist; after either, the model
 * had no idea what it was in the middle of.
 *
 * Plan state is SESSION state, not conversation content: it survives
 * compaction and restarts, and the host re-injects it on every request
 * instead of relying on whatever the transcript still holds.
 *
 * Storage: one SharedPreferences entry per session (same lightweight
 * pattern as [DraftStore] — no Room migration, no second database), written
 * with `commit()`: the whole point is surviving a kill inside the async
 * `apply()` flush window. Values are the user's plan text — never logged.
 *
 * The [Logic] object is Context-free so unit tests run without Robolectric;
 * the Context overloads below are thin adapters.
 */
object SessionPlanStore {

    const val PREFS = "minis_session_plans"
    const val PLAN_PREFIX = "plan."

    /** Bump only when the JSON shape changes; [Logic.decode] is tolerant. */
    const val VERSION = 1

    /** One todo row as persisted: [status] stays a raw string (lenient parse later). */
    data class Todo(val content: String, val status: String)

    /** Everything this store knows about one session. Empty = nothing to persist. */
    data class Snapshot(
        val todos: List<Todo> = emptyList(),
        val plan: String = "",
        val summary: String = "",
    ) {
        fun isEmpty(): Boolean = todos.isEmpty() && plan.isEmpty()
    }

    /** Minimal string KV the pure [Logic] runs against (Context-free for tests). */
    interface Store {
        fun get(key: String): String?
        fun put(key: String, value: String)
        fun remove(key: String)
        fun keys(): Set<String> = emptySet()

        /**
         * Synchronous variants for the plan state: `.apply()` flushes
         * asynchronously, and a kill inside that window loses exactly the
         * thing this store exists to survive. Default delegates so test
         * stores stay one-liners.
         */
        fun putSync(key: String, value: String) = put(key, value)
        fun removeSync(key: String) = remove(key)
    }

    /**
     * The seam the engine's [com.openminis.app.engine.TodoStore] holds.
     * Context-free by design: the engine must not import Android.
     */
    interface Persistence {
        fun load(sessionId: String): Snapshot
        fun save(sessionId: String, snapshot: Snapshot)
        fun clear(sessionId: String)
    }

    object Logic {

        fun key(sessionId: String) = PLAN_PREFIX + sessionId

        fun save(store: Store, sessionId: String, snapshot: Snapshot) {
            if (sessionId.isEmpty()) return
            if (snapshot.isEmpty()) {
                store.removeSync(key(sessionId))
            } else {
                store.putSync(key(sessionId), encode(snapshot))
            }
        }

        fun load(store: Store, sessionId: String): Snapshot {
            if (sessionId.isEmpty()) return Snapshot()
            return decode(store.get(key(sessionId)))
        }

        fun clearSession(store: Store, sessionId: String) {
            if (sessionId.isEmpty()) return
            store.removeSync(key(sessionId))
        }

        /**
         * [T-session-purge] Drop the entries of sessions that no longer
         * exist. Keys this store does not own are left alone.
         */
        fun removeOrphans(store: Store, liveSessionIds: Set<String>) {
            for (key in store.keys()) {
                val sessionId = sessionIdOf(key) ?: continue
                if (sessionId !in liveSessionIds) store.remove(key)
            }
        }

        fun sessionIdOf(key: String): String? =
            if (key.startsWith(PLAN_PREFIX)) key.substring(PLAN_PREFIX.length) else null

        fun encode(snapshot: Snapshot): String {
            val obj = JSONObject().put("v", VERSION)
            if (snapshot.todos.isNotEmpty()) {
                val arr = JSONArray()
                snapshot.todos.forEach { todo ->
                    arr.put(JSONObject().put("c", todo.content).put("s", todo.status))
                }
                obj.put("todos", arr)
            }
            if (snapshot.plan.isNotEmpty()) obj.put("plan", snapshot.plan)
            if (snapshot.summary.isNotEmpty()) obj.put("summary", snapshot.summary)
            return obj.toString()
        }

        /** Tolerant parse: corrupt or old JSON yields the empty snapshot, never a crash. */
        fun decode(raw: String?): Snapshot {
            if (raw.isNullOrBlank()) return Snapshot()
            return runCatching {
                val obj = JSONObject(raw)
                val arr = obj.optJSONArray("todos")
                val todos = if (arr == null) {
                    emptyList()
                } else {
                    (0 until arr.length()).mapNotNull { i ->
                        val row = arr.optJSONObject(i) ?: return@mapNotNull null
                        // Accept both the short keys and the obvious long forms.
                        val content = row.optString("c", row.optString("content", "")).trim()
                        if (content.isEmpty()) {
                            null
                        } else {
                            Todo(content, row.optString("s", row.optString("status", "pending")))
                        }
                    }
                }
                Snapshot(
                    todos = todos,
                    plan = obj.optString("plan", ""),
                    summary = obj.optString("summary", ""),
                )
            }.getOrElse { Snapshot() }
        }
    }

    /** SharedPreferences-backed Store; plan writes are synchronous on purpose. */
    private class PrefsStore(context: Context) : Store {
        private val p = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        override fun get(key: String): String? = p.getString(key, null)
        override fun put(key: String, value: String) { p.edit().putString(key, value).apply() }
        override fun remove(key: String) { p.edit().remove(key).apply() }
        override fun putSync(key: String, value: String) { p.edit().putString(key, value).commit() }
        override fun removeSync(key: String) { p.edit().remove(key).commit() }
        override fun keys(): Set<String> = p.all.keys.toSet()
    }

    private fun store(context: Context): Store = PrefsStore(context)

    /** The engine-held persistence seam for the app process. */
    fun persistence(context: Context): Persistence = object : Persistence {
        private val st = store(context)

        override fun load(sessionId: String): Snapshot = Logic.load(st, sessionId)

        override fun save(sessionId: String, snapshot: Snapshot) =
            Logic.save(st, sessionId, snapshot)

        override fun clear(sessionId: String) = Logic.clearSession(st, sessionId)
    }

    fun load(context: Context, sessionId: String): Snapshot =
        Logic.load(store(context), sessionId)

    fun save(context: Context, sessionId: String, snapshot: Snapshot) =
        Logic.save(store(context), sessionId, snapshot)

    /** [T-session-purge] Everything this store holds for [sessionId]. */
    fun clearSession(context: Context, sessionId: String) =
        Logic.clearSession(store(context), sessionId)

    /** [T-session-purge] Drop the keys of sessions that no longer exist. */
    fun removeOrphans(context: Context, liveSessionIds: Set<String>) =
        Logic.removeOrphans(store(context), liveSessionIds)
}
