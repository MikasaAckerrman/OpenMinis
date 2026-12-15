package com.openminis.app.engine

import com.openminis.app.data.LiveDietMode
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMResponse
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.provider.LLMProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P1-context-live-diet] The gateway seam: off is byte-identical, shadow
 * logs but keeps the legacy wire, on sends the view. Same provider receives
 * the same ids in the same order in all three modes.
 */
class ContextLiveDietWiringTest {

    private class FakeProvider : LLMProvider {
        override val name = "fake"
        override var model = LLMModel(id = "fake-model", displayName = "Fake", provider = "fake")
        var seen: List<LLMMessage> = emptyList()
            private set

        override fun streamMessageClamped(
            messages: List<LLMMessage>,
            systemPrompt: String?,
            maxTokens: Int,
            temperature: Double?,
            imageParts: List<LLMMessage.ImagePart>,
            tools: List<AgentToolDefinition>,
            thinkingLevel: ThinkingLevel,
        ): Flow<LLMStreamChunk> {
            seen = messages
            return flowOf(LLMStreamChunk.Finished(null))
        }

        override suspend fun sendMessageClamped(
            messages: List<LLMMessage>,
            systemPrompt: String?,
            maxTokens: Int,
            temperature: Double?,
            imageParts: List<LLMMessage.ImagePart>,
            tools: List<AgentToolDefinition>,
            thinkingLevel: ThinkingLevel,
        ): LLMResponse = throw UnsupportedOperationException()
    }

    private fun history(groups: Int = 7): List<EngineMessage> = buildList {
        add(EngineMessage(EngineRole.USER, text = "go"))
        for (i in 1..groups) {
            add(
                EngineMessage(
                    role = EngineRole.ASSISTANT,
                    text = "round $i",
                    toolCalls = listOf(EngineToolCall("c$i", "file_read", """{"path":"/tmp/f$i.txt"}""")),
                ),
            )
            add(
                EngineMessage(
                    role = EngineRole.TOOL,
                    text = "x".repeat(8_000),
                    toolCallId = "c$i",
                    toolName = "file_read",
                ),
            )
        }
    }

    private fun result(seen: List<LLMMessage>, id: String): AgentContentPart.ToolResult =
        seen.flatMap { it.contentParts }.filterIsInstance<AgentContentPart.ToolResult>()
            .first { it.id == id }

    @After
    fun resetGate() {
        ContextLiveDiet.mode = LiveDietMode.OFF
        ContextLiveDiet.sink = null
    }

    @Test
    fun `off sends the full body and never logs`() = runTest {
        val lines = mutableListOf<String>()
        ContextLiveDiet.sink = { lines += it }
        val fake = FakeProvider()
        ProviderModelGateway(fake).stream(history(), emptyList(), 100).toList()

        assertEquals(8_000, result(fake.seen, "c1").content.length)
        assertTrue(lines.isEmpty())
    }

    @Test
    fun `shadow logs the saving and still sends the legacy body`() = runTest {
        val lines = mutableListOf<String>()
        ContextLiveDiet.sink = { lines += it }
        ContextLiveDiet.mode = LiveDietMode.SHADOW
        val fake = FakeProvider()
        ProviderModelGateway(fake).stream(history(), emptyList(), 100).toList()

        assertEquals(8_000, result(fake.seen, "c1").content.length)
        val line = lines.single()
        assertTrue(line, line.startsWith("[LiveDiet] mode=shadow wire=legacy"))
        assertTrue(line, line.contains("cleared=2"))
    }

    @Test
    fun `on sends the stubbed body with the same ids and order`() = runTest {
        val lines = mutableListOf<String>()
        ContextLiveDiet.sink = { lines += it }
        ContextLiveDiet.mode = LiveDietMode.ON
        val fake = FakeProvider()
        val input = history()
        ProviderModelGateway(fake).stream(input, emptyList(), 100).toList()

        assertTrue(result(fake.seen, "c1").content.startsWith(ContextLiveDiet.MARKER_PREFIX))
        assertEquals(8_000, result(fake.seen, "c7").content.length)
        assertEquals(
            input.filter { it.role == EngineRole.TOOL }.map { it.toolCallId },
            fake.seen.flatMap { it.contentParts }.filterIsInstance<AgentContentPart.ToolResult>()
                .map { it.id },
        )
        assertTrue(lines.single().startsWith("[LiveDiet] mode=on wire=dieted"))
    }
}
