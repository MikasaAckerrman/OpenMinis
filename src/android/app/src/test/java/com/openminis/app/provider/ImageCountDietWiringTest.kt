package com.openminis.app.provider

import com.openminis.app.data.ImageCountDiet
import com.openminis.app.data.LiveDietMode
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.provider.anthropic.AnthropicProvider
import com.openminis.app.provider.gemini.GeminiProvider
import com.openminis.app.provider.openai.OpenAIProvider
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64

/**
 * [P3-image-count-diet] Call-site wiring: each provider's body builder must
 * actually run the count view before RequestBudget/serialization. A pure
 * ImageCountDietTest alone would stay green if a provider dropped the gate.
 */
class ImageCountDietWiringTest {

    private lateinit var server: MockWebServer
    private var oldMode: LiveDietMode = LiveDietMode.OFF

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        oldMode = ImageCountDiet.mode
        ImageCountDiet.sink = {}
    }

    @After
    fun tearDown() {
        ImageCountDiet.mode = oldMode
        ImageCountDiet.sink = null
        server.shutdown()
    }

    private fun bytesFor(id: Int) = ByteArray(8) { ((id * 7 + it) and 0x7f).toByte() }

    private fun b64(id: Int) = Base64.getEncoder().encodeToString(bytesFor(id))

    private fun history(n: Int = 7): List<LLMMessage> = (1..n).map { id ->
        LLMMessage(
            role = LLMMessage.Role.USER,
            content = "shot $id",
            contentParts = listOf(
                AgentContentPart.Text("shot $id"),
                AgentContentPart.ImageData(
                    data = bytesFor(id),
                    mimeType = "image/jpeg",
                    linuxPath = "/var/minis/browser/shot_$id.jpg",
                ),
            ),
        )
    }

    private fun baseUrl() = server.url("/").toString().trimEnd('/')

    private fun openAiSse() = MockResponse()
        .setBody(
            "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n" +
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: [DONE]\n\n",
        )
        .setHeader("Content-Type", "text/event-stream")

    private fun anthropicSse() = MockResponse()
        .setBody(
            "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":5}}}\n\n" +
                "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n" +
                "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":1}}\n\n",
        )
        .setHeader("Content-Type", "text/event-stream")

    private fun geminiSse() = MockResponse()
        .setBody(
            "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}]}\n\n",
        )
        .setHeader("Content-Type", "text/event-stream")

    private fun markerCount(body: String) =
        body.split(ImageCountDiet.MARKER_PREFIX).size - 1

    @Test
    fun `OpenAI wire keeps five images and elides older ones with paths`() = runBlocking {
        val provider = OpenAIProvider(
            apiKey = "test-key",
            model = LLMModel(
                "gpt-4o", "GPT-4o", "OpenAI",
                inputModalities = listOf("text", "image"),
            ),
            basePath = baseUrl(),
        )
        server.enqueue(openAiSse())
        ImageCountDiet.mode = LiveDietMode.ON

        provider.streamMessage(history(), null, 1024).toList()
        val body = server.takeRequest().body.readUtf8()

        assertEquals(2, markerCount(body))
        assertTrue(body.contains("shot_1.jpg"))
        assertTrue(body.contains("shot_2.jpg"))
        assertTrue("newest image must stay inline", body.contains(b64(7)))
        assertFalse("old image bytes must not ride", body.contains(b64(1)))
        assertFalse("old image bytes must not ride", body.contains(b64(2)))
    }

    @Test
    fun `Anthropic wire keeps five images and elides older ones with paths`() = runBlocking {
        val provider = AnthropicProvider(
            apiKey = "test-key",
            model = LLMModel.claudeHaiku45,
            basePath = baseUrl(),
        )
        server.enqueue(anthropicSse())
        ImageCountDiet.mode = LiveDietMode.ON

        provider.streamMessage(history(), null, 1024).toList()
        val body = server.takeRequest().body.readUtf8()

        assertEquals(2, markerCount(body))
        assertTrue(body.contains("shot_1.jpg"))
        assertTrue(body.contains("shot_2.jpg"))
        assertTrue("newest image must stay inline", body.contains(b64(7)))
        assertFalse("old image bytes must not ride", body.contains(b64(1)))
        assertFalse("old image bytes must not ride", body.contains(b64(2)))
    }

    @Test
    fun `Gemini wire keeps five images and elides older ones with paths`() = runBlocking {
        val provider = GeminiProvider(
            apiKey = "test-key",
            model = LLMModel.gemini25Flash,
            basePath = baseUrl(),
        )
        server.enqueue(geminiSse())
        ImageCountDiet.mode = LiveDietMode.ON

        provider.streamMessage(history(), null, 1024).toList()
        val body = server.takeRequest().body.readUtf8()

        assertEquals(2, markerCount(body))
        assertTrue(body.contains("shot_1.jpg"))
        assertTrue(body.contains("shot_2.jpg"))
        // 7 history images − 2 elided = 5 inline image parts on the wire.
        assertEquals(5, body.split("\"inlineData\"").size - 1)
    }

    @Test
    fun `OpenAI off sends every image unchanged`() = runBlocking {
        val provider = OpenAIProvider(
            apiKey = "test-key",
            model = LLMModel(
                "gpt-4o", "GPT-4o", "OpenAI",
                inputModalities = listOf("text", "image"),
            ),
            basePath = baseUrl(),
        )
        server.enqueue(openAiSse())
        ImageCountDiet.mode = LiveDietMode.OFF

        provider.streamMessage(history(), null, 1024).toList()
        val body = server.takeRequest().body.readUtf8()

        assertEquals(0, markerCount(body))
        assertTrue("off must keep the oldest image", body.contains(b64(1)))
        assertTrue(body.contains(b64(7)))
    }
}
