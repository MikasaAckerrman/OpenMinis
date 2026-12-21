package com.openminis.app.provider

import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.provider.openai.OpenAIProvider
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OpenAIProviderTest {
    private lateinit var server: MockWebServer
    private lateinit var provider: OpenAIProvider

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        provider = OpenAIProvider(
            apiKey = "test-key",
            model = LLMModel.gpt4oMini,
            basePath = server.url("/").toString().trimEnd('/'),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // [T-sendmessage-sse-mocks] sendMessageClamped is STREAMING-INTERNAL
    // by design (some providers reject stream=false with 400) — the old
    // plain-JSON mocks predate that redesign, produced zero stream chunks
    // and tripped failOnSilentEmptyCompletion on every sendMessage test
    // (11 red in the first full-suite run). All sendMessage fixtures are
    // SSE now; streamMessage fixtures were already SSE.
    private fun sse(vararg events: String): MockResponse = MockResponse()
        .setBody(events.joinToString("\n\n", postfix = "\n\n") { "data: $it" } + "data: [DONE]\n\n")
        .setHeader("Content-Type", "text/event-stream")

    // -- sendMessage response parsing --

    @Test
    fun `sendMessage parses ChatCompletions response`() = runBlocking {
        server.enqueue(
            sse(
                """{"choices":[{"delta":{"content":"Hello from GPT!"}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":5}}""",
            ),
        )

        val response = provider.sendMessage(
            listOf(LLMMessage(LLMMessage.Role.USER, "Hi")),
            null, 1024,
        )

        assertEquals("Hello from GPT!", response.text)
        assertEquals("stop", response.stopReason)
        assertEquals(10, response.usage?.inputTokens)
        assertEquals(5, response.usage?.outputTokens)
    }

    @Test
    fun `sendMessage parses cached tokens from prompt_tokens_details`() = runBlocking {
        server.enqueue(
            sse(
                """{"choices":[{"delta":{"content":"ok"}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":100,"completion_tokens":10,"prompt_tokens_details":{"cached_tokens":50}}}""",
            ),
        )
        val response = provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "Hi")), null, 1024)

        // [T-usage-fresh-input] inputTokens is FRESH-only by convention
        // (prompt_tokens minus the cached portion — Anthropic alignment,
        // see parseChatCompletionsUsage): 100 total − 50 cached = 50
        // fresh. latestContextTokens carries the FULL prompt.
        assertEquals(50, response.usage?.inputTokens)
        assertEquals(100, response.usage?.latestContextTokens)
        assertEquals(10, response.usage?.outputTokens)
        assertEquals(50, response.usage?.cacheReadInputTokens)
        assertNull(response.usage?.cacheCreationInputTokens)
    }

    @Test
    fun `sendMessage parses reasoning tokens and full normalized context`() = runBlocking {
        server.enqueue(
            sse(
                """{"choices":[{"delta":{"content":"ok"}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":100,""" +
                    """"completion_tokens":20,"prompt_tokens_details":{"cached_tokens":40},""" +
                    """"completion_tokens_details":{"reasoning_tokens":7}}}""",
            ),
        )
        val response = provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "Hi")), null, 1024)
        val usage = response.usage ?: error("usage missing")
        assertEquals(60, usage.inputTokens)
        assertEquals(20, usage.outputTokens)
        assertEquals(40, usage.cacheReadInputTokens)
        assertEquals(7, usage.reasoningTokens)
        assertEquals(100, usage.latestContextTokens)
        assertEquals(100, usage.contextTokens)
        assertEquals(120, usage.totalTokens)
    }

    @Test
    fun `streamMessage parses Responses API cache and reasoning usage`() = runBlocking {
        val responsesProvider = OpenAIProvider(
            apiKey = "test-key",
            model = LLMModel.gpt4oMini,
            basePath = server.url("/").toString().trimEnd('/'),
            useResponsesAPI = true,
        )
        val completed =
            "{\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"usage\":{" +
                "\"input_tokens\":100,\"output_tokens\":20," +
                "\"input_tokens_details\":{\"cached_tokens\":40}," +
                "\"output_tokens_details\":{\"reasoning_tokens\":7}}}}"
        server.enqueue(
            sse(
                """{"type":"response.output_text.delta","delta":"ok"}""",
                completed,
            ),
        )
        val chunks = responsesProvider.streamMessage(
            listOf(LLMMessage(LLMMessage.Role.USER, "Hi")),
            null,
            1024,
        ).toList()
        val usage = chunks.filterIsInstance<LLMStreamChunk.Usage>().single().usage
        assertEquals(60, usage.inputTokens)
        assertEquals(40, usage.cacheReadInputTokens)
        assertEquals(7, usage.reasoningTokens)
        assertEquals(100, usage.latestContextTokens)
    }

    @Test
    fun `sendMessage returns null cacheReadInputTokens when zero`() = runBlocking {
        server.enqueue(
            sse(
                """{"choices":[{"delta":{"content":"ok"}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":5,"prompt_tokens_details":{"cached_tokens":0}}}""",
            ),
        )
        val response = provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "Hi")), null, 1024)
        assertNull(response.usage?.cacheReadInputTokens)
    }

    @Test
    fun `sendMessage handles empty choices`() = runBlocking {
        // An SSE stream that never yields content, tool call or finish is
        // the empty-stream contract: TransientError so the retry ladder
        // owns it (the old "return an empty LLMResponse" behavior predates
        // the policy and would have masked dead providers as successes).
        server.enqueue(sse("""{"choices":[]}"""))

        val ex = runCatching {
            provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "Hi")), null, 1024)
        }.exceptionOrNull()
        assertTrue(
            "expected TransientError, got $ex",
            ex is com.openminis.app.data.model.LLMError.TransientError,
        )
    }

    // -- Request construction --

    private fun sseOk(): MockResponse = sse(
        """{"choices":[{"delta":{"content":"ok"}}]}""",
        """{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1}}""",
    )

    @Test
    fun `sendMessage includes Bearer auth header`() = runBlocking {
        server.enqueue(sseOk())

        provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "test")), null, 100)

        val request = server.takeRequest()
        assertEquals("Bearer test-key", request.getHeader("Authorization"))
        assertTrue(request.path!!.contains("/chat/completions"))
    }

    @Test
    fun `sendMessage includes system prompt as system message`() = runBlocking {
        server.enqueue(sseOk())

        provider.sendMessage(
            listOf(LLMMessage(LLMMessage.Role.USER, "test")),
            "You are helpful", 100,
        )

        val request = server.takeRequest()
        val body = JSONObject(request.body.readUtf8())
        val messages = body.getJSONArray("messages")
        // System message should be first
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals("You are helpful", messages.getJSONObject(0).getString("content"))
        // User message follows
        assertEquals("user", messages.getJSONObject(1).getString("role"))
    }

    @Test
    fun `sendMessage omits system message when null`() = runBlocking {
        server.enqueue(sseOk())

        provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "test")), null, 100)

        val request = server.takeRequest()
        val body = JSONObject(request.body.readUtf8())
        val messages = body.getJSONArray("messages")
        assertEquals(1, messages.length())
        assertEquals("user", messages.getJSONObject(0).getString("role"))
    }

    @Test
    fun `sendMessage includes temperature when set`() = runBlocking {
        server.enqueue(sseOk())

        provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "test")), null, 100, temperature = 0.8)

        val request = server.takeRequest()
        val body = JSONObject(request.body.readUtf8())
        assertEquals(0.8, body.getDouble("temperature"), 0.001)
    }

    @Test
    fun `sendMessage omits temperature when null`() = runBlocking {
        server.enqueue(sseOk())

        provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "test")), null, 100, temperature = null)

        val request = server.takeRequest()
        val body = JSONObject(request.body.readUtf8())
        assertTrue(!body.has("temperature"))
    }

    @Test
    fun `sendMessage uses max_completion_tokens for OpenAI`() = runBlocking {
        server.enqueue(sseOk())

        provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "test")), null, 2048)

        val request = server.takeRequest()
        val body = JSONObject(request.body.readUtf8())
        assertEquals(2048, body.getInt("max_completion_tokens"))
        assertTrue(!body.has("max_tokens"))
    }

    @Test
    fun `sendMessage sends reasoning_effort through the option map`() = runBlocking {
        val thinkingProvider = OpenAIProvider(
            apiKey = "test-key",
            model = LLMModel.gpt55,
            basePath = server.url("/").toString().trimEnd('/'),
        )
        server.enqueue(sseOk())

        thinkingProvider.sendMessage(
            listOf(LLMMessage(LLMMessage.Role.USER, "test")),
            null,
            2048,
            thinkingLevel = ThinkingLevel.HIGH,
        )

        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("high", body.getString("reasoning_effort"))
        assertEquals(2048, body.getInt("max_completion_tokens"))
    }

    @Test
    fun `sendMessage always requests streaming internally`() = runBlocking {
        // [T-sendmessage-sse-mocks] The non-streaming entry point is
        // streaming-internal BY DESIGN (providers that reject
        // stream=false) — the old "stream: false" contract predates that
        // and its mock tripped the empty-completion gate in the full run.
        server.enqueue(sseOk())

        provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "test")), null, 100)

        val request = server.takeRequest()
        val body = JSONObject(request.body.readUtf8())
        assertEquals(true, body.getBoolean("stream"))
    }

    // -- Streaming --

    @Test
    fun `streamMessage parses SSE events with DONE`() = runBlocking {
        val sseBody = buildString {
            appendLine("data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}")
            appendLine()
            appendLine("data: {\"choices\":[{\"delta\":{\"content\":\" world\"}}]}")
            appendLine()
            appendLine("data: {\"choices\":[{\"delta\":{}}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2}}")
            appendLine()
            appendLine("data: [DONE]")
            appendLine()
        }

        server.enqueue(
            MockResponse()
                .setBody(sseBody)
                .setHeader("Content-Type", "text/event-stream")
        )

        val chunks = provider.streamMessage(
            listOf(LLMMessage(LLMMessage.Role.USER, "Hi")),
            null, 1024,
        ).toList()

        assertTrue(chunks.any { it is LLMStreamChunk.Started })
        val texts = chunks.filterIsInstance<LLMStreamChunk.Text>()
        assertEquals("Hello", texts[0].text)
        assertEquals(" world", texts[1].text)

        val usageChunks = chunks.filterIsInstance<LLMStreamChunk.Usage>()
        assertEquals(1, usageChunks.size)
        assertEquals(5, usageChunks[0].usage.inputTokens)
        assertEquals(2, usageChunks[0].usage.outputTokens)

        assertTrue(chunks.any { it is LLMStreamChunk.Finished })
    }

    @Test
    fun `streamMessage includes stream_options with include_usage`() = runBlocking {
        val sseBody = buildString {
            appendLine("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}")
            appendLine()
            appendLine("data: [DONE]")
            appendLine()
        }
        server.enqueue(MockResponse().setBody(sseBody).setHeader("Content-Type", "text/event-stream"))

        provider.streamMessage(listOf(LLMMessage(LLMMessage.Role.USER, "Hi")), null, 1024).toList()

        val request = server.takeRequest()
        val body = JSONObject(request.body.readUtf8())
        assertTrue(body.getBoolean("stream"))
        val streamOptions = body.getJSONObject("stream_options")
        assertTrue(streamOptions.getBoolean("include_usage"))
    }

    @Test
    fun `streamMessage includes temperature in request`() = runBlocking {
        val sseBody = buildString {
            appendLine("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}")
            appendLine()
            appendLine("data: [DONE]")
            appendLine()
        }
        server.enqueue(MockResponse().setBody(sseBody).setHeader("Content-Type", "text/event-stream"))

        provider.streamMessage(listOf(LLMMessage(LLMMessage.Role.USER, "Hi")), null, 1024, temperature = 1.0).toList()

        val request = server.takeRequest()
        val body = JSONObject(request.body.readUtf8())
        assertEquals(1.0, body.getDouble("temperature"), 0.001)
    }

    @Test
    fun `streamMessage parses cached tokens in usage`() = runBlocking {
        val sseBody = buildString {
            appendLine("""data: {"choices":[{"delta":{"content":"ok"}}]}""")
            appendLine()
            appendLine("""data: {"choices":[{"delta":{}}],"usage":{"prompt_tokens":100,"completion_tokens":10,"prompt_tokens_details":{"cached_tokens":50}}}""")
            appendLine()
            appendLine("data: [DONE]")
            appendLine()
        }

        server.enqueue(MockResponse().setBody(sseBody).setHeader("Content-Type", "text/event-stream"))

        val chunks = provider.streamMessage(listOf(LLMMessage(LLMMessage.Role.USER, "Hi")), null, 1024).toList()

        val usageChunks = chunks.filterIsInstance<LLMStreamChunk.Usage>()
        assertEquals(1, usageChunks.size)
        assertEquals(50, usageChunks[0].usage.cacheReadInputTokens)
    }

    // -- Error handling --

    @Test(expected = LLMError.InvalidApiKey::class)
    fun `sendMessage throws InvalidApiKey on 401`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("Unauthorized"))
        provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "test")), null, 100)
        Unit
    }

    @Test(expected = LLMError.InvalidApiKey::class)
    fun `sendMessage throws InvalidApiKey on 403`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("Forbidden"))
        provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "test")), null, 100)
        Unit
    }

    @Test(expected = LLMError.RateLimited::class)
    fun `sendMessage throws RateLimited on 429`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setBody("Rate limited"))
        provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "test")), null, 100)
        Unit
    }

    @Test
    fun `sendMessage parses error body for ProviderError`() = runBlocking {
        val errorBody = """{"error":{"message":"The model does not exist","type":"invalid_request_error"}}"""
        server.enqueue(MockResponse().setResponseCode(400).setBody(errorBody))

        try {
            provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "test")), null, 100)
        } catch (e: LLMError.ProviderError) {
            assertTrue(e.message!!.contains("400"))
            assertTrue(e.message!!.contains("The model does not exist"))
            return@runBlocking
        }
        throw AssertionError("Expected ProviderError")
    }

    @Test
    fun `503 no upstream account routes to ProviderError not transient retry`() = runBlocking {
        // Relay has no upstream provider with credit for this model. Retrying the
        // SAME gateway is doomed, so it must classify as ProviderError (fallback),
        // NOT TransientError (same-provider retry). Reproduces the user report
        // "Transient error: [503] No upstream account available".
        val body = """{"error":{"message":"No upstream account available. [trace_id=2bc4c1f4]"}}"""
        server.enqueue(MockResponse().setResponseCode(503).setBody(body))
        try {
            provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "test")), null, 100)
        } catch (e: LLMError.ProviderError) {
            assertTrue(e.message!!.contains("503"))
            return@runBlocking
        } catch (e: LLMError) {
            throw AssertionError("Expected ProviderError, got ${e.javaClass.simpleName}: ${e.message}")
        }
        throw AssertionError("Expected ProviderError")
    }

    @Test
    fun `503 all nodes exhausted routes to ProviderError`() = runBlocking {
        // Same class as "no upstream account": the relay has no working node for
        // this model, so retrying the SAME gateway is doomed. User report:
        // "Transient error: [503] all nodes exhausted; retry later".
        val body = """{"error":{"message":"all nodes exhausted; retry later"}}"""
        server.enqueue(MockResponse().setResponseCode(503).setBody(body))
        try {
            provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "test")), null, 100)
        } catch (e: LLMError.ProviderError) {
            return@runBlocking
        } catch (e: LLMError) {
            throw AssertionError("Expected ProviderError, got ${e.javaClass.simpleName}: ${e.message}")
        }
        throw AssertionError("Expected ProviderError")
    }

    @Test
    fun `generic 503 without permanent marker stays transient`() = runBlocking {        // A plain server hiccup should still be retried on the same provider.
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":{"message":"temporary overload"}}"""))
        try {
            provider.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "test")), null, 100)
        } catch (e: LLMError.TransientError) {
            return@runBlocking
        } catch (e: LLMError) {
            throw AssertionError("Expected TransientError, got ${e.javaClass.simpleName}: ${e.message}")
        }
        throw AssertionError("Expected TransientError")
    }

    // -- Provider metadata --

    @Test
    fun `provider name is OpenAI`() {
        assertEquals("OpenAI", provider.name)
    }

    @Test
    fun `provider model snapshot is immutable`() {
        // [P-20] model is a val and the snapshot is fixed at construction.
        assertEquals(LLMModel.gpt4oMini, provider.model)
        assertEquals(LLMModel.gpt4oMini.id, provider.modelSnapshot.descriptor.id)
        val other = OpenAIProvider(
            apiKey = "test-key",
            model = LLMModel.gpt4o,
            basePath = server.url("/").toString().trimEnd('/'),
        )
        assertEquals(LLMModel.gpt4oMini, provider.model)
        assertEquals(LLMModel.gpt4o, other.model)
    }
}
