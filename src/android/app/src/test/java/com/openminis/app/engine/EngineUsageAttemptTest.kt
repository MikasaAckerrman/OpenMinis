package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMFailureCode
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMResponse
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.LLMUsage
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.data.model.UsageOutcome
import com.openminis.app.provider.LLMProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-22 / ZC-PP-013] Per-attempt usage facts from the engine loop: cache,
 * reasoning and full context survive, retry attempts append distinct facts,
 * and the gateway carries the normalized fields.
 */
class EngineUsageAttemptTest {

    private class ScriptedGateway(private val script: List<List<StreamEvent>>) : ModelGateway {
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
    fun `success attempt records merged usage metadata and raw flags`() = runBlocking {
        val gateway = ScriptedGateway(
            listOf(
                listOf(
                    StreamEvent.TextDelta("hi"),
                    StreamEvent.Usage(
                        120,
                        34,
                        cacheReadTokens = 40,
                        cacheWriteTokens = 5,
                        reasoningTokens = 7,
                        latestContextTokens = 200,
                    ),
                    StreamEvent.Done,
                ),
            ),
        )
        val attempts = mutableListOf<AttemptUsage>()
        val events = EngineAgentLoop(
            gateway,
            ToolRegistry(),
            options = EngineLoopOptions(clock = { 1_234L }, onAttemptUsage = { attempts += it }),
        ).runTurn(input()).toList()

        val attempt = attempts.single()
        assertEquals(UsageOutcome.SUCCESS, attempt.outcome)
        assertEquals(1, attempt.attempt)
        assertEquals(120, attempt.inputTokens)
        assertEquals(34, attempt.outputTokens)
        assertEquals(40, attempt.cacheReadTokens)
        assertEquals(5, attempt.cacheWriteTokens)
        assertEquals(7, attempt.reasoningTokens)
        assertEquals(200, attempt.latestContextTokens)
        assertEquals(1_234L, attempt.createdAt)
        assertTrue(
            attempt.rawFlags.containsAll(
                listOf("usage-reported", "cache-read", "cache-write", "reasoning"),
            ),
        )
        assertTrue((attempt.ttftMs ?: -1L) >= 0L)
        assertTrue((attempt.durationMs ?: -1L) >= 0L)

        val usage = events.filterIsInstance<AgentEvent.Usage>().single()
        assertEquals(120, usage.inputTokens)
        assertEquals(7, usage.reasoningTokens)
        assertEquals(200, usage.latestContextTokens)
    }

    @Test
    fun `retry appends a new attempt fact without overwriting the failed one`() = runTest {
        val failure = StreamEvent.Failure(
            "connection reset",
            recoverable = true,
            transient = true,
            code = LLMFailureCode.NETWORK,
        )
        val gateway = ScriptedGateway(
            listOf(
                listOf(failure),
                listOf(
                    StreamEvent.TextDelta("ok"),
                    StreamEvent.Usage(
                        50,
                        5,
                        cacheReadTokens = 10,
                        latestContextTokens = 60,
                    ),
                    StreamEvent.Done,
                ),
            ),
        )
        val attempts = mutableListOf<AttemptUsage>()
        val events = EngineAgentLoop(
            gateway,
            ToolRegistry(),
            options = EngineLoopOptions(
                retryJitterFraction = 0.0,
                clock = { 100L },
                onAttemptUsage = { attempts += it },
            ),
        ).runTurn(input()).toList()

        assertEquals(2, attempts.size)
        val first = attempts[0]
        assertEquals(UsageOutcome.RETRY, first.outcome)
        assertEquals(1, first.attempt)
        assertEquals("NETWORK", first.errorCode)
        assertEquals("network_error", first.retryReason)
        assertTrue(
            first.rawFlags.containsAll(listOf("usage-missing", "retry", "usage=failed")),
        )
        val second = attempts[1]
        assertEquals(UsageOutcome.SUCCESS, second.outcome)
        assertEquals(2, second.attempt)
        assertEquals(50, second.inputTokens)
        assertEquals(5, second.outputTokens)
        assertEquals(10, second.cacheReadTokens)
        assertEquals(60, second.latestContextTokens)
        assertTrue(second.rawFlags.contains("cache-read"))
        assertTrue(first.failedUsage)
        assertTrue(events.last() is AgentEvent.TurnFinished)
    }

    @Test
    fun `terminal failure emits an error attempt with its code`() = runTest {
        val failure = StreamEvent.Failure(
            "blocked",
            recoverable = true,
            transient = false,
            code = LLMFailureCode.CONTENT_FILTER,
        )
        val attempts = mutableListOf<AttemptUsage>()
        val events = EngineAgentLoop(
            ScriptedGateway(listOf(listOf(failure))),
            ToolRegistry(),
            options = EngineLoopOptions(clock = { 55L }, onAttemptUsage = { attempts += it }),
        ).runTurn(input()).toList()
        val attempt = attempts.single()
        assertEquals(UsageOutcome.ERROR, attempt.outcome)
        assertEquals(1, attempt.attempt)
        assertEquals("CONTENT_FILTER", attempt.errorCode)
        assertEquals("blocked", attempt.errorMessage)
        assertTrue(attempt.rawFlags.containsAll(listOf("error", "usage=failed")))
        val error = events.last() as AgentEvent.Error
        assertEquals(LLMFailureCode.CONTENT_FILTER, error.code)
    }

    @Test
    fun `gateway maps normalized cache reasoning and context fields`() = runTest {
        val gateway = ProviderModelGateway(
            FakeProvider(
                flowOf(
                    LLMStreamChunk.Usage(
                        LLMUsage(
                            inputTokens = 60,
                            outputTokens = 10,
                            cacheCreationInputTokens = 5,
                            cacheReadInputTokens = 40,
                            latestContextTokens = 105,
                            reasoningTokens = 7,
                        ),
                    ),
                ),
            ),
        )
        val usage = gateway.stream(emptyList(), emptyList(), 100)
            .toList()
            .filterIsInstance<StreamEvent.Usage>()
            .single()
        assertEquals(60, usage.inputTokens)
        assertEquals(10, usage.outputTokens)
        assertEquals(40, usage.cacheReadTokens)
        assertEquals(5, usage.cacheWriteTokens)
        assertEquals(7, usage.reasoningTokens)
        assertEquals(105, usage.latestContextTokens)
    }

    private class FakeProvider(private val chunks: Flow<LLMStreamChunk>) : LLMProvider {
        override val name = "fake"
        override var model = LLMModel(id = "fake-model", displayName = "Fake", provider = "fake")

        override fun streamMessageClamped(
            messages: List<LLMMessage>,
            systemPrompt: String?,
            maxTokens: Int,
            temperature: Double?,
            imageParts: List<LLMMessage.ImagePart>,
            tools: List<AgentToolDefinition>,
            thinkingLevel: ThinkingLevel,
        ): Flow<LLMStreamChunk> = chunks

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
}
