package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-32 / ZC-RT-029] Engine loop stop-hook continuation capped at 3. */
class EngineStopHookTest {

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

    private fun stopRound(text: String) = listOf(
        StreamEvent.TextDelta(text),
        StreamEvent.FinishReason("stop"),
        StreamEvent.Done,
    )

    private fun input() = TurnInput(
        sessionId = "s1",
        userText = "hi",
        history = emptyList(),
        mode = PermissionMode.AUTO,
    )

    @Test
    fun `blocking stop hook continues three times then stops`() = runTest {
        val gw = ScriptedGateway((1..4).map { stopRound("part$it") })
        var calls = 0
        val loop = EngineAgentLoop(
            gw,
            ToolRegistry(),
            options = EngineLoopOptions(
                stopHook = StopHookEvaluator {
                    calls++
                    HookEngine.Verdict(HookEngine.Action.BLOCK, "keep going")
                },
            ),
        )
        val events = loop.runTurn(input()).toList()
        assertEquals(4, gw.requests.size)
        assertEquals(4, calls)
        for (i in 1..3) {
            val prompt = gw.requests[i].last()
            assertEquals(EngineRole.USER, prompt.role)
            assertTrue(prompt.text.contains("STOP HOOK ($i/3)"))
            assertTrue(prompt.text.contains("keep going"))
        }
        assertEquals(
            listOf("part1", "part2", "part3", "part4"),
            events.filterIsInstance<AgentEvent.TextDelta>().map { it.text },
        )
        assertEquals("stop", (events.last() as AgentEvent.TurnFinished).reason)
    }

    @Test
    fun `block once then clear continues exactly once`() = runTest {
        val gw = ScriptedGateway(listOf(stopRound("first"), stopRound("second")))
        var calls = 0
        val loop = EngineAgentLoop(
            gw,
            ToolRegistry(),
            options = EngineLoopOptions(
                stopHook = StopHookEvaluator {
                    calls++
                    if (calls == 1) HookEngine.Verdict(HookEngine.Action.BLOCK, "finish") else null
                },
            ),
        )
        val events = loop.runTurn(input()).toList()
        assertEquals(2, gw.requests.size)
        assertTrue(gw.requests[1].last().text.contains("STOP HOOK (1/3)"))
        assertEquals("stop", (events.last() as AgentEvent.TurnFinished).reason)
    }

    @Test
    fun `warn verdict does not continue`() = runTest {
        val gw = ScriptedGateway(listOf(stopRound("done")))
        val loop = EngineAgentLoop(
            gw,
            ToolRegistry(),
            options = EngineLoopOptions(
                stopHook = StopHookEvaluator {
                    HookEngine.Verdict(HookEngine.Action.WARN, "just a note")
                },
            ),
        )
        val events = loop.runTurn(input()).toList()
        assertEquals(1, gw.requests.size)
        assertEquals("stop", (events.last() as AgentEvent.TurnFinished).reason)
    }

    @Test
    fun `throwing evaluator never breaks the turn`() = runTest {
        val gw = ScriptedGateway(listOf(stopRound("done")))
        val loop = EngineAgentLoop(
            gw,
            ToolRegistry(),
            options = EngineLoopOptions(
                stopHook = StopHookEvaluator { error("boom") },
            ),
        )
        val events = loop.runTurn(input()).toList()
        assertEquals(1, gw.requests.size)
        assertEquals("stop", (events.last() as AgentEvent.TurnFinished).reason)
    }
}
