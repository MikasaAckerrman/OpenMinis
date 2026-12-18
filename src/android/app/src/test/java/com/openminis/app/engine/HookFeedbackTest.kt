package com.openminis.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-26] Hook-feedback attachment caps and artifact contract. */
class HookFeedbackTest {

    @Test
    fun `single message keeps full text and only truncates above cap`() {
        val short = HookFeedbackCap.single("short", HookFeedbackPhase.PRE)
        assertEquals("short", short.text)
        assertEquals(5, short.originalChars)
        assertEquals(false, short.truncated)
        assertNull(short.artifactPath)

        val long = "x".repeat(HookFeedbackCap.MAX_SINGLE_CHARS + 1)
        val capped = HookFeedbackCap.single(
            long,
            HookFeedbackPhase.POST,
            HookEngine.Action.WARN,
            store = { "/var/minis/offloads/hook.txt" },
        )
        assertTrue(capped.truncated)
        assertEquals(long.length, capped.originalChars)
        assertEquals("/var/minis/offloads/hook.txt", capped.artifactPath)
        assertTrue(capped.text.length <= HookFeedbackCap.MAX_SINGLE_CHARS)
        assertTrue(capped.text.contains("/var/minis/offloads/hook.txt"))
    }

    @Test
    fun `total feedback is bounded across multiple attachments`() {
        val big = "y".repeat(HookFeedbackCap.MAX_SINGLE_CHARS)
        val items = listOf(
            HookFeedbackAttachment(HookFeedbackPhase.PRE, HookEngine.Action.WARN, big),
            HookFeedbackAttachment(HookFeedbackPhase.POST, HookEngine.Action.WARN, big),
            HookFeedbackAttachment(HookFeedbackPhase.POST, HookEngine.Action.WARN, big),
        )
        val capped = HookFeedbackCap.all(items)
        val total = capped.sumOf { it.text.length }
        assertTrue(total <= HookFeedbackCap.MAX_TOTAL_CHARS + 64)
        assertTrue(capped.last().truncated)
        assertNotNull(capped.last().text)
        assertEquals(
            HookFeedbackCap.MAX_TOTAL_CHARS,
            capped.sumOf { minOf(it.text.length, HookFeedbackCap.MAX_TOTAL_CHARS) },
        )
    }
}
