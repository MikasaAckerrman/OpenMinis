package com.openminis.app.data.repository

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.openminis.app.data.PromptFragmentCap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Manages MCP (Model Context Protocol) server configs.
 *
 * Mirrors [SkillRepository] in architecture, but the source of truth for the
 * server list is a single Claude-Desktop-compatible JSON file rather than a
 * SQLite table:
 *   - Server configs live in `/var/minis/mcp-servers/servers.json` (host:
 *     `minis-global/mcp-servers/servers.json`) in the `{ "mcpServers": { … } }`
 *     format. This is the SAME file the `minis-mcp-cli` Python tool reads/writes
 *     inside PRoot, and the file browser can edit — so all three surfaces stay
 *     in sync without an Android-side sync layer (matches Android's local-only
 *     skills/provider model; no CloudKit / whole-file sync here).
 *   - Session enable/disable overrides live in `mcp_session_overrides` (SQLite),
 *     exactly mirroring SkillRepository's `session_skill_overrides`.
 *   - Prompt-fragment generation discloses the Top-N enabled servers, reusing
 *     the same description-truncation cap as skills.
 *
 * No usage-count / recent-use tracking is persisted server-side (the CLI owns
 * invocation); "recent" ordering falls back to recent-add (createdAt desc),
 * which is the best signal Android has locally.
 */
class MCPRepository(private val context: Context) {

    companion object {
        private const val TAG = "MCPRepository"
        private const val DB_NAME = "mcp.db"
        private const val DB_VERSION = 1

        /**
         * [P-16] Prompt caps: at most 10 servers and at most 3 000 chars for
         * the whole fragment (note included). 20 used to let heavy-install
         * exceed the 25K-token constant-start target together with 20 skills.
         */
        const val MAX_MCPS_IN_PROMPT = 10
        // Reuse the skill description cap so MCP notes truncate identically.
        const val MAX_NOTE_LENGTH = 200
        const val MAX_MCP_FRAGMENT_CHARS = 3_000
    }

    // -- Data Types --

    /**
     * A single MCP server entry. [id] is the server name (the key in the
     * `mcpServers` object). Exactly one transport is populated: HTTP/SSE
     * (url + headers) OR STDIO (command + args + env).
     */
    data class MCPServerConfig(
        val id: String,
        val note: String? = null,
        val enabled: Boolean = true,
        /** 24×24 favicon URL shown in UI. Null = use generic icon. */
        val iconUrl: String? = null,
        // HTTP / SSE transport
        val url: String? = null,
        val headers: Map<String, String> = emptyMap(),
        // STDIO transport
        val command: String? = null,
        val args: List<String> = emptyList(),
        val env: Map<String, String> = emptyMap(),
        /**
         * Per-server startup/handshake timeout (seconds) for a STDIO server's
         * first MCP `initialize`. Minis config, not MCP protocol; enforcement is
         * entirely in the in-guest `minis-mcp-cli` daemon. Round-tripped verbatim
         * so an edit/import/export never drops it. Null = daemon default (60s).
         * [T-mcp-startup-timeout]
         */
        val startupTimeoutSeconds: Int? = null,
        /**
         * [P-57] ZCode-compatible per-server knobs: pool isolation
         * (`session` default or `workspace`), MCP protocol version, default
         * per-tool timeout and server-wide `alwaysLoad` projection.
         */
        val isolation: String? = null,
        val protocolVersion: String? = null,
        val timeoutMs: Long? = null,
        val alwaysLoad: Boolean? = null,
        /**
         * [T-android-mcp-oauth] Non-secret OAuth config for an HTTP/SSE
         * server (client id + endpoints + scopes). Null = no OAuth (static
         * headers only). The client secret and issued tokens are NOT here — they
         * live in [com.openminis.app.mcp.oauth.MCPOAuthStore]. Round-tripped
         * verbatim through servers.json.
         */
        val oauth: com.openminis.app.mcp.oauth.MCPOAuthConfig? = null,
        /** Local-only: when this entry was first written, for recent-add ordering. */
        val createdAt: Long = System.currentTimeMillis(),
    ) {
        val isStdio: Boolean get() = !command.isNullOrBlank()
        /** Short transport descriptor for list rows: the URL or the command line. */
        val transportSummary: String
            get() = if (isStdio) {
                (listOf(command).plus(args)).joinToString(" ").trim()
            } else {
                url ?: ""
            }
    }

