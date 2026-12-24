package com.openminis.app.engine

/**
 * [P-52] One executable-hook process request. The runner owns process
 * creation; [HookRuntime] owns protocol, matching, redaction and verdicts.
 */
data class HookProcessRequest(
    val type: HookType,
    val command: String,
    val args: List<String>,
    val shell: String?,
    val stdin: String,
    val timeoutMs: Long,
    val maxOutputBytes: Int,
    val env: Map<String, String>,
    val cwd: String,
)

/** [P-52] Result of one hook process invocation (output already byte-capped). */
data class HookProcessResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
    val failed: Boolean = false,
    val failure: String? = null,
) {
    companion object {
        fun failed(reason: String): HookProcessResult =
            HookProcessResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                failed = true,
                failure = reason,
            )
    }
}

/** [P-52] Injectable process seam: production is PRoot, tests use a fake. */
fun interface HookProcessRunner {
    suspend fun run(request: HookProcessRequest): HookProcessResult

    companion object {
        val NONE = HookProcessRunner {
            HookProcessResult.failed("no hook process runner configured")
        }
    }
}

/** [P-52] Safe shell quoting for process/command hook requests. */
object HookShellCommand {
    private const val SINGLE_QUOTE = '\''
    private const val SINGLE_QUOTE_ESCAPE = "'\"'\"'"

    fun build(request: HookProcessRequest): String {
        rejectNul(request.command)
        return when (request.type) {
            HookType.PROCESS -> {
                val argv = ArrayList<String>(request.args.size + 1)
                argv.add(request.command)
                argv.addAll(request.args)
                argv.joinToString(" ") { quote(it) }
            }
            HookType.COMMAND -> {
                val shell = request.shell
                if (shell.isNullOrBlank()) {
                    request.command
                } else {
                    rejectNul(shell)
                    "${quote(shell)} -c ${quote(request.command)}"
                }
            }
        }
    }

    fun quote(value: String): String {
        rejectNul(value)
        val out = StringBuilder(value.length + 2)
        out.append(SINGLE_QUOTE)
        for (ch in value) {
            if (ch == SINGLE_QUOTE) out.append(SINGLE_QUOTE_ESCAPE) else out.append(ch)
        }
        out.append(SINGLE_QUOTE)
        return out.toString()
    }

    private fun rejectNul(value: String) {
        require(!value.contains('\u0000')) { "hook command or argument contains NUL" }
    }
}
