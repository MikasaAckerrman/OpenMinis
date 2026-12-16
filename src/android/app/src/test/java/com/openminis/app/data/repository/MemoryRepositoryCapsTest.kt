package com.openminis.app.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * [P-11/P-12] Memory prompt caps:
 *  - GLOBAL.md prompt view <= 8K chars + explicit truncation note
 *  - daily-log injected fragment <= caller's total budget (headers included)
 *  - relevant-memory prompt API <= 4K chars + note, while tool getMemory
 *    keeps its 30KB contract and no longer overshoots it
 *     (deterministic line/UTF-8-safe cuts everywhere).
 */
class MemoryRepositoryCapsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun repo() = MemoryRepository(tmp.root)

    private fun dateStr(daysAgo: Int): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        return fmt.format(Date(System.currentTimeMillis() - daysAgo * 86_400_000L))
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

    private fun globalPrefixLength(): Int {
        val dir = tmp.newFolder("prefix-probe")
        File(dir, "GLOBAL.md").writeText("x")
        val f = MemoryRepository(dir).loadGlobalMemoryFragment()!!
        return f.length - 1
    }

    // -- P-11: GLOBAL.md cap ------------------------------------------------

    @Test
    fun `global under cap passes through untouched`() {
        val content = "small global memory"
        tmp.newFile("GLOBAL.md").writeText(content)
        val f = repo().loadGlobalMemoryFragment()!!
        assertTrue(f.endsWith(content))
        assertFalse(f.contains("truncated"))
        assertFalse(f.contains("… truncated …"))
    }

    @Test
    fun `global at exact boundary is not truncated`() {
        val prefixLen = globalPrefixLength()
        val content = "b".repeat(MemoryRepository.MAX_GLOBAL_INJECT_CHARS - prefixLen)
        tmp.newFile("GLOBAL.md").writeText(content)
        val f = repo().loadGlobalMemoryFragment()!!
        assertEquals(MemoryRepository.MAX_GLOBAL_INJECT_CHARS, f.length)
        assertFalse(f.contains("… truncated …"))
    }

    @Test
    fun `global over cap is cut at line boundary with note and file untouched`() {
        val content = (1..2000).joinToString("\n") { "global line $it " + "g".repeat(10) }
        tmp.newFile("GLOBAL.md").writeText(content)
        val f = repo().loadGlobalMemoryFragment()!!
        assertTrue(
            "GLOBAL fragment must stay within 8K, was ${f.length}",
            f.length <= MemoryRepository.MAX_GLOBAL_INJECT_CHARS,
        )
        assertTrue(f.contains("… truncated …"))
        val injected = f.substringAfter(":\n").substringBefore("\n… truncated …")
        assertTrue(injected.isNotEmpty())
        assertTrue(
            "GLOBAL cut must stay on whole lines",
            injected.lines().all { it.startsWith("global line ") && it.endsWith("gggggggggg") },
        )
        // Source file stays intact (read-only prompt view).
        assertEquals(content, File(tmp.root, "GLOBAL.md").readText())
    }

    @Test
    fun `global over cap does not split utf8 surrogate pairs`() {
        tmp.newFile("GLOBAL.md").writeText("😀".repeat(5000))
        val f = repo().loadGlobalMemoryFragment()!!
        assertTrue(f.length <= MemoryRepository.MAX_GLOBAL_INJECT_CHARS)
        assertTrue(f.contains("… truncated …"))
        assertNoUnpairedSurrogates(f)
    }

    @Test
    fun `global empty file yields null`() {
        tmp.newFile("GLOBAL.md").writeText("")
        assertNull(repo().loadGlobalMemoryFragment())
    }

    @Test
    fun `global cap does not affect getMemory tool search`() {
        val marker = "needle-at-the-end"
        val content = "g".repeat(20_000) + "\n$marker"
        tmp.newFile("GLOBAL.md").writeText(content)
        val out = repo().getMemory(marker, "all")
        assertTrue(out.contains(marker))
        assertTrue(out.toByteArray(Charsets.UTF_8).size <= 30 * 1024)
    }

    // -- P-11: daily total budget includes headers ---------------------------

    @Test
    fun `daily default budget is a real total ceiling`() {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val now = System.currentTimeMillis()
        for (offset in 0..2) {
            val ds = dateFmt.format(Date(now - offset * 86_400_000L))
            tmp.newFile("$ds.md").writeText("d".repeat(12_000) + "\nneedle " + "x".repeat(1000))
        }
        val f = repo().loadRecentDailyMemoryFragment()!!
        assertTrue(
            "daily fragment must be <= 8000 total (headers included), was ${f.length}",
            f.length <= MemoryRepository.DEFAULT_INJECT_CHARS_TOTAL,
        )
        assertTrue(f.contains("${dateFmt.format(Date(now))}.md):"))
        assertTrue(f.contains("truncated") || f.contains("more lines") || f.contains("omitted"))
    }

    @Test
    fun `daily custom budgets are hard ceilings`() {
        for (offset in 1..3) {
            tmp.newFile("${dateStr(offset)}.md").writeText((1..200).joinToString("\n") { "x".repeat(40) })
        }
        for (budget in listOf(2_000, 3_300, 4_000, 8_000)) {
            val f = repo().loadRecentDailyMemoryFragment(maxTotalChars = budget)!!
            assertTrue(
                "daily fragment for budget $budget exceeded it: ${f.length}",
                f.length <= budget,
            )
            assertTrue(f.contains("${dateStr(1)}.md):"))
        }
    }

    @Test
    fun `daily giant line cut keeps utf8 valid and within budget`() {
        tmp.newFile("${dateStr(1)}.md").writeText("😀".repeat(5000))
        val f = repo().loadRecentDailyMemoryFragment(maxTotalChars = 1_500)!!
        assertTrue(f.length <= 1_500)
        assertNoUnpairedSurrogates(f)
        assertTrue(f.contains("truncated, use memory_get"))
    }

    // -- P-12: relevant-memory prompt API -----------------------------------

    @Test
    fun `relevant prompt cap bounds the measured 39k fixture`() {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val now = System.currentTimeMillis()
        for (offset in 0..2) {
            val ds = dateFmt.format(Date(now - offset * 86_400_000L))
            tmp.newFile("$ds.md").writeText("d".repeat(12_000) + "\nneedle " + "x".repeat(1000))
        }
        val full = repo().getMemory("needle", "all")
        assertTrue("fixture should exceed the 4K prompt cap (was ${full.length})", full.length > MemoryRepository.MAX_RELEVANT_INJECT_CHARS)
        val r = repo().loadRelevantMemoryFragment("needle", "all")
        assertEquals(MemoryRepository.MAX_RELEVANT_INJECT_CHARS, r.maxChars)
        assertTrue("prompt fragment must be <= 4K, was ${r.text.length}", r.text.length <= r.maxChars)
        assertTrue(r.truncated)
        assertNotNull(r.note)
        assertTrue(r.note!!.contains("Truncated", ignoreCase = true))
        assertTrue(r.text.endsWith(r.note!!))
        assertTrue(r.originalChars >= r.text.length)
    }

    @Test
    fun `relevant small result is unchanged and not marked truncated`() {
        tmp.newFile("${dateStr(1)}.md").writeText("alpha small hit\n")
        val expected = repo().getMemory("alpha", "all")
        val r = repo().loadRelevantMemoryFragment("alpha", "all")
        assertFalse(r.truncated)
        assertNull(r.note)
        assertEquals(expected, r.text)
        assertTrue(r.text.length <= r.maxChars)
    }

    @Test
    fun `relevant empty memory dir is handled`() {
        val r = repo().loadRelevantMemoryFragment("anything", "all")
        assertFalse(r.truncated)
        assertTrue(r.text.startsWith("No memory files found"))
    }

    @Test
    fun `relevant cap respects line order and utf8 boundaries`() {
        // Newest day wins the first lines; giant emoji content exercises the
        // surrogate-safe boundary when the char cap lands mid-pair.
        tmp.newFile("${dateStr(0)}.md").writeText("needle " + "😀".repeat(3000))
        tmp.newFile("${dateStr(1)}.md").writeText("needle older " + "x".repeat(100))
        for (cap in listOf(64, 101, 500, 4000)) {
            val r = repo().loadRelevantMemoryFragment("needle", "all", maxChars = cap)
            assertTrue("cap $cap exceeded: ${r.text.length}", r.text.length <= cap)
            assertNoUnpairedSurrogates(r.text)
        }
        val small = repo().loadRelevantMemoryFragment("needle", "all", maxChars = 1000)
        assertTrue(small.text.contains(dateStr(0)))
    }

    @Test
    fun `relevant empty keywords path is capped too`() {
        tmp.newFile("${dateStr(1)}.md").writeText((1..500).joinToString("\n") { "line $it " + "z".repeat(20) })
        val r = repo().loadRelevantMemoryFragment("", "all")
        assertTrue(r.text.length <= MemoryRepository.MAX_RELEVANT_INJECT_CHARS)
        assertTrue(r.truncated)
        assertNotNull(r.note)
    }

    // -- P-12: getMemory tool 30KB contract / no overshoot -------------------

    @Test
    fun `getMemory single huge entry never overshoots 30KB`() {
        tmp.newFile("${dateStr(0)}.md").writeText("needle " + "x".repeat(40_000))
        val out = repo().getMemory("needle", "all")
        val bytes = out.toByteArray(Charsets.UTF_8).size
        assertTrue("tool output must be <= 30KB, was $bytes", bytes <= 30 * 1024)
        assertTrue(out.contains("Truncated", ignoreCase = true))
        assertTrue(out.startsWith("[${dateStr(0)}.md — 1 match(es)]"))
    }

    @Test
    fun `getMemory multi-file output stays within 30KB`() {
        for (offset in 0..2) {
            tmp.newFile("${dateStr(offset)}.md").writeText("needle " + "y".repeat(15_000))
        }
        val out = repo().getMemory("needle", "all")
        val bytes = out.toByteArray(Charsets.UTF_8).size
        assertTrue("tool output must be <= 30KB, was $bytes", bytes <= 30 * 1024)
        assertTrue(out.contains("Truncated", ignoreCase = true))
    }

    @Test
    fun `getMemory huge utf8 entry cut stays valid`() {
        tmp.newFile("${dateStr(0)}.md").writeText("needle " + "😀".repeat(15_000))
        val out = repo().getMemory("needle", "all")
        assertTrue(out.toByteArray(Charsets.UTF_8).size <= 30 * 1024)
        assertNoUnpairedSurrogates(out)
    }
}
