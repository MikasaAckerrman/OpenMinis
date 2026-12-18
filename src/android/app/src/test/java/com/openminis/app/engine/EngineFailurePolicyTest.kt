package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMFailureCode
import com.openminis.app.provider.EmptyStreamPolicy
import com.openminis.app.provider.RateLimitPolicy
import java.util.Random
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-28] Single retry/fallback policy: Retry-After, jitter, visible-output
 * boundary, FallbackDecision handover by closed code and the separate
 * empty-stream single retry with usage=failed.
 */
class EngineFailurePolicyTest {

    private class ScriptedGateway(
        private val script: List<List<StreamEvent>>,
    ) : ModelGateway {
        override val modelId = "fake"
        private var index = 0
        var requests = 0
            private set

        override fun stream(
            messages: List<EngineMessage>,
            tools: List<AgentToolDefinition>,
            maxTokens: Int,
        ) = flow {
            requests++
            script[index++].forEach { emit(it) }
        }
    }

    private fun input() = TurnInput(
        sessionId = "s1",
        userText = "hi",
        history = emptyList(),
        mode = PermissionMode.AUTO,
    )

    private suspend fun execute(
        script: List<List<StreamEvent>>,
        options: EngineLoopOptions = EngineLoopOptions(retryJitterFraction = 0.0),
    ): Pair<ScriptedGateway, List<AgentEvent>> {
        val gw = ScriptedGateway(script)
        val events = EngineAgentLoop(gw, ToolRegistry(), options = options)
            .runTurn(input()).toList()
        return gw to events
    }

    @Test
    fun `visible output blocks a retry`() = runTest {
        val (gw, events) = execute(
            listOf(
                listOf(
                    StreamEvent.TextDelta("partial answer"),
                    StreamEvent.Failure(
                        "connection closed",
                        recoverable = true,
                        transient = true,
                        code = LLMFailureCode.NETWORK,
                    ),
                ),
            ),
        )
        assertEquals(1, gw.requests)
        assertEquals(0, events.filterIsInstance<AgentEvent.RoundRetrying>().size)
        val error = events.last() as AgentEvent.Error
        assertEquals(LLMFailureCode.NETWORK, error.code)
        assertTrue(error.recoverable)
        assertFalse(error.fallbackSuggested)
    }

    @Test
    fun `retry after hint drives the wait and is clamped`() = runTest {
        val (_, events) = execute(
            listOf(
                listOf(
                    StreamEvent.Failure(
                        "rate limited",
                        recoverable = true,
                        transient = true,
                        code = LLMFailureCode.RATE_LIMITED,
                        retryAfterMs = 5_000L,
                    ),
                ),
                listOf(StreamEvent.TextDelta("ok"), StreamEvent.Done),
            ),
        )
        val retry = events.filterIsInstance<AgentEvent.RoundRetrying>().single()
        assertEquals(5_000L, retry.waitMs)
        assertEquals(LLMFailureCode.RATE_LIMITED, retry.code)
        assertTrue(events.last() is AgentEvent.TurnFinished)

        val clamped = TurnFailurePolicy.decide(
            failure = StreamEvent.Failure(
                "rate limited",
                recoverable = true,
                transient = true,
                code = LLMFailureCode.RATE_LIMITED,
                retryAfterMs = 3_600_000L,
            ),
            context = TurnFailureContext(jitterFraction = 0.0),
        )
        assertEquals(RateLimitPolicy.MAX_WAIT_MS, clamped.waitMs)
    }

    @Test
    fun `jitter stays inside the configured fraction`() {
        val random = Random(7)
        repeat(50) {
            val wait = NetworkRetryPolicy.waitMsForAttempt(
                attempt = 1,
                jitterFraction = 0.2,
                random = random,
            )
            assertTrue("wait=$wait", wait in 1_200L..1_800L)
        }
        assertEquals(1_500L, NetworkRetryPolicy.waitMsForAttempt(1))
    }

