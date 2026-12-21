package com.openminis.app.provider

import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.ReasoningBlock
import com.openminis.app.data.model.ReasoningProviders
import com.openminis.app.provider.openai.OpenAIProvider
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [P-23] OpenAI Responses opaque reasoning items: capture from SSE,
 * stateless replay (`store=false`), cross-model strip and 400 repair.
 */
class OpenAIResponsesReasoningTest {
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

    private fun provider(model: LLMModel = LLMModel.gpt4oMini, useResponses: Boolean = true): OpenAIProvider =
        OpenAIProvider(
            apiKey = "test-key",
            model = model,
            basePath = server.url("/").toString().trimEnd('/'),
            useResponsesAPI = useResponses,
        )

    private fun sse(vararg events: String): MockResponse = MockResponse()
        .setBody(events.joinToString("\n\n", postfix = "\n\n") { "data: $it" } + "data: [DONE]\n\n")
        .setHeader("Content-Type", "text/event-stream")

    private fun completed(text: String = "Hello", withOutput: String = ""): MockResponse {
        val outputPart = if (withOutput.isEmpty()) "" else ",\"output\":$withOutput"
        return sse(
            """{"type":"response.output_text.delta","delta":"$text"}""",
            "{\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"," +
                "\"usage\":{\"input_tokens\":1,\"output_tokens\":1}$outputPart}}",
        )
    }

    private fun reasoningItem(
        id: String = "rs_1",
        encrypted: String = "ENC+/=123",
        extra: String = "",
    ): String {
        val item = JSONObject()
            .put("type", "reasoning")
            .put("id", id)
            .put(
                "summary",
                org.json.JSONArray().put(JSONObject().put("type", "summary_text").put("text", "s")),
            )
            .put("encrypted_content", encrypted)
        if (extra.isNotEmpty()) item.put("extra", extra)
        return item.toString()
    }

    private fun assistantContent(body: JSONObject): JSONArray {
        val messages = body.getJSONArray("messages")
        val last = messages.getJSONObject(messages.length() - 1)
        val content = last.opt("content")
        return content as? JSONArray
            ?: JSONArray().put(JSONObject().put("type", "text").put("text", content?.toString() ?: ""))
    }

    private fun inputItems(body: JSONObject): List<JSONObject> {
        val input = body.getJSONArray("input")
        return (0 until input.length()).mapNotNull { input.optJSONObject(it) }
    }

    @Test
    fun `stream captures opaque reasoning item from output_item_done`() = runBlocking {
        val item = reasoningItem(id = "rs_cap", encrypted = "ENC-CAP+/=")
        val doneEvent = "{\"type\":\"response.output_item.done\",\"item\":$item}"
        val completedEvent =
            "{\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"," +
                "\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}}"
        server.enqueue(
            sse(
                doneEvent,
                """{"type":"response.output_text.delta","delta":"Hello"}""",
                completedEvent,
            ),
        )
        val chunks = provider().streamMessage(
            listOf(LLMMessage(LLMMessage.Role.USER, "Hi")),
            null,
            1024,
        ).toList()
        val block = chunks.filterIsInstance<LLMStreamChunk.ReasoningBlockComplete>().single().block
        assertTrue(block is ReasoningBlock.Opaque)
        val opaque = block as ReasoningBlock.Opaque
        assertEquals("rs_cap", opaque.itemId())
        assertEquals("ENC-CAP+/=", opaque.encryptedContent())
        assertEquals(ReasoningProviders.OPENAI_RESPONSES, opaque.provider)
        assertEquals(LLMModel.gpt4oMini.id, opaque.modelId)
        assertTrue(opaque.rawJson.contains("summary_text"))
    }

