package com.openminis.app.data

import com.openminis.app.data.model.LLMUsage
import com.openminis.app.data.model.UsageJsonCodec
import com.openminis.app.data.model.UsageKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-22 / ZC-CTX-006 / ZC-PP-014] Context anchor: usage+delta when the
 * attribution matches the current model/window, local estimate otherwise,
 * persisted resume from MAIN rows only, and cache carried on the anchor.
 */
class ContextAnchorTest {

    @Test
    fun `usage plus delta math matches the engine contract`() {
        val anchor = ContextAnchorPolicy.usagePlusDelta(
            nowEstimateTokens = 120,
            lastUsageTokens = 1_000,
            estimateAtUsageTokens = 100,
        )
        assertEquals(1_020, anchor.tokens)
        assertEquals(1_000, anchor.usageTokens)
        assertEquals(20, anchor.deltaTokens)
        val estimateOnly = ContextAnchorPolicy.usagePlusDelta(
            nowEstimateTokens = 120,
            lastUsageTokens = null,
            estimateAtUsageTokens = 100,
        )
        assertEquals(120, estimateOnly.tokens)
        assertNull(estimateOnly.usageTokens)
        assertEquals(0, estimateOnly.deltaTokens)
    }

    @Test
    fun `resolve uses attributed usage with cache when model and window match`() {
        val attribution = ContextUsageAttribution.capture(
            tokens = 1_000,
            modelId = "model-a",
            effectiveWindow = 200_000,
            cacheReadTokens = 400,
            cacheWriteTokens = 50,
        )
        val anchor = ContextAnchorPolicy.resolve(
            ContextAnchorRequest(
                estimatedNowTokens = 120,
                window = 200_000,
                lastUsage = attribution,
                modelId = "model-a",
                estimateAtUsage = 100,
                thresholdTokens = 166_000,
            ),
        )
        assertEquals(1_020, anchor.tokens)
        assertEquals(1_000, anchor.usageTokens)
        assertEquals(20, anchor.deltaTokens)
        assertFalse(anchor.estimated)
        assertEquals(ContextAnchorPolicy.SOURCE_USAGE, anchor.source)
        assertEquals(400, anchor.cacheReadTokens)
        assertEquals(50, anchor.cacheWriteTokens)
        assertEquals(1_020 / 200_000.0 * 100.0, anchor.percentOfWindow ?: 0.0, 0.0001)
        assertFalse(anchor.overThreshold)
        assertFalse(anchor.overWindow)
    }

    @Test
    fun `resolve falls back to estimate on a model or window change`() {
        val attribution = ContextUsageAttribution.capture(1_000, "model-a", 200_000, 400, 50)
        val otherModel = ContextAnchorPolicy.resolve(
            ContextAnchorRequest(
                estimatedNowTokens = 120,
                window = 200_000,
                lastUsage = attribution,
                modelId = "model-b",
                estimateAtUsage = 100,
            ),
        )
        assertTrue(otherModel.estimated)
        assertEquals(ContextAnchorPolicy.SOURCE_ESTIMATE, otherModel.source)
        assertEquals(120, otherModel.tokens)
        assertEquals(0, otherModel.cacheReadTokens)
        assertNull(otherModel.usageTokens)

        val otherWindow = ContextAnchorPolicy.resolve(
            ContextAnchorRequest(
                estimatedNowTokens = 120,
                window = 100_000,
                lastUsage = attribution,
                modelId = "model-a",
                estimateAtUsage = 100,
            ),
        )
        assertTrue(otherWindow.estimated)
        assertEquals(120, otherWindow.tokens)
    }

    @Test
    fun `resolve without usage estimates and clamps negative deltas`() {
        val noUsage = ContextAnchorPolicy.resolve(
            ContextAnchorRequest(
                estimatedNowTokens = 500,
                window = 200_000,
                modelId = "model-a",
                estimateAtUsage = 100,
                thresholdTokens = 100,
            ),
        )
        assertTrue(noUsage.estimated)
        assertEquals(500, noUsage.tokens)
        assertTrue(noUsage.overThreshold)
        val shrunk = ContextAnchorPolicy.resolve(
            ContextAnchorRequest(
                estimatedNowTokens = 50,
                window = 200_000,
                lastUsage = ContextUsageAttribution.capture(1_000, "model-a", 200_000),
                modelId = "model-a",
                estimateAtUsage = 100,
            ),
        )
        assertEquals(1_000, shrunk.tokens)
        assertEquals(0, shrunk.deltaTokens)
        val over = shrunk.copy(tokens = 200_001)
        assertTrue(over.overWindow)
    }

    @Test
    fun `persisted rows restore latest main anchor and ignore sidecar and compact`() {
        val rows = listOf(
            UsageJsonCodec.encode(
                LLMUsage(100, 10, cacheReadInputTokens = 20, latestContextTokens = 150),
            ),
            UsageJsonCodec.encode(
                LLMUsage(5_000, 10, latestContextTokens = 9_000),
                UsageKind.SIDECAR,
            ),
            UsageJsonCodec.encode(
                LLMUsage(200, 20, cacheReadInputTokens = 60, latestContextTokens = 400),
            ),
            UsageJsonCodec.encode(
                LLMUsage(4_000, 10, latestContextTokens = 8_000),
                UsageKind.COMPACT,
            ),
        )
        val anchor = ContextAnchorPolicy.fromPersisted(
            PersistedAnchorRequest(
                rows = rows,
                modelId = "model-a",
                window = 200_000,
                deltaTokens = 50,
                thresholdTokens = 166_000,
            ),
        )
        assertNotNull(anchor)
        val restored = anchor ?: error("anchor missing")
        assertEquals(450, restored.tokens)
        assertEquals(400, restored.usageTokens)
        assertEquals(50, restored.deltaTokens)
        assertFalse(restored.estimated)
        assertEquals(ContextAnchorPolicy.SOURCE_PERSISTED, restored.source)
        assertEquals(60, restored.cacheReadTokens)
        assertEquals("model-a", restored.modelId)

        val sidecar = ContextAnchorPolicy.fromPersisted(
            PersistedAnchorRequest(
                rows = rows,
                modelId = "model-a",
                window = 200_000,
                kind = UsageKind.SIDECAR,
            ),
        )
        assertEquals(9_000, sidecar?.usagesTokensOrDefault())
        assertNull(
            ContextAnchorPolicy.fromPersisted(
                PersistedAnchorRequest(
                    rows = listOf(UsageJsonCodec.encode(LLMUsage(0, 0), UsageKind.SIDECAR)),
                    modelId = "model-a",
                    window = 200_000,
                ),
            ),
        )
    }

    @Test
    fun `anchor attribution round-trips for the next turn`() {
        val anchor = ContextAnchorPolicy.resolve(
            ContextAnchorRequest(
                estimatedNowTokens = 100,
                window = 200_000,
                lastUsage = ContextUsageAttribution.capture(900, "model-a", 200_000, 300, 10),
                modelId = "model-a",
                estimateAtUsage = 50,
            ),
        )
        val attribution = anchor.asAttribution()
        assertEquals(950, attribution.tokensFor("model-a", 200_000))
        assertEquals(0, attribution.tokensFor("model-b", 200_000))
        assertEquals(300, attribution.cacheReadTokens)
        assertEquals(10, attribution.cacheWriteTokens)
    }

    private fun ContextAnchor.usagesTokensOrDefault(): Int = usageTokens ?: 0
}
