package com.openminis.app.provider

import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.ReasoningBlock
import com.openminis.app.data.model.ReasoningProviders
import com.openminis.app.provider.anthropic.AnthropicProvider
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
 * [P-23] Anthropic signed/redacted thinking round-trip, replay policy and
 * 400 signature-repair. Fixtures carry exact base64 signatures/data so any
 * re-encoding or unsigned synthesis fails the test.
 */
class AnthropicReasoningReplayTest {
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

    private fun provider(model: LLMModel = LLMModel.claudeHaiku45): AnthropicProvider =
        AnthropicProvider(
            apiKey = "test-key",
            model = model,
            basePath = server.url("/").toString().trimEnd('/'),
        )

    private fun jsonOk(text: String = "ok"): MockResponse = MockResponse().setBody(
        "{\"content\":[{\"type\":\"text\",\"text\":\"$text\"}],\"stop_reason\":\"end_turn\"," +
            "\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}",
    )

    private fun sse(vararg events: String): MockResponse = MockResponse()
        .setBody(events.joinToString("\n\n") { "data: $it" } + "\n\n")
        .setHeader("Content-Type", "text/event-stream")

    private fun assistantContent(body: JSONObject): JSONArray {
        val messages = body.getJSONArray("messages")
        for (i in 0 until messages.length()) {
            val m = messages.getJSONObject(i)
            if (m.getString("role") == "assistant") {
                return m.opt("content") as? JSONArray
                    ?: JSONArray().put(JSONObject().put("type", "text").put("text", m.getString("content")))
            }
        }
        throw AssertionError("no assistant message in $body")
    }

    @Test
    fun `streamMessage captures signed thinking and redacted_thinking bytes verbatim`() = runBlocking {
        server.enqueue(
            sse(
                """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Let me "}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"think."}}""",
                "{\"type\":\"content_block_delta\",\"index\":0," +
                    "\"delta\":{\"type\":\"signature_delta\",\"signature\":\"sig-AB+/=\"}}",
                """{"type":"content_block_stop","index":0}""",
                "{\"type\":\"content_block_start\",\"index\":1," +
                    "\"content_block\":{\"type\":\"redacted_thinking\",\"data\":\"RED+/==\"}}",
                """{"type":"content_block_stop","index":1}""",
                """{"type":"content_block_start","index":2,"content_block":{"type":"text","text":""}}""",
                """{"type":"content_block_delta","index":2,"delta":{"type":"text_delta","text":"Answer"}}""",
                """{"type":"content_block_stop","index":2}""",
                """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}""",
            ),
        )

        val chunks = provider().streamMessage(
            listOf(LLMMessage(LLMMessage.Role.USER, "Hi")),
            null,
            1024,
        ).toList()

        val blocks = chunks.filterIsInstance<LLMStreamChunk.ReasoningBlockComplete>().map { it.block }
        assertEquals(2, blocks.size)
        val thinking = blocks[0] as ReasoningBlock.Thinking
        assertEquals("Let me think.", thinking.text)
        assertEquals("sig-AB+/=", thinking.signature)
        assertEquals(ReasoningProviders.ANTHROPIC, thinking.provider)
        assertEquals(LLMModel.claudeHaiku45.id, thinking.modelId)
        val redacted = blocks[1] as ReasoningBlock.Redacted
        assertEquals("RED+/==", redacted.data)
        assertEquals(ReasoningProviders.ANTHROPIC, redacted.provider)
        assertEquals(LLMModel.claudeHaiku45.id, redacted.modelId)

        val thinkingText = chunks.filterIsInstance<LLMStreamChunk.ThinkingDelta>()
            .joinToString("") { it.text }
        assertEquals("Let me think.", thinkingText)
        assertEquals("Answer", chunks.filterIsInstance<LLMStreamChunk.Text>().joinToString("") { it.text })
    }

