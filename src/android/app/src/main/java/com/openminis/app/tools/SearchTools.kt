package com.openminis.app.tools

import com.openminis.app.data.ToolResultCap
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * [T-embedded-search] grep + glob agent tools over the bundled native
 * ripgrep (ZCode port). The point is not only speed — it is the PATH
 * contract: the model passes guest-style paths (/var/minis/...), the
 * tools resolve them to HOST bind targets and scan those directly,
 * bypassing the PRoot shell completely.
 *
 * Relationship to shell_execute: these tools replace the
 * `grep -r ... | head` pattern — one structured call, no shell spawn,
 * no quoting, bounded output, files-only traversal (no /proc noise).
 */
object SearchTools {

    const val GREP_NAME = "grep"
    const val GLOB_NAME = "glob"

    private const val DEFAULT_MAX_RESULTS = 200

    /** [P-39] Bound one matching line so a minified file cannot blow up output. */
    internal const val RG_MAX_COLUMNS = 2_000

    /**
     * [P3-context-caps] Hard ceiling for one grep: 500 matched lines.
     * The model could request 2000; 500 lines already exceeds what fits in a
     * useful context window, and a 2000-line match dump is re-uploaded on
     * every later round until the in-turn diet trims it.
     */
    private const val GREP_HARD_MAX_RESULTS = 500

    /** Clamp a requested grep `max_results`; exposed for the cap test. */
    internal fun clampGrepMaxResults(requested: Int): Int =
        requested.coerceIn(1, GREP_HARD_MAX_RESULTS)

    /**
     * [P3-grep-total-cap] rg's `-m` is PER FILE, not a total: two files with
     * 600 hits each under `-m 500` print 1000 lines (reproduced on rg 15.2.0,
     * and the bundled binary has the same semantics). The tool contract is a
     * total line cap, so the local path must slice the merged output itself.
     * [maxResults] lines survive; the rest is replaced by an explicit marker.
     */
    internal fun capGrepLines(text: String, maxResults: Int, filesOnly: Boolean = false): String =
        capTotal(
            text, maxResults,
            if (filesOnly) "…(grep output truncated at $maxResults paths total)"
            else "…(grep output truncated at $maxResults lines total)",
        )

    /**
     * [P3-grep-total-cap] Same total contract for glob: `rg --files` IGNORES
     * `-m` (reproduced: 5 files, `-m 2` → 5 paths), so the limit is enforced
     * on the output.
     */
    internal fun capGlobPaths(text: String, maxResults: Int): String =
        capTotal(text, maxResults, "…(glob output truncated at $maxResults paths total)")

    /**
     * Keep the first [maxItems] newline-separated items. An output that
     * already fits is returned unchanged (same instance): callers rely on
     * that to avoid copying a big result for nothing.
     */
    private fun capTotal(text: String, maxItems: Int, marker: String): String {
        if (maxItems <= 0 || text.isEmpty()) return text
        val lines = text.split('\n')
        val count = if (lines.last().isEmpty()) lines.size - 1 else lines.size
        if (count <= maxItems) return text
        return lines.take(maxItems).joinToString("\n") + "\n" + marker
    }

    /**
     * [P-16] Full raw output plus where it was persisted (when the search was
     * truncated by the total line cap or the rg char cap).
     */
    internal data class SearchArtifact(val fullText: String, val artifactPath: String?)

    private fun attachSearchArtifact(
        result: ToolExecutionResult,
        capped: String,
        out: String,
        artifact: SearchArtifact?,
    ): ToolExecutionResult {
        val path = artifact?.artifactPath?.takeIf { it.isNotBlank() }
        val full = artifact?.fullText
        var output = result.output
        if (result.success && path != null && full != null) {
            if (capped != out || full != out) {
                output += ToolResultCap.artifactNote(path, full.length)
            }
        }
        return result.copy(output = output)
    }

    private fun buildSearchArtifact(
        context: android.content.Context,
        sessionId: String,
        toolName: String,
        fullText: String,
        truncated: Boolean,
    ): SearchArtifact? = if (!truncated) {
        null
    } else {
        SearchArtifact(
            fullText = fullText,
            artifactPath = ToolResultCap.sessionStore(context, sessionId, toolName).store(fullText),
        )
    }

