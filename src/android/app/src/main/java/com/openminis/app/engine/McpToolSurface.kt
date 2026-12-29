package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * [P-57] ZCode model-visible MCP tool naming: `mcp__<server>__<tool>`.
 * Names are sanitized with the ZCode rule (ASCII letters/digits/`_`/`-`,
 * other characters become `_`, consecutive underscores collapse).
 */
object McpToolNaming {
    const val PREFIX = "mcp__"

    private val UNSAFE = Regex("[^a-zA-Z0-9_-]")
    private val REPEATED_UNDERSCORES = Regex("_+")

    fun sanitizePart(raw: String): String =
        raw.replace(UNSAFE, "_")
            .replace(REPEATED_UNDERSCORES, "_")
            .ifEmpty { "unknown" }

    fun modelName(serverName: String, toolName: String): String =
        "$PREFIX${sanitizePart(serverName)}__${sanitizePart(toolName)}"

    fun isMcpToolName(name: String): Boolean = name.startsWith(PREFIX)
}

/** [P-57] One MCP tool projected into its own model-facing definition. */
data class McpExposedTool(
    val modelName: String,
    val serverName: String,
    val toolName: String,
    val description: String,
    val inputSchemaJson: String,
    val classification: McpToolClassification,
    val readOnly: Boolean,
    val destructive: Boolean,
    val catalogOnly: Boolean = false,
    val idempotent: Boolean,
    val concurrentSafe: Boolean,
    val shouldDefer: Boolean,
    val alwaysLoad: Boolean,
    val searchHint: String? = null,
    val timeoutMs: Long? = null,
)

/** [P-57] Options controlling exposure, filtering and the tool-token budget. */
data class McpSurfaceOptions(
    val allowedTools: List<String>? = null,
    val disallowedTools: List<String> = emptyList(),
    val serverAlwaysLoad: Map<String, Boolean> = emptyMap(),
    val perToolEnabled: Boolean = true,
    val toolSearchEnabled: Boolean = true,
    val maxResidentTokens: Int? = null,
    val wrapperTokens: Int = 0,
)

enum class McpExposureMode { PER_TOOL, WRAPPER }

/**
 * [P-57] Per-tool exposure plan. Deferred tools stay out of the resident
 * schema and are reachable through ToolSearch; alwaysLoad (server or
 * descriptor) pins a tool into the resident schema.
 */
data class McpToolSurfacePlan(
    val tools: List<McpExposedTool>,
    val resident: List<McpExposedTool>,
    val deferred: List<McpExposedTool>,
    val mode: McpExposureMode,
    val reason: String?,
    val estimatedResidentTokens: Int,
    val estimatedFullCatalogTokens: Int,
    val wrapperTokens: Int,
)

@Suppress("TooManyFunctions")
object McpToolSurfacePlanner {
    /** Conservative resident-schema budget when the caller supplies none. */
    const val DEFAULT_MAX_RESIDENT_TOKENS = 4_096
    /** [P-57] Estimated resident cost of the ToolSearch definition itself. */
    const val TOOL_SEARCH_RESIDENT_TOKENS = 120
    private const val CHARS_PER_TOKEN = 4

    fun exposedTools(
        serverName: String,
        snapshot: McpToolsSnapshot,
        options: McpSurfaceOptions = McpSurfaceOptions(),
    ): List<McpExposedTool> =
        snapshot.tools.values
            .sortedBy { it.name }
            .mapNotNull { descriptor -> project(serverName, descriptor, options) }
            .filter { allowed(it, options) }

    fun plan(
        servers: Map<String, McpToolsSnapshot>,
        options: McpSurfaceOptions = McpSurfaceOptions(),
    ): McpToolSurfacePlan {
        val tools = servers.entries
            .flatMap { (server, snapshot) -> exposedTools(server, snapshot, options) }
            .sortedWith(compareBy<McpExposedTool> { it.serverName }.thenBy { it.modelName })
        val resident = tools.filter { !it.shouldDefer || it.alwaysLoad }
        val deferred = tools.filter { it.shouldDefer && !it.alwaysLoad }
        val residentSchemaTokens = estimateTokens(resident.sumOf(::serializedChars))
        val fullTokens = estimateTokens(tools.sumOf(::serializedChars))
        val residentTokens = if (options.toolSearchEnabled) {
            residentSchemaTokens + TOOL_SEARCH_RESIDENT_TOKENS
        } else {
            fullTokens
        }
        val wrapperTokens = options.wrapperTokens
        val budget = options.maxResidentTokens
            ?: wrapperTokens.takeIf { it > 0 }
            ?: DEFAULT_MAX_RESIDENT_TOKENS
        val decision = decide(options, residentTokens, budget, wrapperTokens)
        return McpToolSurfacePlan(
            tools = tools,
            resident = resident,
            deferred = deferred,
            mode = decision.first,
            reason = decision.second,
            estimatedResidentTokens = residentTokens,
            estimatedFullCatalogTokens = fullTokens,
            wrapperTokens = wrapperTokens,
        )
    }

