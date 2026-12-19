package com.openminis.app.tools

import com.openminis.app.engine.PermissionMode
import org.json.JSONArray
import org.json.JSONObject

/**
 * [P-32 / ZC-RT-018] Pure permission snapshot policy for subagent children.
 *
 * A child never reads the parent's live `_permissionMode` StateFlow (UI) and
 * never gets a wider permission set than its parent. Instead the spawn path
 * computes one immutable snapshot at session-creation time:
 *
 *  - mode: [PermissionMode] clamped to the parent's mode (PLAN < EDIT < AUTO)
 *    — a child or a plugin asking for AUTO under an EDIT parent stays EDIT;
 *  - tools: intersection with the parent's allowlist (inherit allowlist),
 *    canonicalized, with plan-only tools (`plan_submit`, `ask_user`) removed;
 *  - plugin: custom agent files are user-supplied "plugins" and can only
 *    restrict, never elevate;
 *  - plan approval: children are headless and cannot ask the user, so the
 *    snapshot marks the session as headless; [AskUserGate] auto-denies and
 *    [PlanSubmitTool] refuses plan_submit for such sessions.
 *
 * Pure (no Android/Context) so every rule is unit-testable on the JVM.
 */
@Suppress("TooManyFunctions")
object SubagentPermissionPolicy {

    /**
     * Sentinel stored in the allowlist when the intersection is empty: the
     * allowlist store treats an empty list as "unrestricted", which would
     * turn a fully denied child into an unrestricted one.
     */
    const val DENY_ALL_SENTINEL = "__no_tools_permitted__"

    /**
     * Tools that belong to the parent's plan/interaction flow and must never
     * be exposed to a headless child: `plan_submit` asks for user approval
     * and `ask_user` blocks on an interactive prompt that has no UI.
     */
    val PLAN_TOOLS: Set<String> = setOf("plan_submit", "ask_user")

    /** [P-32] Capability view derived from the snapshot's mode + allowlist. */
    enum class ChildCapability { READ, WRITE, EXECUTE, NETWORK }

    /** One child's immutable permission snapshot. */
    data class ChildPermissionSnapshot(
        val sessionId: String,
        val parentSessionId: String? = null,
        val mode: PermissionMode,
        val allowedTools: List<String>,
        val restrictOnly: Boolean = true,
        val plugin: Boolean = false,
    ) {
        /** True when the allowlist is the deny-all sentinel (no tools). */
        val deniesAllTools: Boolean get() = allowedTools == listOf(DENY_ALL_SENTINEL)

        /** Effective capabilities implied by [mode] and [allowedTools]. */
        val capabilities: Set<ChildCapability>
            get() = SubagentPermissionPolicy.capabilitiesFor(mode, allowedTools)
    }

    private val WRITE_TOOLS = setOf(
        "file_write", "file_edit", "todo_write", "memory_write", "memory_blocks_edit",
    )
    private val EXEC_TOOLS = setOf("shell_execute", "bg_run", "shizuku_exec", "root_shell")
    private val NETWORK_TOOLS = setOf("browser_use", "webfetch", "web_search")

    fun capabilitiesFor(
        mode: PermissionMode,
        allowedTools: List<String>,
    ): Set<ChildCapability> {
        if (allowedTools == listOf(DENY_ALL_SENTINEL)) return emptySet()
        val cap = linkedSetOf(ChildCapability.READ)
        val unrestricted = allowedTools.isEmpty() && mode != PermissionMode.PLAN
        if (mode != PermissionMode.PLAN && (unrestricted || allowedTools.any { it in WRITE_TOOLS })) {
            cap.add(ChildCapability.WRITE)
        }
        if (mode != PermissionMode.PLAN && (unrestricted || allowedTools.any { it in EXEC_TOOLS })) {
            cap.add(ChildCapability.EXECUTE)
        }
        if (unrestricted || allowedTools.any { it in NETWORK_TOOLS }) {
            cap.add(ChildCapability.NETWORK)
        }
        return cap
    }

    private fun rank(mode: PermissionMode): Int = when (mode) {
        PermissionMode.PLAN -> 0
        PermissionMode.EDIT -> 1
        PermissionMode.AUTO -> 2
    }

    /** The stricter of two modes; equal modes stay equal. */
    fun mostRestrictive(a: PermissionMode, b: PermissionMode): PermissionMode =
        if (rank(a) <= rank(b)) a else b

    /**
     * Effective child mode. [requested] may come from a custom agent file or
     * a future tool argument; it can only narrow the parent's mode.
     * [restrictOnly] is always true for children; the parameter documents a
     * plugin request explicitly so tests can pin that plugins never elevate.
     */
    fun resolveMode(
        parent: PermissionMode,
        requested: PermissionMode?,
    ): PermissionMode {
        val candidate = requested ?: parent
        // Both ordinary children and plugins are restrict-only: the parent's
        // mode is a hard ceiling.
        return mostRestrictive(parent, candidate)
    }