    /**
     * [P3-grep-total-cap] The local grep result as the model sees it: the
     * TOTAL cap is applied BEFORE the exit-code rendering. This wrapper is
     * what the cap test exercises directly; executeGrep's local branch calls
     * it, but the test alone does not pin that call site.
     * [P-16] With [artifact] the truncated result also carries the path of
     * the complete rg output.
     */
    internal fun renderLocalGrep(
        out: String,
        code: Int,
        maxResults: Int,
        filesOnly: Boolean,
        artifact: SearchArtifact? = null,
    ): ToolExecutionResult {
        val capped = capGrepLines(out, maxResults, filesOnly)
        return attachSearchArtifact(finishSearch(capped, code, "grep"), capped, out, artifact)
    }

    /** [P3-grep-total-cap] Same total contract for the local glob path. */
    internal fun renderLocalGlob(
        out: String,
        code: Int,
        maxResults: Int,
        artifact: SearchArtifact? = null,
    ): ToolExecutionResult {
        val capped = capGlobPaths(out, maxResults)
        return attachSearchArtifact(finishSearch(capped, code, "glob"), capped, out, artifact)
    }

    fun definitions(): List<AgentToolDefinition> = listOf(grepDefinition(), globDefinition())

    private fun grepDefinition(): AgentToolDefinition = AgentToolDefinition(
        name = GREP_NAME,
        description = "Fast native content search (bundled ripgrep, NO shell spawn). " +
            "Use INSTEAD of shell_execute grep/grep -r: faster, bounded output, no " +
            "quoting pitfalls. Searches the Linux filesystem (guest paths like " +
            "/var/minis/workspace). Regex syntax: PCRE-lite (ripgrep default — no " +
            "lookarounds unless you pass pcre=true).",
        parameters = mapOf(
            "pattern" to AgentToolParam(
                type = "string",
                description = "Regex pattern (case-insensitive by default).",
            ),
            "path" to AgentToolParam(
                type = "string",
                description = "File or directory to search (default: this session's /var/minis/workspace).",
            ),
            "glob" to AgentToolParam(
                type = "string",
                description = "Filter files by glob, e.g. \"*.kt\" or \"*.{kt,java}\".",
            ),
            "context" to AgentToolParam(
                type = "integer",
                description = "Context lines around each match (default 0).",
            ),
            "max_results" to AgentToolParam(
                type = "integer",
                description = "Max output lines returned in total (matches + context; " +
                    "one truncation marker may follow when capped; default 200, hard max 500).",
            ),
            "files_with_matches" to AgentToolParam(
                type = "boolean",
                description = "true = return only file paths (-l), not lines.",
            ),
            "case_sensitive" to AgentToolParam(
                type = "boolean",
                description = "false (default) = insensitive.",
            ),
            "pcre" to AgentToolParam(
                type = "boolean",
                description = "true = full PCRE2 (lookarounds/backrefs).",
            ),
        ),
        required = listOf("pattern"),
    )

    private fun globDefinition(): AgentToolDefinition = AgentToolDefinition(
        name = GLOB_NAME,
        description = "Fast native file listing by glob pattern (bundled ripgrep " +
            "--files --glob, NO shell spawn). Use instead of shell_execute find/ls " +
            "when you need files by name pattern. Returns paths sorted.",
        parameters = mapOf(
            "pattern" to AgentToolParam(
                type = "string",
                description = "Glob, e.g. \"*.kt\", \"**/test*.py\", \"*.json\".",
            ),
            "path" to AgentToolParam(
                type = "string",
                description = "Root directory (default: this session's /var/minis/workspace).",
            ),
            "max_results" to AgentToolParam(
                type = "integer",
                description = "Max paths returned in total (one truncation marker may " +
                    "follow when capped; default 200).",
            ),
        ),
        required = listOf("pattern"),
    )

