package com.openminis.app.provider

import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.provider.anthropic.AnthropicProvider
import com.openminis.app.provider.gemini.GeminiProvider
import com.openminis.app.provider.openai.OpenAIProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [P-23] Per-attempt dynamic auth through provider retry wrappers:
 * 401 -> one forced refresh -> retry with the new token, never a refresh loop.
 */
class ProviderDynamicAuthTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private class RotatingSource(initial: String, vararg rotations: String) : AuthTokenSource {
        var current = initial
        private val next = rotations.toMutableList()
        var forceCalls = 0
        var tokenCalls = 0
        val rejectedTokens = mutableListOf<String?>()

        override suspend fun resolve(forceRefresh: Boolean, rejectedToken: String?): AuthToken? {
            if (forceRefresh) {
                forceCalls++
                rejectedTokens.add(rejectedToken)
                if (rejectedToken == current) {
                    val rotated = if (next.isEmpty()) null else next.removeAt(0)
                    rotated ?: return null
                    current = rotated
                }
            } else {
                tokenCalls++
            }
            return AuthToken(current, FINGERPRINT, SCOPE)
        }

        companion object {
            const val SCOPE = "scope-p23"
            const val FINGERPRINT = "fp-p23"
        }
    }

    private fun auth(source: AuthTokenSource): DynamicAuth =
        DynamicAuth(RotatingSource.SCOPE, RotatingSource.FINGERPRINT, source)

    private fun anthropic(token: String = "test-key", auth: DynamicAuth? = null): AnthropicProvider =
        AnthropicProvider(
            apiKey = token,
            model = LLMModel.claudeHaiku45,
            basePath = server.url("/").toString().trimEnd('/'),
            // API-key mode avoids the Claude-Code OAuth identifier prompt;
            // the custom endpoint still sends the resolved token as Bearer.
            isOAuth = false,
            dynamicAuth = auth,
        )

    private fun gemini(token: String = "test-key", auth: DynamicAuth? = null): GeminiProvider =
        GeminiProvider(
            apiKey = token,
            model = LLMModel.gemini25Flash,
            basePath = server.url("/").toString().trimEnd('/'),
            dynamicAuth = auth,
        )

    private fun openai(token: String = "test-key", auth: DynamicAuth? = null): OpenAIProvider =
        OpenAIProvider(
            apiKey = token,
            model = LLMModel.gpt4oMini,
            basePath = server.url("/").toString().trimEnd('/'),
            dynamicAuth = auth,
        )

    private fun anthropicError(status: Int = 401): MockResponse = MockResponse()
        .setResponseCode(status)
        .setBody("""{"type":"error","error":{"type":"authentication_error","message":"invalid credential"}}""")

    private fun geminiError(status: Int = 401): MockResponse = MockResponse()
        .setResponseCode(status)
        .setBody("""{"error":{"code":$status,"message":"API key not valid","status":"UNAUTHENTICATED"}}""")

    private fun openaiError(status: Int = 401): MockResponse = MockResponse()
        .setResponseCode(status)
        .setBody(
            "{\"error\":{\"message\":\"Incorrect API key provided\"," +
                "\"type\":\"invalid_request_error\",\"code\":\"invalid_api_key\"}}",
        )

    private fun anthropicOk(): MockResponse = MockResponse().setBody(
        "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"stop_reason\":\"end_turn\"," +
            "\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}",
    )

    private fun geminiOk(): MockResponse = MockResponse().setBody(
        "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok\"}],\"role\":\"model\"}," +
            "\"finishReason\":\"STOP\"}]," +
            "\"usageMetadata\":{\"promptTokenCount\":1,\"candidatesTokenCount\":1}}",
    )

    private fun openaiOk(): MockResponse = MockResponse()
        .setBody(
            "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n" +
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]," +
                "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}\n\n" +
                "data: [DONE]\n\n",
        )
        .setHeader("Content-Type", "text/event-stream")

    private fun anthropicStreamOk(): MockResponse = MockResponse()
        .setBody(
            "data: {\"type\":\"content_block_start\",\"index\":0," +
                "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n" +
                "data: {\"type\":\"content_block_delta\",\"index\":0," +
                "\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n" +
                "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n" +
                "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"}," +
                "\"usage\":{\"output_tokens\":1}}\n\n",
        )
        .setHeader("Content-Type", "text/event-stream")

    @Test
    fun `anthropic 401 refreshes once, retries with fresh token and keeps it for later attempts`() = runBlocking {
        val source = RotatingSource("tok-old", "tok-new")
        val dynamic = auth(source)
        val p = anthropic(auth = dynamic)
        server.enqueue(anthropicError(401))
        server.enqueue(anthropicOk())

        val response = p.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "hi")), null, 1024)
        assertEquals("ok", response.text)
        assertEquals(2, server.requestCount)
        assertEquals("Bearer tok-old", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer tok-new", server.takeRequest().getHeader("Authorization"))
        assertEquals(1, source.forceCalls)
        assertEquals(listOf<String?>("tok-old"), source.rejectedTokens)
        assertEquals(1, dynamic.refreshAttempts())

        // Next attempt resolves the credential again and uses the refreshed token.
        server.enqueue(anthropicOk())
        p.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "again")), null, 1024)
        assertEquals("Bearer tok-new", server.takeRequest().getHeader("Authorization"))
        assertEquals(1, source.forceCalls)
        assertTrue(source.tokenCalls >= 3)
    }

    @Test
    fun `anthropic stream 401 refreshes once with the rejected token`() = runBlocking {
        val source = RotatingSource("stream-old", "stream-new")
        val dynamic = auth(source)
        val p = anthropic(auth = dynamic)
        server.enqueue(anthropicError(401))
        server.enqueue(anthropicStreamOk())

        val chunks = p.streamMessage(
            listOf(LLMMessage(LLMMessage.Role.USER, "hi")), null, 1024,
        ).toList()
        assertEquals(
            "ok",
            chunks.filterIsInstance<LLMStreamChunk.Text>().joinToString("") { it.text },
        )
        assertEquals(2, server.requestCount)
        assertEquals("Bearer stream-old", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer stream-new", server.takeRequest().getHeader("Authorization"))
        assertEquals(1, source.forceCalls)
        assertEquals(listOf<String?>("stream-old"), source.rejectedTokens)
        assertEquals(1, dynamic.refreshAttempts())
    }

    @Test
    fun `anthropic second 401 after refresh is not retried again`() = runBlocking {
        val source = RotatingSource("tok-old", "tok-new")
        val dynamic = auth(source)
        val p = anthropic(auth = dynamic)
        server.enqueue(anthropicError(401))
        server.enqueue(anthropicError(401))

        val ex = runCatching {
            p.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "hi")), null, 1024)
        }.exceptionOrNull()
        assertTrue("expected InvalidApiKey, got $ex", ex is LLMError.InvalidApiKey)
        assertEquals(2, server.requestCount)
        assertEquals(1, source.forceCalls)
        assertEquals(1, dynamic.refreshAttempts())
    }

    @Test
    fun `same rejected token is not retried`() = runBlocking {
        val source = object : AuthTokenSource {
            var calls = 0
            var lastRejected: String? = null
            override suspend fun resolve(forceRefresh: Boolean, rejectedToken: String?): AuthToken? {
                if (forceRefresh) {
                    calls++
                    lastRejected = rejectedToken
                }
                return AuthToken("static-token", RotatingSource.FINGERPRINT, RotatingSource.SCOPE)
            }
        }
        val dynamic = auth(source)
        val p = anthropic(auth = dynamic)
        server.enqueue(anthropicError(401))

        val ex = runCatching {
            p.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "hi")), null, 1024)
        }.exceptionOrNull()
        assertTrue(ex is LLMError.InvalidApiKey)
        assertEquals(1, server.requestCount)
        assertEquals(1, source.calls)
        assertEquals("static-token", source.lastRejected)
        assertEquals(1, dynamic.refreshAttempts())
    }

    @Test
    fun `gemini oauth 401 rotates bearer once and never uses x-goog-api-key`() = runBlocking {
        val source = RotatingSource("gem-old", "gem-new")
        val dynamic = auth(source)
        val p = gemini(auth = dynamic)
        server.enqueue(geminiError(401))
        server.enqueue(geminiOk())

        val response = p.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "hi")), null, 1024)
        assertEquals("ok", response.text)
        assertEquals(2, server.requestCount)
        val first = server.takeRequest()
        assertEquals("Bearer gem-old", first.getHeader("Authorization"))
        assertEquals(null, first.getHeader("x-goog-api-key"))
        val second = server.takeRequest()
        assertEquals("Bearer gem-new", second.getHeader("Authorization"))
        assertEquals(null, second.getHeader("x-goog-api-key"))
        assertEquals(1, source.forceCalls)
        assertEquals(listOf<String?>("gem-old"), source.rejectedTokens)
        assertEquals(1, dynamic.refreshAttempts())
    }

    @Test
    fun `gemini api key mode keeps x-goog-api-key and no Authorization`() = runBlocking {
        val p = gemini(token = "gem-api-key")
        server.enqueue(geminiOk())

        val response = p.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "hi")), null, 1024)
        assertEquals("ok", response.text)
        val request = server.takeRequest()
        assertEquals("gem-api-key", request.getHeader("x-goog-api-key"))
        assertEquals(null, request.getHeader("Authorization"))
    }

    @Test
    fun `late 401 with old rejected token reuses rotated token`() = runBlocking {
        val source = RotatingSource("tok-old", "tok-new")
        val dynamic = auth(source)
        val p = anthropic(auth = dynamic)
        assertEquals("tok-old", dynamic.currentToken().value)

        // Attempt A's 401 rotates old -> new.
        assertEquals("tok-new", dynamic.refreshAfterUnauthorized("tok-old")?.value)
        // Attempt B was already in flight with old and reports a late 401.
        assertTrue(p.refreshAuthAfterUnauthorized("tok-old"))
        assertEquals(1, source.forceCalls)
        assertEquals(1, dynamic.refreshAttempts())

        server.enqueue(anthropicOk())
        p.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "late")), null, 1024)
        assertEquals("Bearer tok-new", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `concurrent late 401 with old token does not force a second refresh`() = runBlocking {
        val bothResolved = CountDownLatch(2)
        val rotated = CountDownLatch(1)
        var current = "tok-old"
        val forceCalls = AtomicInteger()
        val source = AuthTokenSource { forceRefresh, rejectedToken ->
            if (forceRefresh) {
                forceCalls.incrementAndGet()
                if (rejectedToken == current) {
                    current = "tok-new"
                    rotated.countDown()
                }
            } else if (bothResolved.count > 0) {
                bothResolved.countDown()
                bothResolved.await(5, TimeUnit.SECONDS)
            }
            AuthToken(current, RotatingSource.FINGERPRINT, RotatingSource.SCOPE)
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Authorization") == "Bearer tok-new") return anthropicOk()
                val body = request.body.readUtf8()
                val isAttemptA = body.contains("\"content\":\"A\"")
                if (!isAttemptA) rotated.await(5, TimeUnit.SECONDS)
                return anthropicError(401)
            }
        }
        val dynamic = auth(source)
        val p = anthropic(auth = dynamic)

        val a = async(Dispatchers.IO) {
            p.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "A")), null, 1024)
        }
        val b = async(Dispatchers.IO) {
            p.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "B")), null, 1024)
        }
        assertEquals("ok", a.await().text)
        assertEquals("ok", b.await().text)
        assertEquals(1, forceCalls.get())
        assertEquals(1, dynamic.refreshAttempts())
        assertEquals(4, server.requestCount)
    }

    @Test
    fun `openai chat 401 rotates bearer once`() = runBlocking {
        val source = RotatingSource("oa-old", "oa-new")
        val dynamic = auth(source)
        val p = openai(auth = dynamic)
        server.enqueue(openaiError(401))
        server.enqueue(openaiOk())

        val response = p.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "hi")), null, 1024)
        assertEquals("ok", response.text)
        assertEquals(2, server.requestCount)
        assertEquals("Bearer oa-old", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer oa-new", server.takeRequest().getHeader("Authorization"))
        assertEquals(1, source.forceCalls)
        assertEquals(listOf<String?>("oa-old"), source.rejectedTokens)
        assertEquals(1, dynamic.refreshAttempts())
    }

    @Test
    fun `openai chat error masks request-owned token in detail`() = runBlocking {
        val source = RotatingSource("custom-request-secret", "tok-new")
        val p = openai(token = "custom-request-secret", auth = auth(source))
        server.enqueue(
            MockResponse().setResponseCode(500).setBody(
                """{"error":{"message":"upstream echoed custom-request-secret"}}""",
            ),
        )
        val ex = runCatching {
            p.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "hi")), null, 1024)
        }.exceptionOrNull()
        assertTrue("expected LLMError, got $ex", ex is LLMError)
        assertTrue(!ex!!.message.orEmpty().contains("custom-request-secret"))
        assertTrue(ex.message.orEmpty().contains("***"))
    }

    @Test
    fun `scope or fingerprint mismatch fails before any network call`() = runBlocking {
        val wrongFingerprint = DynamicAuth(RotatingSource.SCOPE, RotatingSource.FINGERPRINT) { _, _ ->
            AuthToken("tok", "other-fp", RotatingSource.SCOPE)
        }
        val p = anthropic(auth = wrongFingerprint)
        val ex = runCatching {
            p.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "hi")), null, 1024)
        }.exceptionOrNull()
        assertTrue("expected InvalidApiKey, got $ex", ex is LLMError.InvalidApiKey)
        assertEquals(0, server.requestCount)

        val wrongScope = DynamicAuth(RotatingSource.SCOPE, RotatingSource.FINGERPRINT) { _, _ ->
            AuthToken("tok", RotatingSource.FINGERPRINT, "other-scope")
        }
        val p2 = gemini(auth = wrongScope)
        val ex2 = runCatching {
            p2.sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "hi")), null, 1024)
        }.exceptionOrNull()
        assertTrue("expected InvalidApiKey, got $ex2", ex2 is LLMError.InvalidApiKey)
        assertEquals(0, server.requestCount)
    }
}
