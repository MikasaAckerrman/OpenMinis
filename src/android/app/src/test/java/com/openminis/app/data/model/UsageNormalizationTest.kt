package com.openminis.app.data.model

import com.openminis.app.data.UsageAggregation
import com.openminis.app.data.summarizeAttempts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-22 / ZC-PP-012] Golden usage fixtures for OpenAI, Anthropic and Gemini:
 * fresh input excludes cache, cache fields are preserved, latestContextTokens
 * is the full context, and persisted JSON round-trips canonical + legacy keys.
 */
class UsageNormalizationTest {

    @Test
    fun `openai keeps fresh input cache read reasoning and full context`() {
        val usage = UsageNormalization.openAi(
            promptTokens = 100,
            completionTokens = 20,
            cachedTokens = 50,
            reasoningTokens = 7,
        )
        assertEquals(50, usage.inputTokens)
        assertEquals(20, usage.outputTokens)
        assertEquals(50, usage.cacheRead)
        assertEquals(50, usage.cacheReadInputTokens)
        assertNull(usage.cacheCreationInputTokens)
        assertEquals(100, usage.latestContextTokens)
        assertEquals(100, usage.contextTokens)
        assertEquals(7, usage.reasoningTokens)
        assertEquals(120, usage.totalTokens)
        assertEquals(UsageSource.PROVIDER, usage.source)
    }

    @Test
    fun `openai drops zero cache and clamps an oversized cached count`() {
        val zero = UsageNormalization.openAi(10, 5, cachedTokens = 0)
        assertNull(zero.cacheReadInputTokens)
        assertEquals(10, zero.inputTokens)
        assertEquals(10, zero.contextTokens)
        val clamped = UsageNormalization.openAi(10, 5, cachedTokens = 99)
        assertEquals(0, clamped.inputTokens)
        assertEquals(10, clamped.cacheRead)
        assertEquals(10, clamped.latestContextTokens)
        assertNull(UsageNormalization.openAi(10, 5).reasoningTokens)
    }

    @Test
    fun `anthropic latest context counts cache read and write`() {
        val usage = UsageNormalization.anthropic(
            inputTokens = 100,
            outputTokens = 20,
            cacheCreationTokens = 50,
            cacheReadTokens = 30,
        )
        assertEquals(100, usage.inputTokens)
        assertEquals(20, usage.outputTokens)
        assertEquals(50, usage.cacheWrite)
        assertEquals(30, usage.cacheRead)
        assertEquals(180, usage.latestContextTokens)
        assertEquals(180, usage.contextTokens)
        assertEquals(200, usage.totalTokens)
        assertEquals(50, usage.cacheCreationInputTokens)
        assertEquals(30, usage.cacheReadInputTokens)
    }

    @Test
    fun `anthropic zero cache stays null and context is input only`() {
        val usage = UsageNormalization.anthropic(10, 5)
        assertNull(usage.cacheCreationInputTokens)
        assertNull(usage.cacheReadInputTokens)
        assertEquals(10, usage.latestContextTokens)
        assertEquals(10, usage.contextTokens)
        assertEquals(15, usage.totalTokens)
    }

    @Test
    fun `gemini reads cached content and thoughts tokens`() {
        val usage = UsageNormalization.gemini(
            promptTokens = 100,
            candidatesTokens = 20,
            cachedContentTokens = 40,
            thoughtsTokens = 7,
        )
        assertEquals(60, usage.inputTokens)
        assertEquals(20, usage.outputTokens)
        assertEquals(40, usage.cacheRead)
        assertEquals(100, usage.latestContextTokens)
        assertEquals(100, usage.contextTokens)
        assertEquals(7, usage.reasoningTokens)
        assertEquals(120, usage.totalTokens)
        assertNull(usage.cacheCreationInputTokens)
    }

    @Test
    fun `gemini clamps cached content to prompt and drops zero thoughts`() {
        val clamped = UsageNormalization.gemini(10, 3, cachedContentTokens = 50)
        assertEquals(0, clamped.inputTokens)
        assertEquals(10, clamped.cacheRead)
        assertEquals(10, clamped.latestContextTokens)
        assertNull(clamped.reasoningTokens)
        assertNull(UsageNormalization.gemini(10, 3, cachedContentTokens = 0).cacheReadInputTokens)
    }

