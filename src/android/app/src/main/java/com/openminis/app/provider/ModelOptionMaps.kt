@file:Suppress("TooManyFunctions")

package com.openminis.app.provider

import com.openminis.app.data.model.ThinkingLevel
import org.json.JSONObject

/**
 * [P-21] API dialects currently implemented by Minis. See
 * docs/PROVIDER_CONFIG_OPTIONS.md for the ZC-PP-005/PP-007 decisions.
 */
internal enum class ProviderDialect(val wireName: String) {
    OPENAI_CHAT_COMPLETIONS("openai-chat-completions"),
    OPENAI_RESPONSES("openai-responses"),
    ANTHROPIC_MESSAGES("anthropic-messages"),
    GEMINI_GENERATIVE_AI("google-generative-ai"),
}

/** [P-21] A JSON-serializable patch value used by the declarative option maps. */
internal sealed interface OptionMapValue {
    data class Str(val value: String) : OptionMapValue
    data class Num(val value: Int) : OptionMapValue
    data class Bool(val value: Boolean) : OptionMapValue
    data class Obj(val fields: Map<String, OptionMapValue>) : OptionMapValue

    fun toJsonValue(): Any = when (this) {
        is Str -> value
        is Num -> value
        is Bool -> value
        is Obj -> JSONObject().apply {
            for ((key, field) in fields) put(key, field.toJsonValue())
        }
    }
}

/**
 * [P-21] One merge-patch operation addressed by a JSON path. Option maps return
 * these declarations instead of mutating provider request bodies ad hoc; the
 * engine rejects conflicting or overlapping paths before applying them.
 */
internal data class OptionMapPatch(val path: List<String>, val value: OptionMapValue) {
    constructor(dottedPath: String, value: OptionMapValue) : this(dottedPath.split('.'), value)

    val dottedPath: String get() = path.joinToString(".")

    init {
        require(path.isNotEmpty() && path.all { it.isNotBlank() }) {
            "option map patch path must be non-empty and non-blank"
        }
    }
}

/** [P-21] Fail-closed conflict between two option map patches. */
internal class OptionMapConflictException(message: String) : IllegalArgumentException(message)

/**
 * [P-21] Applies declarative patches to a JSON object body. Mirrors ZCode's
 * merge-patch discipline (ZC-PP-003): duplicate paths with different values and
 * ancestor/descendant overlaps are errors, and a non-object intermediate or
 * existing conflicting leaf fails instead of silently clobbering the body.
 */
internal object OptionMapEngine {
    fun apply(root: JSONObject, patches: List<OptionMapPatch>): JSONObject {
        val unique = LinkedHashMap<String, OptionMapPatch>()
        for (patch in patches) {
            val previous = unique[patch.dottedPath]
            if (previous != null) {
                if (previous.value != patch.value) {
                    throw OptionMapConflictException(
                        "conflicting option map patches for '${patch.dottedPath}'",
                    )
                }
                continue
            }
            unique[patch.dottedPath] = patch
        }
        val ordered = unique.values.toList()
        for (i in ordered.indices) {
            for (j in i + 1 until ordered.size) {
                val a = ordered[i]
                val b = ordered[j]
                if (isAncestor(a.path, b.path) || isAncestor(b.path, a.path)) {
                    throw OptionMapConflictException(
                        "overlapping option map patches '${a.dottedPath}' and '${b.dottedPath}'",
                    )
                }
            }
        }
        for (patch in ordered) putAtPath(root, patch.path, 0, patch.value)
        return root
    }

    private fun isAncestor(shorter: List<String>, longer: List<String>): Boolean =
        shorter.size < longer.size && longer.subList(0, shorter.size) == shorter

    private fun putAtPath(target: JSONObject, path: List<String>, index: Int, value: OptionMapValue) {
        val key = path[index]
        if (index == path.lastIndex) {
            val jsonValue = value.toJsonValue()
            if (target.has(key) && target.opt(key)?.toString() != jsonValue.toString()) {
                throw OptionMapConflictException(
                    "option map patch conflicts with existing body value at '${path.joinToString(".")}'",
                )
            }
            target.put(key, jsonValue)
            return
        }
        val existing = if (target.has(key)) target.opt(key) else null
        val child = when (existing) {
            null -> JSONObject().also { target.put(key, it) }
            is JSONObject -> existing
            else -> throw OptionMapConflictException(
                "option map patch needs an object at '${path.take(index + 1).joinToString(".")}'",
            )
        }
        putAtPath(child, path, index + 1, value)
    }
}

