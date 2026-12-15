package com.openminis.app.engine

import com.openminis.app.data.LiveDietMode
import com.openminis.app.data.model.AgentToolDefinition
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [F1-context-wire] The loop builds the diet view ONCE per round and every
 * measurement line describes the list that actually rides:
 *  - OFF/SHADOW send the legacy list; ON sends the view;
 *  - `[Context] est` is the OUTBOUND estimate (regression: it measured the
 *    raw working history and over-reported ON by >2x);
 *  - `[Wire] toolResult` is the outbound size, not the pre-diet one.
 *
 * A fake ModelGateway is enough — after the fix the view lives in the loop,
 * not in ProviderModelGateway.
 */
class ContextLiveDietSeamTest {

    private class RecordingGateway(
        override val contextWindowTokens: Int = 200_000,
    ) : ModelGateway {
        override val modelId = "fake"
        val requests = mutableListOf<List<EngineMessage>>()

        override fun stream(
            messages: List<EngineMessage>,
            tools: List<AgentToolDefinition>,
            maxTokens: Int,
        ): Flow<StreamEvent> = flow {
            requests += messages
            emit(StreamEvent.Done)
        }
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

    private fun toolMsg(messages: List<EngineMessage>, id: String): EngineMessage =
        messages.first { it.role == EngineRole.TOOL && it.toolCallId == id }

    private fun estOf(line: String): Int =
        Regex("est=(\\d+)").find(line)!!.groupValues[1].toInt()

    private fun wireToolResult(line: String): Int =
        Regex("toolResult=(\\d+)").find(line)!!.groupValues[1].toInt()

    private class Result(
        val gateway: RecordingGateway,
        val engineLines: List<String>,
        val dietLines: List<String>,
    )

    private suspend fun run(mode: LiveDietMode, input: List<EngineMessage>): Result {
        ContextLiveDiet.mode = mode
        val dietLines = mutableListOf<String>()
        // The diet logger is a separate channel from onEngineEvent.
        ContextLiveDiet.sink = { dietLines += it }
        val gateway = RecordingGateway()
        val lines = mutableListOf<String>()
        EngineAgentLoop(gateway, ToolRegistry(), onEngineEvent = { lines += it }) { _, _ ->
            EngineAgentLoop.ToolOutcome("unused", true)
        }.runTurn(
            TurnInput(
                sessionId = "s1",
                userText = "",
                history = input,
                mode = PermissionMode.AUTO,
            ),
        ).toList()
        return Result(gateway, lines, dietLines)
    }

    @After
    fun resetGate() {
        ContextLiveDiet.mode = LiveDietMode.OFF
        ContextLiveDiet.sink = null
    }

    @Test
    fun `off sends and measures the full history, no diet log`() = runTest {
        val input = history()
        val result = run(LiveDietMode.OFF, input)

        assertEquals(8_000, toolMsg(result.gateway.requests.single(), "c1").text.length)
        assertTrue(result.dietLines.isEmpty())
        assertEquals(
            TurnPressure.estimateTokens(input),
            estOf(result.engineLines.first { it.startsWith("[Context]") }),
        )
    }

    @Test
    fun `shadow logs the saving and still sends and measures the legacy list`() = runTest {
        val input = history()
        val result = run(LiveDietMode.SHADOW, input)

        assertEquals(8_000, toolMsg(result.gateway.requests.single(), "c1").text.length)
        val diet = result.dietLines.single()
        assertTrue(diet, diet.contains("mode=shadow wire=legacy"))
        assertTrue(diet, diet.contains("cleared=2"))
        assertEquals(
            TurnPressure.estimateTokens(input),
            estOf(result.engineLines.first { it.startsWith("[Context]") }),
        )
    }

    @Test
    fun `on sends the view and every line measures the outbound list`() = runTest {
        val input = history()
        val view = ContextLiveDiet.view(input)
        val result = run(LiveDietMode.ON, input)

        val sent = result.gateway.requests.single()
        assertTrue(toolMsg(sent, "c1").text.startsWith(ContextLiveDiet.MARKER_PREFIX))
        assertEquals(8_000, toolMsg(sent, "c7").text.length)
        assertEquals(input.size, sent.size)

        // [F1] est == the view's estimate, not the raw history's.
        val expected = TurnPressure.estimateTokens(view.messages)
        assertEquals(expected, estOf(result.engineLines.first { it.startsWith("[Context]") }))
        assertTrue(expected < TurnPressure.estimateTokens(input))

        // [Wire] toolResult is the outbound size too.
        val outboundToolChars = view.messages
            .filter { it.role == EngineRole.TOOL }
            .sumOf { it.text.length }
        assertEquals(
            outboundToolChars,
            wireToolResult(result.engineLines.first { it.startsWith("[Wire] round=1") }),
        )
        assertTrue(result.dietLines.single().contains("wire=dieted"))
    }
}
