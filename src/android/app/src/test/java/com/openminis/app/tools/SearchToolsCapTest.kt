package com.openminis.app.tools

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P3-grep-total-cap] The local rg path must cap TOTAL lines/paths, not
 * rely on rg's per-file `-m`: two files with 600 hits each under `-m 500`
 * print 1000 lines (reproduced on rg 15.2.0), and `rg --files` ignores
 * `-m` entirely.
 */
class SearchToolsCapTest {

    private fun hits(prefix: String, n: Int) = (1..n).joinToString("\n") { "$prefix:$it:hit" }

    @Test
    fun `grep cap slices total lines across files`() {
        val text = hits("f1", 600) + "\n" + hits("f2", 600) + "\n"
        val out = SearchTools.capGrepLines(text, 500)

        // 500 kept lines + one marker line, regardless of the file split.
        assertEquals(501, out.split('\n').size)
        assertTrue(out.endsWith("…(grep output truncated at 500 lines total)"))
        assertTrue(out.startsWith("f1:1:hit"))
        assertTrue(out.contains("f1:500:hit"))
        assertFalse(out.contains("f1:501:hit"))
        assertFalse(out.contains("f2:1:hit"))
    }

    @Test
    fun `grep output that fits is returned unchanged`() {
        val text = hits("f1", 500)
        assertSame(text, SearchTools.capGrepLines(text, 500))

        // A trailing newline is not an extra line: still fits.
        val withNewline = text + "\n"
        assertSame(withNewline, SearchTools.capGrepLines(withNewline, 500))
    }

    @Test
    fun `grep files-only cap says paths, not lines`() {
        val text = (1..600).joinToString("\n") { "src/file$it.kt" }
        val out = SearchTools.capGrepLines(text, 500, filesOnly = true)
        assertEquals(501, out.split('\n').size)
        assertTrue(out.endsWith("…(grep output truncated at 500 paths total)"))
    }

    @Test
    fun `glob cap slices total paths`() {
        val text = (1..5).joinToString("\n") { "p$it.kt" } + "\n"
        val out = SearchTools.capGlobPaths(text, 2)

        assertEquals(3, out.split('\n').size) // 2 paths + marker
        assertTrue(out.endsWith("…(glob output truncated at 2 paths total)"))
        assertTrue(out.startsWith("p1.kt\np2.kt"))
        assertFalse(out.contains("p3.kt"))
    }

    @Test
    fun `glob output that fits is returned unchanged`() {
        val text = (1..5).joinToString("\n") { "p$it.kt" }
        assertSame(text, SearchTools.capGlobPaths(text, 5))
    }

    @Test
    fun `grep and glob schemas tell the truth about the total cap`() {
        val defs = SearchTools.definitions().associateBy { it.name }
        val grepMax = defs.getValue(SearchTools.GREP_NAME)
            .parameters.getValue("max_results").description
        assertTrue(grepMax.contains("output lines"))
        assertTrue(grepMax.contains("matches + context"))
        assertTrue(grepMax.contains("truncation marker"))

        val globMax = defs.getValue(SearchTools.GLOB_NAME)
            .parameters.getValue("max_results").description
        assertTrue(globMax.contains("paths returned in total"))
        assertTrue(globMax.contains("truncation marker"))
    }

    @Test
    fun `local grep wiring caps before rendering`() {
        val text = hits("f1", 600) + "\n" + hits("f2", 600) + "\n"
        val result = SearchTools.renderLocalGrep(text, code = 0, maxResults = 500, filesOnly = false)

        assertTrue(result.success)
        assertEquals(501, result.output.split('\n').size)
        assertTrue(result.output.endsWith("…(grep output truncated at 500 lines total)"))
    }

    @Test
    fun `local glob wiring caps before rendering`() {
        val text = (1..5).joinToString("\n") { "p$it.kt" } + "\n"
        val result = SearchTools.renderLocalGlob(text, code = 0, maxResults = 2)

        assertTrue(result.success)
        assertEquals(3, result.output.split('\n').size)
        assertTrue(result.output.endsWith("…(glob output truncated at 2 paths total)"))
    }

    @Test
    fun `local grep argv bounds max columns`() {
        val argv = SearchTools.buildGrepArgv(
            JSONObject(),
            "needle",
            File("/tmp/search-host"),
            maxResults = 200,
        )
        val flag = argv.indexOf("--max-columns")
        assertTrue("--max-columns flag must be present", flag >= 0)
        assertEquals(SearchTools.RG_MAX_COLUMNS.toString(), argv[flag + 1])
        assertEquals("200", argv[argv.indexOf("-m") + 1])
        assertEquals("--", argv[argv.size - 3])
        assertEquals("needle", argv[argv.size - 2])
    }
}
