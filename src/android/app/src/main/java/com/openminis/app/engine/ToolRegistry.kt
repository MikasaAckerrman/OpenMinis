package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition

/**
 * [T-tool-registry] The engine's tool surface: registration, lookup, and
 * the mode-filtered schema the model sees.
 *
 * Two layers of enforcement, deliberately:
 *  1. [schemaFor] — mutating (WRITE) tools vanish from the schema in PLAN,
 *     so the model cannot plan around a tool it will never get.
 *  2. [DefaultPermissionGate] — per-call backstop for what remains visible
 *     (EXECUTE tools stay visible in PLAN: read-only shell calls are
 *     legitimate exploration and are gated per-call).
 *
 * [P-57] Deferred tools (MCP per-tool exposure) are registered and
 * discoverable by [find], but enter [schemaFor] only when the caller passes
 * their names in `loadedDeferred` (after ToolSearch). This keeps the
 * resident schema bounded without losing the definitions.
 */
class ToolRegistry {

    private val tools = LinkedHashMap<String, EngineTool>()
    private val deferred = LinkedHashMap<String, EngineTool>()

    @Synchronized
    fun register(tool: EngineTool) {
        require(!tools.containsKey(tool.name) && !deferred.containsKey(tool.name)) {
            "duplicate tool registration: ${tool.name}"
        }
        tools[tool.name] = tool
        publishCapabilities(tool)
    }

    @Synchronized
    fun registerDeferred(tool: EngineTool) {
        require(!tools.containsKey(tool.name) && !deferred.containsKey(tool.name)) {
            "duplicate tool registration: ${tool.name}"
        }
        deferred[tool.name] = tool
        publishCapabilities(tool)
    }

    private fun publishCapabilities(tool: EngineTool) {
        // [P-25] An EngineTool's declared capabilities are the single source
        // for every engine consumer. Publish an explicit override into the
        // catalogue so scheduler, policy, concurrency, preflight, categories
        // and resource extractors all see the same metadata; the implicit
        // fail-closed fallback is not published as if it were declared.
        val declared = tool.capabilities
        if (declared != ToolCapabilitiesCatalog.fallback(tool.name, tool.mutation)) {
            ToolCapabilitiesCatalog.register(declared)
        }
    }

    @Synchronized
    fun find(name: String): EngineTool? = tools[name] ?: deferred[name]

    @Synchronized
    fun names(): Set<String> = tools.keys.toSet()

    @Synchronized
    fun deferredNames(): Set<String> = deferred.keys.toSet()

    /**
     * The schema for one request build, filtered by mode. Rebuilt per call —
     * mode flips and tool toggles take effect on the next request, never
     * mid-schema-cache. [loadedDeferred] names are deferred tools whose
     * definitions ToolSearch has loaded into this request.
     */
    fun schemaFor(
        gate: DefaultPermissionGate,
        loadedDeferred: Set<String> = emptySet(),
    ): List<AgentToolDefinition> {
        val resident = tools.values
            .filter { gate.visibleInSchema(it.capabilities) }
            .map { it.definition() }
        val loaded = deferred.values
            .filter { it.name in loadedDeferred && gate.visibleInSchema(it.capabilities) }
            .map { it.definition() }
        return resident + loaded
    }
}
