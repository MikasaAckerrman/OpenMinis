package com.openminis.app.tools

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.data.ContextOffload
import com.openminis.app.data.TokenEstimator
import com.openminis.app.data.ToolResultCap
import com.openminis.app.sandbox.ExecutionCoordinator
import com.openminis.app.sandbox.PRootKernel
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-16] Integration tests for the unified cap/artifact contract on real
 * session offload storage: truncated results carry a path, and that path
 * resolves (through PRootKernel, as the agent's file_read sees it) to the
 * complete original output.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ToolResultCapIntegrationTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val artifactPathRegex = Regex("\\[full result saved: (\\S+) ")

    private fun hostArtifact(sessionId: String, output: String): Pair<String, File> {
        val path = artifactPathRegex.find(output)?.groupValues?.get(1)
        assertNotNull("artifact path missing from output: $output", path)
        val host = PRootKernel.resolveSessionHostPath(sessionId, path!!, context)
        assertNotNull("artifact path did not resolve: $path", host)
        assertTrue("artifact file does not exist: ${host!!.absolutePath}", host.exists())
        return path to host
    }

    @Test
    fun `context offload tool result writes the full payload and returns a resolvable path`() {
        val sid = "p16-offload-${System.nanoTime()}"
        val path = ContextOffload.offloadToolResult(context, sid, "payload-body", "demo")
        assertTrue(path.startsWith("/var/minis/offloads/tools/demo_"))
        assertTrue(path.endsWith(".txt"))
        val host = PRootKernel.resolveSessionHostPath(sid, path, context)
        assertNotNull(host)
        assertEquals("payload-body", host!!.readText())
    }

    @Test
    fun `shell cap keeps head and tail and persists the complete sanitized output`() {
        ExecutionCoordinator.init(context)
        val sid = "p16-shell-${System.nanoTime()}"
        val full = "L".repeat(40_000)
        val output = ExecutionCoordinator.capShellOutput(
            full, sid, ExecutionCoordinator.OutputOptions(),
        )
        assertTrue(output.contains("[... 10000 characters omitted ...]"))
        val (path, host) = hostArtifact(sid, output)
        assertTrue(path.startsWith("/var/minis/offloads/tools/shell_"))
        assertEquals(full, host.readText())

        // Raw output mode (maxChars = null) bypasses both cap and artifact.
        assertEquals(
            full,
            ExecutionCoordinator.capShellOutput(
                full, sid, ExecutionCoordinator.OutputOptions(maxChars = null),
            ),
        )
    }

    @Test
    fun `mcp cap stores full cli output and appends the artifact note`() {
        val sid = "p16-mcp-${System.nanoTime()}"
        val full = "m".repeat(9_000)
        val output = McpCallTool.capOutput(full, sid, context)
        assertTrue(output.startsWith("m".repeat(ToolResultCap.MCP_MAX_CHARS)))
        assertTrue(output.contains("truncated, 1000 chars dropped"))
        val (path, host) = hostArtifact(sid, output)
        assertTrue(path.startsWith("/var/minis/offloads/tools/mcp_"))
        assertEquals(full, host.readText())
    }

    @Test
    fun `file_read truncation points at an artifact with the full content`() {
        val sid = "p16-read-${System.nanoTime()}"
        val file = File(context.filesDir, "minis-sessions/$sid/workspace/big.txt")
        file.parentFile?.mkdirs()
        val full = "r".repeat(20_000)
        file.writeText(full)

        val result = FileReadTool.execute(
            """{"path":"/var/minis/workspace/big.txt"}""", sid, context,
        )
        assertTrue(result.success)
        assertTrue(result.output.contains("... (truncated)"))
        assertTrue(result.output.startsWith("[/var/minis/workspace/big.txt | 20000 bytes |"))
        val (path, host) = hostArtifact(sid, result.output)
        assertTrue(path.startsWith("/var/minis/offloads/tools/file_read_"))
        assertEquals(full, host.readText())
    }

    @Test
    fun `small file read stays untouched and writes no artifact`() {
        val sid = "p16-read-small-${System.nanoTime()}"
        val file = File(context.filesDir, "minis-sessions/$sid/workspace/small.txt")
        file.parentFile?.mkdirs()
        file.writeText("tiny file")

        val result = FileReadTool.execute(
            """{"path":"/var/minis/workspace/small.txt"}""", sid, context,
        )
        assertTrue(result.success)
        assertTrue(result.output.contains("tiny file"))
        assertFalse(result.output.contains("truncated"))
        assertFalse(result.output.contains("full result saved"))
    }

    @Test
    fun `webfetch cap stores full body through the shared artifact dir`() {
        ToolResultCap.initSharedArtifacts(context.filesDir)
        val full = "w".repeat(16_000)
        val output = WebFetchTool.capBody(full, ToolResultCap.WEB_FETCH_DEFAULT_MAX_CHARS)
        assertTrue(output.contains("truncated, 1000 more chars — refetch with max_length"))
        val path = artifactPathRegex.find(output)!!.groupValues[1]
        assertTrue(path.startsWith("/var/minis/shared/tool-artifacts/webfetch_"))
        val tail = path.removePrefix("/var/minis/shared/")
        val host = File(context.filesDir, "minis-global/shared/$tail")
        assertTrue("shared artifact missing: ${host.absolutePath}", host.exists())
        assertEquals(full, host.readText())
    }

    @Test
    fun `grep and glob truncated results append the artifact note`() {
        val rawGrep = (1..700).joinToString("\n") { "f:$it:hit" }
        val grepArtifact = SearchTools.SearchArtifact(rawGrep, "/var/minis/offloads/tools/grep_demo.txt")
        val grepResult = SearchTools.renderLocalGrep(
            rawGrep, code = 0, maxResults = 500, filesOnly = false, artifact = grepArtifact,
        )
        assertTrue(grepResult.success)
        assertTrue(grepResult.output.contains("…(grep output truncated at 500 lines total)"))
        val expectedTokens = TokenEstimator.ofChars(rawGrep.length.toLong())
        val expectedNote = "\n[full result saved: /var/minis/offloads/tools/grep_demo.txt " +
            "(${rawGrep.length} chars, ~$expectedTokens tokens; use file_read)]"
        assertTrue(grepResult.output.endsWith(expectedNote))
        // Errors keep the plain error text (no artifact note).
        val errorResult = SearchTools.renderLocalGrep(
            rawGrep, code = 2, maxResults = 500, filesOnly = false, artifact = grepArtifact,
        )
        assertFalse(errorResult.success)
        assertFalse(errorResult.output.contains("full result saved"))

        val rawGlob = (1..10).joinToString("\n") { "p$it.kt" }
        val globResult = SearchTools.renderLocalGlob(
            rawGlob, code = 0, maxResults = 3,
            artifact = SearchTools.SearchArtifact(rawGlob, "/var/minis/offloads/tools/glob_demo.txt"),
        )
        assertTrue(globResult.output.contains("…(glob output truncated at 3 paths total)"))
        assertTrue(globResult.output.contains("/var/minis/offloads/tools/glob_demo.txt"))
    }
}
