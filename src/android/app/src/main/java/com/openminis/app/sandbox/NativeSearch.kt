package com.openminis.app.sandbox

import android.content.Context
import com.openminis.app.data.ToolResultCap
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * [T-embedded-search] Native ripgrep execution for the agent's grep/glob
 * tools. The binary ships as `jniLibs/arm64-v8a/librg.so` — the package
 * installer extracts it into `nativeLibraryDir`, the ONLY app-writable
 * location Android's SELinux allows exec() from on API 29+ (same pattern
 * as our proot: RootfsManager.libproot). Executing from filesDir was
 * EACCES (live-tested on device, vc83 self-check).
 */
// [P3-context-caps] rg output cap lowered 400K → 100K chars (the code has
// always counted UTF-16 chars, not bytes — the old name lied). A match dump
// above 100K chars is re-uploaded every round; the full text stays on disk.
private const val RG_MAX_OUTPUT_CHARS = ToolResultCap.RG_MAX_CHARS

/**
 * Human label for a cap: "100K" for a round thousand, the exact count
 * otherwise, so the marker cannot lie when a caller passes a custom cap.
 */
private fun capLabel(maxChars: Int): String =
    if (maxChars % 1000 == 0) "${maxChars / 1000}K" else maxChars.toString()

/**
 * Apply the rg tool-result cap. Top-level so the cap test does not have to
 * load the Android-facing [NativeSearch] object.
 */
internal fun capRgOutput(text: String, maxChars: Int = RG_MAX_OUTPUT_CHARS): String =
    if (text.length > maxChars) {
        // [review-minor] The cap counts UTF-16 chars, not bytes: say chars.
        text.take(maxChars) + "\n…(rg output truncated at ${capLabel(maxChars)} chars)"
    } else {
        text
    }

object NativeSearch {

    /** First-version output we accept (any "ripgrep <ver>" prefix). */
    private const val VERSION_PREFIX = "ripgrep"

    @Volatile
    private var verified = false

    /**
     * The installed binary; null (with an error message) if the package
     * is broken or the ABI is wrong — callers degrade to their error text.
     */
    fun binary(context: Context): Pair<File?, String> {
        val bin = File(context.applicationInfo.nativeLibraryDir, "librg.so")
        if (!bin.exists() || bin.length() < 1_000_000) {
            return null to "native rg binary missing from nativeLibraryDir " +
                "(broken install or wrong ABI)"
        }
        return bin to ""
    }

    /** One-per-process version probe; sets [verified] on success. */
    private fun selfCheck(bin: File): Pair<Boolean, String> {
        if (verified) return true to ""
        val probe = runRg(bin, listOf("--version"), 5)
        val ok = probe.second == 0 && probe.first.startsWith(VERSION_PREFIX)
        if (ok) verified = true
        return ok to if (ok) "" else
            "native rg failed self-check: ${probe.first.take(120)}"
    }

    /**
     * Run rg with [argv]; returns (stdout, exitCode). Exit 1 = no matches
     * (caller decides semantics); negative = infra failure (timeout/exec).
     * [onFullOutput] receives the raw stdout before [capRgOutput] slices it,
     * so callers can persist the complete result as an artifact ([P-16]).
     */
    fun exec(
        context: Context,
        argv: List<String>,
        timeoutSec: Int = 30,
        onFullOutput: ((String) -> Unit)? = null,
    ): Pair<String, Int> {
        val (bin, err) = binary(context)
        if (bin == null) return err to -1
        val (ok, checkErr) = selfCheck(bin)
        return if (!ok) checkErr to -1 else runRg(bin, argv, timeoutSec, onFullOutput)
    }

    private fun runRg(
        bin: File,
        argv: List<String>,
        timeoutSec: Int,
        onFullOutput: ((String) -> Unit)? = null,
    ): Pair<String, Int> {
        return runCatching {
            val cmd = listOf(bin.absolutePath) + argv
            val proc = ProcessBuilder(cmd)
                // [B45-deadlock] stderr MUST be merged into stdout: a
                // separate stderr pipe nobody drains fills at 64 KiB and
                // the child blocks on write() forever while the parent
                // blocks in readBytes() — the classic ProcessBuilder
                // deadlock (vc157 live report: 4 tools frozen holding
                // their scheduler permits, the whole round stalls). A
                // bonus: rg's own error text now reaches the model
                // instead of vanishing into an undrained pipe.
                .redirectErrorStream(true)
                .start()
            try {
                // [B45-deadlock] Drain on a side thread: readBytes()
                // blocks until EOF and EOF never comes from a blocked
                // child, so waitFor() below would never be reached. The
                // pattern is TelegramLoginRunner's: side-thread drain +
                // bounded waitFor + destroyForcibly backstop.
                var out = ""
                val reader = kotlin.concurrent.thread(name = "rg-out", isDaemon = true) {
                    try {
                        out = proc.inputStream.bufferedReader().readText()
                    } catch (_: Exception) {
                        // Stream torn down by the timeout path — nothing to do.
                    }
                }
                val finished = proc.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                    reader.join(2000)
                    return@runCatching "(rg timed out after ${timeoutSec}s — pattern too " +
                        "expensive or tree too large; narrow it)" to -1
                }
                reader.join(2000)
                // [T-output-cap] Truncate to the tool budget before returning.
                // [P-16] Hand the raw text to the caller first for the artifact.
                onFullOutput?.invoke(out)
                capRgOutput(out) to proc.exitValue()
            } finally {
                proc.destroyForcibly()
            }
        }.getOrElse { Pair("rg exec failed: ${it.message?.take(200)}", -1) }
    }
}
