package com.openminis.app.engine

import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * [P-25] Central capability metadata for one tool call surface.
 *
 * Every classification the engine needs — permission policy, Plan-mode
 * matrix, scheduler effect, concurrency pool, resource-key extraction and
 * catalogue categories — reads this object instead of a hardcoded name
 * table. A new tool supplies its metadata once; every consumer picks it up.
 */
data class ToolCapabilities(
    val name: String,
    val mutation: MutationKind,
    val readOnly: Boolean,
    val destructive: Boolean,
    val needsApproval: Boolean,
    val alwaysAsk: Boolean,
    val risk: RiskLevel,
    val effect: ToolScheduler.Effect,
    val io: Boolean,
    val resourceKeys: ResourceKeyKind = ResourceKeyKind.NONE,
    val uniqueKeyPerCall: Boolean = false,
    val planPolicy: PlanModePolicy = if (readOnly) PlanModePolicy.ALLOW else PlanModePolicy.DENY,
    val categoryKey: String? = null,
    val argAliases: Map<String, String> = emptyMap(),
    /** Required string fields where the empty literal is a legal value. */
    val emptyStringFields: Set<String> = emptySet(),
    val batchSafe: Boolean = false,
    /** [P-57] Safe to run concurrently by declared annotations (MCP). */
    val concurrentSafe: Boolean = false,
    /** Optional custom resource extractor for a tool added outside the built-ins. */
    val customResourceKeys: ((JSONObject) -> Set<String>?)? = null,
) {
    /**
     * [P-27] Only read-only, non-destructive, no-approval tools with READ
     * effect may start streaming pre-execution before the model's stream ends.
     * A side-effect call (write/shell/MCP/unknown fallback) waits for
     * end-of-stream and is dispatched through the scheduler afterwards.
     */
    val streamingPreExecSafe: Boolean
        get() = readOnly && !destructive && !needsApproval && !alwaysAsk &&
            effect == ToolScheduler.Effect.READ

    init {
        require(name.isNotBlank()) { "tool name must not be blank" }
        require(!(readOnly && destructive)) {
            "readOnly tool '$name' cannot also be destructive"
        }
    }
}

enum class RiskLevel { LOW, MEDIUM, HIGH, CRITICAL }

/** Explicit PLAN-mode rule carried by every capability. */
enum class PlanModePolicy {
    ALLOW,
    SHELL_READ_ONLY,
    DENY,
}

/** Resource-key domain extracted for scheduler conflict detection. */
enum class ResourceKeyKind {
    NONE,
    FILE_PATH,
    FILE_TREE,
    SEARCH,
    URL,
    MEMORY_STORE,
    TELEGRAM,
    SHELL,
}

/**
 * [P-25] The single metadata registry. Built-ins live in one list; added
 * tools register their own [ToolCapabilities] via [register]. Unknown
 * names have no metadata: callers that need a conservative policy use
 * [fallback], while the scheduler reports [ToolScheduler.Effect.UNKNOWN]
 * instead of silently assigning GLOBAL by name lookup.
 */
object ToolCapabilitiesCatalog {

    private val PATH_ALIASES = mapOf(
        "file_path" to "path",
        "filepath" to "path",
    )
    private val COMMAND_ALIASES = mapOf(
        "cmd" to "command",
    )
    private val EDIT_ALIASES = mapOf(
        "file_path" to "path",
        "filepath" to "path",
        "old_str" to "old_string",
        "oldString" to "old_string",
        "new_str" to "new_string",
        "newString" to "new_string",
    )

    private val TOOL_ALIASES = mapOf(
        "shell" to "shell_execute",
        "shell-execute" to "shell_execute",
        "shell_execute" to "shell_execute",
        "file_read" to "file_read",
        "file-read" to "file_read",
        "read" to "file_read",
        "file_write" to "file_write",
        "file-write" to "file_write",
        "write" to "file_write",
        "file_edit" to "file_edit",
        "file-edit" to "file_edit",
        "edit" to "file_edit",
        "read_image" to "read_image",
        "read-image" to "read_image",
        "image" to "read_image",
        "browser" to "browser_use",
        "browser_use" to "browser_use",
        "browser-use" to "browser_use",
        "memory-write" to "memory_write",
        "memory-get" to "memory_get",
        "toolsearch" to "ToolSearch",
        "local_tool_search" to "ToolSearch",
        "localtoolsearch" to "ToolSearch",
        "waitformcpservers" to "WaitForMcpServers",
        "wait_for_mcp_servers" to "WaitForMcpServers",
    )