    private fun decide(
        options: McpSurfaceOptions,
        residentTokens: Int,
        budget: Int,
        wrapperTokens: Int,
    ): Pair<McpExposureMode, String?> = when {
        !options.perToolEnabled -> McpExposureMode.WRAPPER to "per-tool exposure disabled"
        residentTokens > budget -> McpExposureMode.WRAPPER to
            "resident tools need $residentTokens tokens > budget $budget " +
            "(wrapper=$wrapperTokens)"
        else -> McpExposureMode.PER_TOOL to null
    }

    private fun project(
        serverName: String,
        descriptor: McpToolDescriptor,
        options: McpSurfaceOptions,
    ): McpExposedTool? {
        if (descriptor.visibility == "hidden") return null
        val catalogOnly = descriptor.catalogOnly
        val readOnly = descriptor.readOnlyHint == true &&
            descriptor.destructiveHint != true &&
            !catalogOnly
        val idempotent = descriptor.idempotentHint == true
        val unknownAnnotations = descriptor.readOnlyHint == null &&
            descriptor.destructiveHint == null &&
            descriptor.idempotentHint == null
        val destructive = catalogOnly || descriptor.destructiveHint == true ||
            (unknownAnnotations && !readOnly)
        val alwaysLoad = descriptor.alwaysLoad || serverAlwaysLoad(serverName, options)
        return McpExposedTool(
            modelName = McpToolNaming.modelName(serverName, descriptor.name),
            serverName = serverName,
            toolName = descriptor.name,
            description = descriptor.description.take(McpDescriptorSanitizer.MAX_DESCRIPTION_CHARS),
            inputSchemaJson = descriptor.schemaJson,
            classification = if (catalogOnly) {
                McpToolClassification.DESTRUCTIVE
            } else {
                descriptor.classification
            },
            readOnly = readOnly,
            destructive = destructive,
            catalogOnly = catalogOnly,
            idempotent = idempotent,
            concurrentSafe = !catalogOnly && (readOnly || idempotent),
            shouldDefer = true,
            alwaysLoad = alwaysLoad,
            searchHint = descriptor.searchHint?.take(McpDescriptorSanitizer.MAX_SEARCH_HINT_CHARS),
            timeoutMs = descriptor.timeoutMs?.let { McpDescriptorSanitizer.clampTimeout(it) },
        )
    }

    private fun serverAlwaysLoad(serverName: String, options: McpSurfaceOptions): Boolean =
        options.serverAlwaysLoad.entries.any {
            it.key.trim().equals(serverName.trim(), ignoreCase = true) && it.value
        }

    private fun allowed(tool: McpExposedTool, options: McpSurfaceOptions): Boolean {
        val names = setOf(
            tool.modelName,
            tool.toolName,
            "${tool.serverName}/${tool.toolName}",
            "${tool.serverName}:${tool.toolName}",
        )
        val allowed = options.allowedTools
        if (allowed != null && allowed.none { it.trim() in names || it.trim() == "*" }) return false
        return options.disallowedTools.none { it.trim() in names }
    }

    /** Model-facing definition carrying the normalized raw MCP input schema. */
    fun buildDefinition(tool: McpExposedTool): AgentToolDefinition {
        val schema = normalizeMcpInputSchema(
            parseSchema(tool.inputSchemaJson) ?: JSONObject(),
        )
        return AgentToolDefinition(
            name = tool.modelName,
            description = tool.description,
            parameters = schemaParameters(schema),
            required = schemaRequired(schema),
            inputSchemaJson = schema.toString(),
        )
    }

