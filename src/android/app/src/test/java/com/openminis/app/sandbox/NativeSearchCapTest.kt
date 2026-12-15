package com.openminis.app.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P3-context-caps] rg output cap: 400 KB → 100 KB chars, with an explicit marker. */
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
}
