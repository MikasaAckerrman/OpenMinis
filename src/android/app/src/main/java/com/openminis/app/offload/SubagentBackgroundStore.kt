package com.openminis.app.offload

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/** [P-32 / ZC-RT-020] One background subagent active when the process died. */
data class BackgroundRunRecord(
    val taskId: String,
    val teamId: String?,
    val role: String,
    val task: String,
    val startedAtMs: Long,
)

/**
 * [P-32 / ZC-RT-020] Durable metadata of active background subagent runs.
 *
 * Before P-32 a background spawn lived only in [SubagentExecutor]'s memory:
 * when the process died, the only trace was the board row closed by the
 * startup orphan sweep (and the child itself was gone). This store persists
 * the active run metadata (task id, team, role, task preview, start time)
 * so the next process can restore the fact of the run, close its board row
 * with an honest "interrupted by process restart" result and report the
 * interrupted ids.
 *
 * Pure persistence seam: production uses SharedPreferences via
 * [SubagentBackgroundAndroid]; tests use an in-memory map and simulate
 * process death by clearing the in-memory registry and calling [restore].
 */
object SubagentBackgroundStore {

    interface Persistence {
        fun load(): String?
        fun save(json: String)
    }

    private val active = ConcurrentHashMap<String, BackgroundRunRecord>()

    @Volatile
    private var persistence: Persistence? = null

    fun attach(persistence: Persistence?) {
        this.persistence = persistence
    }

    fun start(record: BackgroundRunRecord) {
        active[record.taskId] = record
        persist()
    }

    fun finish(taskId: String) {
        active.remove(taskId)
        persist()
    }

    fun active(): List<BackgroundRunRecord> = active.values.toList()

    /**
     * Load the runs left behind by a dead process, clear them from storage
     * and return them so the caller can close their board rows. No live
     * coroutine exists for them: the boot is a new process.
     */
    fun restore(): List<BackgroundRunRecord> {
        val p = persistence ?: return emptyList()
        val parsed = p.load()?.let(::parseAll) ?: emptyList()
        active.clear()
        persist()
        return parsed
    }

    internal fun resetForTests() {
        active.clear()
        persistence = null
    }

    private fun persist() {
        val arr = JSONArray()
        active.values.forEach { arr.put(recordToJson(it)) }
        persistence?.save(JSONObject().put("version", 1).put("runs", arr).toString())
    }

    private fun recordToJson(r: BackgroundRunRecord): JSONObject = JSONObject().apply {
        put("taskId", r.taskId)
        if (r.teamId != null) put("teamId", r.teamId)
        put("role", r.role)
        put("task", r.task)
        put("startedAtMs", r.startedAtMs)
    }

    private fun parseAll(raw: String): List<BackgroundRunRecord> {
        val out = ArrayList<BackgroundRunRecord>()
        try {
            val arr = JSONObject(raw).optJSONArray("runs") ?: JSONArray()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let(::parseRecord)?.let { out.add(it) }
            }
        } catch (e: org.json.JSONException) {
            com.openminis.app.logging.AppLogger.warning(
                "SubagentBackgroundStore",
                "malformed persisted runs ignored: ${e.message}",
            )
        }
        return out
    }

    private fun parseRecord(o: JSONObject): BackgroundRunRecord? {
        val id = o.optString("taskId", "").trim()
        if (id.isEmpty()) return null
        return BackgroundRunRecord(
            taskId = id,
            teamId = o.optString("teamId", "").ifBlank { null },
            role = o.optString("role", ""),
            task = o.optString("task", ""),
            startedAtMs = o.optLong("startedAtMs", 0L),
        )
    }
}

/** Production SharedPreferences adapter for [SubagentBackgroundStore]. */
object SubagentBackgroundAndroid {

    private const val PREFS = "minis_subagent_runs"
    private const val KEY_RUNS = "active_runs_json"

    private fun adapter(context: Context): SubagentBackgroundStore.Persistence {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return object : SubagentBackgroundStore.Persistence {
            override fun load(): String? = prefs.getString(KEY_RUNS, null)

            override fun save(json: String) {
                prefs.edit().putString(KEY_RUNS, json).commit()
            }
        }
    }

    fun attachTo(context: Context) {
        SubagentBackgroundStore.attach(adapter(context))
    }

    /** Install persistence and return runs left by the previous process. */
    fun install(context: Context): List<BackgroundRunRecord> {
        attachTo(context)
        return SubagentBackgroundStore.restore()
    }
}
