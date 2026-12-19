package com.openminis.app.engine

/** [P-26][P-32] Which hook phase produced a feedback attachment. */
enum class HookFeedbackPhase { PRE, POST, STOP }

/**
 * [P-26] Hook feedback travels on its own channel / attachment — never
 * concatenated into the tool result text, so it cannot consume the tool
 * result budget or be compressed away with the tool output. The UI/model
 * contract (P-29) renders [text] separately; when [truncated] is true the
 * full hook message was bounded and [artifactPath] points to the stored copy
 * when an artifact store was supplied.
 */
data class HookFeedbackAttachment(
    val phase: HookFeedbackPhase,
    val action: HookEngine.Action,
    val text: String,
    val originalChars: Int = text.length,
    val truncated: Boolean = false,
    val artifactPath: String? = null,
)

/**
 * [P-26] RT-015 caps for the hook-feedback channel: at most 10 000 chars for
 * one message and 24 000 chars for all feedback on one call, with an optional
 * artifact store for the full text. Hook text never enters ToolExecutionResult.
 */
object HookFeedbackCap {
    const val MAX_SINGLE_CHARS = 10_000
    const val MAX_TOTAL_CHARS = 24_000

    fun single(
        text: String,
        phase: HookFeedbackPhase,
        action: HookEngine.Action = HookEngine.Action.WARN,
        store: ((String) -> String?)? = null,
        maxChars: Int = MAX_SINGLE_CHARS,
    ): HookFeedbackAttachment {
        val original = text.length
        if (maxChars <= 0 || original <= maxChars) {
            return HookFeedbackAttachment(phase, action, text, original)
        }
        val artifact = store?.invoke(text)?.takeIf { it.isNotBlank() }
        val marker = if (artifact != null) {
            "\n[hook feedback saved: $artifact ($original chars)]"
        } else {
            "\n…(truncated, ${original - maxChars} chars dropped)"
        }
        val keep = (maxChars - marker.length).coerceAtLeast(0)
        val preview = text.substring(0, safeCut(text, keep)) + marker
        return HookFeedbackAttachment(
            phase = phase,
            action = action,
            text = preview,
            originalChars = original,
            truncated = true,
            artifactPath = artifact,
        )
    }

    /** Cap a list both per message and in total; later items are bounded. */
    fun all(
        items: List<HookFeedbackAttachment>,
        store: ((String) -> String?)? = null,
    ): List<HookFeedbackAttachment> {
        var remaining = MAX_TOTAL_CHARS
        val out = ArrayList<HookFeedbackAttachment>(items.size)
        for (item in items) {
            if (remaining <= 0) break
            val one = if (item.text.length > MAX_SINGLE_CHARS) {
                single(item.text, item.phase, item.action, store)
                    .copy(originalChars = maxOf(item.originalChars, item.text.length))
            } else {
                item
            }
            if (one.text.length <= remaining) {
                out.add(one)
                remaining -= one.text.length
            } else {
                out.add(totalCapped(one, remaining))
                remaining = 0
            }
        }
        return out
    }

    private fun totalCapped(item: HookFeedbackAttachment, remaining: Int): HookFeedbackAttachment {
        val marker = "\n…(total hook feedback capped)"
        val keep = (remaining - marker.length).coerceAtLeast(0)
        val preview = item.text.substring(0, safeCut(item.text, keep)) + marker
        return item.copy(
            text = preview,
            truncated = true,
            originalChars = maxOf(item.originalChars, item.text.length),
        )
    }

    private fun safeCut(text: String, cut: Int): Int {
        var result = cut.coerceIn(0, text.length)
        if (result > 0 && result < text.length) {
            val insidePair = text[result - 1].isHighSurrogate() && text[result].isLowSurrogate()
            if (insidePair) result -= 1
        }
        return result
    }
}