    // -- State --

    private val _servers = MutableStateFlow<List<MCPServerConfig>>(emptyList())
    val servers: StateFlow<List<MCPServerConfig>> = _servers.asStateFlow()

    private val db: SQLiteDatabase by lazy {
        McpDbHelper(context).writableDatabase
    }

    /** Host dir backing `/var/minis/mcp-servers` (mirrors skills' minis-global dir). */
    private val mcpDir: File
        get() = File(context.filesDir, "minis-global/mcp-servers")

    private val serversFile: File
        get() = File(mcpDir, "servers.json")

    init {
        load()
    }

    // -- Load / Save (servers.json is the source of truth) --

    /** Re-read `servers.json` from disk and re-publish [servers]. */
    fun load() {
        _servers.value = readServersFile()
    }

    /** Alias matching SkillRepository.reloadFromDisk() so callers read symmetrically. */
    // [W1-mcp-statchate] buildSystemPrompt calls reloadFromDisk() EVERY round;
    // SkillRepository's stat-gate pattern bounds its re-read, this one re-read
    // and re-parsed servers.json from flash per round (17/day + every retry).
    // Same dir-stamp discipline: skip the load when the file has not changed.
    private var lastServersStamp: Pair<Long, Long>? = null  // (lastModified, length)

    fun reloadFromDisk() {
        val f = serversFile
        val stamp = if (f.exists()) f.lastModified() to f.length() else null
        if (stamp == lastServersStamp) return
        lastServersStamp = stamp
        load()
    }

    private fun readServersFile(): List<MCPServerConfig> {
        val file = serversFile
        if (!file.exists()) return emptyList()
        val text = try { file.readText() } catch (e: Exception) {
            Log.w(TAG, "Failed to read servers.json: ${e.message}")
            return emptyList()
        }
        if (text.isBlank()) return emptyList()
        val root = try { JSONObject(text) } catch (e: Exception) {
            Log.w(TAG, "servers.json is not valid JSON: ${e.message}")
            return emptyList()
        }
        val obj = root.optJSONObject("mcpServers") ?: return emptyList()
        val out = mutableListOf<MCPServerConfig>()
        // [T-mcp-review-fixes-android] FIX 2: createdAt must be a STABLE recency
        // signal. Entries written by the CLI / JSON-import have no createdAt; we
        // must NOT mint now() on every read (that churns the createdAt-desc
        // Top-20 sort and floats those servers to the top forever). Assign a
        // stable value once on first sight and persist it back to servers.json.
        // Stagger the assigned timestamps by file order so a batch of
        // createdAt-less entries keeps a deterministic (not all-equal) order.
        var needsPersist = false
        val now = System.currentTimeMillis()
        var idx = 0
        for (name in obj.keys()) {
            val entry = obj.optJSONObject(name) ?: continue
            val parsed = parseEntry(name, entry)
            if (!entry.has("createdAt")) {
                needsPersist = true
                // Older-looking, stable, and order-preserving: earlier keys get
                // slightly smaller stamps so iteration order is the tiebreak.
                out.add(parsed.copy(createdAt = now - (idx + 1)))
            } else {
                out.add(parsed)
            }
            idx++
        }
        val sorted = out.sortedWith(
            compareByDescending<MCPServerConfig> { it.createdAt }.thenBy { it.id },
        )
        // Persist the freshly-assigned createdAt values once so subsequent reads
        // are stable. Pass the list explicitly — _servers.value isn't updated
        // until load() returns this.
        if (needsPersist) save(sorted)
        return sorted
    }

    /** Write [list] (defaults to current [servers]) to servers.json in mcpServers format. */
    private fun save(list: List<MCPServerConfig> = _servers.value) {
        mcpDir.mkdirs()
        val mcpServers = JSONObject()
        for (s in list) {
            mcpServers.put(s.id, entryToJson(s))
        }
        val root = JSONObject().put("mcpServers", mcpServers)
        try {
            serversFile.writeText(root.toString(2))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write servers.json: ${e.message}")
        }
    }

