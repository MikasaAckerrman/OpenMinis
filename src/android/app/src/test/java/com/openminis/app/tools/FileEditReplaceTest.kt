package com.openminis.app.tools

import org.junit.Assert.assertEquals
import org.junit.Test

/** [W2-20] The one-pass replace used by file_edit. */
class FileEditReplaceTest {

    @Test
    fun `a unique match is replaced and counted`() {
        val r = replaceWithCount("one two three", "two", "2", replaceAll = false)
        assertEquals("one 2 three", r.text)
        assertEquals(1, r.occurrences)
    }

    @Test
    fun `a non-unique replaceFirst hands back the original and the total count`() {
        // The tool refuses this edit ("found 3 times"); the rebuilt text is
        // never written, and the count still proves the match is not unique.
        val r = replaceWithCount("a a a", "a", "b", replaceAll = false)
        assertEquals("a a a", r.text)
        assertEquals(3, r.occurrences)
    }

    @Test
    fun `replaceAll rewrites every non-overlapping occurrence`() {
        val r = replaceWithCount("a a a", "a", "b", replaceAll = true)
        assertEquals("b b b", r.text)
        assertEquals(3, r.occurrences)
    }

    @Test
    fun `matches are non-overlapping like String replace`() {
        val r = replaceWithCount("aaaa", "aa", "b", replaceAll = true)
        assertEquals("bb", r.text)
        assertEquals(2, r.occurrences)
        assertEquals("aaaa".replace("aa", "b"), r.text)
    }

    @Test
    fun `no match returns the original text`() {
        val r = replaceWithCount("hello", "zzz", "x", replaceAll = true)
        assertEquals("hello", r.text)
        assertEquals(0, r.occurrences)
    }

    @Test
    fun `deletion and multi-char insertion behave like the stdlib`() {
        val del = replaceWithCount("a-b-c", "-", "", replaceAll = true)
        assertEquals("abc", del.text)
        assertEquals(2, del.occurrences)

        val grow = replaceWithCount("x", "x", "long replacement", replaceAll = false)
        assertEquals("long replacement", grow.text)
        assertEquals(1, grow.occurrences)
    }

    @Test
    fun `the result matches the stdlib replace for both modes`() {
        val content = "abcabcabc\nmulti line text abc\nabc"
        for (all in listOf(false, true)) {
            val expected = when {
                all -> content.replace("abc", "Z")
                // Non-unique on the replaceFirst path: the caller refuses and
                // never writes; the helper hands back the original text.
                else -> content
            }
            val actual = replaceWithCount(content, "abc", "Z", all)
            assertEquals(expected, actual.text)
            assertEquals(5, actual.occurrences)
        }
    }

    @Test
    fun `an empty needle is refused without throwing`() {
        val r = replaceWithCount("abc", "", "x", replaceAll = true)
        assertEquals("abc", r.text)
        assertEquals(0, r.occurrences)
    }
}