    suspend fun executeGrep(
        argsJson: String,
        sessionId: String,
        context: android.content.Context,
    ): ToolExecutionResult =
        withContext(Dispatchers.IO) {
            val args = runCatching { JSONObject(argsJson) }.getOrElse {
                return@withContext ToolExecutionResult("Error: malformed arguments", false)
            }
            val pattern = args.optString("pattern", "")
            if (pattern.isEmpty()) {
                return@withContext ToolExecutionResult("Error: 'pattern' is required", false)
            }
            val guestPath = args.optString("path", "/var/minis").trim()
            val maxResults = clampGrepMaxResults(args.optInt("max_results", DEFAULT_MAX_RESULTS))

            val host = resolveHost(sessionId, guestPath, context)
                ?: return@withContext ToolExecutionResult(
                    "Error: cannot resolve path: $guestPath", false)
            // [T-embedded-search-default] A missing host target must fail
            // with a model-actionable message BEFORE rg turns it into an
            // unexplained exit 2.
            if (!host.exists()) {
                return@withContext ToolExecutionResult(
                    "Error: path not present in this session's sandbox: $guestPath " +
                        "(search inside /var/minis/workspace)", false)
            }

            // [M-R3.3] Daemon path first: the rust daemon greps the session
            // workspace in-memory — no fork, no pipes (the B45 deadlock
            // class). The output is re-rendered into the rg shape, so the
            // model sees ONE format whichever path answered. Anything the
            // daemon cannot serve (not eligible, daemon down, wrong
            // workspace, business error) falls through to the local fork.
            if (grepRpcEligible(args)) {
                val rel = workspaceRelative(guestPath)
                if (rel != null &&
                    com.openminis.app.sandbox.TelegramVaultManager
                        .ensureWorkspaceFor(sessionId, context)
                ) {
                    val filesOnly = args.optBoolean("files_with_matches", false)
                    val rpcArgs = org.json.JSONObject()
                        .put("pattern", pattern)
                        .put("ignore_case", !args.optBoolean("case_sensitive", false))
                    if (rel.isNotEmpty()) rpcArgs.put("path", rel)
                    val envelope = com.openminis.app.sandbox.MinisdToolClient
                        .toolsCall(context, GREP_NAME, rpcArgs)
                    if (envelope != null) {
                        return@withContext ToolExecutionResult(
                            formatGrepResult(envelope, maxResults, filesOnly), true)
                    }
                }
            }

            val argv = buildGrepArgv(args, pattern, host, maxResults)

            var rawOut = ""
            val (out, code) = com.openminis.app.sandbox.NativeSearch.exec(
                context, argv, onFullOutput = { rawOut = it })
            val filesOnly = args.optBoolean("files_with_matches", false)
            val capped = capGrepLines(out, maxResults, filesOnly)
            val full = rawOut.ifEmpty { out }
            val artifact = if (code == 0) {
                buildSearchArtifact(context, sessionId, GREP_NAME, full, capped != out || full != out)
            } else {
                null
            }
            renderLocalGrep(out, code, maxResults, filesOnly, artifact)
        }

    /**
     * [P3-grep-total-cap] Local rg argv. `-m` is PER FILE (two files x 600
     * hits under -m 500 print 1000 lines); it stays as a cheap per-file
     * bound while the tool's TOTAL cap is capGrepLines on the output.
     */
    internal fun buildGrepArgv(
        args: JSONObject,
        pattern: String,
        host: File,
        maxResults: Int,
    ): List<String> {
        val argv = mutableListOf<String>()
        if (!args.optBoolean("case_sensitive", false)) argv.add("-i")
        if (args.optBoolean("files_with_matches", false)) argv.add("-l")
        args.optInt("context", 0).let { if (it > 0) argv += listOf("-C", it.toString()) }
        argv += listOf("-m", maxResults.toString())
        argv += listOf("--max-columns", RG_MAX_COLUMNS.toString())
        if (args.optBoolean("pcre", false)) argv.add("-P")
        args.optString("glob", "").takeIf { it.isNotBlank() }?.let {
            argv += listOf("--glob", it)
        }
        argv += listOf("--", pattern, host.absolutePath)
        return argv
    }

