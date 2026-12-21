package com.openminis.app.provider

import com.openminis.app.data.model.ThinkingLevel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * [P-21] Golden coverage for the declarative option maps (ZC-PP-003). Every
 * dialect and model-family rule is pinned to its wire JSON so moving a branch
 * out of a provider cannot silently change what the provider sends.
 */
class ModelOptionMapsTest {
    private val dashscopeBase = "https://dashscope.aliyuncs.com/compatible-mode/v1"


    private data class TestRoute(
        val supportsReasoning: Boolean? = true,
        val openAi: OpenAiRoute = OpenAiRoute(basePath = "https://api.openai.com/v1"),
        val adaptiveThinking: Boolean = false,
    )

    private fun applied(
        dialect: ProviderDialect,
        modelId: String,
        level: ThinkingLevel,
        maxTokens: Int = 2048,
        route: TestRoute = TestRoute(),
    ): String {
        val ctx = OptionMapContext(
            dialect = dialect,
            modelId = modelId,
            supportsReasoning = route.supportsReasoning,
            level = level,
            maxTokens = maxTokens,
            openAi = route.openAi,
            adaptiveThinking = route.adaptiveThinking,
        )
        val body = JSONObject()
        ModelOptionMaps.apply(body, ctx)
        return canonical(body)
    }

    @Test
    fun `four implemented dialects have stable wire names`() {
        assertEquals(
            listOf(
                "openai-chat-completions",
                "openai-responses",
                "anthropic-messages",
                "google-generative-ai",
            ),
            ProviderDialect.values().map { it.wireName },
        )
    }

    // -- OpenAI Chat Completions --

    @Test
    fun `chat gpt-5 family maps level to reasoning_effort and max_completion_tokens`() {
        assertEquals(
            """{"max_completion_tokens":2048,"reasoning_effort":"high"}""",
            applied(ProviderDialect.OPENAI_CHAT_COMPLETIONS, "gpt-5.5", ThinkingLevel.HIGH),
        )
        assertEquals(
            """{"max_completion_tokens":2048,"reasoning_effort":"none"}""",
            applied(ProviderDialect.OPENAI_CHAT_COMPLETIONS, "gpt-5.5", ThinkingLevel.OFF),
        )
    }

    @Test
    fun `chat azure omits an undocumented off tier`() {
        val azure = OpenAiRoute(basePath = "https://example.openai.azure.com", isAzure = true)
        assertEquals(
            """{"max_completion_tokens":2048}""",
            applied(
                ProviderDialect.OPENAI_CHAT_COMPLETIONS,
                "gpt-5.5",
                ThinkingLevel.OFF,
                route = TestRoute(openAi = azure),
            ),
        )
    }

    @Test
    fun `chat openrouter uses max_tokens and nested reasoning effort`() {
        val openRouter = OpenAiRoute(basePath = "https://openrouter.ai/api/v1")
        assertEquals(
            """{"max_tokens":2048,"reasoning":{"effort":"high"}}""",
            applied(
                ProviderDialect.OPENAI_CHAT_COMPLETIONS,
                "openai/gpt-4o",
                ThinkingLevel.HIGH,
                route = TestRoute(openAi = openRouter),
            ),
        )
        assertEquals(
            """{"max_tokens":2048}""",
            applied(
                ProviderDialect.OPENAI_CHAT_COMPLETIONS,
                "openai/gpt-4o",
                ThinkingLevel.OFF,
                route = TestRoute(openAi = openRouter),
            ),
        )
    }

    @Test
    fun `chat deepseek-v4 native uses explicit enabled and disabled thinking`() {
        val relay = OpenAiRoute(basePath = "https://relay.example/v1")
        assertEquals(
            """{"max_completion_tokens":4096,"thinking":{"reasoning_effort":"max","type":"enabled"}}""",
            applied(
                ProviderDialect.OPENAI_CHAT_COMPLETIONS,
                "deepseek-v4-pro",
                ThinkingLevel.HIGH,
                4096,
                route = TestRoute(openAi = relay),
            ),
        )
        assertEquals(
            """{"max_completion_tokens":4096,"thinking":{"type":"disabled"}}""",
            applied(
                ProviderDialect.OPENAI_CHAT_COMPLETIONS,
                "deepseek-v4-pro",
                ThinkingLevel.OFF,
                4096,
                route = TestRoute(openAi = relay),
            ),
        )
    }

