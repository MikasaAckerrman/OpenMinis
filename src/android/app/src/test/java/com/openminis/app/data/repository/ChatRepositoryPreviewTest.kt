package com.openminis.app.data.repository

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [W2-49] The preview pipeline: the eleven rules are now precompiled once
 * instead of per call. These cases pin the exact output of the old inline
 * chain so the refactor cannot drift.
 */
class ChatRepositoryPreviewTest {

    @Test
    fun `markdown markers are stripped`() {
        assertEquals(
            "Title Some bold and code here.",
            ChatRepository.cleanPreviewText("## Title\nSome **bold** and `code` here."),
        )
    }

    @Test
    fun `newlines collapse before the line-anchored rules`() {
        // Only the FIRST bullet sits at a line start once newlines are
        // spaces — the same order the inline pipeline had.
        assertEquals("one - two", ChatRepository.cleanPreviewText("- one\n- two"))
        assertEquals("item", ChatRepository.cleanPreviewText("1. item"))
        assertEquals("quote", ChatRepository.cleanPreviewText("> quote"))
    }

    @Test
    fun `links become their text and images keep the old bang quirk`() {
        assertEquals(
            "text and !alt",
            ChatRepository.cleanPreviewText("[text](https://x.y) and ![alt](img.png)"),
        )
    }

    @Test
    fun `system reminders never reach the preview`() {
        assertEquals(
            "hello",
            ChatRepository.cleanPreviewText(
                "<system-reminder>task nudge</system-reminder>hello",
            ),
        )
    }

    @Test
    fun `whitespace collapses and the result is capped at 100 chars`() {
        assertEquals("a b", ChatRepository.cleanPreviewText("a    b"))
        assertEquals("x".repeat(100), ChatRepository.cleanPreviewText("x".repeat(150)))
    }

    @Test
    fun `empty and blank inputs stay empty`() {
        assertEquals("", ChatRepository.cleanPreviewText(""))
        assertEquals("", ChatRepository.cleanPreviewText("   \n\t "))
    }
}
