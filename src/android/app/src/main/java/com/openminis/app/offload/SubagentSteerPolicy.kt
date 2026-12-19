package com.openminis.app.offload

/**
 * [P-32 / ZC-RT-019] Minimal steering policy for a running background
 * subagent. Full ZCode park/SendMessage is deliberately NOT ported; this is
 * the bounded minimal contract: one-line messages, capped in count and size,
 * queued to the running child and reported in its delivered result.
 */
object SubagentSteerPolicy {

    const val MAX_STEER_CHARS = 1000
    const val MAX_QUEUED_STEERS = 3

    /** Refusal text, or null when [input] is a valid one-line steer. */
    fun validate(input: String): String? {
        val text = input.trim()
        return when {
            text.isEmpty() -> "steer: message must not be empty"
            text.contains('\n') || text.contains('\r') ->
                "steer: message must be a SINGLE line (no newlines)"
            text.length > MAX_STEER_CHARS ->
                "steer: message too long (${text.length} > $MAX_STEER_CHARS chars)"
            else -> null
        }
    }

    fun formatQueued(messages: List<String>): String {
        val clean = messages.map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_QUEUED_STEERS)
        if (clean.isEmpty()) return ""
        return "\n\n[steer note(s) queued while running]\n" +
            clean.joinToString("\n") { "- ${it.take(MAX_STEER_CHARS)}" }
    }
}