    /**
     * Parent mode from the persisted UI vocabulary. Mirrors
     * PermissionModePrefs.get: a stored `mode_<id>` wins, legacy
     * PlanModePrefs `plan_mode_<id>` maps to PLAN, otherwise AUTO.
     */
    fun parentMode(rawMode: String?, legacyPlanEnabled: Boolean): PermissionMode =
        parseMode(rawMode) ?: if (legacyPlanEnabled) PermissionMode.PLAN else PermissionMode.AUTO

    /** Lenient mode parser: "edit", "PLAN", " auto " all resolve; junk = null. */
    fun parseMode(raw: String?): PermissionMode? {
        val text = raw?.trim()?.uppercase().orEmpty()
        if (text.isEmpty()) return null
        return try {
            PermissionMode.valueOf(text)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Child allowlist: canonical names, intersected with the parent's
     * allowlist when the parent is restricted (non-empty), then stripped of
     * [PLAN_TOOLS]. Empty [childTools] means "unspecified/unrestricted" —
     * kept empty (optionally narrowed by the parent) to preserve legacy
     * graph nodes; the headless guards still block plan tools at runtime.
     */
    fun effectiveTools(
        parentTools: List<String>?,
        childTools: List<String>,
    ): List<String> {
        val parentSet = parentTools
            ?.takeIf { it.isNotEmpty() }
            ?.map { AgentTools.canonicalToolName(it) }
            ?.toSet()
        val child = childTools
            .map { AgentTools.canonicalToolName(it) }
            .filterNot { it in PLAN_TOOLS }
        val base = if (childTools.isEmpty()) {
            parentSet?.filterNot { it in PLAN_TOOLS } ?: emptyList()
        } else {
            if (parentSet == null) child else child.filter { it in parentSet }
        }
        val distinct = base.distinct()
        return if (childTools.isNotEmpty() && distinct.isEmpty()) {
            listOf(DENY_ALL_SENTINEL)
        } else {
            distinct
        }
    }

    /** Compute the snapshot one child session runs under. */
    @Suppress("LongParameterList")
    fun computeSnapshot(
        sessionId: String,
        parentSessionId: String?,
        parentMode: PermissionMode,
        parentTools: List<String>?,
        childTools: List<String>,
        requestedMode: PermissionMode? = null,
        isPlugin: Boolean = false,
    ): ChildPermissionSnapshot = ChildPermissionSnapshot(
        sessionId = sessionId,
        parentSessionId = parentSessionId,
        mode = resolveMode(parentMode, requestedMode),
        allowedTools = effectiveTools(parentTools, childTools),
        restrictOnly = true,
        plugin = isPlugin,
    )

    /** True when this tool may never be exposed to a subagent child. */
    fun isPlanTool(toolName: String): Boolean =
        AgentTools.canonicalToolName(toolName) in PLAN_TOOLS

    /** True when the stored allowlist permits [toolName] (empty = unrestricted). */
    fun allows(allowedTools: List<String>, toolName: String): Boolean = when {
        allowedTools.isEmpty() -> !isPlanTool(toolName)
        allowedTools == listOf(DENY_ALL_SENTINEL) -> false
        else -> AgentTools.canonicalToolName(toolName) in allowedTools
    }

    // ---- Snapshot codec (used by the persistent store) ----

    fun toJson(snapshot: ChildPermissionSnapshot): JSONObject = JSONObject().apply {
        put("sessionId", snapshot.sessionId)
        if (snapshot.parentSessionId != null) put("parentSessionId", snapshot.parentSessionId)
        put("mode", snapshot.mode.name)
        put("allowedTools", JSONArray().apply { snapshot.allowedTools.forEach { put(it) } })
        put("restrictOnly", snapshot.restrictOnly)
        put("plugin", snapshot.plugin)
    }

    fun fromJson(o: JSONObject): ChildPermissionSnapshot? {
        val sessionId = o.optString("sessionId", "").trim()
        val mode = parseMode(o.optString("mode", ""))
        if (sessionId.isEmpty() || mode == null) return null
        val arr = o.optJSONArray("allowedTools") ?: JSONArray()
        val tools = buildList {
            for (i in 0 until arr.length()) {
                val t = arr.optString(i, "").trim()
                if (t.isNotEmpty()) add(t)
            }
        }
        return ChildPermissionSnapshot(
            sessionId = sessionId,
            parentSessionId = o.optString("parentSessionId", "").ifBlank { null },
            mode = mode,
            allowedTools = tools,
            restrictOnly = o.optBoolean("restrictOnly", true),
            plugin = o.optBoolean("plugin", false),
        )
    }
}
