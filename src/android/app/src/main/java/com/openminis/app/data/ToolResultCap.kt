package com.openminis.app.data

import android.util.Log
import java.io.File
import java.util.UUID

/**
 * [P-16] Unified tool-result truncation contract.
 *
 * Every tool that can return a large result uses this object so the model sees
 * the same pair everywhere: a bounded preview (head, or head+tail for shell
 * logs) plus, when the full text no longer fits, an explicit path to the full
 * artifact. The artifact is written through [ContextOffload] (per-session
 * `/var/minis/offloads/tools/...`) or, for tools without a session handle
 * (webfetch), through the globally mounted `/var/minis/shared/tool-artifacts/`.
 *
 * Limits live here as named constants so they cannot drift between call sites;
 * changing one is a deliberate, reviewed move. Character counts are UTF-16
 * chars (the same unit every cap in the codebase already uses).
 */
object ToolResultCap {

    // Name/size limits (chars). These are the existing tool caps, now single-sourced.
    const val SHELL_MAX_CHARS = 30_000
    const val RG_MAX_CHARS = 100_000
    const val WEB_FETCH_DEFAULT_MAX_CHARS = 15_000
    const val WEB_FETCH_HARD_MAX_CHARS = 60_000
    const val FILE_READ_DEFAULT_MAX_CHARS = 15_000
    const val FILE_READ_HARD_MAX_CHARS = 80_000
    const val PDF_READ_HARD_MAX_CHARS = 60_000
    const val MCP_MAX_CHARS = 8_000

    /** Guest path of the globally mounted tool-artifact directory. */
    const val SHARED_LINUX_DIR = "/var/minis/shared/tool-artifacts"

    private const val SHARED_HOST_DIR = "minis-global/shared/tool-artifacts"
    private const val ID_CHARS = 12

    @Volatile
    private var sharedDir: File? = null

    /** Shape of the preview kept before the truncation marker. */
    enum class PreviewShape { HEAD, HEAD_TAIL }

    /**
     * Result of a cap decision. [output] is what the model receives; the
     * preview/total char and token numbers are exposed so callers and logs
     * never need to re-derive them.
     */
    data class Result(
        val output: String,
        val truncated: Boolean,
        val originalChars: Int,
        val previewChars: Int,
        val artifactPath: String?,
    ) {
        val originalTokens: Int get() = TokenEstimator.ofChars(originalChars.toLong())
        val previewTokens: Int get() = TokenEstimator.ofChars(previewChars.toLong())
        val omittedChars: Int get() = (originalChars - previewChars).coerceAtLeast(0)
    }

    /** Where the full text goes when a cap fires. */
    fun interface ArtifactStore {
        /** Returns the Linux-visible path of the saved artifact, or "". */
        fun store(fullText: String): String
    }

    /** Per-session artifact store under `/var/minis/offloads/tools/`. */
    fun sessionStore(
        context: android.content.Context,
        sessionId: String,
        toolName: String,
    ): ArtifactStore = ArtifactStore { fullText ->
        ContextOffload.offloadToolResult(context, sessionId, fullText, toolName)
    }

    /** Shared artifact store for tools without a session handle (webfetch). */
    fun sharedStore(toolName: String): ArtifactStore = ArtifactStore { fullText ->
        storeSharedArtifact(fullText, toolName)
    }

    /**
     * Pure cap: returns [fullText] unchanged when it fits; otherwise preview +
     * marker (+ artifact note when [artifactPath] is non-blank). No I/O.
     */
    fun cap(
        fullText: String,
        maxChars: Int,
        shape: PreviewShape = PreviewShape.HEAD,
        marker: (omittedChars: Int) -> String = { omitted -> "…(truncated, $omitted chars dropped)" },
        artifactPath: String? = null,
    ): Result {
        val originalChars = fullText.length
        if (maxChars <= 0 || originalChars <= maxChars) {
            return Result(
                output = fullText,
                truncated = false,
                originalChars = originalChars,
                previewChars = originalChars,
                artifactPath = null,
            )
        }
        val (preview, keptChars) = when (shape) {
            PreviewShape.HEAD -> headPreview(fullText, maxChars, marker)
            PreviewShape.HEAD_TAIL -> headTailPreview(fullText, maxChars, marker)
        }
        val path = artifactPath?.takeIf { it.isNotBlank() }
        val output = if (path == null) preview else preview + artifactNote(path, originalChars)
        return Result(
            output = output,
            truncated = true,
            originalChars = originalChars,
            previewChars = keptChars,
            artifactPath = path,
        )
    }