    // Category order mirrors ToolCategories: File, Shell, Web, Memory,
    // Subagent, System. plan_submit/shizuku_exec stay category-less
    // (plan_submit is never allowlist-able; shizuku is a device extra).
    private val BUILTINS: List<ToolCapabilities> = listOf(
        ToolCapabilities(
            name = "file_read", mutation = MutationKind.READ,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.READ, io = true,
            resourceKeys = ResourceKeyKind.FILE_PATH, categoryKey = "file",
            argAliases = PATH_ALIASES, batchSafe = true,
        ),
        ToolCapabilities(
            name = "file_write", mutation = MutationKind.WRITE,
            readOnly = false, destructive = true, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.MEDIUM, effect = ToolScheduler.Effect.WRITE, io = true,
            resourceKeys = ResourceKeyKind.FILE_PATH, categoryKey = "file",
            argAliases = PATH_ALIASES, batchSafe = true,
        ),
        ToolCapabilities(
            name = "file_edit", mutation = MutationKind.WRITE,
            readOnly = false, destructive = true, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.MEDIUM, effect = ToolScheduler.Effect.WRITE, io = true,
            resourceKeys = ResourceKeyKind.FILE_PATH, categoryKey = "file",
            argAliases = EDIT_ALIASES, emptyStringFields = setOf("new_string"),
            batchSafe = true,
        ),
        ToolCapabilities(
            name = "read_image", mutation = MutationKind.READ,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.READ, io = true,
            resourceKeys = ResourceKeyKind.FILE_PATH, categoryKey = "file",
            argAliases = PATH_ALIASES, batchSafe = true,
        ),
        ToolCapabilities(
            name = "grep", mutation = MutationKind.READ,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.READ, io = true,
            resourceKeys = ResourceKeyKind.FILE_TREE, categoryKey = "file",
            argAliases = PATH_ALIASES,
        ),
        ToolCapabilities(
            name = "glob", mutation = MutationKind.READ,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.READ, io = true,
            resourceKeys = ResourceKeyKind.FILE_TREE, categoryKey = "file",
            argAliases = PATH_ALIASES,
        ),

        ToolCapabilities(
            name = "shell_execute", mutation = MutationKind.EXECUTE,
            readOnly = false, destructive = true, needsApproval = true, alwaysAsk = false,
            risk = RiskLevel.HIGH, effect = ToolScheduler.Effect.WRITE, io = false,
            resourceKeys = ResourceKeyKind.SHELL, planPolicy = PlanModePolicy.SHELL_READ_ONLY,
            categoryKey = "shell", argAliases = COMMAND_ALIASES,
        ),
        ToolCapabilities(
            name = "root_shell", mutation = MutationKind.EXECUTE,
            readOnly = false, destructive = true, needsApproval = true, alwaysAsk = true,
            risk = RiskLevel.CRITICAL, effect = ToolScheduler.Effect.GLOBAL, io = false,
            categoryKey = "shell", argAliases = COMMAND_ALIASES,
        ),
        ToolCapabilities(
            name = "bg_run", mutation = MutationKind.EXECUTE,
            readOnly = false, destructive = true, needsApproval = true, alwaysAsk = false,
            risk = RiskLevel.HIGH, effect = ToolScheduler.Effect.GLOBAL, io = false,
            categoryKey = "shell", argAliases = COMMAND_ALIASES,
        ),
        ToolCapabilities(
            name = "bg_check", mutation = MutationKind.READ,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.READ, io = false,
            categoryKey = "shell",
        ),
        ToolCapabilities(
            name = "bg_list", mutation = MutationKind.READ,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.READ, io = false,
            categoryKey = "shell",
        ),
        ToolCapabilities(
            name = "bg_kill", mutation = MutationKind.EXECUTE,
            readOnly = false, destructive = true, needsApproval = true, alwaysAsk = false,
            risk = RiskLevel.HIGH, effect = ToolScheduler.Effect.GLOBAL, io = false,
            categoryKey = "shell",
        ),
        ToolCapabilities(
            name = "bg_steer", mutation = MutationKind.META,
            readOnly = false, destructive = true, needsApproval = true, alwaysAsk = false,
            risk = RiskLevel.HIGH, effect = ToolScheduler.Effect.META, io = false,
            categoryKey = "shell",
        ),

        ToolCapabilities(
            name = "web_search", mutation = MutationKind.NETWORK,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.READ, io = true,
            resourceKeys = ResourceKeyKind.SEARCH, categoryKey = "web",
        ),
        ToolCapabilities(
            name = "webfetch", mutation = MutationKind.NETWORK,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.MEDIUM, effect = ToolScheduler.Effect.READ, io = true,
            resourceKeys = ResourceKeyKind.URL, categoryKey = "web",
        ),
        ToolCapabilities(
            name = "browser_use", mutation = MutationKind.NETWORK,
            readOnly = false, destructive = false, needsApproval = true, alwaysAsk = false,
            risk = RiskLevel.HIGH, effect = ToolScheduler.Effect.GLOBAL, io = false,
            categoryKey = "web",
        ),

        ToolCapabilities(
            name = "memory_write", mutation = MutationKind.WRITE,
            readOnly = false, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.WRITE, io = true,
            resourceKeys = ResourceKeyKind.MEMORY_STORE, categoryKey = "memory",
        ),
        ToolCapabilities(
            name = "memory_get", mutation = MutationKind.READ,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.READ, io = true,
            resourceKeys = ResourceKeyKind.MEMORY_STORE, categoryKey = "memory",
            batchSafe = true,
        ),
        ToolCapabilities(
            name = "supermemory_search", mutation = MutationKind.READ,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.READ, io = true,
            resourceKeys = ResourceKeyKind.MEMORY_STORE, categoryKey = "memory",
        ),
        ToolCapabilities(
            name = "memory_blocks_view", mutation = MutationKind.READ,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.READ, io = true,
            resourceKeys = ResourceKeyKind.MEMORY_STORE, categoryKey = "memory",
        ),
        ToolCapabilities(
            name = "memory_blocks_edit", mutation = MutationKind.WRITE,
            readOnly = false, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.MEDIUM, effect = ToolScheduler.Effect.WRITE, io = true,
            resourceKeys = ResourceKeyKind.MEMORY_STORE, categoryKey = "memory",
        ),

        ToolCapabilities(
            name = "spawn_subagent", mutation = MutationKind.EXECUTE,
            readOnly = false, destructive = false, needsApproval = true, alwaysAsk = false,
            risk = RiskLevel.HIGH, effect = ToolScheduler.Effect.WRITE, io = false,
            uniqueKeyPerCall = true, categoryKey = "subagent",
        ),
        ToolCapabilities(
            name = "spawn_many", mutation = MutationKind.EXECUTE,
            readOnly = false, destructive = false, needsApproval = true, alwaysAsk = false,
            risk = RiskLevel.HIGH, effect = ToolScheduler.Effect.WRITE, io = false,
            uniqueKeyPerCall = true, categoryKey = "subagent",
        ),
        ToolCapabilities(
            name = "cancel_subagent", mutation = MutationKind.EXECUTE,
            readOnly = false, destructive = false, needsApproval = true, alwaysAsk = false,
            risk = RiskLevel.MEDIUM, effect = ToolScheduler.Effect.GLOBAL, io = false,
            categoryKey = "subagent",
        ),
        ToolCapabilities(
            name = "await_result", mutation = MutationKind.READ,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.READ, io = false,
            categoryKey = "subagent",
        ),
        ToolCapabilities(
            name = "run_graph", mutation = MutationKind.EXECUTE,
            readOnly = false, destructive = false, needsApproval = true, alwaysAsk = false,
            risk = RiskLevel.HIGH, effect = ToolScheduler.Effect.GLOBAL, io = false,
            categoryKey = "subagent",
        ),
        ToolCapabilities(
            name = "list_agents", mutation = MutationKind.READ,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.READ, io = false,
            categoryKey = "subagent",
        ),
        ToolCapabilities(
            name = "task_board", mutation = MutationKind.READ,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.READ, io = false,
            categoryKey = "subagent",
        ),

        ToolCapabilities(
            name = "todo_write", mutation = MutationKind.META,
            readOnly = false, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.WRITE, io = true,
            resourceKeys = ResourceKeyKind.MEMORY_STORE, categoryKey = "system",
        ),
        ToolCapabilities(
            name = "todo_read", mutation = MutationKind.READ,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.READ, io = true,
            resourceKeys = ResourceKeyKind.MEMORY_STORE, categoryKey = "system",
        ),
        ToolCapabilities(
            name = "ask_user", mutation = MutationKind.META,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.META, io = false,
            planPolicy = PlanModePolicy.ALLOW, categoryKey = "system",
        ),
        ToolCapabilities(
            name = "turn_timer", mutation = MutationKind.META,
            readOnly = false, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.META, io = false,
            categoryKey = "system",
        ),
        ToolCapabilities(
            name = "mcp", mutation = MutationKind.EXECUTE,
            readOnly = false, destructive = true, needsApproval = true, alwaysAsk = false,
            risk = RiskLevel.HIGH, effect = ToolScheduler.Effect.GLOBAL, io = false,
            categoryKey = "system",
        ),
        ToolCapabilities(
            name = "session_gc", mutation = MutationKind.EXECUTE,
            readOnly = false, destructive = true, needsApproval = true, alwaysAsk = false,
            risk = RiskLevel.HIGH, effect = ToolScheduler.Effect.GLOBAL, io = false,
            categoryKey = "system",
        ),

        ToolCapabilities(
            name = "plan_submit", mutation = MutationKind.META,
            readOnly = true, destructive = false, needsApproval = false, alwaysAsk = false,
            risk = RiskLevel.LOW, effect = ToolScheduler.Effect.META, io = false,
            planPolicy = PlanModePolicy.ALLOW,
        ),
        ToolCapabilities(
            name = "shizuku_exec", mutation = MutationKind.EXECUTE,
            readOnly = false, destructive = true, needsApproval = true, alwaysAsk = true,
            risk = RiskLevel.CRITICAL, effect = ToolScheduler.Effect.GLOBAL, io = false,
            argAliases = COMMAND_ALIASES,
        ),
    )

