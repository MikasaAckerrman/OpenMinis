package com.openminis.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-16] Pure contract tests for the unified tool-result cap: preview shape,
 * omitted count, char/token numbers, artifact note and failure behaviour.
 * The real on-disk artifact round-trip is covered by the Robolectric
 * integration test; this test owns the arithmetic and edge cases.
 */
class ToolResultCapTest {

    @Test
    fun `text within the cap is returned unchanged and the store is not called`() {
        var calls = 0
        val store = ToolResultCap.ArtifactStore {
            calls++
            "/should/not/be/used.txt"
        }
        val result = ToolResultCap.capAndStore("hello", maxChars = 10, store = store)
        assertSame("hello", result.output)
        assertFalse(result.truncated)
        assertEquals(0, calls)
        assertNull(result.artifactPath)
        assertEquals(5, result.originalChars)
        assertEquals(5, result.previewChars)
        assertEquals(0, result.omittedChars)
    }

    @Test
    fun `head cap keeps maxChars, reports omitted chars and attaches the artifact note`() {
        val full = "a".repeat(1_000)
        var stored = ""
        val store = ToolResultCap.ArtifactStore {
            stored = it
            "/var/minis/offloads/tools/demo_test.txt"
        }
        val result = ToolResultCap.capAndStore(full, maxChars = 100, store = store)

        assertEquals(full, stored)
        assertTrue(result.truncated)
        assertEquals(1_000, result.originalChars)
        assertEquals(100, result.previewChars)
        assertEquals(900, result.omittedChars)
        assertEquals(286, result.originalTokens)
        assertEquals(29, result.previewTokens)
        assertEquals("/var/minis/offloads/tools/demo_test.txt", result.artifactPath)
        assertTrue(result.output.startsWith("a".repeat(100) + "\n"))
        assertTrue(result.output.contains("truncated, 900 chars dropped"))
        assertTrue(result.output.contains("/var/minis/offloads/tools/demo_test.txt"))
        assertTrue(result.output.contains("1000 chars, ~286 tokens"))
    }

    @Test
    fun `head-tail preview matches the shell truncate shape and omission math`() {
        val full = "A".repeat(50) + "B".repeat(50) + "C".repeat(50)
        val result = ToolResultCap.cap(
            fullText = full,
            maxChars = 100,
            shape = ToolResultCap.PreviewShape.HEAD_TAIL,
            marker = { omitted -> "[... $omitted characters omitted ...]" },
        )
        assertEquals(
            "A".repeat(50) + "\n\n[... 50 characters omitted ...]\n\n" + "C".repeat(50),
            result.output,
        )
        assertEquals(100, result.previewChars)
        assertEquals(50, result.omittedChars)
    }

    @Test
    fun `odd shell limit counts omitted chars exactly`() {
        val full = "x".repeat(200)
        val result = ToolResultCap.cap(
            fullText = full,
            maxChars = 101,
            shape = ToolResultCap.PreviewShape.HEAD_TAIL,
            marker = { omitted -> "[... $omitted characters omitted ...]" },
        )
        // keepEach = 50 -> 100 kept, 100 omitted (not 99 as length-maxChars would say).
        assertEquals(100, result.omittedChars)
        assertTrue(result.output.contains("[... 100 characters omitted ...]"))
    }

    @Test
    fun `store failure never breaks the tool result`() {
        val store = ToolResultCap.ArtifactStore { error("disk full") }
        val result = ToolResultCap.capAndStore("x".repeat(200), maxChars = 100, store = store)
        assertTrue(result.truncated)
        assertNull(result.artifactPath)
        assertTrue(result.output.contains("truncated, 100 chars dropped"))
        assertFalse(result.output.contains("full result saved"))
    }

    @Test
    fun `utf16 surrogate pairs are not split by either preview shape`() {
        val full = "😀".repeat(100)
        for (shape in ToolResultCap.PreviewShape.values()) {
            val result = ToolResultCap.cap(
                fullText = full,
                maxChars = 51,
                shape = shape,
                marker = { omitted -> "…($omitted)" },
            )
            assertNoUnpairedSurrogates(result.output)
            assertTrue(result.previewChars <= 51)
        }
    }

    @Test
    fun `even head-tail cap stays within maxChars when the tail cut hits a surrogate pair`() {
        val full = "a".repeat(49) + "😀".repeat(100)
        val result = ToolResultCap.cap(
            fullText = full,
            maxChars = 50,
            shape = ToolResultCap.PreviewShape.HEAD_TAIL,
            marker = { omitted -> "…($omitted)" },
        )
        assertNoUnpairedSurrogates(result.output)
        assertTrue(result.previewChars <= 50)
        assertEquals(full.length - result.previewChars, result.omittedChars)
        assertTrue(result.output.contains("…(${result.omittedChars})"))
    }

    private fun assertNoUnpairedSurrogates(s: String) {
        for (i in s.indices) {
            val c = s[i]
            if (c.isHighSurrogate()) {
                assertTrue("unpaired high surrogate at $i", i + 1 < s.length && s[i + 1].isLowSurrogate())
            }
            if (c.isLowSurrogate()) {
                assertTrue("unpaired low surrogate at $i", i > 0 && s[i - 1].isHighSurrogate())
            }
        }
    }
}
