package com.openminis.app.data.model

import com.openminis.app.data.FallbackDecision
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-28] Closed failure taxonomy and LLMError → FallbackDecision mapping. */
class LLMFailureCodeTest {

    @Test
    fun `closed codes have stable reasons and retry fallback flags`() {
        assertEquals("stream_idle_timeout", LLMFailureCode.STREAM_IDLE_TIMEOUT.reason)
        assertTrue(LLMFailureCode.STREAM_IDLE_TIMEOUT.retryable)
        assertFalse(LLMFailureCode.STREAM_IDLE_TIMEOUT.fallbackable)
        assertEquals("empty_response", LLMFailureCode.EMPTY_RESPONSE.reason)
        assertTrue(LLMFailureCode.EMPTY_RESPONSE.retryable)
        assertTrue(LLMFailureCode.EMPTY_RESPONSE.fallbackable)
        assertEquals("content_filter", LLMFailureCode.CONTENT_FILTER.reason)
        assertFalse(LLMFailureCode.CONTENT_FILTER.retryable)
        assertTrue(LLMFailureCode.CONTENT_FILTER.fallbackable)
        assertEquals("model_repetition_loop", LLMFailureCode.MODEL_REPETITION_LOOP.reason)
    }

    @Test
    fun `LLMError subclasses expose their closed code`() {
        assertEquals(LLMFailureCode.NETWORK, LLMError.failureCodeOf(IOException("x")))
        assertEquals(LLMFailureCode.RATE_LIMITED, LLMError.RateLimited(1_000L).code)
        assertEquals(LLMFailureCode.INVALID_API_KEY, LLMError.InvalidApiKey().code)
        assertEquals(LLMFailureCode.QUOTA_EXCEEDED, LLMError.QuotaExceeded("x").code)
        assertEquals(LLMFailureCode.DECODING_ERROR, LLMError.DecodingError(IOException("x")).code)
        assertEquals(LLMFailureCode.CANCELLED, LLMError.Cancelled().code)
        assertEquals(LLMFailureCode.UNKNOWN, LLMError.failureCodeOf(null))
        assertEquals(
            LLMFailureCode.EMPTY_RESPONSE,
            LLMError.TransientError("empty", LLMFailureCode.EMPTY_RESPONSE).code,
        )
        assertEquals(
            LLMFailureCode.CONTENT_FILTER,
            LLMError.ProviderError("blocked", LLMFailureCode.CONTENT_FILTER).code,
        )
    }

    @Test
    fun `FallbackDecision decides from LLMError codes`() {
        assertTrue(FallbackDecision.shouldFallback(LLMError.RateLimited()))
        assertTrue(FallbackDecision.shouldFallback(LLMError.InvalidApiKey()))
        assertTrue(FallbackDecision.shouldFallback(LLMError.QuotaExceeded("x")))
        assertTrue(
            FallbackDecision.shouldFallback(
                LLMError.ProviderError("blocked", LLMFailureCode.CONTENT_FILTER),
            ),
        )
        assertTrue(
            FallbackDecision.shouldFallback(
                LLMError.TransientError("empty", LLMFailureCode.EMPTY_RESPONSE),
            ),
        )
        assertFalse(FallbackDecision.shouldFallback(LLMError.TransientError("blip")))
        assertTrue(
            FallbackDecision.shouldFallback(
                LLMError.TransientError("blip"),
                transientRetriesExhausted = true,
            ),
        )
        assertTrue(
            FallbackDecision.shouldFallback(
                LLMError.NetworkError(IOException("x")),
                strategyIsAlways = true,
            ),
        )
    }
}