    private fun headPreview(
        fullText: String,
        maxChars: Int,
        marker: (omittedChars: Int) -> String,
    ): Pair<String, Int> {
        val end = safeCutIndex(fullText, maxChars.coerceAtMost(fullText.length))
        val omitted = fullText.length - end
        return (fullText.substring(0, end) + "\n" + marker(omitted)) to end
    }

    private fun headTailPreview(
        fullText: String,
        maxChars: Int,
        marker: (omittedChars: Int) -> String,
    ): Pair<String, Int> {
        val originalChars = fullText.length
        val keepEach = safeCutIndex(fullText, maxChars / 2)
        val tailStart = safeCutIndex(fullText, originalChars - keepEach)
        val tailChars = originalChars - tailStart
        // When the tail cut stepped back over a high surrogate it gained one
        // char; take that back from the head so previewChars stays <= maxChars.
        val headTarget = minOf(keepEach, (maxChars - tailChars).coerceAtLeast(0))
        val headEnd = safeCutIndex(fullText, headTarget)
        val head = fullText.substring(0, headEnd)
        val tail = fullText.substring(tailStart)
        val keptChars = headEnd + tailChars
        val preview = "$head\n\n${marker(originalChars - keptChars)}\n\n$tail"
        return preview to keptChars
    }

    /** Keeps the cut from landing between a high and a low surrogate. */
    private fun safeCutIndex(text: String, cut: Int): Int {
        var result = cut
        if (cut > 0 && cut < text.length) {
            val insidePair = text[cut - 1].isHighSurrogate() && text[cut].isLowSurrogate()
            if (insidePair) result = cut - 1
        }
        return result
    }

    /**
     * Cap + persist contract: only when the text exceeds [maxChars] is [store]
     * invoked for the full text; the returned preview then carries the artifact
     * note. A store failure never breaks the tool — the preview still returns
     * with the truncation marker and [Result.artifactPath] stays null.
     */
    @Suppress("TooGenericExceptionCaught")
    fun capAndStore(
        fullText: String,
        maxChars: Int,
        shape: PreviewShape = PreviewShape.HEAD,
        marker: (omittedChars: Int) -> String = { omitted -> "…(truncated, $omitted chars dropped)" },
        store: ArtifactStore,
    ): Result {
        if (fullText.length <= maxChars) {
            return cap(fullText, maxChars, shape, marker, null)
        }
        val path = try {
            store.store(fullText)
        } catch (e: Exception) {
            Log.w("ToolResultCap", "artifact store failed: ${e.message}")
            ""
        }
        return cap(fullText, maxChars, shape, marker, path)
    }

    /** Standard note appended to a truncated preview when the artifact exists. */
    fun artifactNote(artifactPath: String, originalChars: Int): String {
        val tokens = TokenEstimator.ofChars(originalChars.toLong())
        return "\n[full result saved: $artifactPath ($originalChars chars, ~$tokens tokens; use file_read)]"
    }

    /** Initialize the shared (session-independent) artifact directory. */
    fun initSharedArtifacts(filesDir: File) {
        sharedDir = File(filesDir, SHARED_HOST_DIR)
    }

    /**
     * Write [fullText] under the globally mounted shared dir and return its
     * `/var/minis/shared/...` guest path ("" when unavailable).
     */
    fun storeSharedArtifact(fullText: String, toolName: String): String {
        val dir = sharedDir ?: return ""
        return try {
            dir.mkdirs()
            val safeName = toolName.ifEmpty { "tool" }.replace('/', '_')
            val id = UUID.randomUUID().toString().replace("-", "").take(ID_CHARS)
            val file = File(dir, "${safeName}_$id.txt")
            file.writeText(fullText)
            "$SHARED_LINUX_DIR/${file.name}"
        } catch (_: Exception) {
            ""
        }
    }
}
