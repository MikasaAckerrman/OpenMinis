package com.openminis.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [P2-context-budget] The send-time warning reads ContextPolicy, so the
 * policy's compact line must be the working budget T, not the old 90% ring.
 */
class ContextPolicyBudgetTest {

    @Test
    fun `the warning line is T, not 90 percent`() {
        val policy = ContextPolicy.forContextWindow(200_000)
        assertEquals(166_000, policy.compactThreshold)
        assertEquals(ContextPolicy.CheckResult.OK, policy.check(165_999, 200_000))
        assertEquals(ContextPolicy.CheckResult.NEEDS_COMPACT, policy.check(166_000, 200_000))
        // The old 90% line (180K) is now well past T — still a compact warning.
        assertEquals(ContextPolicy.CheckResult.NEEDS_COMPACT, policy.check(180_000, 200_000))
    }

    @Test
    fun `128K uses the same formula`() {
        assertEquals(94_000, ContextPolicy.forContextWindow(128_000).compactThreshold)
        assertEquals(70_000, ContextPolicy.forContextWindow(104_000).compactThreshold)
    }

    @Test
    fun `the 32-64K tier keeps offload-only and no compact`() {
        val policy = ContextPolicy.forContextWindow(50_000)
        assertEquals(0, policy.compactThreshold)
        assertEquals(40_000, policy.offloadThreshold)
        // No compact tier: the exhaust line (the offload threshold) still fires.
        assertEquals(ContextPolicy.CheckResult.EXHAUSTED, policy.check(40_000, 50_000))
    }
}