    @Test
    fun `chat deepseek-v4 on unified-effort gateway falls through to reasoning_effort`() {
        val azure = OpenAiRoute(basePath = "https://example.openai.azure.com", isAzure = true)
        assertEquals(
            """{"max_completion_tokens":4096,"reasoning_effort":"high"}""",
            applied(
                ProviderDialect.OPENAI_CHAT_COMPLETIONS,
                "deepseek-v4-pro",
                ThinkingLevel.HIGH,
                4096,
                route = TestRoute(openAi = azure),
            ),
        )
        assertEquals(
            """{"max_completion_tokens":4096}""",
            applied(
                ProviderDialect.OPENAI_CHAT_COMPLETIONS,
                "deepseek-v4-pro",
                ThinkingLevel.OFF,
                4096,
                route = TestRoute(openAi = azure),
            ),
        )
    }

    @Test
    fun `chat qwen clamps thinking budget strictly below max tokens and duplicates extra_body`() {
        assertEquals(
            "{\"enable_thinking\":true,\"extra_body\":{\"enable_thinking\":true," +
                "\"thinking_budget\":14336},\"max_completion_tokens\":16384," +
                "\"thinking_budget\":14336}",
            applied(
                ProviderDialect.OPENAI_CHAT_COMPLETIONS,
                "qwen3-max",
                ThinkingLevel.MEDIUM,
                maxTokens = 16384,
                route = TestRoute(openAi = OpenAiRoute(basePath = dashscopeBase)),
            ),
        )
        assertEquals(
            """{"max_completion_tokens":16384}""",
            applied(
                ProviderDialect.OPENAI_CHAT_COMPLETIONS,
                "qwen3-max",
                ThinkingLevel.OFF,
                maxTokens = 16384,
                route = TestRoute(openAi = OpenAiRoute(basePath = dashscopeBase)),
            ),
        )
    }

    @Test
    fun `chat native self-reasoning families keep no params unless unified effort`() {
        val relay = OpenAiRoute(basePath = "https://relay.example/v1")
        assertEquals(
            """{"max_completion_tokens":2048}""",
            applied(
                ProviderDialect.OPENAI_CHAT_COMPLETIONS,
                "deepseek-chat",
                ThinkingLevel.HIGH,
                route = TestRoute(openAi = relay),
            ),
        )
        assertEquals(
            """{"max_completion_tokens":2048}""",
            applied(
                ProviderDialect.OPENAI_CHAT_COMPLETIONS,
                "glm-5",
                ThinkingLevel.OFF,
                route = TestRoute(openAi = relay),
            ),
        )
        val ark = OpenAiRoute(basePath = "https://ark.cn-beijing.volces.com/api/v3")
        assertEquals(
            """{"max_completion_tokens":2048,"reasoning_effort":"high"}""",
            applied(
                ProviderDialect.OPENAI_CHAT_COMPLETIONS,
                "glm-5",
                ThinkingLevel.HIGH,
                route = TestRoute(openAi = ark),
            ),
        )
    }

    @Test
    fun `chat generic relay gates reasoning_effort on hard false only`() {
        val relay = OpenAiRoute(basePath = "https://relay.example/v1")
        assertEquals(
            """{"max_completion_tokens":2048,"reasoning_effort":"medium"}""",
            applied(
                ProviderDialect.OPENAI_CHAT_COMPLETIONS,
                "custom-reasoner",
                ThinkingLevel.MEDIUM,
                route = TestRoute(supportsReasoning = null, openAi = relay),
            ),
        )
        assertEquals(
            """{"max_completion_tokens":2048}""",
            applied(
                ProviderDialect.OPENAI_CHAT_COMPLETIONS,
                "custom-chat",
                ThinkingLevel.MEDIUM,
                route = TestRoute(supportsReasoning = false, openAi = relay),
            ),
        )
    }

    // -- OpenAI Responses --

    @Test
    fun `responses oauth keeps client fingerprint without max_output_tokens`() {
        val oauth = OpenAiRoute(basePath = "https://chatgpt.com/backend-api/codex", isOAuth = true)
        assertEquals(
            """{"reasoning":{"effort":"high","summary":"auto"}}""",
            applied(
                ProviderDialect.OPENAI_RESPONSES,
                "gpt-5.3-codex",
                ThinkingLevel.HIGH,
                route = TestRoute(openAi = oauth),
            ),
        )
        assertEquals(
            """{"reasoning":{"effort":"low","summary":"auto"}}""",
            applied(
                ProviderDialect.OPENAI_RESPONSES,
                "gpt-5.3-codex",
                ThinkingLevel.OFF,
                route = TestRoute(openAi = oauth),
            ),
        )
    }