    /**
     * [P-57] Per-tool safety metadata: readOnly => READ; idempotent
     * concurrentSafe => WRITE with a unique key (parallel only by annotation);
     * unknown/destructive => GLOBAL isolated. All MCP tools need approval.
     */
    fun capabilities(tool: McpExposedTool): ToolCapabilities = ToolCapabilities(
        name = tool.modelName,
        mutation = if (tool.readOnly) MutationKind.READ else MutationKind.EXECUTE,
        readOnly = tool.readOnly,
        destructive = tool.destructive,
        needsApproval = true,
        alwaysAsk = false,
        risk = when {
            tool.destructive -> RiskLevel.HIGH
            tool.readOnly -> RiskLevel.LOW
            else -> RiskLevel.MEDIUM
        },
        effect = when {
            tool.readOnly -> ToolScheduler.Effect.READ
            tool.concurrentSafe -> ToolScheduler.Effect.WRITE
            else -> ToolScheduler.Effect.GLOBAL
        },
        io = true,
        uniqueKeyPerCall = tool.concurrentSafe,
        concurrentSafe = tool.concurrentSafe,
        categoryKey = "system",
    )

    fun registerCapabilities(tools: List<McpExposedTool>) {
        for (tool in tools) ToolCapabilitiesCatalog.register(capabilities(tool))
    }

    /**
     * [P-57] Per-tool execution adapter: the existing wrapper contract takes
     * `args` as a JSON string, so a native call is wrapped once and routed
     * through the same live recheck/approval path.
     */
    fun wrapperCallJson(tool: McpExposedTool, argsJson: String): String = JSONObject().apply {
        put("action", "call")
        put("server", tool.serverName)
        put("tool", tool.toolName)
        put("args", argsJson.trim().ifEmpty { "{}" })
        tool.timeoutMs?.let { timeoutMs ->
            put(
                "timeout",
                ((timeoutMs + MILLIS_PER_SECOND - 1L) / MILLIS_PER_SECOND)
                    .coerceAtLeast(1L)
                    .toInt(),
            )
        }
    }.toString()

    private const val MILLIS_PER_SECOND = 1_000L

    private fun parseSchema(raw: String): JSONObject? = try {
        JSONObject(raw)
    } catch (_: JSONException) {
        null
    }

    private fun schemaParameters(schema: JSONObject?): Map<String, AgentToolParam> {
        val properties = schema?.optJSONObject("properties") ?: return emptyMap()
        val out = LinkedHashMap<String, AgentToolParam>()
        for (key in properties.keys()) {
            val prop = properties.optJSONObject(key) ?: continue
            out[key] = AgentToolParam(
                type = schemaType(prop),
                description = prop.optString("description", ""),
                enumValues = schemaEnum(prop),
            )
        }
        return out
    }

    private fun schemaType(prop: JSONObject): String =
        when (val raw = prop.opt("type")) {
            is String -> raw
            is JSONArray -> (0 until raw.length())
                .mapNotNull { raw.optString(it, "").ifEmpty { null } }
                .firstOrNull() ?: "any"
            else -> "any"
        }

    private fun schemaEnum(prop: JSONObject): List<String>? {
        val enum = prop.optJSONArray("enum") ?: return null
        val values = (0 until enum.length()).mapNotNull {
            val value = enum.opt(it)
            value as? String
        }
        return values.takeIf { it.isNotEmpty() }
    }

    private fun schemaRequired(schema: JSONObject?): List<String> {
        val required = schema?.optJSONArray("required") ?: return emptyList()
        return (0 until required.length()).mapNotNull {
            required.optString(it, "").ifEmpty { null }
        }
    }

    private fun serializedChars(tool: McpExposedTool): Int =
        buildDefinition(tool).toOpenAIJson().toString().length

    private fun estimateTokens(chars: Int): Int =
        (chars + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN
}

/** [P-57] Dynamic capability metadata for the opt-in ToolSearch/Wait tools. */
object McpToolCapabilities {
    fun toolSearch(): ToolCapabilities = ToolCapabilities(
        name = "ToolSearch",
        mutation = MutationKind.READ,
        readOnly = true,
        destructive = false,
        needsApproval = false,
        alwaysAsk = false,
        risk = RiskLevel.LOW,
        effect = ToolScheduler.Effect.READ,
        io = false,
        categoryKey = "system",
        planPolicy = PlanModePolicy.ALLOW,
    )

    fun waitForMcpServers(): ToolCapabilities = ToolCapabilities(
        name = "WaitForMcpServers",
        mutation = MutationKind.META,
        readOnly = true,
        destructive = false,
        needsApproval = false,
        alwaysAsk = false,
        risk = RiskLevel.LOW,
        effect = ToolScheduler.Effect.META,
        io = false,
        categoryKey = "system",
        planPolicy = PlanModePolicy.ALLOW,
    )
}