    private val builtinByName: Map<String, ToolCapabilities> = BUILTINS.associateBy { it.name }
    private val extra = ConcurrentHashMap<String, ToolCapabilities>()

    /** Resolve loose tool-name aliases (`shell`, `read`, `edit`, ...). */
    fun canonicalName(raw: String): String {
        val trimmed = raw.trim()
        val lower = trimmed.lowercase()
        return TOOL_ALIASES[lower]
            ?: if (builtinByName.containsKey(lower) || lower.startsWith("tg_")) lower else trimmed
    }

    /**
     * Built-in or registered metadata for [toolName], resolving aliases and
     * the dynamic `tg_*` read-only MCP surface. Returns null for a tool that
     * has not declared metadata.
     */
    fun find(toolName: String): ToolCapabilities? {
        val canonical = canonicalName(toolName)
        return extra[canonical] ?: builtinByName[canonical] ?: dynamicCapability(canonical)
    }

    private fun dynamicCapability(canonical: String): ToolCapabilities? =
        if (canonical.startsWith("tg_")) {
            ToolCapabilities(
                name = canonical,
                mutation = MutationKind.READ,
                readOnly = true,
                destructive = false,
                needsApproval = false,
                alwaysAsk = false,
                risk = RiskLevel.LOW,
                effect = ToolScheduler.Effect.READ,
                io = true,
                resourceKeys = ResourceKeyKind.TELEGRAM,
            )
        } else {
            null
        }