    @Test
    fun `response_completed output is a fallback source for opaque JSON bodies`() = runBlocking {
        server.enqueue(
            completed(
                text = "Hi",
                withOutput = "[${reasoningItem(id = "rs_fallback", encrypted = "ENC-FB")}]",
            ),
        )
        val response = provider().sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "Hi")), null, 1024)
        assertEquals("Hi", response.text)
        val opaque = response.reasoningBlocks.single() as ReasoningBlock.Opaque
        assertEquals("rs_fallback", opaque.itemId())
        assertEquals("ENC-FB", opaque.encryptedContent())
    }

    @Test
    fun `opaque items replay verbatim into the next stateless request`() = runBlocking {
        val raw = reasoningItem(id = "rs_replay", encrypted = "ENC-RPL+/=")
        val block = ReasoningBlock.Opaque(
            rawJson = raw,
            provider = ReasoningProviders.OPENAI_RESPONSES,
            modelId = LLMModel.gpt4oMini.id,
        )
        val history = listOf(
            LLMMessage(LLMMessage.Role.USER, "Hi"),
            LLMMessage(
                role = LLMMessage.Role.ASSISTANT,
                content = "Hello",
                reasoningBlocks = listOf(block),
            ),
            LLMMessage(LLMMessage.Role.USER, "next"),
        )
        server.enqueue(completed(text = "World"))
        provider().sendMessage(history, null, 1024)

        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertFalse("stateless Responses must keep store=false", body.getBoolean("store"))
        val items = inputItems(body)
        val reasoning = items.filter { it.optString("type") == "reasoning" }
        assertEquals(1, reasoning.size)
        assertEquals("rs_replay", reasoning.single().getString("id"))
        assertEquals("ENC-RPL+/=", reasoning.single().getString("encrypted_content"))
        assertTrue(JSONObject(raw).similar(reasoning.single()))
    }

    @Test
    fun `foreign-model or incomplete opaque items are stripped`() = runBlocking {
        val foreign = ReasoningBlock.Opaque(
            rawJson = reasoningItem(id = "rs_foreign", encrypted = "ENC-FOREIGN"),
            provider = ReasoningProviders.OPENAI_RESPONSES,
            modelId = LLMModel.gpt4oMini.id,
        )
        val noEncrypted = ReasoningBlock.Opaque(
            rawJson = """{"type":"reasoning","id":"rs_noenc"}""",
            provider = ReasoningProviders.OPENAI_RESPONSES,
            modelId = LLMModel.gpt4o.id,
        )
        val history = listOf(
            LLMMessage(LLMMessage.Role.USER, "Hi"),
            LLMMessage(
                role = LLMMessage.Role.ASSISTANT,
                content = "Hello",
                reasoningBlocks = listOf(foreign, noEncrypted),
            ),
            LLMMessage(LLMMessage.Role.USER, "next"),
        )
        server.enqueue(completed(text = "World"))
        provider(model = LLMModel.gpt4o).sendMessage(history, null, 1024)

        val body = JSONObject(server.takeRequest().body.readUtf8())
        val reasoning = inputItems(body).filter { it.optString("type") == "reasoning" }
        assertTrue("no compatible reasoning item may be echoed: $reasoning", reasoning.isEmpty())
        assertTrue("visible assistant text survives", body.getJSONArray("input").toString().contains("Hello"))
    }

    @Test
    fun `trailing reasoning-only assistant is stripped and kept non-empty`() = runBlocking {
        val block = ReasoningBlock.Opaque(
            rawJson = reasoningItem(id = "rs_tail", encrypted = "ENC-TAIL"),
            provider = ReasoningProviders.OPENAI_RESPONSES,
            modelId = LLMModel.gpt4oMini.id,
        )
        val history = listOf(
            LLMMessage(LLMMessage.Role.USER, "Hi"),
            LLMMessage(
                role = LLMMessage.Role.ASSISTANT,
                content = "",
                reasoningBlocks = listOf(block),
            ),
        )
        server.enqueue(completed(text = "World"))
        provider().sendMessage(history, null, 1024)

        val body = JSONObject(server.takeRequest().body.readUtf8())
        val items = inputItems(body)
        assertTrue(items.none { it.optString("type") == "reasoning" })
        assertTrue(items.any { it.optString("role") == "assistant" && it.optString("content") == "[Thinking removed]" })
    }

    @Test
    fun `400 invalid_encrypted_content strips reasoning and repairs once`() = runBlocking {
        val p = provider()
        val block = ReasoningBlock.Opaque(
            rawJson = reasoningItem(id = "rs_bad", encrypted = "ENC-BAD"),
            provider = ReasoningProviders.OPENAI_RESPONSES,
            modelId = LLMModel.gpt4oMini.id,
        )
        val history = listOf(
            LLMMessage(LLMMessage.Role.USER, "Hi"),
            LLMMessage(
                role = LLMMessage.Role.ASSISTANT,
                content = "Hello",
                reasoningBlocks = listOf(block),
            ),
            LLMMessage(LLMMessage.Role.USER, "again"),
        )
        val errorBody = JSONObject().apply {
            put(
                "error",
                JSONObject().apply {
                    put(
                        "message",
                        "Invalid 'input[1].encrypted_content': encrypted content could not be verified",
                    )
                    put("type", "invalid_request_error")
                    put("code", "invalid_encrypted_content")
                },
            )
        }.toString()
        server.enqueue(MockResponse().setResponseCode(400).setBody(errorBody))
        server.enqueue(completed(text = "repaired"))

        val response = p.sendMessage(history, null, 1024)
        assertEquals("repaired", response.text)
        assertEquals(2, server.requestCount)
        val first = JSONObject(server.takeRequest().body.readUtf8())
        assertTrue(first.toString().contains("ENC-BAD"))
        val second = JSONObject(server.takeRequest().body.readUtf8())
        assertFalse(second.toString().contains("ENC-BAD"))
        assertFalse(second.toString().contains("\"type\":\"reasoning\""))

        // Marker persists for later turns on this provider binding.
        server.enqueue(completed(text = "later"))
        assertEquals("later", p.sendMessage(history, null, 1024).text)
        val third = JSONObject(server.takeRequest().body.readUtf8())
        assertFalse(third.toString().contains("ENC-BAD"))
        assertFalse(third.toString().contains("\"type\":\"reasoning\""))
    }

    @Test
    fun `chat completions path ignores opaque reasoning replay`() = runBlocking {
        val block = ReasoningBlock.Opaque(
            rawJson = reasoningItem(id = "rs_chat", encrypted = "ENC-CHAT"),
            provider = ReasoningProviders.OPENAI_RESPONSES,
            modelId = LLMModel.gpt4oMini.id,
        )
        val history = listOf(
            LLMMessage(LLMMessage.Role.USER, "Hi"),
            LLMMessage(
                role = LLMMessage.Role.ASSISTANT,
                content = "Hello",
                reasoningBlocks = listOf(block),
            ),
        )
        server.enqueue(
            sse(
                """{"choices":[{"delta":{"content":"World"}}]}""",
                "{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]," +
                    "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}",
            ),
        )
        val response = provider(useResponses = false).sendMessage(history, null, 1024)
        assertEquals("World", response.text)
        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertFalse("Chat Completions must not carry Responses reasoning items", body.toString().contains("ENC-CHAT"))
        val content = assistantContent(body)
        assertTrue(content.toString().contains("Hello"))
    }
}