/**
 * [P-21] OpenAI-compatible endpoint facts derived from the configured base URL.
 * The same predicates that used to live as scattered provider branches are
 * evaluated once here so the option map and its golden tests share one source.
 */
internal data class OpenAiRoute(
    val basePath: String = "",
    val isAzure: Boolean = false,
    val isOAuth: Boolean = false,
) {
    val isOpenRouter: Boolean get() = basePath.contains("openrouter.ai")
    val isDashScope: Boolean get() = basePath.contains("dashscope")
    val usesUnifiedReasoningEffort: Boolean
        get() = isAzure || basePath.lowercase().let { it.contains("volces") || it.contains("ark.") }
}

/**
 * [P-21] Inputs of one declarative option projection. [adaptiveThinking] is
 * set by AnthropicProvider from its Claude version parser.
 */
internal data class OptionMapContext(
    val dialect: ProviderDialect,
    val modelId: String,
    val supportsReasoning: Boolean?,
    val level: ThinkingLevel,
    val maxTokens: Int,
    val openAi: OpenAiRoute = OpenAiRoute(),
    val adaptiveThinking: Boolean = false,
)

/**
 * [P-21] Declarative option maps for reasoning, max-tokens and dialect-specific
 * request fields (ZC-PP-003). Provider executors only report their environment;
 * which JSON paths carry the options and which model families suppress them is
 * data in the rule tables below and is pinned by golden tests per dialect.
 */
internal object ModelOptionMaps {
    fun patches(ctx: OptionMapContext): List<OptionMapPatch> = when (ctx.dialect) {
        ProviderDialect.OPENAI_CHAT_COMPLETIONS -> openAiChatPatches(ctx)
        ProviderDialect.OPENAI_RESPONSES -> openAiResponsesPatches(ctx)
        ProviderDialect.ANTHROPIC_MESSAGES -> anthropicPatches(ctx)
        ProviderDialect.GEMINI_GENERATIVE_AI -> geminiPatches(ctx)
    }

    fun apply(body: JSONObject, ctx: OptionMapContext): JSONObject =
        OptionMapEngine.apply(body, patches(ctx))

    fun anthropicThinkingBudget(maxTokens: Int, level: ThinkingLevel): Int {
        if (!level.isEnabled || maxTokens <= 0) return 0
        val cap = when (level) {
            ThinkingLevel.OFF -> 0
            ThinkingLevel.LOW -> ANTHROPIC_BUDGET_LOW
            ThinkingLevel.MEDIUM -> ANTHROPIC_BUDGET_MEDIUM
            ThinkingLevel.HIGH -> minOf(maxTokens, ANTHROPIC_BUDGET_HIGH)
            ThinkingLevel.MAX -> maxTokens
        }
        // [P-22] Leave room for a visible answer via the shared preflight
        // budget: budget = min(cap, maxTokens - MIN_VISIBLE_ANSWER_TOKENS),
        // which also keeps budget_tokens strictly below max_tokens.
        return PreflightMaxOutput.fitThinkingBudget(maxTokens, cap)
    }

    fun anthropicThinkingEffort(level: ThinkingLevel): String = when (level) {
        ThinkingLevel.OFF -> "low" // unreached: caller checks isEnabled
        ThinkingLevel.LOW -> "low"
        ThinkingLevel.MEDIUM -> "medium"
        ThinkingLevel.HIGH -> "high"
        ThinkingLevel.MAX -> "max"
    }
}

private const val ANTHROPIC_BUDGET_LOW = 8_192
private const val ANTHROPIC_BUDGET_MEDIUM = 32_768
private const val ANTHROPIC_BUDGET_HIGH = 65_536
private const val QWEN_BUDGET_LOW = 4_096
private const val QWEN_BUDGET_MEDIUM = 16_384
private const val QWEN_BUDGET_HIGH = 32_768
private const val QWEN_BUDGET_MAX = 65_536
private const val QWEN_MARGIN_FLOOR = 2_048
private const val QWEN_MARGIN_DIVISOR = 8
private const val GEMINI_25_PRO_OFF = 128
private const val GEMINI_25_PRO_LOW = 2_048
private const val GEMINI_25_PRO_MEDIUM = 8_192
private const val GEMINI_25_PRO_HIGH = 16_384
private const val GEMINI_25_PRO_MAX = 32_768
private const val GEMINI_25_FLASH_LOW = 1_024
private const val GEMINI_25_FLASH_MEDIUM = 4_096
private const val GEMINI_25_FLASH_HIGH = 8_192
private const val GEMINI_25_FLASH_MAX = 16_384

