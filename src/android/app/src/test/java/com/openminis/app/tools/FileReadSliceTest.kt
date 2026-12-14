package com.openminis.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [W2-2] The streaming file read that replaced `readLines()` +
 * `joinToString("\n")` in FileReadTool.
 */
class FileReadSliceTest {

    private fun tempFile(content: String): File =
        File.createTempFile("filereadslice", ".txt").apply {
            deleteOnExit()
            writeText(content)
        }

    private val lines = (1..10).joinToString("\n") { "line$it" }

    @Test
    fun `head window returns exactly the requested lines`() {
        val s = readSlice(tempFile(lines), offset = 3, requestedLines = 4, direction = "head")
        assertEquals(listOf("line3", "line4", "line5", "line6"), s.lines)
        assertEquals(10, s.totalLines)
    }

    @Test
    fun `head without a count runs to the end`() {
        val s = readSlice(tempFile(lines), offset = 8, requestedLines = null, direction = "head")
        assertEquals(listOf("line8", "line9", "line10"), s.lines)
    }

    @Test
    fun `tail window is the last N lines in file order`() {
        val s = readSlice(tempFile(lines), offset = 1, requestedLines = 3, direction = "tail")
        assertEquals(listOf("line8", "line9", "line10"), s.lines)
        assertEquals(10, s.totalLines)
    }

    @Test
    fun `tail without a count is the whole file`() {
        val s = readSlice(tempFile(lines), offset = 1, requestedLines = null, direction = "tail")
        assertEquals(10, s.lines.size)
    }

    @Test
    fun `the fingerprint equals the line-normalized sha256 of the whole file`() {
        val file = tempFile(lines)
        val s = readSlice(file, offset = 1, requestedLines = 2, direction = "head")
        assertEquals(FileReadCache.sha256(file.readText().trimEnd('\n')), s.sha256)
        // A windowed read must fingerprint the WHOLE file: an edit on a line
        // outside the window still invalidates the cached shape.
        file.writeText(lines + "\nchanged tail")
        val after = readSlice(file, offset = 1, requestedLines = 2, direction = "head")
        assertTrue(after.sha256 != s.sha256)
        assertEquals(s.lines, after.lines)
    }

    @Test
    fun `CRLF text uses the same fingerprint as the line-normalized content`() {
        val crlf = tempFile("a\r\nb\r\nc")
        val lf = tempFile("a\nb\nc")
        assertEquals(
            readSlice(lf, 1, null, "head").sha256,
            readSlice(crlf, 1, null, "head").sha256,
        )
        assertEquals(listOf("a", "b", "c"), readSlice(crlf, 1, null, "head").lines)
    }

    @Test
    fun `an empty file yields no lines and the empty-content fingerprint`() {
        val s = readSlice(tempFile(""), offset = 1, requestedLines = null, direction = "head")
        assertEquals(0, s.totalLines)
        assertTrue(s.lines.isEmpty())
        assertEquals(FileReadCache.sha256(""), s.sha256)
    }

    @Test
    fun `an offset past the end yields an empty window but the real count`() {
        val s = readSlice(tempFile(lines), offset = 99, requestedLines = 5, direction = "head")
        assertTrue(s.lines.isEmpty())
        assertEquals(10, s.totalLines)
    }
}
