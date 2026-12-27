package com.openminis.app.sandbox

import com.openminis.app.engine.HookProcessRequest
import com.openminis.app.engine.HookProcessResult
import com.openminis.app.engine.HookProcessRunner
import com.openminis.app.engine.HookShellCommand
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * [P-52] Production hook runner: every process/command hook executes inside
 * the PRoot guest rootfs (same sandbox as shell_execute), with a sanitized
 * environment, a hard timeout and a byte-capped stdout/stderr.
 *
 * The command/process path is never executed on the Android host shell:
 * [HookShellCommand] quotes process argv one argument at a time and
 * [PRootKernel.buildProotCommand] wraps the result in `proot -r <rootfs>
 * /bin/sh -c <command>`. If PRoot is not booted the hook fails closed
 * (callers apply their `onError` policy).
 */
@Suppress("SwallowedException")
class PRootHookProcessRunner(
    private val prootTmpDir: String? = null,
    private val baseEnvProvider: () -> Map<String, String> = { productionEnv() },
    private val buildCommand: (String) -> List<String> = { PRootKernel.buildProotCommand(it) },
    private val ready: () -> Boolean = { PRootKernel.isBooted },
) : HookProcessRunner {

    @Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException")
    override suspend fun run(request: HookProcessRequest): HookProcessResult = withContext(Dispatchers.IO) {
        if (!ready()) return@withContext HookProcessResult.failed("PRoot sandbox is not ready")
        val shellCommand = try {
            HookShellCommand.build(request)
        } catch (e: IllegalArgumentException) {
            return@withContext HookProcessResult.failed(e.message ?: "invalid hook command")
        }
        val argv = try {
            buildCommand(shellCommand)
        } catch (e: IllegalStateException) {
            return@withContext HookProcessResult.failed(e.message ?: "cannot build PRoot command")
        }
        val builder = ProcessBuilder(argv)
        builder.redirectErrorStream(false)
        configureEnvironment(builder, request)
        val process = try {
            builder.start()
        } catch (e: IOException) {
            return@withContext HookProcessResult.failed(
                "cannot start hook process: ${e.message ?: e.javaClass.simpleName}",
            )
        } catch (e: SecurityException) {
            return@withContext HookProcessResult.failed(
                "cannot start hook process: ${e.message ?: "security error"}",
            )
        }
        // A cancelled turn must not leave a hook process running until its
        // timeout: runInterruptible interrupts the blocking wait, execute
        // kills the process on InterruptedException, and finally reaps it.
        try {
            runInterruptible { execute(process, request) }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun configureEnvironment(builder: ProcessBuilder, request: HookProcessRequest) {
        val environment = builder.environment()
        environment.clear()
        environment.putAll(baseEnvProvider())
        environment.putAll(request.env)
        if (prootTmpDir != null) environment["PROOT_TMP_DIR"] = prootTmpDir
    }

    private fun execute(process: Process, request: HookProcessRequest): HookProcessResult {
        val stdout = BoundedReader(process.inputStream, request.maxOutputBytes)
        val stderr = BoundedReader(process.errorStream, request.maxOutputBytes)
        val outThread = Thread(stdout, "hook-stdout").apply {
            isDaemon = true
            start()
        }
        val errThread = Thread(stderr, "hook-stderr").apply {
            isDaemon = true
            start()
        }
        val inThread = Thread({ writeStdin(process, request.stdin) }, "hook-stdin").apply {
            isDaemon = true
            start()
        }
        val finished = try {
            process.waitFor(request.timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            process.destroyForcibly()
            waitQuietly(process, FORCE_KILL_WAIT_MS)
            joinQuietly(outThread, STREAM_JOIN_MS)
            joinQuietly(errThread, STREAM_JOIN_MS)
            joinQuietly(inThread, STDIN_JOIN_MS)
            return HookProcessResult(
                exitCode = -1,
                stdout = stdout.text(),
                stderr = stderr.text(),
                timedOut = true,
            )
        }
        joinQuietly(outThread, STREAM_JOIN_MS)
        joinQuietly(errThread, STREAM_JOIN_MS)
        joinQuietly(inThread, STDIN_JOIN_MS)
        val code = try {
            process.exitValue()
        } catch (e: IllegalThreadStateException) {
            -1
        }
        return HookProcessResult(code, stdout.text(), stderr.text())
    }

    private fun writeStdin(process: Process, stdin: String) {
        try {
            process.outputStream.use { stream ->
                stream.write(stdin.toByteArray(Charsets.UTF_8))
                stream.flush()
            }
        } catch (e: IOException) {
            // The hook may exit without reading stdin; the exit code and
            // output still decide the verdict.
            if (e.message == null) return
        }
    }

    private fun waitQuietly(process: Process, millis: Long) {
        try {
            process.waitFor(millis, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun joinQuietly(thread: Thread, millis: Long) {
        try {
            thread.join(millis)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private class BoundedReader(
        private val stream: InputStream,
        private val cap: Int,
    ) : Runnable {
        private val buffer = ByteArrayOutputStream()

        override fun run() {
            val chunk = ByteArray(READ_CHUNK)
            try {
                while (true) {
                    val read = stream.read(chunk)
                    if (read < 0) break
                    val room = cap - buffer.size()
                    if (room > 0) {
                        buffer.write(chunk, 0, minOf(read, room))
                    }
                }
            } catch (e: IOException) {
                // Stream closed by process kill/timeout; keep what was read.
                if (e.message == null) return
            }
        }

        fun text(): String = buffer.toString(Charsets.UTF_8.name())
    }

    private companion object {
        const val READ_CHUNK = 4096
        const val FORCE_KILL_WAIT_MS = 500L
        const val STREAM_JOIN_MS = 1_000L
        const val STDIN_JOIN_MS = 200L

        fun productionEnv(): Map<String, String> {
            val env = LinkedHashMap<String, String>()
            env["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            env["HOME"] = "/root"
            env["TERM"] = "dumb"
            env["LANG"] = "C.UTF-8"
            env["TZ"] = PRootKernel.posixTz()
            if (PRootKernel.nativeLibDir.isNotEmpty()) {
                env["LD_LIBRARY_PATH"] = PRootKernel.nativeLibDir
            }
            if (PRootKernel.prootLoaderPath.isNotEmpty()) {
                env["PROOT_LOADER"] = PRootKernel.prootLoaderPath
            }
            if (PRootKernel.prootLoader32Path.isNotEmpty()) {
                env["PROOT_LOADER_32"] = PRootKernel.prootLoader32Path
            }
            return env
        }
    }
}
