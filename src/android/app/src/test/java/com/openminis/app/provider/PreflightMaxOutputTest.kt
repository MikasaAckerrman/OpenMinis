package com.openminis.app.provider

import com.openminis.app.data.model.ThinkingLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-22 / ZC-PP-015] Preflight output boundaries: min(global, provider,
 * model, session), a separate 1 000-token safety reserve, the existing
 * 1 024-token floor (never zero output), and thinking-budget agreement.
 */
class PreflightMaxOutputTest {

    @Test
    fun `ceiling takes the minimum positive limit`() {
        val base = PreflightMaxOutput.Inputs(
            globalMaxOutputTokens = 128_000,
            providerMaxOutputTokens = 16_384,
        )
        assertEquals(16_384, PreflightMaxOutput.plan(base).ceiling)
        assertEquals(
            8_192,
            PreflightMaxOutput.plan(base.copy(modelMaxOutputTokens = 8_192)).ceiling,
        )
        assertEquals(
            4_096,
            PreflightMaxOutput.plan(base.copy(sessionMaxOutputTokens = 4_096)).ceiling,
        )
        assertEquals(
            4_096,
            PreflightMaxOutput.plan(
                base.copy(modelMaxOutputTokens = 8_192, sessionMaxOutputTokens = 4_096),
            ).ceiling,
        )
        val noLimits = PreflightMaxOutput.Inputs(
            globalMaxOutputTokens = 32_000,
            providerMaxOutputTokens = 0,
            modelMaxOutputTokens = 0,
        )
        assertEquals(32_000, PreflightMaxOutput.plan(noLimits).ceiling)
    }

    @Test
    fun `unknown window returns the ceiling and is not context capped`() {
        val decision = PreflightMaxOutput.plan(
            PreflightMaxOutput.Inputs(contextWindow = 0, inputTokens = 99_999),
        )
        assertEquals(16_384, decision.maxOutputTokens)
        assertEquals(0, decision.remainingTokens)
        assertFalse(decision.contextCapped)
    }

    @Test
    fun `safety reserve of 1000 keeps the edge slack`() {
        val decision = PreflightMaxOutput.plan(
            PreflightMaxOutput.Inputs(
                contextWindow = 8_000,
                inputTokens = 5_000,
                providerMaxOutputTokens = 16_384,
                modelMaxOutputTokens = 8_192,
            ),
        )
        assertEquals(8_000 - 5_000 - 1_000, decision.maxOutputTokens)
        assertEquals(1_000, decision.safetyReserveTokens)
        assertEquals(3_000, decision.remainingTokens)
        assertTrue(decision.contextCapped)
        val disabledReserve = PreflightMaxOutput.plan(
            PreflightMaxOutput.Inputs(
                contextWindow = 8_000,
                inputTokens = 5_000,
                safetyReserveTokens = 0,
            ),
        )
        assertEquals(3_000, disabledReserve.maxOutputTokens)
    }

    @Test
    fun `input beyond window and model cap 64K never yield zero output`() {
        val exceeded = PreflightMaxOutput.plan(
            PreflightMaxOutput.Inputs(contextWindow = 8_000, inputTokens = 9_000),
        )
        assertEquals(PreflightMaxOutput.MIN_MAX_TOKENS, exceeded.maxOutputTokens)
        assertTrue(exceeded.contextCapped)

        val model64k = PreflightMaxOutput.plan(
            PreflightMaxOutput.Inputs(
                contextWindow = 200_000,
                inputTokens = 100_000,
                globalMaxOutputTokens = 128_000,
                providerMaxOutputTokens = 128_000,
                modelMaxOutputTokens = 64_000,
            ),
        )
        assertEquals(64_000, model64k.maxOutputTokens)
        assertEquals(64_000, model64k.ceiling)
        assertFalse(model64k.contextCapped)
        assertEquals(100_000, model64k.remainingTokens)
    }

    @Test
    fun `thinking budget leaves a visible answer and stays strictly below max`() {
        assertEquals(
            38_976,
            PreflightMaxOutput.fitThinkingBudget(maxTokens = 40_000, requestedBudget = 40_000),
        )
        assertEquals(
            65_536,
            PreflightMaxOutput.fitThinkingBudget(maxTokens = 100_000, requestedBudget = 65_536),
        )
        assertEquals(0, PreflightMaxOutput.fitThinkingBudget(maxTokens = 1_024, requestedBudget = 4_096))
        assertEquals(
            0,
            PreflightMaxOutput.fitThinkingBudget(maxTokens = 0, requestedBudget = 4_096),
        )
        assertEquals(
            8_192,
            PreflightMaxOutput.fitThinkingBudget(maxTokens = 20_000, requestedBudget = 8_192),
        )
    }

    @Test
    fun `plan fits requested thinking budget or reports it disabled`() {
        val tight = PreflightMaxOutput.plan(
            PreflightMaxOutput.Inputs(
                contextWindow = 10_000,
                inputTokens = 5_000,
                requestedThinkingBudget = 4_096,
            ),
        )
        assertEquals(4_000, tight.maxOutputTokens)
        assertEquals(2_976, tight.thinkingBudgetTokens)
        assertFalse(tight.thinkingDisabled)

        val tiny = PreflightMaxOutput.plan(
            PreflightMaxOutput.Inputs(
                contextWindow = 10_000,
                inputTokens = 8_000,
                requestedThinkingBudget = 4_096,
            ),
        )
        assertEquals(PreflightMaxOutput.MIN_MAX_TOKENS, tiny.maxOutputTokens)
        assertEquals(0, tiny.thinkingBudgetTokens)
        assertTrue(tiny.thinkingDisabled)

        val adaptive = PreflightMaxOutput.plan(
            PreflightMaxOutput.Inputs(contextWindow = 100_000, inputTokens = 10_000),
        )
        assertEquals(0, adaptive.thinkingBudgetTokens)
        assertFalse(adaptive.thinkingDisabled)
    }

    @Test
    fun `model option maps legacy budget uses the shared visible-answer margin`() {
        assertEquals(65_536, ModelOptionMaps.anthropicThinkingBudget(100_000, ThinkingLevel.HIGH))
        assertEquals(38_976, ModelOptionMaps.anthropicThinkingBudget(40_000, ThinkingLevel.MAX))
        assertEquals(1_024, ModelOptionMaps.anthropicThinkingBudget(2_048, ThinkingLevel.HIGH))
        assertEquals(0, ModelOptionMaps.anthropicThinkingBudget(1_024, ThinkingLevel.MAX))
        assertEquals(0, ModelOptionMaps.anthropicThinkingBudget(100_000, ThinkingLevel.OFF))
    }
}
