package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMFailureCode
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-28] Text repetition guard: pure detector + engine retry/discard. */
class EngineRepetitionGuardTest {

    private val degenerateText = "the model keeps repeating this exact line forever\n".repeat(300)

    private class ScriptedGateway(
        private val script: List<List<StreamEvent>>,
    ) : ModelGateway {
        override val modelId = "fake"
        private var index = 0

        override fun stream(
            messages: List<EngineMessage>,
            tools: List<AgentToolDefinition>,
            maxTokens: Int,
        ) = flow {
            script[index++].forEach { emit(it) }
        }
    }

    private fun input() = TurnInput(
        sessionId = "s1",
        userText = "hi",
        history = emptyList(),
        mode = PermissionMode.AUTO,
    )

    @Test
    fun `detector flags a degenerate repeated tail`() {
        val finding = TextRepetitionGuard().accept(degenerateText)
        assertNotNull(finding)
        val detected = requireNotNull(finding)
        assertTrue(detected.compressionRatio < TextRepetitionGuard.COMPRESSION_RATIO)
        assertTrue(detected.preview.isNotBlank())
    }

    @Test
    fun `detector ignores varied prose and code`() {
        val text = buildString {
            var i = 0
            while (length < 10_000) {
                append("val value$i = compute(${i * 7}, \"item-${i * 13}\")\n")
                i++
            }
        }
        assertNull(TextRepetitionGuard().accept(text))
    }

    @Test
    fun `engine discards the degenerate text and retries`() = runTest {
        val gw = ScriptedGateway(
            listOf(
                listOf(StreamEvent.TextDelta(degenerateText), StreamEvent.Done),
                listOf(StreamEvent.TextDelta("clean answer"), StreamEvent.Done),
            ),
        )
        val events = EngineAgentLoop(
            gw,
            ToolRegistry(),
            options = EngineLoopOptions(retryJitterFraction = 0.0),
        ).runTurn(input()).toList()
        val retry = events.filterIsInstance<AgentEvent.RoundRetrying>().single()
        assertEquals(1, retry.attempt)
        assertEquals(LLMFailureCode.MODEL_REPETITION_LOOP, retry.code)
        assertEquals(listOf("clean answer"), events.filterIsInstance<AgentEvent.TextDelta>().map { it.text })
        assertTrue(events.last() is AgentEvent.TurnFinished)
    }

    @Test
    fun `exhausted repetition loops fail non-recoverable without fallback`() = runTest {
        val round = listOf(StreamEvent.TextDelta(degenerateText), StreamEvent.Done)
        val gw = ScriptedGateway(listOf(round, round, round, round))
        val events = EngineAgentLoop(
            gw,
            ToolRegistry(),
            options = EngineLoopOptions(retryJitterFraction = 0.0),
        ).runTurn(input()).toList()
        assertEquals(3, events.filterIsInstance<AgentEvent.RoundRetrying>().size)
        val error = events.last() as AgentEvent.Error
        assertEquals(LLMFailureCode.MODEL_REPETITION_LOOP, error.code)
        assertFalse(error.recoverable)
        assertFalse(error.fallbackSuggested)
        assertTrue(events.filterIsInstance<AgentEvent.TextDelta>().isEmpty())
    }
}
