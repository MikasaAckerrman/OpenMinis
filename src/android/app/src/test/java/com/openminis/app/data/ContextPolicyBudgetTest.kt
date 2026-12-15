package com.openminis.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [P2/F3/F4-context-budget] Two lines, deliberately separate:
 *  - [ContextPolicy.compactThreshold] = working budget T (warning/[Pressure]);
 *  - [ContextPolicy.autoCompactThreshold] = pre-P2 headroom (auto-mode ACTION).
 * P2 must move only the warning; the autonomous mode keeps the line the user
 * approved. T also follows the model's DECLARED output ceiling.
 */
class ContextPolicyBudgetTest {

    @Test
    fun `the warning line is T while auto mode keeps the old headroom`() {
        val policy = ContextPolicy.forContextWindow(200_000)
        assertEquals(166_000, policy.compactThreshold)
        assertEquals(180_000, policy.autoCompactThreshold)

        assertEquals(ContextPolicy.CheckResult.OK, policy.checkWarning(165_999, 200_000))
        assertEquals(ContextPolicy.CheckResult.NEEDS_COMPACT, policy.checkWarning(166_000, 200_000))

        // [F3] Auto mode did not move earlier: it still fires at 180K.
        assertEquals(ContextPolicy.CheckResult.OK, policy.check(179_999, 200_000))
        assertEquals(ContextPolicy.CheckResult.NEEDS_COMPACT, policy.check(180_000, 200_000))
    }

    @Test
    fun `64K warns at T but compacts only at the old 54K line`() {
        val policy = ContextPolicy.forContextWindow(64_000)
        assertEquals(30_000, policy.compactThreshold)
        assertEquals(54_000, policy.autoCompactThreshold)
        assertEquals(ContextPolicy.CheckResult.NEEDS_COMPACT, policy.checkWarning(30_000, 64_000))
        assertEquals(ContextPolicy.CheckResult.OK, policy.check(53_999, 64_000))
        assertEquals(ContextPolicy.CheckResult.NEEDS_COMPACT, policy.check(54_000, 64_000))
    }

    @Test
    fun `the declared output ceiling lowers T for the warning only`() {
        // 1M window, Claude 128K output: reserve 80K → T 907K.
        val opus = ContextPolicy.forContextWindow(1_000_000, 128_000)
        assertEquals(907_000, opus.compactThreshold)
        assertEquals(980_000, opus.autoCompactThreshold)
        // Claude Sonnet/Haiku 64K output: reserve 64K → T 923K.
        assertEquals(923_000, ContextPolicy.forContextWindow(1_000_000, 64_000).compactThreshold)
        // Unknown ceiling: default 32K reserve → 955K.
        assertEquals(955_000, ContextPolicy.forContextWindow(1_000_000).compactThreshold)
    }

    @Test
    fun `the 32-64K tier keeps offload-only and no compact`() {
        val policy = ContextPolicy.forContextWindow(50_000)
        assertEquals(0, policy.compactThreshold)
        assertEquals(0, policy.autoCompactThreshold)
        assertEquals(40_000, policy.offloadThreshold)
        // No compact tier: the exhaust line (the offload threshold) fires.
        assertEquals(ContextPolicy.CheckResult.EXHAUSTED, policy.checkWarning(40_000, 50_000))
        assertEquals(ContextPolicy.CheckResult.EXHAUSTED, policy.check(40_000, 50_000))
    }
}
