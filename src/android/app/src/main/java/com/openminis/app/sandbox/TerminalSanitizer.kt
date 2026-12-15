package com.openminis.app.sandbox

/**
 * Strips ANSI escape sequences and handles CR-based line overwrites
 * from terminal output. Corresponds to iOS AIChatViewModel.sanitizeTerminalOutput().
 */
object TerminalSanitizer {

    // Matches ANSI/VT escape sequences:
    //   ESC [ ... final_byte (CSI sequences)
    //   ESC ] ... ST (OSC sequences terminated by BEL or ESC\)
    //   ESC followed by single character (simple escapes)
    private val ANSI_REGEX = Regex(
        """\x1B(?:\[[0-9;]*[A-Za-z]|\][^\x07]*(?:\x07|\x1B\\)|\[[0-9;]*m|[()][0-2AB]|[A-Za-z])"""
    )

    /**
     * Sanitize terminal output in two passes:
     * 1. CR folding — simulate carriage return overwriting
     * 2. Strip remaining ANSI/VT escape sequences
     */
    fun sanitize(raw: String): String {
        if (raw.isEmpty()) return raw

        // Pass 1: CR folding
        val crFolded = foldCarriageReturns(raw)

        // Pass 2: Strip ANSI sequences
        val stripped = ANSI_REGEX.replace(crFolded, "")

        // Pass 3: Remove null bytes and non-printable control chars (except \n \t)
        val cleaned = stripped.filter { it == '\n' || it == '\t' || it.code >= 0x20 }

        // Pass 4: Remove "null" artifacts from PRoot/pipe issues
        // - Lines that are entirely "null"
        // - Runs of repeated "null" (e.g., "nullnullnull" → "")
        // - Lines that are just "null" appended to a prefix (e.g., "file:nullnullnull")
        val noNullLines = cleaned.lines()
            .filter { it.trim() != "null" }
            .joinToString("\n")
            .replace(Regex("(?:null){2,}"), "") // Remove runs of 2+ consecutive "null"

        // Pass 5: Collapse excessive blank lines (3+ consecutive → 2).
        // [T-sanitize-space-truth] Trim NEWLINES only, not spaces: the
        // whole-output trim() ate meaningful whitespace — progress bars
        // pad with spaces by design ("  100%[====>]", "complete   ") and
        // the full-suite gate pinned that terminal truth. Leading/trailing
        // blank lines are still display noise worth removing.
        return noNullLines.replace(Regex("\n{3,}"), "\n\n").trim('\n', '\r')
    }

    /**
     * Truncate output if it exceeds maxChars, keeping head and tail.
     *
     * [P3-context-caps] Default lowered 50K → 30K chars: a shell dump is the
     * single biggest context producer on the wire, and 30K still holds a full
     * build log head/tail. The full text stays in the session DB.
     * Soft cap, not hard: the returned string is maxChars plus the marker.
     */
    fun truncateIfNeeded(output: String, maxChars: Int = 30_000): String {
        if (output.length <= maxChars) return output

        val keepEach = maxChars / 2
        val head = output.substring(0, keepEach)
        val tail = output.substring(output.length - keepEach)
        // [P3-context-caps] Count what is ACTUALLY removed. For an odd
        // maxChars head+tail keep maxChars-1 chars, so `length - maxChars`
        // understated the omission by one.
        val omitted = output.length - 2 * keepEach
        return "$head\n\n[... $omitted characters omitted ...]\n\n$tail"
    }

    /**
     * Simulate CR (\r) behavior: when a line contains \r (without \n),
     * the text after \r overwrites from the beginning of the line.
     * Each \r resets the cursor to position 0, so only the last segment's
     * content (up to its length) is visible.
     */
    private fun foldCarriageReturns(text: String): String {
        val lines = text.split('\n')
        val result = StringBuilder()

        for ((index, line) in lines.withIndex()) {
            if (index > 0) result.append('\n')

            if ('\r' !in line) {
                result.append(line)
                continue
            }

            // [T-cr-fold-cursor] True terminal semantics: each \r resets the
            // cursor to column 0 and the following segment OVERWRITES the
            // buffer in place — "AAAA\rBB" leaves "BBAA" (the tail beyond the
            // overwrite survives). The old code kept only the last non-empty
            // segment, silently deleting the surviving tail — the full-suite
            // gate caught it via the "AAAA\rBB" case. Simulate the buffer
            // exactly: segments write char-by-char at position i.
            val segments = line.split('\r')
            val buf = StringBuilder()
            for (seg in segments) {
                for (i in seg.indices) {
                    if (i < buf.length) buf.setCharAt(i, seg[i]) else buf.append(seg[i])
                }
            }
            result.append(buf)
        }

        return result.toString()
    }
}
