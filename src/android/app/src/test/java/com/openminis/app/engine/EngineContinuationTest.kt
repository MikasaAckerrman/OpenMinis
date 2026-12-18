package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.provider.OutputLimitPolicy
import com.openminis.app.tools.ToolExecutionResult
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-28] OutputLimitPolicy continuation for finish_reason=length. */
class EngineContinuationTest {

    private class ScriptedGateway(
        private val script: List<List<StreamEvent>>,
    ) : ModelGateway {
        override val modelId = "fake"
        private var index = 0
        val requests = mutableListOf<List<EngineMessage>>()

        override fun stream(
            messages: List<EngineMessage>,
            tools: List<AgentToolDefinition>,
            maxTokens: Int,
        ) = flow {
            requests.add(messages.toList())
            script[index++].forEach { emit(it) }
        }
    }

    private fun registry(): ToolRegistry = ToolRegistry().apply {
        register(object : EngineTool {
            override val name = "file_read"
            override val mutation = MutationKind.READ
            override fun definition() = AgentToolDefinition(
                name = "file_read",
                description = "Read",
                parameters = mapOf("path" to AgentToolParam(type = "string", description = "p")),
                required = listOf("path"),
            )
            override suspend fun execute(argsJson: String, ctx: ToolContext) =
                ToolExecutionResult("read", true)
        })
    }

    private fun input() = TurnInput(
        sessionId = "s1",
        userText = "hi",
        history = emptyList(),
        mode = PermissionMode.AUTO,
    )

    private fun lengthRound(text: String) = listOf(
        StreamEvent.TextDelta(text),
        StreamEvent.FinishReason("length"),
        StreamEvent.Done,
    )

    @Test
    fun `length finish continues three times with explicit prompt then stops length`() = runTest {
        val gw = ScriptedGateway(
            listOf(lengthRound("part1"), lengthRound("part2"), lengthRound("part3"), lengthRound("part4")),
        )
        val events = EngineAgentLoop(gw, registry()).runTurn(input()).toList()
        assertEquals(4, gw.requests.size)
        assertEquals(
            listOf("part1", "part2", "part3", "part4"),
            events.filterIsInstance<AgentEvent.TextDelta>().map { it.text },
        )
        for (extension in 1..3) {
            val request = gw.requests[extension]
            val prompt = request.last()
            assertEquals(EngineRole.USER, prompt.role)
            assertEquals(OutputLimitPolicy.continuationPrompt(extension), prompt.text)
        }
        assertTrue(gw.requests[1].any { it.role == EngineRole.ASSISTANT && it.text == "part1" })
        val prompt4 = OutputLimitPolicy.continuationPrompt(4)
        assertTrue(gw.requests.none { request -> request.any { it.text == prompt4 } })
        val finished = events.last() as AgentEvent.TurnFinished
        assertEquals("length", finished.reason)
    }

    @Test
    fun `length continuation ends normally when the next round stops`() = runTest {
        val gw = ScriptedGateway(
            listOf(
                lengthRound("a"),
                listOf(StreamEvent.TextDelta("b"), StreamEvent.FinishReason("stop"), StreamEvent.Done),
            ),
        )
        val events = EngineAgentLoop(gw, registry()).runTurn(input()).toList()
        assertEquals(2, gw.requests.size)
        assertEquals(OutputLimitPolicy.continuationPrompt(1), gw.requests[1].last().text)
        assertEquals(listOf("a", "b"), events.filterIsInstance<AgentEvent.TextDelta>().map { it.text })
        assertEquals("stop", (events.last() as AgentEvent.TurnFinished).reason)
    }

    @Test
    fun `length with a tool call does not continue or redispatch the tool`() = runTest {
        val gw = ScriptedGateway(
            listOf(
                listOf(
                    StreamEvent.ToolCall(EngineToolCall("c1", "file_read", """{"path":"/a"}""")),
                    StreamEvent.FinishReason("length"),
                    StreamEvent.Done,
                ),
                listOf(StreamEvent.TextDelta("done"), StreamEvent.FinishReason("stop"), StreamEvent.Done),
            ),
        )
        var executed = 0
        val loop = EngineAgentLoop(gw, registry()) { _, _ ->
            executed++
            EngineAgentLoop.ToolOutcome("body", true)
        }
        val events = loop.runTurn(input()).toList()
        assertEquals(1, executed)
        assertEquals(2, gw.requests.size)
        val second = gw.requests[1]
        assertTrue(second.any { it.role == EngineRole.ASSISTANT && it.toolCalls.any { call -> call.id == "c1" } })
        assertTrue(second.any { it.role == EngineRole.TOOL && it.toolCallId == "c1" })
        assertFalse(second.any { it.text == OutputLimitPolicy.continuationPrompt(1) })
        assertEquals(listOf("done"), events.filterIsInstance<AgentEvent.TextDelta>().map { it.text })
        assertEquals("stop", (events.last() as AgentEvent.TurnFinished).reason)
    }
}
