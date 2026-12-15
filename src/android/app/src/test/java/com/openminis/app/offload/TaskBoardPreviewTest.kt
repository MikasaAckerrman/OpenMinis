package com.openminis.app.offload

import org.junit.Assert.assertEquals
import org.junit.Test

/** [W2-43] The board prefix that replaced `board.toString().take(9000)`. */
class TaskBoardPreviewTest {

    @Test
    fun `a short board is returned whole`() {
        val board = StringBuilder("short board")
        assertEquals("short board", boardPreview(board))
    }

    @Test
    fun `an empty board yields an empty string`() {
        assertEquals("", boardPreview(StringBuilder()))
    }

    @Test
    fun `a long board is cut to the requested prefix`() {
        val board = StringBuilder()
        repeat(1_000) { board.append("line $it\n") }
        val preview = boardPreview(board, max = 50)
        assertEquals(50, preview.length)
        assertEquals(board.substring(0, 50), preview)
    }

    @Test
    fun `the boundary is not truncated`() {
        val board = StringBuilder("x".repeat(9_000))
        assertEquals(board.toString(), boardPreview(board))
        assertEquals("x".repeat(9_001), boardPreview(StringBuilder("x".repeat(9_001)), max = 9_001))
    }
}
