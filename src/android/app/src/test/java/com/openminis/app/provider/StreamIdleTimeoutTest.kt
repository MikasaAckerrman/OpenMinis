package com.openminis.app.provider

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.LLMFailureCode
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMResponse
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.engine.NetworkRetryPolicy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** [P-28] Per-chunk idle timeout and prompt upstream cancellation. */
@OptIn(ExperimentalCoroutinesApi::class)
class StreamIdleTimeoutTest {

    private suspend fun failureOf(flow: Flow<*>): Throwable {
        try {
            flow.collect {}
        } catch (t: Throwable) {
            return t
        }
        fail("expected a failure")
        error("unreachable")
    }

    @Test
    fun `chunks within the idle window pass through unchanged`() = runTest {
        val source = flow {
            emit(1)
            delay(50)
            emit(2)
        }
        assertEquals(listOf(1, 2), source.withChunkIdleTimeout(100).toList())
    }

    @Test
    fun `silence past the idle window fails STREAM_IDLE_TIMEOUT and cancels upstream`() = runTest {
        var cleanedUp = false
        val source = flow {
            emit("a")
            try {
                delay(10_000)
                emit("b")
            } finally {
                cleanedUp = true
            }
        }
        val start = testScheduler.currentTime
        val thrown = failureOf(source.withChunkIdleTimeout(100))
        val elapsed = testScheduler.currentTime - start
        assertTrue("upstream must be cancelled", cleanedUp)
        val error = thrown as LLMError.TransientError
        assertEquals(LLMFailureCode.STREAM_IDLE_TIMEOUT, error.code)
        assertTrue(error.message.orEmpty().contains(StreamIdleTimeout.ERROR_PREFIX))
        assertTrue(NetworkRetryPolicy.isTransientCause(error))
        assertTrue("virtual elapsed=$elapsed", elapsed <= 1_000L)
    }

    @Test
    fun `streamMessage applies the idle timeout wrapper`() = runTest {
        val provider = object : LLMProvider {
            override val name = "fake-idle"
            override var model = LLMModel(id = "fake-idle", displayName = "Idle", provider = "fake")
            override fun streamMessageClamped(
                messages: List<LLMMessage>,
                systemPrompt: String?,
                maxTokens: Int,
                temperature: Double?,
                imageParts: List<LLMMessage.ImagePart>,
                tools: List<AgentToolDefinition>,
                thinkingLevel: ThinkingLevel,
            ): Flow<LLMStreamChunk> = flow {
                emit(LLMStreamChunk.Text("start"))
                delay(StreamIdleTimeout.DEFAULT_IDLE_MS * 2)
                emit(LLMStreamChunk.Finished("stop"))
            }

            override suspend fun sendMessageClamped(
                messages: List<LLMMessage>,
                systemPrompt: String?,
                maxTokens: Int,
                temperature: Double?,
                imageParts: List<LLMMessage.ImagePart>,
                tools: List<AgentToolDefinition>,
                thinkingLevel: ThinkingLevel,
            ): LLMResponse = error("unused")
        }
        val thrown = failureOf(provider.streamMessage(emptyList(), null, 16))
        assertEquals(LLMFailureCode.STREAM_IDLE_TIMEOUT, (thrown as LLMError).code)
        assertTrue(testScheduler.currentTime >= StreamIdleTimeout.DEFAULT_IDLE_MS)
        assertTrue(testScheduler.currentTime < StreamIdleTimeout.DEFAULT_IDLE_MS * 2)
    }
}
