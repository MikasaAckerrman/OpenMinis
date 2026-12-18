package com.openminis.app.engine

import java.util.zip.Deflater

/** [P-28] Result of the text repetition detector. */
data class TextRepetitionFinding(
    val compressionRatio: Double,
    val preview: String,
)

/**
 * [P-28] Streaming repetition guard for visible assistant text.
 *
 * Ported from ZCode's repetition-loop guard: every [CHECK_STEP_CHARS] new
 * characters it compresses the trailing [WINDOW_CHARS]-character window with
 * deflate (level 6). Normal prose/code compresses far worse than
 * [COMPRESSION_RATIO]; a degenerate repeated tail compresses below it.
 * The buffer is trimmed so a very long answer never keeps the whole text.
 * Create one guard per model request (reset on retry).
 */
internal class TextRepetitionGuard(
    private val windowChars: Int = WINDOW_CHARS,
    private val stepChars: Int = CHECK_STEP_CHARS,
    private val ratioThreshold: Double = COMPRESSION_RATIO,
) {
    private val buffer = StringBuilder()
    private var nextCheckAt = windowChars

    fun accept(delta: CharSequence): TextRepetitionFinding? {
        if (delta.isEmpty()) return null
        buffer.append(delta)
        trimIfNeeded()
        var finding: TextRepetitionFinding? = null
        while (finding == null && buffer.length >= nextCheckAt) {
            val end = nextCheckAt
            nextCheckAt += stepChars
            val window = buffer.substring(end - windowChars, end)
            val ratio = compressionRatio(window)
            if (ratio < ratioThreshold) {
                finding = TextRepetitionFinding(
                    compressionRatio = ratio,
                    preview = window.takeLast(UNIT_PREVIEW_CHARS),
                )
            }
        }
        return finding
    }

    private fun trimIfNeeded() {
        if (buffer.length <= BUFFER_TRIM_CHARS) return
        val dropped = buffer.length - BUFFER_KEEP_CHARS
        buffer.delete(0, dropped)
        nextCheckAt = maxOf(windowChars, nextCheckAt - dropped)
    }

    private fun compressionRatio(window: String): Double {
        val input = window.toByteArray(Charsets.UTF_8)
        if (input.isEmpty()) return 1.0
        val deflater = Deflater(COMPRESSION_LEVEL)
        try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArray(DEFLATE_CHUNK)
            var total = 0
            while (!deflater.finished()) {
                val n = deflater.deflate(out)
                if (n <= 0) break
                total += n
            }
            return total.toDouble() / input.size.toDouble()
        } finally {
            deflater.end()
        }
    }

    companion object {
        const val WINDOW_CHARS = 4_000
        const val CHECK_STEP_CHARS = 256
        const val COMPRESSION_RATIO = 0.08
        const val BUFFER_KEEP_CHARS = WINDOW_CHARS * 2
        const val BUFFER_TRIM_CHARS = WINDOW_CHARS * 4
        const val UNIT_PREVIEW_CHARS = 80
        private const val COMPRESSION_LEVEL = 6
        private const val DEFLATE_CHUNK = 1_024
    }
}
