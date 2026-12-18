package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-25] The engine path normalizes the call before checks and executor. */
class EngineToolCallNormalizationTest {

    private class ScriptedGateway(private val script: List<List<StreamEvent>>) : ModelGateway {
        override val modelId = "fake"
        private var index = 0

        override fun stream(
            messages: List<EngineMessage>,
            tools: List<AgentToolDefinition>,
            maxTokens: Int,
        ): Flow<StreamEvent> = flow {
            val events = script[index++]
            for (event in events) emit(event)
        }
    }

    private fun registry(): ToolRegistry = ToolRegistry().apply {
        register(object : EngineTool {
            override val name = "file_read"
            override val mutation = MutationKind.READ
            override fun definition() = AgentToolDefinition(
                name = "file_read",
                description = "Read",
                parameters = mapOf("path" to AgentToolParam("string", "p")),
                required = listOf("path"),
            )
            override suspend fun execute(
                argsJson: String,
                ctx: ToolContext,
            ) = com.openminis.app.tools.ToolExecutionResult("unused", true)
        })
    }

    private fun input() = TurnInput(
        sessionId = "s1",
        userText = "hi",
        history = emptyList(),
        mode = PermissionMode.AUTO,
    )

    @Test
    fun `engine loop dispatches canonical tool name and canonical args`() = runTest {
        val gw = ScriptedGateway(
            listOf(
                listOf(
                    StreamEvent.ToolCall(
                        EngineToolCall("c1", "read", """{"file_path": "/a.kt"}"""),
                    ),
                    StreamEvent.Done,
                ),
                listOf(StreamEvent.Done),
            ),
        )
        val seen = mutableListOf<Pair<String, String>>()
        val events = EngineAgentLoop(gw, registry()) { name, argsJson ->
            seen += name to argsJson
            EngineAgentLoop.ToolOutcome("body", true)
        }.runTurn(input()).toList()
        assertEquals(listOf("file_read" to """{"path":"/a.kt"}"""), seen)
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertTrue(finished.success)
    }

    @Test
    fun `malformed args are blocked before the executor`() = runTest {
        val gw = ScriptedGateway(
            listOf(
                listOf(
                    StreamEvent.ToolCall(EngineToolCall("c1", "file_read", "{bad json")),
                    StreamEvent.Done,
                ),
                listOf(StreamEvent.Done),
            ),
        )
        var executed = 0
        val events = EngineAgentLoop(gw, registry()) { _, _ ->
            executed++
            EngineAgentLoop.ToolOutcome("never", true)
        }.runTurn(input()).toList()
        assertEquals(0, executed)
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertFalse(finished.success)
        assertTrue(finished.summary.contains("invalid"))
    }
}
