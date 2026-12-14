package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [W2-39] The pre-retry hook: a connection-level transient failure must reach
 * the gateway before the loop retries, so the production adapter can evict the
 * dead pooled socket. The policy (StaleConnectionPolicy) had no caller before
 * this wiring — the eviction never ran.
 */
class RetryEvictionWiringTest {

    private class RecordingGateway(
        private val script: List<List<StreamEvent>>,
    ) : ModelGateway {
        override val modelId = "fake"
        private var index = 0
        val retryHooks = mutableListOf<String>()

        override fun onTransientRetry(errorMessage: String) {
            retryHooks += errorMessage
        }

        override fun stream(
            messages: List<EngineMessage>,
            tools: List<AgentToolDefinition>,
            maxTokens: Int,
        ): Flow<StreamEvent> = flow {
            val events = script[index]
            index++
            for (e in events) emit(e)
        }
    }

    private fun run(gateway: ModelGateway) = runBlocking {
        EngineAgentLoop(gateway, ToolRegistry())
            .runTurn(
                TurnInput(
                    sessionId = "s1",
                    userText = "",
                    history = listOf(EngineMessage(EngineRole.USER, text = "hi")),
                    mode = PermissionMode.AUTO,
                ),
            ).toList()
    }

    @Test
    fun `a stale-connection transient failure notifies the gateway before the retry`() {
        val message = "no response from server (30s) — check network/proxy"
        val gateway = RecordingGateway(
            listOf(
                listOf(StreamEvent.Failure(message, recoverable = true, transient = true)),
                listOf(StreamEvent.TextDelta("recovered"), StreamEvent.Done),
            ),
        )
        val events = run(gateway)
        assertEquals(listOf(message), gateway.retryHooks)
        // The retried round actually completed the turn.
        assertTrue(events.any { it is AgentEvent.TurnFinished })
    }

    @Test
    fun `a non-transient failure never reaches the hook`() {
        val gateway = RecordingGateway(
            listOf(listOf(StreamEvent.Failure("content filter", recoverable = true, transient = false))),
        )
        run(gateway)
        assertEquals(emptyList<String>(), gateway.retryHooks)
    }
}
