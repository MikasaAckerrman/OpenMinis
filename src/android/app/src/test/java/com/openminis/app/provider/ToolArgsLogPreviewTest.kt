package com.openminis.app.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** [W2-32] The debug preview that replaced `args.toString().take(300)`. */
class ToolArgsLogPreviewTest {

    @Test
    fun `a short payload comes back unchanged`() {
        assertEquals("{\"a\":1}", toolArgsLogPreview("{\"a\":1}"))
        assertEquals("", toolArgsLogPreview(""))
    }

    @Test
    fun `a long payload is cut to the default 300 chars`() {
        val long = "x".repeat(400_000)
        val preview = toolArgsLogPreview(long)
        assertEquals(300, preview.length)
        assertEquals("x".repeat(300), preview)
    }

    @Test
    fun `a StringBuilder payload is previewed without materialising the blob`() {
        val buffer = StringBuilder().append("{\"path\":\"").append("/var/minis/x.sh".repeat(10_000)).append("\"}")
        val preview = toolArgsLogPreview(buffer)
        assertEquals(300, preview.length)
        assertEquals(buffer.substring(0, 300), preview)
    }

    @Test
    fun `an explicit max is honoured`() {
        assertEquals("abcd", toolArgsLogPreview("abcdef", max = 4))
        assertEquals("abcdef", toolArgsLogPreview("abcdef", max = 6))
        assertEquals("", toolArgsLogPreview("abcdef", max = 0))
    }

    @Test
    fun `the exact boundary is not copied unnecessarily`() {
        val exact = "y".repeat(300)
        assertSame(exact, toolArgsLogPreview(exact))
    }
}