    @Test
    fun `json codec round-trips canonical fields and kind`() {
        val usage = LLMUsage(
            inputTokens = 60,
            outputTokens = 20,
            cacheCreationInputTokens = 5,
            cacheReadInputTokens = 40,
            latestContextTokens = 105,
            reasoningTokens = 7,
            source = UsageSource.PROVIDER,
        )
        val raw = UsageJsonCodec.encode(usage, UsageKind.SIDECAR)
        val decoded = UsageJsonCodec.decode(raw)
        assertNotNull(decoded)
        val row = decoded ?: error("decode returned null")
        assertEquals(usage.inputTokens, row.usage.inputTokens)
        assertEquals(usage.outputTokens, row.usage.outputTokens)
        assertEquals(5, row.usage.cacheWrite)
        assertEquals(40, row.usage.cacheRead)
        assertEquals(105, row.usage.latestContextTokens)
        assertEquals(7, row.usage.reasoningTokens)
        assertEquals(UsageSource.PROVIDER, row.usage.source)
        assertEquals(UsageKind.SIDECAR, row.kind)
        assertEquals(125, row.totalTokens)
    }

    @Test
    fun `json codec reads legacy snake case and deepseek cache hit keys`() {
        val legacy = """{"input_tokens":100,"output_tokens":20,""" +
            """"cache_creation_input_tokens":50,"cache_read_input_tokens":30,""" +
            """"latestContextTokens":100}"""
        val row = UsageJsonCodec.decode(legacy) ?: error("legacy decode returned null")
        assertEquals(100, row.usage.inputTokens)
        assertEquals(50, row.usage.cacheWrite)
        assertEquals(30, row.usage.cacheRead)
        assertEquals(180, row.usage.contextTokens)
        assertEquals(UsageKind.MAIN, row.kind)
        assertEquals(UsageSource.PERSISTED, row.usage.source)

        val deepseek = """{"inputTokens":20,"outputTokens":5,"prompt_cache_hit_tokens":80}"""
        val ds = UsageJsonCodec.decode(deepseek) ?: error("deepseek decode returned null")
        assertEquals(80, ds.usage.cacheRead)
        assertEquals(UsageKind.MAIN, ds.kind)
        assertNull(UsageJsonCodec.decode("not json"))
        assertNull(UsageJsonCodec.decode(""))
    }

    @Test
    fun `session aggregation keeps main separate from sidecar and compact`() {
        val main1 = UsageJsonCodec.encode(
            LLMUsage(100, 10, cacheReadInputTokens = 50, latestContextTokens = 150),
        )
        val main2 = UsageJsonCodec.encode(
            LLMUsage(200, 20, latestContextTokens = 200),
        )
        val sidecar = UsageJsonCodec.encode(
            LLMUsage(1_000, 100, cacheReadInputTokens = 500, latestContextTokens = 1_500),
            UsageKind.SIDECAR,
        )
        val compact = UsageJsonCodec.encode(
            LLMUsage(800, 80, latestContextTokens = 900),
            UsageKind.COMPACT,
        )
        val summary = UsageAggregation.summarize(listOf(main1, main2, sidecar, compact))
        assertEquals(2, summary.main.requestCount)
        assertEquals(300L, summary.main.inputTokens)
        assertEquals(50L, summary.main.cacheReadTokens)
        assertEquals(30L, summary.main.outputTokens)
        assertEquals(380L, summary.main.totalTokens)
        assertEquals(1_600L, summary.sidecar.totalTokens)
        assertEquals(1, summary.sidecar.requestCount)
        assertEquals(880L, summary.compact.totalTokens)
        assertEquals(200, summary.latestMainContextTokens)
        assertEquals(0, summary.latestMainCacheReadTokens)
        assertTrue(summary.all.requestCount == 4)
    }

