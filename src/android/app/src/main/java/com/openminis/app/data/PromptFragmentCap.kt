package com.openminis.app.data

/**
 * [P-16] Character ceiling for a system-prompt fragment (skills / MCP list).
 *
 * The count caps (10 entries each) bound the normal case; this guard bounds
 * pathological input too (very long names, many omitted names) so a fragment
 * can never push the constant start past the 25K-token target. The cut is
 * surrogate-safe and prefers a line boundary, and the note is part of the
 * ceiling: the returned string never exceeds [cap.maxChars].
 */
object PromptFragmentCap {

    fun cap(text: String, maxChars: Int, note: String): String {
        val suffix = if (note.startsWith("\n")) note else "\n$note"
        return when {
            maxChars <= 0 || text.length <= maxChars -> text
            suffix.length >= maxChars -> text.take(maxChars)
            else -> capBody(text, maxChars - suffix.length, suffix)
        }
    }

    private fun capBody(text: String, limit: Int, suffix: String): String {
        val end = safeCutIndex(text, limit.coerceAtMost(text.length))
        val cut = text.lastIndexOf('\n', end - 1)
        val body = if (cut > 0) text.substring(0, cut) else text.substring(0, end)
        return body + suffix
    }

    /** Keeps the cut from landing between a high and a low surrogate. */
    private fun safeCutIndex(text: String, cut: Int): Int {
        var result = cut
        if (cut > 0 && cut < text.length) {
            if (text[cut - 1].isHighSurrogate() && text[cut].isLowSurrogate()) result = cut - 1
        }
        return result
    }
}