    suspend fun executeGlob(
        argsJson: String,
        sessionId: String,
        context: android.content.Context,
    ): ToolExecutionResult =
        withContext(Dispatchers.IO) {
            val args = runCatching { JSONObject(argsJson) }.getOrElse {
                return@withContext ToolExecutionResult("Error: malformed arguments", false)
            }
            val pattern = args.optString("pattern", "")
            if (pattern.isEmpty()) {
                return@withContext ToolExecutionResult("Error: 'pattern' is required", false)
            }
            val guestPath = args.optString("path", "/var/minis").trim()
            val maxResults = args.optInt("max_results", DEFAULT_MAX_RESULTS).coerceIn(1, 2000)
            val host = resolveHost(sessionId, guestPath, context)
                ?: return@withContext ToolExecutionResult(
                    "Error: cannot resolve path: $guestPath", false)
            if (!host.exists()) {
                return@withContext ToolExecutionResult(
                    "Error: path not present in this session's sandbox: $guestPath " +
                        "(search inside /var/minis/workspace)", false)
            }

            // [M-R3.3] Daemon path first — same contract as grep's route
            // above (eligibility gate, workspace-relative translation,
            // rg-shaped output, local fork fallback).
            if (globRpcEligible(args)) {
                val rel = workspaceRelative(guestPath)
                if (rel != null &&
                    com.openminis.app.sandbox.TelegramVaultManager
                        .ensureWorkspaceFor(sessionId, context)
                ) {
                    val rpcArgs = org.json.JSONObject().put("pattern", pattern)
                    if (rel.isNotEmpty()) rpcArgs.put("path", rel)
                    val envelope = com.openminis.app.sandbox.MinisdToolClient
                        .toolsCall(context, GLOB_NAME, rpcArgs)
                    if (envelope != null) {
                        return@withContext ToolExecutionResult(
                            formatGlobResult(envelope, maxResults), true)
                    }
                }
            }

            val argv = mutableListOf<String>()
            argv += listOf("--files", "--glob", pattern)
            // [P3-grep-total-cap] `--files` ignores -m, so no per-file flag;
            // capGlobPaths enforces the total contract on the output.
            argv += listOf("--", host.absolutePath)

            var rawOut = ""
            val (out, code) = com.openminis.app.sandbox.NativeSearch.exec(
                context, argv, onFullOutput = { rawOut = it })
            val capped = capGlobPaths(out, maxResults)
            val full = rawOut.ifEmpty { out }
            val artifact = if (code == 0) {
                buildSearchArtifact(context, sessionId, GLOB_NAME, full, capped != out || full != out)
            } else {
                null
            }
            renderLocalGlob(out, code, maxResults, artifact)
        }

    private fun resolveHost(
        sessionId: String,
        guestPath: String,
        context: android.content.Context,
    ): File? {
        val abs = if (guestPath.startsWith("/")) guestPath else "/var/minis/$guestPath"
        // [T-embedded-search-default] The bare /var/minis has NO host
        // counterpart (the workspace is a per-session bind; the rest rides
        // minis-global) — resolveHostPath("/var/minis") hands rg a host
        // path that does not exist and rg dies exit 2 (vc155 live, 08.11).
        // The honest default is THIS session's workspace: where the
        // model's own files actually live.
        if (abs == "/var/minis" || abs == "/var/minis/") {
            return com.openminis.app.sandbox.PRootKernel.resolveSessionHostPath(
                sessionId, "/var/minis/workspace", context)
        }
        return com.openminis.app.sandbox.PRootKernel.resolveSessionHostPath(
            sessionId, abs, context)
    }

    private fun finishSearch(out: String, code: Int, tool: String): ToolExecutionResult {
        val body = out.trim()
        return when {
            code == 0 -> ToolExecutionResult(if (body.isEmpty()) "(no matches)" else body, true)
            code == 1 -> ToolExecutionResult("(no matches)", true)
            code == 124 -> ToolExecutionResult(body, false)
            else -> ToolExecutionResult("rg error (exit $code):\n$body", false)
        }
    }

    // ── [M-R3.3] RPC routing helpers ────────────────────────────────────
    // Pure, unit-pinned decision + rendering logic for the daemon path.