    @Test
    fun `non-streaming response parses thinking and redacted blocks`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"content":[
                    {"type":"thinking","thinking":"plan","signature":"SIG+/="},
                    {"type":"redacted_thinking","data":"DATA=="},
                    {"type":"text","text":"final"}
                ],"stop_reason":"end_turn","usage":{"input_tokens":1,"output_tokens":1}}""",
            ),
        )
        val response = provider().sendMessage(listOf(LLMMessage(LLMMessage.Role.USER, "Hi")), null, 1024)
        assertEquals("final", response.text)
        assertEquals(2, response.reasoningBlocks.size)
        assertEquals(
            ReasoningBlock.Thinking("plan", "SIG+/=", ReasoningProviders.ANTHROPIC, LLMModel.claudeHaiku45.id),
            response.reasoningBlocks[0],
        )
        assertEquals(
            ReasoningBlock.Redacted("DATA==", ReasoningProviders.ANTHROPIC, LLMModel.claudeHaiku45.id),
            response.reasoningBlocks[1],
        )
    }

    @Test
    fun `signed and redacted blocks replay byte-identically to same model`() = runBlocking {
        val thinking = ReasoningBlock.Thinking(
            text = "plan\n<&>",
            signature = "SIG-90+/=_-AB",
            provider = ReasoningProviders.ANTHROPIC,
            modelId = LLMModel.claudeHaiku45.id,
        )
        val redacted = ReasoningBlock.Redacted(
            data = "RD-+/==",
            provider = ReasoningProviders.ANTHROPIC,
            modelId = LLMModel.claudeHaiku45.id,
        )
        val history = listOf(
            LLMMessage(LLMMessage.Role.USER, "hi"),
            LLMMessage(
                role = LLMMessage.Role.ASSISTANT,
                content = "Answer",
                reasoningBlocks = listOf(thinking, redacted),
            ),
        )
        server.enqueue(jsonOk())
        provider().sendMessage(history, null, 1024)

        val content = assistantContent(JSONObject(server.takeRequest().body.readUtf8()))
        assertEquals("thinking", content.getJSONObject(0).getString("type"))
        assertEquals("plan\n<&>", content.getJSONObject(0).getString("thinking"))
        assertEquals("SIG-90+/=_-AB", content.getJSONObject(0).getString("signature"))
        assertEquals("redacted_thinking", content.getJSONObject(1).getString("type"))
        assertEquals("RD-+/==", content.getJSONObject(1).getString("data"))
        assertEquals("text", content.getJSONObject(2).getString("type"))
        assertEquals("Answer", content.getJSONObject(2).getString("text"))
    }

    @Test
    fun `unsigned block and legacy reasoning are not synthesized for official model`() = runBlocking {
        val history = listOf(
            LLMMessage(LLMMessage.Role.USER, "hi"),
            LLMMessage(
                role = LLMMessage.Role.ASSISTANT,
                content = "Answer",
                reasoningContent = "legacy reasoning",
                reasoningBlocks = listOf(
                    ReasoningBlock.Thinking(
                        text = "unsigned",
                        signature = null,
                        provider = ReasoningProviders.ANTHROPIC,
                        modelId = LLMModel.claudeHaiku45.id,
                    ),
                ),
            ),
        )
        server.enqueue(jsonOk())
        provider().sendMessage(history, null, 1024)

        val content = assistantContent(JSONObject(server.takeRequest().body.readUtf8()))
        for (i in 0 until content.length()) {
            assertFalse(
                "official model must not receive synthesized thinking",
                content.getJSONObject(i).getString("type") == "thinking",
            )
        }
        assertEquals("text", content.getJSONObject(0).getString("type"))
        assertEquals("Answer", content.getJSONObject(0).getString("text"))
    }

    @Test
    fun `contentParts legacy reasoning never gets a leading placeholder`() = runBlocking {
        val history = listOf(
            LLMMessage(LLMMessage.Role.USER, "hi"),
            LLMMessage(
                role = LLMMessage.Role.ASSISTANT,
                content = "Answer",
                contentParts = listOf(
                    AgentContentPart.Text("Answer"),
                    AgentContentPart.ToolUse("call_1", "read_file", JSONObject()),
                ),
                reasoningContent = "legacy reasoning",
            ),
            LLMMessage(LLMMessage.Role.USER, "next"),
        )
        server.enqueue(jsonOk())
        provider().sendMessage(history, null, 1024)

        val content = assistantContent(JSONObject(server.takeRequest().body.readUtf8()))
        assertEquals(2, content.length())
        assertEquals("text", content.getJSONObject(0).getString("type"))
        assertEquals("Answer", content.getJSONObject(0).getString("text"))
        assertEquals("tool_use", content.getJSONObject(1).getString("type"))
        assertEquals("call_1", content.getJSONObject(1).getString("id"))
        assertFalse(content.toString().contains("[Thinking removed]"))
    }

    @Test
    fun `contentParts foreign reasoning blocks never get a leading placeholder`() = runBlocking {
        val foreign = ReasoningBlock.Thinking(
            text = "foreign",
            signature = "SIG-FOREIGN",
            provider = ReasoningProviders.ANTHROPIC,
            modelId = "claude-sonnet-4-6",
        )
        val history = listOf(
            LLMMessage(LLMMessage.Role.USER, "hi"),
            LLMMessage(
                role = LLMMessage.Role.ASSISTANT,
                content = "",
                contentParts = listOf(
                    AgentContentPart.ToolUse("call_2", "write_file", JSONObject().put("path", "a")),
                ),
                reasoningBlocks = listOf(foreign),
            ),
            LLMMessage(LLMMessage.Role.USER, "next"),
        )
        server.enqueue(jsonOk())
        provider().sendMessage(history, null, 1024)

        val content = assistantContent(JSONObject(server.takeRequest().body.readUtf8()))
        assertEquals(1, content.length())
        assertEquals("tool_use", content.getJSONObject(0).getString("type"))
        assertEquals("call_2", content.getJSONObject(0).getString("id"))
        assertFalse(content.toString().contains("[Thinking removed]"))
        assertFalse(content.toString().contains("SIG-FOREIGN"))
    }

    @Test
    fun `cross-model blocks are stripped from outbound history`() = runBlocking {
        val foreign = ReasoningBlock.Thinking(
            text = "foreign",
            signature = "SIG-FOREIGN",
            provider = ReasoningProviders.ANTHROPIC,
            modelId = "claude-sonnet-4-6",
        )
        val history = listOf(
            LLMMessage(LLMMessage.Role.USER, "hi"),
            LLMMessage(
                role = LLMMessage.Role.ASSISTANT,
                content = "Answer",
                reasoningBlocks = listOf(foreign),
            ),
            LLMMessage(LLMMessage.Role.USER, "next"),
        )
        server.enqueue(jsonOk())
        provider().sendMessage(history, null, 1024)

        val content = assistantContent(JSONObject(server.takeRequest().body.readUtf8()))
        for (i in 0 until content.length()) {
            assertTrue(content.getJSONObject(i).getString("type") != "thinking")
        }
        assertTrue("visible text survives", content.toString().contains("Answer"))
    }

    @Test
    fun `400 signature error strips blocks and repairs once, marker persists`() = runBlocking {
        val provider = provider()
        val signed = ReasoningBlock.Thinking(
            text = "bad-plan",
            signature = "SIG-BAD",
            provider = ReasoningProviders.ANTHROPIC,
            modelId = LLMModel.claudeHaiku45.id,
        )
        val history = listOf(
            LLMMessage(LLMMessage.Role.USER, "hi"),
            LLMMessage(
                role = LLMMessage.Role.ASSISTANT,
                content = "Answer",
                reasoningBlocks = listOf(signed),
            ),
            LLMMessage(LLMMessage.Role.USER, "again"),
        )
        server.enqueue(
            MockResponse().setResponseCode(400).setBody(
                "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\"," +
                    "\"message\":\"messages.1.content.0.thinking.signature: Field required\"}}",
            ),
        )
        server.enqueue(jsonOk("repaired"))

        val response = provider.sendMessage(history, null, 1024)
        assertEquals("repaired", response.text)
        assertEquals(2, server.requestCount)

        val first = JSONObject(server.takeRequest().body.readUtf8())
        assertTrue(first.toString().contains("SIG-BAD"))
        val second = JSONObject(server.takeRequest().body.readUtf8())
        assertFalse("repair retry must not send rejected thinking", second.toString().contains("SIG-BAD"))
        assertFalse(second.toString().contains("\"type\":\"thinking\""))

        // The provider binding stays repaired on later turns without re-sending.
        server.enqueue(jsonOk("later"))
        val later = provider.sendMessage(history, null, 1024)
        assertEquals("later", later.text)
        val third = JSONObject(server.takeRequest().body.readUtf8())
        assertFalse(third.toString().contains("SIG-BAD"))
        assertFalse(third.toString().contains("\"type\":\"thinking\""))
    }

    @Test
    fun `streamMessage repairs signature 400 once`() = runBlocking {
        val provider = provider()
        val signed = ReasoningBlock.Thinking(
            text = "bad-plan",
            signature = "SIG-STREAM",
            provider = ReasoningProviders.ANTHROPIC,
            modelId = LLMModel.claudeHaiku45.id,
        )
        val history = listOf(
            LLMMessage(LLMMessage.Role.USER, "hi"),
            LLMMessage(
                role = LLMMessage.Role.ASSISTANT,
                content = "Answer",
                reasoningBlocks = listOf(signed),
            ),
            LLMMessage(LLMMessage.Role.USER, "again"),
        )
        server.enqueue(
            MockResponse().setResponseCode(400).setBody(
                "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\"," +
                    "\"message\":\"thinking block signature is invalid\"}}",
            ),
        )
        server.enqueue(
            sse(
                """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"streamed"}}""",
                """{"type":"content_block_stop","index":0}""",
                """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
            ),
        )

        val chunks = provider.streamMessage(history, null, 1024).toList()
        assertEquals("streamed", chunks.filterIsInstance<LLMStreamChunk.Text>().joinToString("") { it.text })
        assertEquals(2, server.requestCount)
        val first = JSONObject(server.takeRequest().body.readUtf8())
        assertTrue(first.toString().contains("SIG-STREAM"))
        val second = JSONObject(server.takeRequest().body.readUtf8())
        assertFalse(second.toString().contains("SIG-STREAM"))
    }
}
