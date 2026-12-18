package com.openminis.app.provider

import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.LLMFailureCode
import com.openminis.app.data.model.LLMStreamChunk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmptyStreamPolicyTest {

    @Test
    fun `clean empty completion is retried`() {
        assertTrue(
            EmptyStreamPolicy.shouldRetry(
                hasVisibleText = false,
                hasCompletedToolCall = false,
                hasMedia = false,
                finishReason = "stop",
            ),
        )
        assertTrue(
            EmptyStreamPolicy.shouldRetry(
                hasVisibleText = false,
                hasCompletedToolCall = false,
                hasMedia = false,
                finishReason = "end_turn",
            ),
        )
    }

    @Test
    fun `silent empty completion is retried`() {
        assertTrue(
            EmptyStreamPolicy.shouldRetry(
                hasVisibleText = false,
                hasCompletedToolCall = false,
                hasMedia = false,
                finishReason = null,
            ),
        )
    }

    @Test
    fun `empty response marker remains distinguishable after transient wrapping`() {
        assertTrue(
            EmptyStreamPolicy.isEmptyResponse(
                LLMError.TransientError(EmptyStreamPolicy.ERROR_DETAIL),
            ),
        )
        val coded = LLMError.TransientError(
            EmptyStreamPolicy.ERROR_DETAIL,
            LLMFailureCode.EMPTY_RESPONSE,
        )
        assertEquals(LLMFailureCode.EMPTY_RESPONSE, coded.code)
        assertTrue(EmptyStreamPolicy.isEmptyResponse(coded))
        assertTrue(
            !EmptyStreamPolicy.isEmptyResponse(
                LLMError.TransientError("unrelated transient failure"),
            ),
        )
    }

    @Test
    fun `silent empty completion flow throws coded EMPTY_RESPONSE`() = runTest {
        val thrown = try {
            flowOf(LLMStreamChunk.Finished("stop"))
                .failOnSilentEmptyCompletion("fake")
                .toList()
            null
        } catch (e: LLMError) {
            e
        }
        val error = thrown as? LLMError.TransientError
        assertEquals(LLMFailureCode.EMPTY_RESPONSE, error?.code)
        assertTrue(EmptyStreamPolicy.isEmptyResponse(requireNotNull(error)))
    }

    @Test
    fun `provider clean completion names are case normalized`() {
        assertTrue(EmptyStreamPolicy.shouldRetry(false, false, false, "STOP"))
        assertTrue(EmptyStreamPolicy.shouldRetry(false, false, false, "completed"))
        assertTrue(EmptyStreamPolicy.shouldRetry(false, false, false, "stop_sequence"))
    }

    @Test
    fun `usable assistant result is accepted`() {
        assertFalse(EmptyStreamPolicy.shouldRetry(true, false, false, "stop"))
        assertFalse(EmptyStreamPolicy.shouldRetry(false, true, false, "tool_calls"))
        assertFalse(EmptyStreamPolicy.shouldRetry(false, false, true, "stop"))
    }

    @Test
    fun `token limit completion is not retried as transient empty`() {
        assertFalse(
            EmptyStreamPolicy.shouldRetry(
                hasVisibleText = false,
                hasCompletedToolCall = false,
                hasMedia = false,
                finishReason = "length",
            ),
        )
        assertFalse(
            EmptyStreamPolicy.shouldRetry(
                hasVisibleText = false,
                hasCompletedToolCall = false,
                hasMedia = false,
                finishReason = "max_tokens",
            ),
        )
    }
}