    /**
     * True when the args shape maps 1:1 onto the daemon's grep contract:
     * the daemon search is a LITERAL substring scan with a fixed 200-hit
     * cap — regex syntax, context lines and the glob pre-filter have no
     * daemon equivalent, and routing them would silently change results.
     * `case_sensitive` and `files_with_matches` map cleanly (ignore_case
     * inversion / file dedupe in the formatter).
     */
    internal fun grepRpcEligible(args: JSONObject): Boolean {
        if (args.optInt("context", 0) > 0) return false
        if (args.optBoolean("pcre", false)) return false
        if (!args.optString("glob", "").isBlank()) return false
        return isLiteralPattern(args.optString("pattern", ""))
    }

    /**
     * Same gate for glob: the daemon matcher implements the star, question
     * and double-star forms but NOT braces (`*.{kt,java}`) or bracket
     * classes — those patterns stay on rg, which does expand them.
     */
    internal fun globRpcEligible(args: JSONObject): Boolean {
        val pattern = args.optString("pattern", "")
        if (pattern.isEmpty()) return false
        return !pattern.any { it in "{}[]" }
    }

    /** A regex metachar in the pattern means rg semantics, not substring. */
    internal fun isLiteralPattern(pattern: String): Boolean =
        pattern.none { it in "\\^$.|?*+()[]{}" }

    /**
     * Guest path → daemon workspace-relative path. The daemon resolves
     * relative args against ITS ONE --workspace root, which IS the session
     * workspace — so only guest paths inside /var/minis/workspace (plus
     * the bare /var/minis default, which [resolveHost] already maps to the
     * workspace) are servable; everything else keeps the local rg path
     * with the exact pre-M-R3.3 semantics.
     */
    internal fun workspaceRelative(guestPath: String): String? {
        val abs = (if (guestPath.startsWith("/")) guestPath else "/var/minis/$guestPath")
            .trimEnd('/')
        if (abs == "/var/minis" || abs.isEmpty() || abs == "/var/minis/workspace") return ""
        if (abs.startsWith("/var/minis/workspace/")) {
            return abs.removePrefix("/var/minis/workspace/")
        }
        return null
    }

    /**
     * Daemon grep envelope → the rg-shaped text the model has always
     * seen: `file:line:text` lines (paths are workspace-relative, exactly
     * what a follow-up file_read wants). `files_with_matches` dedupes to
     * the `-l` shape. The daemon's 200-hit cap surfaces as an explicit
     * truncation note instead of a silent cut.
     */
    internal fun formatGrepResult(envelope: JSONObject, maxResults: Int, filesOnly: Boolean): String {
        val matches = envelope.optJSONArray("matches") ?: return "(no matches)"
        if (matches.length() == 0) return "(no matches)"
        val truncated = envelope.optBoolean("truncated", false)
        if (filesOnly) {
            val files = LinkedHashSet<String>()
            for (i in 0 until matches.length()) {
                matches.optJSONObject(i)?.let { files.add(it.optString("file")) }
            }
            val head = files.take(maxResults).joinToString("\n")
            return if (truncated) {
                "$head\n(more files contain matches; refine the pattern)"
            } else head
        }
        val lines = ArrayList<String>(matches.length())
        for (i in 0 until matches.length()) {
            val m = matches.optJSONObject(i) ?: continue
            lines.add("${m.optString("file")}:${m.optInt("line")}:${m.optString("text")}")
        }
        val head = lines.take(maxResults).joinToString("\n")
        return if (truncated) {
            "$head\n(more matches exist; refine the pattern or narrow the path)"
        } else head
    }

    /** Daemon glob envelope → newline-joined workspace-relative paths. */
    internal fun formatGlobResult(envelope: JSONObject, maxResults: Int): String {
        val matches = envelope.optJSONArray("matches") ?: return "(no matches)"
        if (matches.length() == 0) return "(no matches)"
        val paths = (0 until matches.length()).mapNotNull { matches.optString(it) }
        val head = paths.take(maxResults).joinToString("\n")
        return if (envelope.optBoolean("truncated", false)) {
            "$head\n(more paths match; refine the pattern)"
        } else head
    }
}
