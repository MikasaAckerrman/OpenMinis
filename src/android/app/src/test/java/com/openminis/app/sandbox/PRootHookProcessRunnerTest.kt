@file:Suppress("MagicNumber")

package com.openminis.app.sandbox

import com.openminis.app.engine.HookProcessRequest
import com.openminis.app.engine.HookProcessResult
import com.openminis.app.engine.HookShellCommand
import com.openminis.app.engine.HookType
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-52] Host-JVM mechanics of the PRoot hook process runner (injected argv). */
class PRootHookProcessRunnerTest {

    private fun hostRunner(
        ready: () -> Boolean = { true },
        build: (String) -> List<String> = { listOf("/bin/sh", "-c", it) },
    ) = PRootHookProcessRunner(
        baseEnvProvider = { mapOf("PATH" to "/usr/bin:/bin", "HOME" to "/tmp") },
        buildCommand = build,
        ready = ready,
    )

    @Suppress("LongParameterList")
    private fun request(
        type: HookType = HookType.COMMAND,
        command: String,
        args: List<String> = emptyList(),
        shell: String? = null,
        stdin: String = "",
        timeoutMs: Long = 5_000L,
        maxOutputBytes: Int = 4_096,
    ) = HookProcessRequest(
        type = type,
        command = command,
        args = args,
        shell = shell,
        stdin = stdin,
        timeoutMs = timeoutMs,
        maxOutputBytes = maxOutputBytes,
        env = mapOf("ZCODE_SESSION_ID" to "sess-1"),
        cwd = "/var/minis/workspace",
    )

    @Test
    fun `command hook receives stdin and returns stdout`() = runBlocking {
        val result = hostRunner().run(
            request(command = "cat", stdin = """{"continue":true}"""),
        )
        assertEquals(0, result.exitCode)
        assertFalse(result.failed)
        assertFalse(result.timedOut)
        assertEquals("""{"continue":true}""", result.stdout)
    }

    @Test
    fun `process hook quotes argv as separate arguments`() = runBlocking {
        val result = hostRunner().run(
            request(
                type = HookType.PROCESS,
                command = "/bin/sh",
                args = listOf("-c", "printf '%s' \"\$1\"", "--", "a b'c"),
            ),
        )
        assertEquals(0, result.exitCode)
        assertEquals("a b'c", result.stdout)
    }

    @Test
    fun `hook environment receives session variables`() = runBlocking {
        val result = hostRunner().run(
            request(
                command = "printf '%s:%s' \"\$ZCODE_SESSION_ID\" \"\$HOME\"",
            ),
        )
        assertEquals("sess-1:/tmp", result.stdout)
    }

    @Test
    fun `timeout kills the hook process`() = runBlocking {
        val result = hostRunner().run(
            request(command = "sleep 2", timeoutMs = 100L),
        )
        assertTrue(result.timedOut)
        assertEquals(-1, result.exitCode)
        assertFalse(result.failed)
    }

    @Test
    fun `cancelling the coroutine kills the hook process`() = runBlocking {
        val pidFile = Files.createTempFile("hook-pid", ".txt").toFile()
        pidFile.delete()
        val job = launch(Dispatchers.IO) {
            hostRunner().run(
                request(
                    command = """echo ${'$'}${'$'} > '${pidFile.absolutePath}'; exec sleep 30""",
                    timeoutMs = 30_000L,
                ),
            )
        }
        var pid = -1L
        val startDeadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < startDeadline) {
            val text = pidFile.takeIf { it.exists() }?.readText()?.trim()
            pid = text?.toLongOrNull() ?: -1L
            if (pid > 0) break
            delay(20)
        }
        assertTrue("hook process did not start", pid > 0)
        val cancelStart = System.currentTimeMillis()
        job.cancelAndJoin()
        val cancelMs = System.currentTimeMillis() - cancelStart
        assertTrue("cancellation waited ${cancelMs}ms instead of killing the hook", cancelMs < 5_000)
        var alive = true
        val killDeadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < killDeadline) {
            alive = File("/proc/$pid").exists()
            if (!alive) break
            delay(20)
        }
        if (alive) runCatching { ProcessBuilder("kill", "-9", pid.toString()).start().waitFor() }
        pidFile.delete()
        assertFalse("hook process survived coroutine cancellation", alive)
    }

    @Test
    fun `stdout is capped at maxOutputBytes`() = runBlocking {
        val result = hostRunner().run(
            request(command = "printf 'abcdef'", maxOutputBytes = 3),
        )
        assertEquals(0, result.exitCode)
        assertEquals("abc", result.stdout)
    }

    @Test
    fun `not ready fails closed before spawning`() = runBlocking {
        val result = hostRunner(ready = { false }).run(
            request(command = "echo hi"),
        )
        assertTrue(result.failed)
        assertTrue(result.failure.orEmpty().contains("not ready"))
        assertEquals("", result.stdout)
    }

    @Test
    fun `build failure reports failed instead of throwing`() = runBlocking {
        val result = hostRunner(build = { error("no proot") }).run(
            request(command = "echo hi"),
        )
        assertTrue(result.failed)
        assertTrue(result.failure.orEmpty().contains("no proot"))
    }

    @Test
    fun `command shell override is applied`() = runBlocking {
        val result = hostRunner().run(
            request(command = "printf ok", shell = "/bin/sh"),
        )
        assertEquals(0, result.exitCode)
        assertEquals("ok", result.stdout)
    }

    @Test
    fun `shell quote handles embedded single quotes`() {
        assertEquals("'plain'", HookShellCommand.quote("plain"))
        assertEquals("'a'\"'\"'b'", HookShellCommand.quote("a'b"))
        val built = HookShellCommand.build(
            request(type = HookType.PROCESS, command = "/bin/tool", args = listOf("x y", "z")),
        )
        assertEquals("'/bin/tool' 'x y' 'z'", built)
        val command = HookShellCommand.build(
            request(command = "echo hi", shell = "/bin/sh"),
        )
        assertEquals("'/bin/sh' -c 'echo hi'", command)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `nul in command is rejected`() {
        HookShellCommand.build(request(command = "echo \u0000"))
    }
}