    @Test
    fun `responses api key maps explicit effort and max_output_tokens`() {
        assertEquals(
            """{"max_output_tokens":2048,"reasoning":{"effort":"high","summary":"auto"}}""",
            applied(ProviderDialect.OPENAI_RESPONSES, "gpt-5.5", ThinkingLevel.HIGH),
        )
        assertEquals(
            """{"max_output_tokens":2048,"reasoning":{"effort":"none"}}""",
            applied(ProviderDialect.OPENAI_RESPONSES, "gpt-5.5", ThinkingLevel.OFF),
        )
        assertEquals(
            """{"max_output_tokens":2048}""",
            applied(
                ProviderDialect.OPENAI_RESPONSES,
                "gpt-4o",
                ThinkingLevel.OFF,
                route = TestRoute(supportsReasoning = null),
            ),
        )
    }

    // -- Anthropic Messages --

    @Test
    fun `anthropic adaptive thinking sends summarized thinking and effort`() {
        assertEquals(
            "{\"max_tokens\":4096,\"output_config\":{\"effort\":\"high\"}," +
                "\"thinking\":{\"display\":\"summarized\",\"type\":\"adaptive\"}}",
            applied(
                ProviderDialect.ANTHROPIC_MESSAGES,
                "claude-sonnet-5",
                ThinkingLevel.HIGH,
                maxTokens = 4096,
                route = TestRoute(adaptiveThinking = true),
            ),
        )
        assertEquals(
            """{"max_tokens":4096,"thinking":{"type":"disabled"}}""",
            applied(
                ProviderDialect.ANTHROPIC_MESSAGES,
                "claude-sonnet-5",
                ThinkingLevel.OFF,
                maxTokens = 4096,
                route = TestRoute(adaptiveThinking = true),
            ),
        )
    }

    @Test
    fun `anthropic legacy thinking uses budget_tokens and temperature one`() {
        assertEquals(
            """{"max_tokens":100000,"temperature":1,"thinking":{"budget_tokens":65536,"type":"enabled"}}""",
            applied(
                ProviderDialect.ANTHROPIC_MESSAGES,
                "claude-sonnet-4-5",
                ThinkingLevel.HIGH,
                maxTokens = 100_000,
            ),
        )
        assertEquals(
            """{"max_tokens":40000,"temperature":1,"thinking":{"budget_tokens":38976,"type":"enabled"}}""",
            applied(
                ProviderDialect.ANTHROPIC_MESSAGES,
                "claude-sonnet-4-5",
                ThinkingLevel.MAX,
                maxTokens = 40_000,
            ),
        )
        assertEquals(
            """{"max_tokens":4096}""",
            applied(
                ProviderDialect.ANTHROPIC_MESSAGES,
                "claude-sonnet-4-5",
                ThinkingLevel.OFF,
                maxTokens = 4096,
            ),
        )
    }

    // -- Gemini generateContent --

    @Test
    fun `gemini 3 maps thinking level and includes thoughts only when enabled`() {
        assertEquals(
            "{\"generationConfig\":{\"maxOutputTokens\":2048," +
                "\"thinkingConfig\":{\"includeThoughts\":true,\"thinkingLevel\":\"high\"}}}",
            applied(ProviderDialect.GEMINI_GENERATIVE_AI, "gemini-3-pro-preview", ThinkingLevel.HIGH),
        )
        assertEquals(
            """{"generationConfig":{"maxOutputTokens":2048,"thinkingConfig":{"thinkingLevel":"low"}}}""",
            applied(ProviderDialect.GEMINI_GENERATIVE_AI, "gemini-3-pro-preview", ThinkingLevel.OFF),
        )
        assertEquals(
            """{"generationConfig":{"maxOutputTokens":2048,"thinkingConfig":{"thinkingLevel":"minimal"}}}""",
            applied(ProviderDialect.GEMINI_GENERATIVE_AI, "gemini-3-flash-preview", ThinkingLevel.OFF),
        )
        assertEquals(
            "{\"generationConfig\":{\"maxOutputTokens\":2048," +
                "\"thinkingConfig\":{\"includeThoughts\":true,\"thinkingLevel\":\"high\"}}}",
            applied(ProviderDialect.GEMINI_GENERATIVE_AI, "gemini-3-flash-preview", ThinkingLevel.MAX),
        )
    }

