package com.openminis.app.tools

import android.content.Context
import com.openminis.app.engine.PermissionMode
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/**
 * [P-32 / ZC-RT-018] Process cache + persistent snapshot store for subagent
 * child permissions.
 *
 * The snapshot is created when the child session is created and survives the
 * process: it is serialized into SharedPreferences (production adapter
 * [SubagentPermissionAndroid]) and restored on app start. The same adapter
 * mirrors the child's mode into the existing `permission_mode_prefs` file
 * (`mode_<sessionId>`), which is the key the chat layer already reads — no UI
 * changes are needed for the child turn to see its own snapshot.
 *
 * Pure tests attach a fake [Persistence] and simulate process death by
 * clearing the in-memory map and calling [restore].
 */
@Suppress("TooManyFunctions")
object SubagentPermissionStore {

    /** Storage seam; production = SharedPreferences, tests = in-memory map. */
    interface Persistence {
        fun loadSnapshots(): String?
        fun saveSnapshots(json: String)
        fun writeMode(sessionId: String, mode: PermissionMode)
        fun clearMode(sessionId: String) {}
    }

    private val snapshots = ConcurrentHashMap<String, SubagentPermissionPolicy.ChildPermissionSnapshot>()

    @Volatile
    private var persistence: Persistence? = null

    fun attach(persistence: Persistence?) {
        this.persistence = persistence
    }

    fun snapshotFor(sessionId: String): SubagentPermissionPolicy.ChildPermissionSnapshot? =
        snapshots[sessionId]

    /** True for every child session created under a snapshot (headless). */
    fun isChildSession(sessionId: String): Boolean = snapshots.containsKey(sessionId)

    fun register(snapshot: SubagentPermissionPolicy.ChildPermissionSnapshot) {
        snapshots[snapshot.sessionId] = snapshot
        persistence?.writeMode(snapshot.sessionId, snapshot.mode)
        persist()
    }

    fun clear(sessionId: String) {
        snapshots.remove(sessionId)
        persistence?.clearMode(sessionId)
        persist()
    }

    /**
     * Load persisted snapshots (called once at app start). Returns the count
     * restored; malformed rows are skipped rather than crashing the startup.
     */
    fun restore(): Int {
        val p = persistence ?: return 0
        val parsed = p.loadSnapshots()?.let(::parseAll) ?: emptyList()
        if (parsed.isNotEmpty()) {
            snapshots.clear()
            for (s in parsed) {
                snapshots[s.sessionId] = s
                // Re-sync the chat-layer key in case the process died between the
                // snapshot write and the mode mirror.
                p.writeMode(s.sessionId, s.mode)
            }
        }
        return parsed.size
    }

    fun all(): List<SubagentPermissionPolicy.ChildPermissionSnapshot> = snapshots.values.toList()

    /** Test hook: drop cache and detach persistence. */
    internal fun resetForTests() {
        snapshots.clear()
        persistence = null
    }

    /** Serialize the current snapshots (also used by tests). */
    internal fun serialize(): String {
        val arr = JSONArray()
        snapshots.values.forEach { arr.put(SubagentPermissionPolicy.toJson(it)) }
        return JSONObject().put("version", 1).put("snapshots", arr).toString()
    }

    private fun persist() {
        persistence?.saveSnapshots(serialize())
    }

    private fun parseAll(raw: String): List<SubagentPermissionPolicy.ChildPermissionSnapshot> {
        val out = ArrayList<SubagentPermissionPolicy.ChildPermissionSnapshot>()
        try {
            val arr = JSONObject(raw).optJSONArray("snapshots") ?: JSONArray()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let(SubagentPermissionPolicy::fromJson)?.let { out.add(it) }
            }
        } catch (e: org.json.JSONException) {
            com.openminis.app.logging.AppLogger.warning(
                "SubagentPermissionStore",
                "malformed persisted snapshots ignored: ${e.message}",
            )
        }
        return out
    }
}

/**
 * Production SharedPreferences adapter for [SubagentPermissionStore].
 * Lives in core (not UI) so subagent code can seed and restore the child's
 * mode without importing the UI `PermissionModePrefs` object.
 */
object SubagentPermissionAndroid {

    const val PREFS = "minis_subagent_permissions"
    const val KEY_SNAPSHOTS = "snapshots_json"
    private const val MODE_PREFS = "permission_mode_prefs"
    private const val MODE_KEY_PREFIX = "mode_"
    private const val PLAN_PREFS = "plan_mode_prefs"
    private const val PLAN_KEY_PREFIX = "plan_mode_"

    private fun persistenceFor(context: Context): SubagentPermissionStore.Persistence {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return object : SubagentPermissionStore.Persistence {
            override fun loadSnapshots(): String? = prefs.getString(KEY_SNAPSHOTS, null)

            override fun saveSnapshots(json: String) {
                // commit(): the snapshot must survive a process kill.
                prefs.edit().putString(KEY_SNAPSHOTS, json).commit()
            }

            override fun writeMode(sessionId: String, mode: PermissionMode) {
                if (sessionId.isBlank()) return
                app.getSharedPreferences(MODE_PREFS, Context.MODE_PRIVATE)
                    .edit().putString(MODE_KEY_PREFIX + sessionId, mode.name).commit()
            }

            override fun clearMode(sessionId: String) {
                if (sessionId.isBlank()) return
                app.getSharedPreferences(MODE_PREFS, Context.MODE_PRIVATE)
                    .edit().remove(MODE_KEY_PREFIX + sessionId).commit()
            }
        }
    }

    /** Install the persistent store and restore snapshots after process death. */
    fun install(context: Context): Int {
        SubagentPermissionStore.attach(persistenceFor(context))
        return SubagentPermissionStore.restore()
    }

    /** Register a child snapshot (attaches persistence on first use). */
    fun register(
        context: Context,
        snapshot: SubagentPermissionPolicy.ChildPermissionSnapshot,
    ) {
        if (SubagentPermissionStore.snapshotFor(snapshot.sessionId) == null) {
            // attach only if not already attached; restore() is a startup job
            SubagentPermissionStore.attach(persistenceFor(context))
        }
        SubagentPermissionStore.register(snapshot)
    }

    fun clear(context: Context, sessionId: String) {
        SubagentPermissionStore.attach(persistenceFor(context))
        SubagentPermissionStore.clear(sessionId)
    }

    /** Parent's current mode for a spawner session (UI-compatible read). */
    fun readParentMode(context: Context, sessionId: String?): PermissionMode {
        if (sessionId.isNullOrBlank()) return PermissionMode.AUTO
        val app = context.applicationContext
        val raw = app.getSharedPreferences(MODE_PREFS, Context.MODE_PRIVATE)
            .getString(MODE_KEY_PREFIX + sessionId, null)
        val legacyPlan = app.getSharedPreferences(PLAN_PREFS, Context.MODE_PRIVATE)
            .getBoolean(PLAN_KEY_PREFIX + sessionId, false)
        return SubagentPermissionPolicy.parentMode(raw, legacyPlan)
    }
}