    /**
     * Register metadata for a new tool (or an explicit override). Any
     * [EngineTool] registered in a [ToolRegistry] publishes its declared
     * capabilities through this method, so every consumer reads the same
     * object.
     */
    fun register(capabilities: ToolCapabilities) {
        val key = canonicalName(capabilities.name)
        extra[key] = if (key == capabilities.name) capabilities else capabilities.copy(name = key)
    }

    fun unregister(name: String) {
        extra.remove(canonicalName(name))
    }

    fun allBuiltins(): List<ToolCapabilities> = BUILTINS

    /**
     * All metadata currently available: built-ins in their declared order
     * (an explicit override replaces the entry in place), followed by newly
     * registered tools sorted by name.
     */
    fun allRegistered(): List<ToolCapabilities> {
        val overriddenBuiltins = BUILTINS.map { extra[it.name] ?: it }
        val newTools = extra.values
            .filter { !builtinByName.containsKey(it.name) }
            .sortedBy { it.name }
        return overriddenBuiltins + newTools
    }

    fun builtinNames(): Set<String> = builtinByName.keys

    fun forCategory(categoryKey: String): List<String> =
        allRegistered().filter { it.categoryKey == categoryKey }.map { it.name }

    /**
     * Conservative metadata for a call whose tool has no declared metadata.
     * It fails closed for every declared mutation kind: PLAN denies, EDIT
     * asks (unless explicitly allowlisted), and the scheduler reports
     * [ToolScheduler.Effect.UNKNOWN] instead of guessing GLOBAL/READ.
     */
    fun fallback(toolName: String, mutation: MutationKind? = null): ToolCapabilities {
        val canonical = canonicalName(toolName)
        return ToolCapabilities(
            name = canonical,
            mutation = mutation ?: MutationKind.EXECUTE,
            readOnly = false,
            destructive = true,
            needsApproval = true,
            alwaysAsk = false,
            risk = RiskLevel.HIGH,
            effect = ToolScheduler.Effect.UNKNOWN,
            io = false,
            resourceKeys = ResourceKeyKind.NONE,
            planPolicy = PlanModePolicy.DENY,
        )
    }
}