private data class OptionRule(
    val name: String,
    val matches: (OptionMapContext) -> Boolean,
    val patches: (OptionMapContext) -> List<OptionMapPatch>,
)

private fun str(value: String) = OptionMapValue.Str(value)
private fun num(value: Int) = OptionMapValue.Num(value)
private fun flag(value: Boolean) = OptionMapValue.Bool(value)
private fun obj(vararg fields: Pair<String, OptionMapValue>) = OptionMapValue.Obj(fields.toMap())
private fun obj(fields: List<Pair<String, OptionMapValue>>) = OptionMapValue.Obj(fields.toMap())

private fun OptionMapContext.lowerId(): String = modelId.lowercase()

private fun openAiEffort(level: ThinkingLevel): String? = when (level) {
    ThinkingLevel.OFF -> null
    ThinkingLevel.LOW -> "low"
    ThinkingLevel.MEDIUM -> "medium"
    ThinkingLevel.HIGH -> "high"
    ThinkingLevel.MAX -> "max"
}

/** Keep MiMo/Agnes from receiving a non-portable effort tier (xhigh → high). */
private fun clampEffort(modelId: String, effort: String): String {
    val lid = modelId.lowercase()
    return if (effort == "xhigh" && containsAny(lid, "mimo", "agnes")) "high" else effort
}

private fun containsAny(value: String, vararg needles: String): Boolean =
    needles.any { value.contains(it) }

private fun isOpenAiEffortFamily(ctx: OptionMapContext): Boolean {
    val lid = ctx.lowerId()
    return lid.startsWith("o") || lid.startsWith("gpt-5")
}

private fun isDeepSeekV4Native(ctx: OptionMapContext): Boolean =
    ctx.lowerId().contains("deepseek-v4") && !ctx.openAi.usesUnifiedReasoningEffort

private fun isNativeSelfReasoning(ctx: OptionMapContext): Boolean =
    containsAny(ctx.lowerId(), "deepseek", "glm", "kimi", "minimax")

private fun explicitOffEffort(ctx: OptionMapContext): String? {
    val base = ctx.openAi.basePath.lowercase()
    val lid = ctx.lowerId()
    return when {
        ctx.openAi.isAzure -> null
        base.startsWith("https://api.openai.com") -> "none"
        base.contains("volces") || base.contains("ark.") || containsAny(lid, "seed-", "doubao") -> "minimal"
        else -> null
    }
}

private fun reasoningEffortPatches(ctx: OptionMapContext): List<OptionMapPatch> {
    val effort = openAiEffort(ctx.level) ?: return emptyList()
    return listOf(OptionMapPatch("reasoning_effort", str(clampEffort(ctx.modelId, effort))))
}

private fun qwenThinkingBudget(level: ThinkingLevel, maxTokens: Int): Int {
    val base = when (level) {
        ThinkingLevel.OFF -> 0
        ThinkingLevel.LOW -> QWEN_BUDGET_LOW
        ThinkingLevel.MEDIUM -> QWEN_BUDGET_MEDIUM
        ThinkingLevel.HIGH -> QWEN_BUDGET_HIGH
        ThinkingLevel.MAX -> QWEN_BUDGET_MAX
    }
    if (base <= 0 || maxTokens <= 0) return base
    val margin = maxOf(QWEN_MARGIN_FLOOR, maxTokens / QWEN_MARGIN_DIVISOR)
    val ceiling = maxOf(1, minOf(maxTokens - margin, maxTokens - 1))
    return if (base >= ceiling) ceiling else base
}

private fun qwenPatches(ctx: OptionMapContext): List<OptionMapPatch> {
    val budget = qwenThinkingBudget(ctx.level, ctx.maxTokens)
    val patches = mutableListOf<OptionMapPatch>()
    patches += OptionMapPatch("enable_thinking", flag(true))
    val extraFields = mutableListOf<Pair<String, OptionMapValue>>("enable_thinking" to flag(true))
    if (budget > 0) {
        patches += OptionMapPatch("thinking_budget", num(budget))
        extraFields += "thinking_budget" to num(budget)
    }
    patches += OptionMapPatch("extra_body", obj(extraFields))
    return patches
}