    private fun parseEntry(name: String, entry: JSONObject): MCPServerConfig {
        // `disabled: true` (Cursor variant) maps to enabled=false; `enabled`
        // takes precedence when present. Default enabled=true.
        val enabled = when {
            entry.has("enabled") -> entry.optBoolean("enabled", true)
            entry.has("disabled") -> !entry.optBoolean("disabled", false)
            else -> true
        }
        val headers = entry.optJSONObject("headers")?.let { stringMap(it) } ?: emptyMap()
        val env = entry.optJSONObject("env")?.let { stringMap(it) } ?: emptyMap()
        val args = entry.optJSONArray("args")?.let { arr ->
            (0 until arr.length()).map { arr.optString(it) }
        } ?: emptyList()
        val note = entry.optString("note", "").ifBlank { null }
        val createdAt = entry.optLong("createdAt", System.currentTimeMillis())
        return MCPServerConfig(
            id = name,
            note = note,
            enabled = enabled,
            url = entry.optString("url", "").ifBlank { null },
            headers = headers,
            command = entry.optString("command", "").ifBlank { null },
            args = args,
            env = env,
            startupTimeoutSeconds = parseStartupTimeout(entry),
            iconUrl = entry.optString("iconUrl", "").ifBlank { null },
            oauth = com.openminis.app.mcp.oauth.MCPOAuthConfig.fromJson(entry.optJSONObject("oauth")),
            createdAt = createdAt,
            isolation = parseIsolation(entry),
            protocolVersion = entry.optString("protocolVersion", "").ifBlank { null },
            timeoutMs = parseTimeoutMs(entry),
            alwaysLoad = parseOptionalBoolean(entry, "alwaysLoad"),
        )
    }

    /** [P-57] `isolation: "session"` (default) or `"workspace"`; unknown values fall back. */
    private fun parseIsolation(entry: JSONObject): String? =
        entry.optString("isolation", "").trim().lowercase()
            .takeIf { it == "session" || it == "workspace" }

    private fun parseTimeoutMs(entry: JSONObject): Long? {
        val keys = listOf("timeoutMs", "timeout_ms", "timeout")
        for (key in keys) {
            if (!entry.has(key) || entry.isNull(key)) continue
            val raw = entry.get(key)
            val value = when (raw) {
                is Number -> raw.toLong()
                is String -> raw.trim().toLongOrNull()
                else -> null
            }
            if (value != null && value > 0L) return value
        }
        return null
    }

    private fun parseOptionalBoolean(entry: JSONObject, key: String): Boolean? =
        when (val raw = entry.opt(key)) {
            is Boolean -> raw
            is String -> raw.toBooleanStrictOrNull()
            else -> null
        }

