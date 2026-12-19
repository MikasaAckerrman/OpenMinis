package com.openminis.app.offload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-32 / ZC-RT-019] Minimal steer validation/formatting + watchdog background policy. */
class SubagentSteerPolicyTest {

    @Test
    fun `valid one-line steer passes`() {
        assertNull(SubagentSteerPolicy.validate("focus on the auth module"))
    }

    @Test
    fun `blank, multiline and oversized steers are refused`() {
        assertNotNull(SubagentSteerPolicy.validate("   "))
        assertNotNull(SubagentSteerPolicy.validate("line1\nline2"))
        assertNotNull(SubagentSteerPolicy.validate("x".repeat(SubagentSteerPolicy.MAX_STEER_CHARS + 1)))
    }

    @Test
    fun `queued steers are bounded and formatted`() {
        assertTrue(SubagentSteerPolicy.formatQueued(emptyList()).isEmpty())
        val text = SubagentSteerPolicy.formatQueued(listOf(" a ", "b", "c", "d", ""))
        assertTrue(text.contains("- a"))
        assertTrue(text.contains("- c"))
        assertTrue(!text.contains("- d"))
    }

    @Test
    fun `background watchdog uses a longer bounded ceiling and same stall policy`() {
        assertEquals(300_000L, SubagentWatchdogPolicy.backgroundTimeoutMs(null))
        assertEquals(30_000L, SubagentWatchdogPolicy.backgroundTimeoutMs(1_000L))
        assertEquals(300_000L, SubagentWatchdogPolicy.backgroundTimeoutMs(999_000L))
        assertTrue(SubagentWatchdogPolicy.shouldBackgroundStallCancel(60_000L, true))
        assertEquals(false, SubagentWatchdogPolicy.shouldBackgroundStallCancel(60_000L, false))
    }
}