private val CHAT_ON_RULES = listOf(
    OptionRule("openrouter", { it.openAi.isOpenRouter }) { ctx ->
        val effort = openAiEffort(ctx.level) ?: return@OptionRule emptyList()
        listOf(
            OptionMapPatch(
                "reasoning",
                obj("effort" to str(clampEffort(ctx.modelId, effort))),
            ),
        )
    },
    OptionRule("deepseek-v4-native", { isDeepSeekV4Native(it) }) { ctx ->
        val effort = when (ctx.level) {
            ThinkingLevel.HIGH, ThinkingLevel.MAX -> "max"
            else -> "high"
        }
        listOf(
            OptionMapPatch(
                "thinking",
                obj("type" to str("enabled"), "reasoning_effort" to str(effort)),
            ),
        )
    },
    OptionRule("openai-effort-family", { isOpenAiEffortFamily(it) }) { reasoningEffortPatches(it) },
    OptionRule("qwen-dashscope", { it.lowerId().contains("qwen") }) { qwenPatches(it) },
    OptionRule(
        "native-self-reasoning",
        { isNativeSelfReasoning(it) && !it.openAi.usesUnifiedReasoningEffort },
    ) { emptyList() },
    OptionRule("generic-reasoning-effort", { it.supportsReasoning != false }) { reasoningEffortPatches(it) },
)

private val CHAT_OFF_RULES = listOf(
    OptionRule("openrouter", { it.openAi.isOpenRouter }) { emptyList() },
    OptionRule("deepseek-v4-native", { isDeepSeekV4Native(it) }) {
        listOf(OptionMapPatch("thinking", obj("type" to str("disabled"))))
    },
    OptionRule("no-explicit-off", { explicitOffEffort(it) == null }) { emptyList() },
    OptionRule("mimo-agnes", { containsAny(it.lowerId(), "mimo", "agnes") }) { emptyList() },
    OptionRule("openai-effort-family", { isOpenAiEffortFamily(it) }) { ctx ->
        val off = explicitOffEffort(ctx) ?: return@OptionRule emptyList()
        listOf(OptionMapPatch("reasoning_effort", str(off)))
    },
    OptionRule(
        "qwen-dashscope",
        { it.lowerId().contains("qwen") || it.openAi.isDashScope },
    ) { emptyList() },
    OptionRule("native-self-reasoning", { isNativeSelfReasoning(it) }) { ctx ->
        val off = explicitOffEffort(ctx) ?: return@OptionRule emptyList()
        if (ctx.openAi.usesUnifiedReasoningEffort) {
            listOf(OptionMapPatch("reasoning_effort", str(off)))
        } else {
            emptyList()
        }
    },
    OptionRule("generic-reasoning-effort", { it.supportsReasoning != false }) { ctx ->
        val off = explicitOffEffort(ctx) ?: return@OptionRule emptyList()
        listOf(OptionMapPatch("reasoning_effort", str(off)))
    },
)

private fun openAiChatPatches(ctx: OptionMapContext): List<OptionMapPatch> {
    val maxField = if (ctx.openAi.isOpenRouter) "max_tokens" else "max_completion_tokens"
    val reasoningRule = if (ctx.level.isEnabled) CHAT_ON_RULES else CHAT_OFF_RULES
    val reasoningPatches = reasoningRule
        .firstOrNull { it.matches(ctx) }
        ?.patches
        ?.invoke(ctx)
        .orEmpty()
    return listOf(OptionMapPatch(maxField, num(ctx.maxTokens))) + reasoningPatches
}

private fun openAiResponsesPatches(ctx: OptionMapContext): List<OptionMapPatch> {
    val patches = mutableListOf<OptionMapPatch>()
    if (ctx.maxTokens > 0 && !ctx.openAi.isOAuth) {
        patches += OptionMapPatch("max_output_tokens", num(ctx.maxTokens))
    }
    patches += responsesReasoningPatches(ctx)
    return patches
}

private fun responsesReasoningPatches(ctx: OptionMapContext): List<OptionMapPatch> {
    val effort = openAiEffort(ctx.level)
    val offEffort = explicitOffEffort(ctx)
    return when {
        ctx.level.isEnabled && effort != null -> listOf(
            OptionMapPatch(
                "reasoning",
                obj(
                    "effort" to str(clampEffort(ctx.modelId, effort)),
                    "summary" to str("auto"),
                ),
            ),
        )
        ctx.level.isEnabled -> emptyList()
        ctx.openAi.isOAuth -> listOf(
            OptionMapPatch(
                "reasoning",
                obj("effort" to str("low"), "summary" to str("auto")),
            ),
        )
        ctx.supportsReasoning == true &&
            !containsAny(ctx.lowerId(), "mimo", "agnes") &&
            offEffort != null -> listOf(OptionMapPatch("reasoning", obj("effort" to str(offEffort))))
        else -> emptyList()
    }
}

