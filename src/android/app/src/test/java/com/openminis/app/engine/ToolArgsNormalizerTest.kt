package com.openminis.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-25] One canonical JSON form + aliases before policy and execution. */
class ToolArgsNormalizerTest {

    @Test
    fun `whitespace variants normalize to the same canonical object`() {
        val compact = ToolArgsNormalizer.normalize("demo", """{"a":1}""")
        val spaced = ToolArgsNormalizer.normalize("demo", """{ "a" : 1 }""")
        assertTrue(compact.valid)
        assertEquals("""{"a":1}""", compact.argsJson)
        assertEquals(compact.argsJson, spaced.argsJson)
        assertEquals(compact.args!!.optInt("a"), spaced.args!!.optInt("a"))
    }

    @Test
    fun `keys sort recursively and numbers are canonicalized`() {
        val result = ToolArgsNormalizer.normalize(
            "demo",
            """{"b":{"y":2,"x":1},"a":[3,{"z":1,"a":2}],"n":1.0,"e":1e3}""",
        )
        assertEquals(
            """{"a":[3,{"a":2,"z":1}],"b":{"x":1,"y":2},"e":1000,"n":1}""",
            result.argsJson,
        )
    }

    @Test
    fun `blank arguments become an empty object`() {
        val result = ToolArgsNormalizer.normalize("demo", "   ")
        assertTrue(result.valid)
        assertEquals("{}", result.argsJson)
        assertEquals(0, result.args!!.length())
    }

    @Test
    fun `field aliases map to canonical keys and canonical wins when both exist`() {
        val read = ToolArgsNormalizer.normalize("file_read", """{"file_path":"/a.txt"}""")
        assertEquals("""{"path":"/a.txt"}""", read.argsJson)

        val shell = ToolArgsNormalizer.normalize("shell_execute", """{"cmd":"ls -la"}""")
        assertEquals("""{"command":"ls -la"}""", shell.argsJson)

        val edit = ToolArgsNormalizer.normalize(
            "file_edit",
            """{"path":"/a","old_str":"x","newString":"y"}""",
        )
        assertEquals("""{"new_string":"y","old_string":"x","path":"/a"}""", edit.argsJson)

        val canonicalWins = ToolArgsNormalizer.normalize(
            "shell_execute",
            """{"command":"real","cmd":"alias"}""",
        )
        assertEquals("""{"command":"real"}""", canonicalWins.argsJson)
    }

    @Test
    fun `tool name aliases canonicalize before policy and execution`() {
        val read = ToolArgsNormalizer.normalize("read", """{"file_path":"/a"}""")
        assertEquals("file_read", read.toolName)
        assertEquals("read", read.requestedName)
        val shell = ToolArgsNormalizer.normalize("shell", """{"cmd":"echo hi"}""")
        assertEquals("shell_execute", shell.toolName)
        assertEquals("""{"command":"echo hi"}""", shell.argsJson)
    }

    @Test
    fun `malformed json is rejected as invalid and not rewritten`() {
        val invalid = ToolArgsNormalizer.normalize("shell_execute", "not json")
        assertFalse(invalid.valid)
        assertNull(invalid.args)
        assertEquals("not json", invalid.argsJson)
        assertTrue(invalid.error!!.contains("Malformed"))
    }

    @Test
    fun `control characters escape and unicode stays readable`() {
        val result = ToolArgsNormalizer.normalize("demo", """{"s":"a\nb\t\"c\" привет"}""")
        assertEquals("""{"s":"a\nb\t\"c\" привет"}""", result.argsJson)
    }
}
