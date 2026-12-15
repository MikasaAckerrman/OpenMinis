package com.openminis.app.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P3-context-caps] rg output cap: 400K → 100K UTF-16 chars, with a truthful marker. */
class NativeSearchCapTest {

    @Test
    fun `output at or below 100 KB is unchanged`() {
        val text = "x".repeat(100_000)
        assertSame(text, capRgOutput(text))
    }

    @Test
    fun `output above 100K chars is cut with a chars marker`() {
        val out = capRgOutput("x".repeat(150_000))
        assertTrue(out.endsWith("…(rg output truncated at 100K chars)"))
        assertEquals(100_000 + "\n…(rg output truncated at 100K chars)".length, out.length)
    }

    @Test
    fun `a custom cap is named exactly, not as 100K`() {
        val out = capRgOutput("x".repeat(2_000), maxChars = 1_500)
        assertTrue(out.endsWith("…(rg output truncated at 1500 chars)"))
        assertEquals(1_500 + "\n…(rg output truncated at 1500 chars)".length, out.length)
    }

    @Test
    fun `a custom round-thousand cap keeps the compact K label`() {
        val out = capRgOutput("x".repeat(3_000), maxChars = 2_000)
        assertTrue(out.endsWith("…(rg output truncated at 2K chars)"))
    }
}