    @Test
    fun `rate limit hands over immediately when a fallback is available`() = runTest {
        val (gw, events) = execute(
            listOf(
                listOf(
                    StreamEvent.Failure(
                        "rate limited",
                        recoverable = true,
                        transient = true,
                        code = LLMFailureCode.RATE_LIMITED,
                        retryAfterMs = 1_000L,
                    ),
                ),
            ),
            options = EngineLoopOptions(
                retryJitterFraction = 0.0,
                fallbackAvailable = true,
            ),
        )
        assertEquals(1, gw.requests)
        assertEquals(0, events.filterIsInstance<AgentEvent.RoundRetrying>().size)
        val error = events.last() as AgentEvent.Error
        assertEquals(LLMFailureCode.RATE_LIMITED, error.code)
        assertTrue(error.fallbackSuggested)
    }

    @Test
    fun `content filter and auth failures suggest fallback without retry`() = runTest {
        for (code in listOf(LLMFailureCode.CONTENT_FILTER, LLMFailureCode.INVALID_API_KEY)) {
            val (gw, events) = execute(
                listOf(
                    listOf(
                        StreamEvent.Failure(
                            "permanent rejection",
                            recoverable = true,
                            transient = false,
                            code = code,
                        ),
                    ),
                ),
            )
            assertEquals(1, gw.requests)
            assertEquals(0, events.filterIsInstance<AgentEvent.RoundRetrying>().size)
            val error = events.last() as AgentEvent.Error
            assertEquals(code, error.code)
            assertTrue("$code", error.fallbackSuggested)
        }
    }

    @Test
    fun `exhausted transient retries suggest fallback`() = runTest {
        val failure = StreamEvent.Failure(
            "connection closed",
            recoverable = true,
            transient = true,
            code = LLMFailureCode.NETWORK,
        )
        val (_, events) = execute(
            listOf(listOf(failure), listOf(failure), listOf(failure), listOf(failure)),
        )
        val retries = events.filterIsInstance<AgentEvent.RoundRetrying>()
        assertEquals(listOf(1_500L, 3_000L, 6_000L), retries.map { it.waitMs })
        assertEquals(listOf(1, 2, 3), retries.map { it.attempt })
        val error = events.last() as AgentEvent.Error
        assertEquals(LLMFailureCode.NETWORK, error.code)
        assertTrue(error.fallbackSuggested)
    }

    @Test
    fun `empty stream retries once with usage failed then succeeds`() = runTest {
        val empty = StreamEvent.Failure(
            EmptyStreamPolicy.ERROR_DETAIL,
            recoverable = true,
            transient = true,
            code = LLMFailureCode.EMPTY_RESPONSE,
        )
        val (_, events) = execute(
            listOf(
                listOf(empty),
                listOf(StreamEvent.TextDelta("ok"), StreamEvent.Done),
            ),
        )
        val retry = events.filterIsInstance<AgentEvent.RoundRetrying>().single()
        assertEquals(1, retry.attempt)
        assertEquals(NetworkRetryPolicy.EMPTY_MAX_RETRIES, retry.maxRetries)
        assertEquals(NetworkRetryPolicy.EMPTY_RETRY_WAIT_MS, retry.waitMs)
        assertEquals(LLMFailureCode.EMPTY_RESPONSE, retry.code)
        val failedUsage = events.filterIsInstance<AgentEvent.Usage>().filter { it.failed }
        assertEquals(1, failedUsage.size)
        assertTrue(events.last() is AgentEvent.TurnFinished)
    }

    @Test
    fun `second empty stream fails with EMPTY_RESPONSE and fallback suggestion`() = runTest {
        val empty = StreamEvent.Failure(
            EmptyStreamPolicy.ERROR_DETAIL,
            recoverable = true,
            transient = true,
            code = LLMFailureCode.EMPTY_RESPONSE,
        )
        val (gw, events) = execute(listOf(listOf(empty), listOf(empty)))
        assertEquals(2, gw.requests)
        assertEquals(1, events.filterIsInstance<AgentEvent.RoundRetrying>().size)
        assertEquals(2, events.filterIsInstance<AgentEvent.Usage>().count { it.failed })
        val error = events.last() as AgentEvent.Error
        assertEquals(LLMFailureCode.EMPTY_RESPONSE, error.code)
        assertTrue(error.fallbackSuggested)
        assertTrue(error.recoverable)
    }
}