    @Test
    fun `gemini 2_5 models map budget ranges and flash lite has no thinking config`() {
        assertEquals(
            "{\"generationConfig\":{\"maxOutputTokens\":2048," +
                "\"thinkingConfig\":{\"includeThoughts\":true,\"thinkingBudget\":32768}}}",
            applied(ProviderDialect.GEMINI_GENERATIVE_AI, "gemini-2.5-pro", ThinkingLevel.MAX),
        )
        assertEquals(
            """{"generationConfig":{"maxOutputTokens":2048,"thinkingConfig":{"thinkingBudget":128}}}""",
            applied(ProviderDialect.GEMINI_GENERATIVE_AI, "gemini-2.5-pro", ThinkingLevel.OFF),
        )
        assertEquals(
            "{\"generationConfig\":{\"maxOutputTokens\":2048," +
                "\"thinkingConfig\":{\"includeThoughts\":true,\"thinkingBudget\":8192}}}",
            applied(ProviderDialect.GEMINI_GENERATIVE_AI, "gemini-2.5-flash", ThinkingLevel.HIGH),
        )
        assertEquals(
            """{"generationConfig":{"maxOutputTokens":2048,"thinkingConfig":{"thinkingBudget":0}}}""",
            applied(ProviderDialect.GEMINI_GENERATIVE_AI, "gemini-2.5-flash", ThinkingLevel.OFF),
        )
        assertEquals(
            """{"generationConfig":{"maxOutputTokens":2048}}""",
            applied(ProviderDialect.GEMINI_GENERATIVE_AI, "gemini-2.5-flash-lite", ThinkingLevel.HIGH),
        )
        assertEquals(
            """{"generationConfig":{"maxOutputTokens":2048}}""",
            applied(ProviderDialect.GEMINI_GENERATIVE_AI, "gemini-custom", ThinkingLevel.HIGH),
        )
    }

    // -- Engine conflict rules --

    @Test
    fun `engine rejects duplicate path with different value`() {
        val patches = listOf(
            OptionMapPatch("reasoning.effort", OptionMapValue.Str("low")),
            OptionMapPatch("reasoning.effort", OptionMapValue.Str("high")),
        )
        assertThrows(OptionMapConflictException::class.java) {
            OptionMapEngine.apply(JSONObject(), patches)
        }
    }

    @Test
    fun `engine dedupes identical paths and rejects ancestor overlap`() {
        val duplicates = listOf(
            OptionMapPatch("reasoning.effort", OptionMapValue.Str("high")),
            OptionMapPatch("reasoning.effort", OptionMapValue.Str("high")),
        )
        assertEquals(
            """{"reasoning":{"effort":"high"}}""",
            canonical(OptionMapEngine.apply(JSONObject(), duplicates)),
        )
        val overlap = listOf(
            OptionMapPatch("reasoning", OptionMapValue.Str("x")),
            OptionMapPatch("reasoning.effort", OptionMapValue.Str("high")),
        )
        assertThrows(OptionMapConflictException::class.java) {
            OptionMapEngine.apply(JSONObject(), overlap)
        }
    }

    @Test
    fun `engine fails closed on non-object intermediate and conflicting existing leaf`() {
        val nonObject = JSONObject("""{"reasoning":"already-set"}""")
        assertThrows(OptionMapConflictException::class.java) {
            OptionMapEngine.apply(
                nonObject,
                listOf(OptionMapPatch("reasoning.effort", OptionMapValue.Str("high"))),
            )
        }
        val body = JSONObject("""{"max_tokens":1024}""")
        assertThrows(OptionMapConflictException::class.java) {
            OptionMapEngine.apply(
                body,
                listOf(OptionMapPatch("max_tokens", OptionMapValue.Num(2048))),
            )
        }
    }

    private fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().toList().sorted()
            .joinToString(",", "{", "}") { key -> "\"$key\":${canonical(value.opt(key))}" }
        is JSONArray -> (0 until value.length())
            .joinToString(",", "[", "]") { index -> canonical(value.opt(index)) }
        is String -> "\"$value\""
        null, JSONObject.NULL -> "null"
        else -> value.toString()
    }
}