    @Test
    fun `attempt factory derives success flags and metadata`() {
        val ctx = UsageAttemptContext(
            sessionId = "s1",
            modelId = "model-a",
            turnId = "t1",
            messageId = "m1",
        )
        val success = UsageAttemptFactory.create(
            UsageAttemptSpec(
                context = ctx,
                attempt = 1,
                usage = LLMUsage(
                    inputTokens = 60,
                    outputTokens = 10,
                    cacheCreationInputTokens = 5,
                    cacheReadInputTokens = 40,
                    latestContextTokens = 105,
                    reasoningTokens = 7,
                ),
                ttftMs = 120,
                durationMs = 500,
                createdAt = 10,
            ),
        )
        assertEquals(UsageOutcome.SUCCESS, success.outcome)
        assertFalse(success.failed)
        assertTrue(
            success.rawFlags.containsAll(
                listOf("usage-reported", "cache-read", "cache-write", "reasoning"),
            ),
        )
        assertEquals(105, success.latestContextTokens)
        assertEquals(120L, success.ttftMs)
    }

    @Test
    fun `attempt factory marks retry and error slots`() {
        val ctx = UsageAttemptContext(sessionId = "s1", modelId = "model-a")
        val retry = UsageAttemptFactory.create(
            UsageAttemptSpec(
                context = ctx,
                attempt = 2,
                outcome = UsageOutcome.RETRY,
                failure = UsageFailure(
                    outcome = UsageOutcome.RETRY,
                    retryReason = "network",
                    errorCode = "NETWORK",
                    errorMessage = "reset",
                ),
                createdAt = 20,
            ),
        )
        assertTrue(retry.failed)
        assertTrue(retry.rawFlags.containsAll(listOf("usage-missing", "retry", "usage=failed")))
        assertEquals("NETWORK", retry.errorCode)
        assertEquals("network", retry.retryReason)
        assertEquals("reset", retry.errorMessage)

        val error = UsageAttemptFactory.create(
            UsageAttemptSpec(
                context = ctx,
                attempt = 3,
                outcome = UsageOutcome.ERROR,
                failure = UsageFailure(outcome = UsageOutcome.ERROR, errorCode = "CONTENT_FILTER"),
                createdAt = 30,
            ),
        )
        assertTrue(error.rawFlags.containsAll(listOf("error", "usage=failed")))
    }

    @Test
    fun `attempt aggregation keeps retry history and anchors only main success`() {
        val ctx = UsageAttemptContext(sessionId = "s1", modelId = "m1", turnId = "t1")
        val failed = UsageAttemptFactory.create(
            UsageAttemptSpec(
                context = ctx,
                attempt = 1,
                outcome = UsageOutcome.RETRY,
                ttftMs = 10,
                createdAt = 1,
            ),
        )
        val success = UsageAttemptFactory.create(
            UsageAttemptSpec(
                context = ctx,
                attempt = 2,
                usage = LLMUsage(
                    inputTokens = 60,
                    outputTokens = 10,
                    cacheReadInputTokens = 40,
                    cacheCreationInputTokens = 5,
                    latestContextTokens = 105,
                ),
                ttftMs = 20,
                createdAt = 2,
            ),
        )
        val sidecar = UsageAttemptFactory.create(
            UsageAttemptSpec(
                context = ctx.copy(kind = UsageKind.SIDECAR),
                attempt = 1,
                usage = LLMUsage(inputTokens = 500, outputTokens = 50, latestContextTokens = 500),
                createdAt = 3,
            ),
        )
        val summary = summarizeAttempts(listOf(failed, success, sidecar))
        assertEquals(2, summary.main.requestCount)
        assertEquals(1, summary.main.failedCount)
        assertEquals(60L, summary.main.inputTokens)
        assertEquals(40L, summary.main.cacheReadTokens)
        assertEquals(5L, summary.main.cacheWriteTokens)
        assertEquals(10L, summary.main.outputTokens)
        assertEquals(105, summary.latestMainContextTokens)
        assertEquals(40, summary.latestMainCacheReadTokens)
        assertEquals(5, summary.latestMainCacheWriteTokens)
        assertEquals(1, summary.sidecar.requestCount)
        assertEquals(500L, summary.sidecar.inputTokens)
    }
}
