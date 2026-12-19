package com.openminis.app.offload

import com.openminis.app.data.TokenEstimator

/**
 * [P-32 / ZC-RT-021] Optional, capped persistent-memory section for a child
 * subagent. A custom agent opts in with `memory: true` in its frontmatter;
 * nothing is injected by default.
 *
 * ZCode's persistent-memory prompt/index is many kilobytes paid on EVERY
 * child request. This port keeps only the compact part: a short header and
 * one line per core-memory block, bounded by a token budget measured with
 * the shared [TokenEstimator] (3.5 chars/token), so the cost is measurable
 * and capped rather than open-ended.
 */
object SubagentMemoryPolicy {

    const val DEFAULT_MAX_TOKENS = 600
    const val MAX_BLOCKS = 8
    const val MAX_LABEL_CHARS = 80
    const val MAX_VALUE_CHARS = 400
    const val HEADER = "== SUBAGENT PERSISTENT MEMORY (optional, capped) =="

    fun buildSection(
        blocks: List<Pair<String, String>>,
        maxTokens: Int = DEFAULT_MAX_TOKENS,
    ): String {
        if (blocks.isEmpty() || maxTokens <= 0) return ""
        val lines = blocks.take(MAX_BLOCKS).mapNotNull { (label, value) ->
            val cleanLabel = label.trim().take(MAX_LABEL_CHARS)
            val cleanValue = value.trim().replace('\n', ' ').take(MAX_VALUE_CHARS)
            if (cleanLabel.isEmpty() && cleanValue.isEmpty()) null
            else "- $cleanLabel: $cleanValue"
        }
        val sb = StringBuilder(HEADER)
        var emitted = 0
        for (line in lines) {
            val candidate = sb.toString() + "\n" + line
            if (TokenEstimator.ofText(candidate) > maxTokens) {
                val marker = "\n… (memory capped at $maxTokens tokens)"
                if (emitted > 0 && TokenEstimator.ofText(sb.toString() + marker) <= maxTokens) {
                    sb.append(marker)
                }
                break
            }
            sb.append('\n').append(line)
            emitted++
        }
        return if (emitted == 0) "" else sb.toString()
    }

    /** Measured token cost of a built section. */
    fun measureTokens(section: String): Int = TokenEstimator.ofText(section)
}