    /**
     * [T-mcp-startup-timeout] Read a STDIO startup timeout, honouring the same
     * primary-field-then-alias priority as the in-guest CLI so a config migrated
     * from another MCP client keeps its value. Validation/enforcement is the
     * daemon's job; here we only preserve an integer if one is present.
     */
    private fun parseStartupTimeout(entry: JSONObject): Int? {
        val keys = listOf(
            "startupTimeoutSeconds", "startup_timeout_sec", "startupTimeout",
            "handshakeTimeout", "initializeTimeout",
        )
        for (key in keys) {
            if (!entry.has(key) || entry.isNull(key)) continue
            // optInt returns 0 for a non-numeric string; distinguish that from a
            // real 0 by re-parsing the raw value.
            val raw = entry.get(key)
            when (raw) {
                is Number -> return raw.toInt()
                is String -> raw.trim().toIntOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun entryToJson(s: MCPServerConfig): JSONObject {
        val o = JSONObject()
        if (s.isStdio) {
            o.put("command", s.command)
            if (s.args.isNotEmpty()) o.put("args", JSONArray(s.args))
            if (s.env.isNotEmpty()) o.put("env", JSONObject(s.env))
            s.startupTimeoutSeconds?.let { o.put("startupTimeoutSeconds", it) }
        } else if (!s.url.isNullOrBlank()) {
            o.put("url", s.url)
            if (s.headers.isNotEmpty()) o.put("headers", JSONObject(s.headers))
            // [T-android-mcp-oauth] Persist the non-secret OAuth config alongside
            // the URL. Secret + tokens live in MCPOAuthStore, never in JSON.
            s.oauth?.takeIf { it.isConfigured }?.let { o.put("oauth", it.toJson()) }
        }
        s.note?.takeIf { it.isNotBlank() }?.let { o.put("note", it) }
        s.iconUrl?.takeIf { it.isNotBlank() }?.let { o.put("iconUrl", it) }
        s.isolation?.takeIf { it.isNotBlank() }?.let { o.put("isolation", it) }
        s.protocolVersion?.takeIf { it.isNotBlank() }?.let { o.put("protocolVersion", it) }
        s.timeoutMs?.takeIf { it > 0L }?.let { o.put("timeoutMs", it) }
        s.alwaysLoad?.let { o.put("alwaysLoad", it) }
        o.put("enabled", s.enabled)
        o.put("createdAt", s.createdAt)
        return o
    }

    private fun stringMap(obj: JSONObject): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (k in obj.keys()) out[k] = obj.optString(k, "")
        return out
    }

    /**
     * [T-mcp-server-export-android] Serialize a SINGLE server as standard,
     * importable `{ "mcpServers": { "<id>": { … } } }` JSON. Values are exported
     * VERBATIM ($$VAR references and literals as-is). The output is the same
     * shape importJSON reads, so it round-trips. [server] may be built from the
     * live edit-form fields, so the export reflects unsaved edits.
     */
    fun exportServerJSON(server: MCPServerConfig): String {
        val mcpServers = JSONObject().put(server.id, entryToJson(server))
        return JSONObject().put("mcpServers", mcpServers).toString(2)
    }

    // -- CRUD --

    /** Add or overwrite a server (rename/overwrite is last-write-wins by id). */
    fun add(server: MCPServerConfig): Boolean {
        if (server.id.isBlank()) return false
        _servers.value = _servers.value.filter { it.id != server.id } + server
        save()
        Log.i(TAG, "Added MCP server: ${server.id}")
        return true
    }

    fun update(server: MCPServerConfig): Boolean {
        if (_servers.value.none { it.id == server.id }) return false
        _servers.value = _servers.value.map { if (it.id == server.id) server else it }
        save()
        return true
    }

    fun delete(id: String) {
        db.execSQL("DELETE FROM mcp_session_overrides WHERE mcp_id=?", arrayOf(id))
        _servers.value = _servers.value.filter { it.id != id }
        save()
        Log.i(TAG, "Deleted MCP server: $id")
    }

    fun setEnabled(id: String, enabled: Boolean) {
        _servers.value = _servers.value.map {
            if (it.id == id) it.copy(enabled = enabled) else it
        }
        save()
    }

    fun toggle(id: String) {
        val current = _servers.value.find { it.id == id } ?: return
        setEnabled(id, !current.enabled)
    }

    // -- Session Overrides (mirror SkillRepository) --

    fun isEnabledForSession(mcpId: String, sessionId: String): Boolean {
        val cursor = db.rawQuery(
            "SELECT is_enabled FROM mcp_session_overrides WHERE session_id=? AND mcp_id=?",
            arrayOf(sessionId, mcpId)
        )
        val override = if (cursor.moveToFirst()) cursor.getInt(0) == 1 else null
        cursor.close()
        if (override != null) return override
        return _servers.value.find { it.id == mcpId }?.enabled ?: false
    }

    /**
     * [T-mcp-review-fixes-android] FIX 3: sparse-clear to match iOS. When the
     * chosen [enabled] equals the server's CURRENT global enabled, DELETE the
     * override row instead of pinning it — so a later flip of the global
     * default propagates to this session (a permanently-pinned row would leave
     * the session stuck at the old value). Only store a row when the session
     * value genuinely diverges from the global default. Read precedence
     * (override → global → false) in [isEnabledForSession] is unchanged.
     */
    fun setSessionOverride(sessionId: String, mcpId: String, enabled: Boolean) {
        val globalEnabled = _servers.value.find { it.id == mcpId }?.enabled
        if (globalEnabled != null && enabled == globalEnabled) {
            db.execSQL(
                "DELETE FROM mcp_session_overrides WHERE session_id=? AND mcp_id=?",
                arrayOf(sessionId, mcpId)
            )
        } else {
            db.execSQL(
                "INSERT OR REPLACE INTO mcp_session_overrides (session_id, mcp_id, is_enabled) VALUES (?, ?, ?)",
                arrayOf<Any>(sessionId, mcpId, if (enabled) 1 else 0)
            )
        }
    }

    fun clearSessionOverrides(sessionId: String) {
        db.execSQL("DELETE FROM mcp_session_overrides WHERE session_id=?", arrayOf(sessionId))
    }

    /**
     * [T-android-session-skill-override-init-timing] Re-point every
     * `mcp_session_overrides` row that was written against the draft session
     * id ([fromDraft], e.g. `__new__<uuid>`) onto the persisted session id
     * ([toReal]) once `ensureSession()` creates the real DB row. Without
     * this hop, a pre-first-message MCP toggle stays bound to the draft key
     * and becomes invisible the next time the chat is opened under its real
     * id. Paired with [SkillRepository.renameSessionOverrides].
     */
    fun renameSessionOverrides(fromDraft: String, toReal: String) {
        if (fromDraft == toReal) return
        db.execSQL(
            "UPDATE OR REPLACE mcp_session_overrides SET session_id=? WHERE session_id=?",
            arrayOf<Any>(toReal, fromDraft),
        )
    }

    // -- JSON Import (4 format variants, last-write-wins on name) --

    /**
     * Parse pasted JSON and import any server entries. Returns the imported
     * configs (already merged into state + written to disk), empty on no-op.
     *
     * Accepted formats (probed in priority order):
     *   1. `{ "mcpServers": { "name": { … } } }` — standard Claude Desktop.
     *   2. `{ "name": { "command"|"url": … } }` — name-keyed object.
     *   3. `{ "command": "npx", … }` / `{ "url": … }` — single bare entry
     *      (name derived from a `name` field or "imported-mcp").
     *   4. Any of the above with `disabled: true` → enabled=false.
     * Rename/overwrite is last-write-wins by name.
     */
    fun importJSON(text: String): List<MCPServerConfig> {
        val root = try { JSONObject(text.trim()) } catch (e: Exception) {
            Log.w(TAG, "importJSON: not valid JSON: ${e.message}")
            return emptyList()
        }
        val parsed = parseImportRoot(root)
        if (parsed.isEmpty()) return emptyList()
        // Merge: overwrite same-name entries, keep the rest.
        val incomingIds = parsed.mapTo(HashSet()) { it.id }
        _servers.value = _servers.value.filter { it.id !in incomingIds } + parsed
        _servers.value = _servers.value.sortedWith(
            compareByDescending<MCPServerConfig> { it.createdAt }.thenBy { it.id },
        )
        save()
        Log.i(TAG, "Imported ${parsed.size} MCP server(s)")
        return parsed
    }

    /**
     * Preview-only parse: how many servers a paste would import, without
     * mutating state. Powers the import sheet's "found N servers" hint.
     */
    fun previewImport(text: String): Int {
        val root = try { JSONObject(text.trim()) } catch (_: Exception) { return 0 }
        return parseImportRoot(root).size
    }

    private fun parseImportRoot(root: JSONObject): List<MCPServerConfig> {
        // Variant 1: { "mcpServers": { … } }
        root.optJSONObject("mcpServers")?.let { obj ->
            return obj.keys().asSequence().mapNotNull { name ->
                obj.optJSONObject(name)?.let { parseEntry(name, it) }
            }.toList()
        }
        // Variant 3: single bare entry { "command"|"url": … }
        if (root.has("command") || root.has("url")) {
            val name = root.optString("name", "").ifBlank { "imported-mcp" }
            return listOf(parseEntry(name, root))
        }
        // Variant 2: name-keyed object { "name": { "command"|"url": … } }
        val out = mutableListOf<MCPServerConfig>()
        for (name in root.keys()) {
            val entry = root.optJSONObject(name) ?: continue
            if (entry.has("command") || entry.has("url")) {
                out.add(parseEntry(name, entry))
            }
        }
        return out
    }

    // -- Prompt Fragment (Top 20) --

    /**
     * Build the system-prompt fragment disclosing enabled MCP servers, Top
     * [MAX_MCPS_IN_PROMPT] sorted by recent-add (createdAt desc, id asc
     * tiebreak — Android has no server-side use tracking; the CLI owns
     * invocation). Notes are truncated at [MAX_NOTE_LENGTH] to match the
     * skill description cap. Returns null when the session has no enabled
     * servers. Format per the feature design doc §6a.
     *
     * [P-16] Deterministic and bounded: selected servers are emitted in id
     * order (byte-identical prompt prefix across calls/instances) and the
     * whole fragment is capped at [MAX_MCP_FRAGMENT_CHARS] chars including
     * the truncation note.
     */
    /**
     * [W1-overrides-batch] ONE query for the session's MCP overrides
     * (enabled, disabled) — the fragment filter no longer pays an N+1
     * rawQuery per server per prompt build.
     */
    private fun mcpOverrideSets(sessionId: String): Pair<Set<String>, Set<String>>? {
        val cursor = db.rawQuery(
            "SELECT mcp_id, is_enabled FROM mcp_session_overrides WHERE session_id=?",
            arrayOf(sessionId)
        )
        val enabled = HashSet<String>()
        val disabled = HashSet<String>()
        cursor.use { c ->
            while (c.moveToNext()) {
                if (c.getInt(1) == 1) enabled.add(c.getString(0)) else disabled.add(c.getString(0))
            }
        }
        return if (enabled.isEmpty() && disabled.isEmpty()) null else enabled to disabled
    }

    fun mcpPromptFragment(sessionId: String): String? {
        val overrides = mcpOverrideSets(sessionId)
        val enabled = _servers.value
            .filter { server ->
                if (overrides == null) return@filter server.enabled
                when (server.id) {
                    in overrides.second -> false
                    in overrides.first -> true
                    else -> server.enabled
                }
            }
            .sortedWith(compareByDescending<MCPServerConfig> { it.createdAt }.thenBy { it.id })
        if (enabled.isEmpty()) return null

        // [P-16] Top-N selection is recent-add; emission order is id so the
        // prompt bytes do not depend on store iteration order or clock ties.
        val selected = enabled.take(MAX_MCPS_IN_PROMPT).sortedBy { it.id }

        val fragment = buildString {
            append("Available MCP Servers (use minis-mcp-cli to discover and call):\n")
            for (s in selected) {
                var note = s.note ?: ""
                if (note.length > MAX_NOTE_LENGTH) note = note.substring(0, MAX_NOTE_LENGTH) + "…"
                append("- ").append(s.id)
                if (note.isNotBlank()) append(": ").append(note)
                append("\n")
            }
            append("\n")
            append("To use: run `minis-mcp-cli tools <server>` to see available tools,\n")
            append("then `minis-mcp-cli call <server> <tool> [args]` to invoke.\n")
            // [T-mcp-dollar-var-systemprompt-android] Document the $$VAR runtime
            // env placeholder (mirrors iOS 5fa9e6a9). Agent-facing English — not
            // localized; wording must match iOS verbatim.
            append("When adding or modifying an MCP server config (via minis-mcp-cli add / the UI), use \$\$VARNAME in env/headers/url values as a placeholder resolved at runtime from the system/App environment variables — do not hardcode secrets; reference an existing App environment variable as \$\$NAME.")
        }
        return PromptFragmentCap.cap(
            fragment,
            MAX_MCP_FRAGMENT_CHARS,
            "…(MCP server list truncated at $MAX_MCP_FRAGMENT_CHARS chars; see MCP settings for all)",
        )
    }

    // -- Database Helper (session overrides only) --

    private class McpDbHelper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            com.openminis.app.data.db.StoragePragmas.apply(db)
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE mcp_session_overrides (
                    session_id TEXT NOT NULL,
                    mcp_id TEXT NOT NULL,
                    is_enabled INTEGER NOT NULL,
                    PRIMARY KEY (session_id, mcp_id)
                )
            """)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // v1 only — no migrations yet.
        }
    }
}
