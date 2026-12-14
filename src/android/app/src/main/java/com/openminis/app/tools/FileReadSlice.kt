package com.openminis.app.tools

import java.io.File
import java.security.MessageDigest

/**
 * [W2-2] One streaming pass over a text file: count the lines, keep only the
 * requested window, and fingerprint the WHOLE file — without materialising
 * the file twice.
 *
 * Before this, `FileReadTool` called `file.readLines()` (a list of every line
 * in the file) and then `allLines.joinToString("\n")` (a second full copy)
 * merely to hash it for the unchanged-read cache. A 5 MB log read for a
 * 200-line window allocated >10 MB and two full passes of copying.
 *
 * The fingerprint stays exactly what [FileReadCache.sha256] produced for
 * `lines.joinToString("\n")`: the same lines, joined with '\n', no trailing
 * newline — so cached shapes recorded by either path match.
 */
internal data class FileReadSlice(
    /** The requested window, in file order. */
    val lines: List<String>,
    val totalLines: Int,
    /** sha256 of the line-normalized full content (see kdoc above). */
    val sha256: String,
)

/**
 * Stream [file] once.
 *
 * [offset] is 1-based (as the tool surface defines it). [requestedLines] =
 * null means "to the end" (head) / "the whole file" (tail) — the caller's
 * semantics, preserved byte-for-byte for the response.
 */
internal fun readSlice(
    file: File,
    offset: Int,
    requestedLines: Int?,
    direction: String,
): FileReadSlice {
    val digest = MessageDigest.getInstance("SHA-256")
    val headStart = (offset - 1).coerceAtLeast(0)
    val headEnd = requestedLines?.let { headStart + it } ?: Int.MAX_VALUE
    val window = ArrayList<String>()
    val tailWindow = ArrayDeque<String>()
    val tailCount = if (direction == "tail") (requestedLines ?: Int.MAX_VALUE) else 0
    var total = 0
    var firstLine = true

    file.bufferedReader().use { reader ->
        while (true) {
            val line = reader.readLine() ?: break
            if (!firstLine) digest.update('\n'.code.toByte())
            digest.update(line.toByteArray(Charsets.UTF_8))
            firstLine = false
            total++
            if (direction == "tail") {
                tailWindow.addLast(line)
                if (tailWindow.size > tailCount) tailWindow.removeFirst()
            } else {
                val index = total - 1 // 0-based line index
                if (index >= headStart && index < headEnd) window.add(line)
            }
        }
    }

    return FileReadSlice(
        lines = if (direction == "tail") tailWindow.toList() else window,
        totalLines = total,
        sha256 = FileReadCache.hex(digest.digest()),
    )
}
