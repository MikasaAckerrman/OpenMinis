package com.openminis.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [P2-context-budget] `T = W − reserve − 13K` reproduces the zcode table
 * (analysis §8.8.4) exactly. These numbers are the contract: the warning in
 * the UI and the engine's `[Context]` line both read this object.
 */
class ContextWindowBudgetTest {

    @Test
    fun `reproduces the zcode table for a 32K output ceiling`() {
        assertEquals(30_000, ContextWindowBudget.threshold(64_000))
        assertEquals(94_000, ContextWindowBudget.threshold(128_000))
        assertEquals(166_000, ContextWindowBudget.threshold(200_000))
        assertEquals(355_000, ContextWindowBudget.threshold(400_000))
        assertEquals(955_000, ContextWindowBudget.threshold(1_000_000))
    }

    @Test
    fun `the reserve is the output ceiling when it dominates`() {
        // 8% of 400K = 32K → the ceiling wins; on 200K the 21K floor wins.
        assertEquals(32_000, ContextWindowBudget.reserveTokens(400_000))
        assertEquals(21_000, ContextWindowBudget.reserveTokens(200_000))
        // A declared small ceiling lowers the reserve.
        assertEquals(8_000, ContextWindowBudget.reserveTokens(200_000, maxOutputTokens = 8_000))
        assertEquals(179_000, ContextWindowBudget.threshold(200_000, maxOutputTokens = 8_000))
    }

    @Test
    fun `the floor keeps small windows sane`() {
        assertEquals(21_000, ContextWindowBudget.reserveTokens(32_000))
        // W − 21K − 13K is negative here: the threshold clamps to zero.
        assertEquals(0, ContextWindowBudget.threshold(32_000))
        assertEquals(43_000, ContextWindowBudget.threshold(64_000, maxOutputTokens = 8_000))
    }

    @Test
    fun `an unknown window has no threshold and no reserve`() {
        assertEquals(0, ContextWindowBudget.threshold(0))
        assertEquals(0, ContextWindowBudget.threshold(-1))
        assertEquals(0, ContextWindowBudget.reserveTokens(0))
        assertEquals(0, ContextWindowBudget.reserveTokens(-5))
    }
}
