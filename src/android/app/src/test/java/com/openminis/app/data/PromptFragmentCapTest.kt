package com.openminis.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-16] Pure tests for the prompt-fragment ceiling helper. */
class PromptFragmentCapTest {

    @Test
    fun `fragment within the cap is returned unchanged`() {
        val text = "short fragment"
        assertSame(text, PromptFragmentCap.cap(text, 100, "…(truncated)"))
    }

    @Test
    fun `fragment over the cap is cut at a line boundary and note fits inside the cap`() {
        val text = (1..100).joinToString("\n") { "line-$it-" + "x".repeat(20) }
        val note = "…(truncated at 300 chars)"
        val result = PromptFragmentCap.cap(text, 300, note)
        assertTrue(result.length <= 300)
        assertTrue(result.endsWith("\n$note"))
        // The kept body ends on a complete line (no half-cut line).
        val body = result.substringBeforeLast("\n$note")
        assertTrue(body.lines().last().startsWith("line-") || body.isEmpty())
    }

    @Test
    fun `surrogate pair is not split at the cut`() {
        val text = "😀".repeat(100)
        val result = PromptFragmentCap.cap(text, 51, "note")
        assertTrue(result.length <= 51)
        for (i in result.indices) {
            val c = result[i]
            if (c.isHighSurrogate()) {
                assertTrue(i + 1 < result.length && result[i + 1].isLowSurrogate())
            }
        }
    }

    @Test
    fun `pathological tiny cap still returns at most maxChars`() {
        val result = PromptFragmentCap.cap("x".repeat(50), 5, "…(a long truncation note)")
        assertEquals(5, result.length)
    }
}