private fun anthropicPatches(ctx: OptionMapContext): List<OptionMapPatch> {
    val patches = mutableListOf(OptionMapPatch("max_tokens", num(ctx.maxTokens)))
    if (ctx.adaptiveThinking) {
        if (ctx.level.isEnabled) {
            patches += OptionMapPatch(
                "thinking",
                obj("type" to str("adaptive"), "display" to str("summarized")),
            )
            patches += OptionMapPatch(
                "output_config",
                obj("effort" to str(ModelOptionMaps.anthropicThinkingEffort(ctx.level))),
            )
        } else {
            patches += OptionMapPatch("thinking", obj("type" to str("disabled")))
        }
    } else if (ctx.level.isEnabled) {
        val budget = ModelOptionMaps.anthropicThinkingBudget(ctx.maxTokens, ctx.level)
        if (budget > 0) {
            patches += OptionMapPatch(
                "thinking",
                obj("type" to str("enabled"), "budget_tokens" to num(budget)),
            )
            patches += OptionMapPatch("temperature", num(1))
        }
    }
    return patches
}

private fun geminiThinkingConfig(ctx: OptionMapContext): OptionMapValue.Obj? {
    val lid = ctx.lowerId()
    return when {
        lid.contains("gemini-2.5-flash-lite") -> null
        lid.contains("gemini-3") -> gemini3Thinking(lid, ctx.level)
        lid.contains("gemini-2.5-pro") -> gemini25ProThinking(ctx.level)
        lid.contains("gemini-2.5-flash") && !lid.contains("lite") -> gemini25FlashThinking(ctx.level)
        else -> null
    }
}

private fun gemini3Thinking(lid: String, level: ThinkingLevel): OptionMapValue.Obj =
    if (level == ThinkingLevel.OFF) {
        obj("thinkingLevel" to str(if (lid.contains("flash")) "minimal" else "low"))
    } else {
        val mapped = when (level) {
            ThinkingLevel.LOW -> "low"
            ThinkingLevel.MEDIUM -> "medium"
            ThinkingLevel.HIGH, ThinkingLevel.MAX -> "high"
            ThinkingLevel.OFF -> "low"
        }
        obj(
            "thinkingLevel" to str(mapped),
            "includeThoughts" to flag(true),
        )
    }

private fun gemini25ProThinking(level: ThinkingLevel): OptionMapValue.Obj {
    val budget = when (level) {
        ThinkingLevel.OFF -> GEMINI_25_PRO_OFF
        ThinkingLevel.LOW -> GEMINI_25_PRO_LOW
        ThinkingLevel.MEDIUM -> GEMINI_25_PRO_MEDIUM
        ThinkingLevel.HIGH -> GEMINI_25_PRO_HIGH
        ThinkingLevel.MAX -> GEMINI_25_PRO_MAX
    }
    val fields = mutableListOf<Pair<String, OptionMapValue>>("thinkingBudget" to num(budget))
    if (level.isEnabled) fields += "includeThoughts" to flag(true)
    return obj(fields)
}

private fun gemini25FlashThinking(level: ThinkingLevel): OptionMapValue.Obj {
    val budget = when (level) {
        ThinkingLevel.OFF -> 0
        ThinkingLevel.LOW -> GEMINI_25_FLASH_LOW
        ThinkingLevel.MEDIUM -> GEMINI_25_FLASH_MEDIUM
        ThinkingLevel.HIGH -> GEMINI_25_FLASH_HIGH
        ThinkingLevel.MAX -> GEMINI_25_FLASH_MAX
    }
    val fields = mutableListOf<Pair<String, OptionMapValue>>("thinkingBudget" to num(budget))
    if (level.isEnabled) fields += "includeThoughts" to flag(true)
    return obj(fields)
}

private fun geminiPatches(ctx: OptionMapContext): List<OptionMapPatch> {
    val patches = mutableListOf(
        OptionMapPatch("generationConfig.maxOutputTokens", num(ctx.maxTokens)),
    )
    geminiThinkingConfig(ctx)?.let {
        patches += OptionMapPatch("generationConfig.thinkingConfig", it)
    }
    return patches
}
