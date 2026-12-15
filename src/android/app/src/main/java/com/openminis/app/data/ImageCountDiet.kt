package com.openminis.app.data

import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage

/**
 * [P3-image-count-diet] Request-boundary COUNT diet for inline images.
 *
 * ## The gap this closes
 *
 * [ImageBudget.planRequestBudget] is a BYTE cap (25 MB per request): a long
 * browser/tool session can stay far under 25 MB while still re-sending ten or
 * twenty screenshots on every round — each one costs vision tokens on every
 * later request even though the model already described it. This module is
 * the count-side counterpart: only the newest [DEFAULT_KEEP_RECENT_IMAGES]
 * images ride the wire inline; older images become a text placeholder that
 * names the `linuxPath` where the bytes still live (`read_image` can re-fetch
 * them on demand), or a clear "re-attach" hint when no path was recorded.
 *
 * ## View, not mutation
 *
 * [view] is pure: it never mutates the input list, its messages, or their
 * content parts. When nothing needs eliding it returns the SAME list instance
 * (callers rely on that to avoid copying a large history for nothing); when
 * something is elided it returns a new list with copied parts only for the
 * touched messages. The session history / DB rows stay intact.
 *
 * ## Current message untouched
 *
 * The LAST message in the outbound list is the current step (the just-sent
 * user message or the freshest tool-result batch). Every image inside that
 * message is kept verbatim no matter how many it carries — the newest
 * screenshot is exactly what the model is being asked about. Images supplied
 * through the provider's top-level `imageParts` argument (current-turn user
 * attachments, appended to the last user message) are likewise never touched
 * and are passed as [currentImageCount] so they count against the keep budget.
 * If the current message alone exceeds the budget, all older history images
 * are replaced and the current ones still stay.
 *
 * ## Protocol invariants
 *
 *  - messages are never removed, reordered, or re-identified;
 *  - a [AgentContentPart.ImageData] part becomes a [AgentContentPart.Text]
 *    placeholder in the same slot;
 *  - a [AgentContentPart.ToolResult] keeps its id/name/isError and text (the
 *    placeholder is appended to `content`), losing `imageData` /
 *    `imageMimeType` / `imageLinuxPath` — tool_use ↔ tool_result pairing is
 *    untouched.
 *
 * ## Gate and modes
 *
 * `files/context_image_diet` = `off` | `shadow` | `on`
 * ([ImageCountDietFlag]). `shadow` computes and logs the view but the legacy
 * list goes on the wire; `on` sends the view. Default off → byte-identical
 * request path.
 */
object ImageCountDiet {

    /**
     * Newest images kept inline on one request. The approved range is 3–5;
     * the upper bound is the default so a browser session keeps the live
     * working set while still bounding growth. Tests cover 3 and 5.
     */
    const val DEFAULT_KEEP_RECENT_IMAGES = 5

    /** First words of every placeholder this module writes. */
    const val MARKER_PREFIX = "[old image elided to fit the wire image-count diet"

    /** Armed by [ImageCountDietFlag] at process start. */
    @Volatile
    var mode: LiveDietMode = LiveDietMode.OFF

    /** Log seam: null -> AppLogger; tests install a recorder or a no-op. */
    @Volatile
    var sink: ((String) -> Unit)? = null

    data class View(
        /** Messages for the wire. Same size/order as input. */
        val messages: List<LLMMessage>,
        /** Inline images considered in the history plus current-turn imageParts. */
        val imagesTotal: Int,
        /** Inline images that ride the wire (total minus elided). */
        val imagesKept: Int,
        /** History images replaced by text placeholders in this view. */
        val imagesElided: Int,
        /** Images kept untouched in the current message (last message + imageParts). */
        val currentImagesKept: Int,
        /** Raw bytes of the replaced image parts. */
        val bytesElided: Int,
    ) {
        val mutated: Boolean get() = imagesElided > 0
    }

    /**
     * Build the outbound view. Pure: no clock, no I/O, no mutation.
     *
     * @param keepRecentImages total inline-image budget on the wire; the
     *   current message is always kept, even when it alone exceeds this.
     * @param currentImageCount images carried by the provider's top-level
     *   `imageParts` argument (appended to the last user message). They are
     *   untouched and count toward the keep budget.
     */
    fun view(
        messages: List<LLMMessage>,
        keepRecentImages: Int = DEFAULT_KEEP_RECENT_IMAGES,
        currentImageCount: Int = 0,
    ): View {
        val externalCurrent = currentImageCount.coerceAtLeast(0)
        val currentMsgIdx = messages.lastIndex
        val slots = ArrayList<Slot>()
        for ((mi, msg) in messages.withIndex()) {
            for ((pi, part) in msg.contentParts.withIndex()) {
                when (part) {
                    is AgentContentPart.ImageData -> slots.add(
                        Slot(
                            msgIdx = mi,
                            partIdx = pi,
                            bytes = part.data.size,
                            linuxPath = part.linuxPath,
                        ),
                    )
                    is AgentContentPart.ToolResult -> part.imageData?.let { data ->
                        slots.add(
                        Slot(
                            msgIdx = mi,
                            partIdx = pi,
                            bytes = data.size,
                            linuxPath = part.imageLinuxPath,
                        ),
                        )
                    }
                    else -> Unit
                }
            }
        }
        val currentProtected = slots.count { it.msgIdx == currentMsgIdx } + externalCurrent
        val total = slots.size + externalCurrent
        if (slots.isEmpty()) {
            return View(messages, total, total, 0, currentProtected, 0)
        }

        // Walk newest → oldest; the last message is protected. Older images
        // consume the remaining budget until it runs out, then become
        // placeholders. When the current message already exceeds the budget
        // every older image is elided (remaining = 0).
        val elide = BooleanArray(slots.size)
        var remaining = (keepRecentImages.coerceAtLeast(0) - currentProtected).coerceAtLeast(0)
        var elided = 0
        var bytesElided = 0
        for (i in slots.indices.reversed()) {
            val slot = slots[i]
            if (slot.msgIdx == currentMsgIdx) continue
            if (remaining > 0) {
                remaining -= 1
            } else {
                elide[i] = true
                elided += 1
                bytesElided += slot.bytes
            }
        }
        if (elided == 0) {
            return View(messages, total, total, 0, currentProtected, 0)
        }

        val edited = HashMap<Int, MutableList<AgentContentPart>>()
        for (i in slots.indices) {
            if (!elide[i]) continue
            val slot = slots[i]
            val parts = edited.getOrPut(slot.msgIdx) {
                messages[slot.msgIdx].contentParts.toMutableList()
            }
            val original = parts[slot.partIdx]
            val placeholder = placeholder(slot.linuxPath, slot.bytes)
            parts[slot.partIdx] = when (original) {
                is AgentContentPart.ImageData -> AgentContentPart.Text(placeholder)
                is AgentContentPart.ToolResult -> {
                    val content = if (original.content.isEmpty()) {
                        placeholder
                    } else {
                        original.content + "\n" + placeholder
                    }
                    original.copy(
                        content = content,
                        imageData = null,
                        imageMimeType = null,
                        // The path describes the imageData being removed; once
                        // elided the part no longer carries an image, so the
                        // field must not keep claiming one (P3 review minor).
                        imageLinuxPath = null,
                    )
                }
                else -> original // unreachable: slots only reference image parts
            }
        }
        val out = ArrayList<LLMMessage>(messages.size)
        for (i in messages.indices) {
            val parts = edited[i]
            out.add(if (parts == null) messages[i] else messages[i].copy(contentParts = parts))
        }
        return View(
            messages = out,
            imagesTotal = total,
            imagesKept = total - elided,
            imagesElided = elided,
            currentImagesKept = currentProtected,
            bytesElided = bytesElided,
        )
    }

    /**
     * Request-boundary gate used by every provider's body builder. Reads the
     * armed [mode]: OFF returns [messages] untouched; SHADOW logs and returns
     * the legacy list; ON returns the view. Idempotent for repeated calls
     * (placeholders contain no image bytes).
     *
     * [P5-context-native] The view itself comes from
     * [ContextNative.imageCountDietView]: context_native off → null → the
     * Kotlin `view` below; shadow → compares Kotlin vs Rust bytes and uses
     * Kotlin; on → decodes the Rust plan (null/failure falls back to Kotlin).
     * A context_native shadow gate alone (even with context_image_diet off)
     * still computes and compares once per provider request.
     */
    fun gate(
        messages: List<LLMMessage>,
        currentImageCount: Int = 0,
        keepRecentImages: Int = DEFAULT_KEEP_RECENT_IMAGES,
    ): List<LLMMessage> {
        val armed = mode
        val nativeShadow = ContextNative.mode == ContextNativeMode.SHADOW
        if (armed == LiveDietMode.OFF && !nativeShadow) return messages
        val v = ContextNative.imageCountDietView(
            messages, keepRecentImages, currentImageCount,
        ) ?: view(messages, keepRecentImages, currentImageCount)
        report(v, armed)
        return if (armed == LiveDietMode.ON) v.messages else messages
    }

    /** One log line per request that carries images when the gate is armed. */
    fun report(view: View, appliedMode: LiveDietMode) {
        if (appliedMode == LiveDietMode.OFF) return
        if (view.imagesTotal == 0) return
        val wire = if (appliedMode == LiveDietMode.ON) "dieted" else "legacy"
        val line = "[ImageDiet] mode=${appliedMode.name.lowercase()} wire=$wire " +
            "images=${view.imagesKept}/${view.imagesTotal} elided=${view.imagesElided} " +
            "current=${view.currentImagesKept} savedBytes=${view.bytesElided}"
        val recorder = sink
        if (recorder != null) {
            recorder(line)
        } else {
            com.openminis.app.logging.AppLogger.info("ImageCountDiet", line)
        }
    }

    /** The text the model sees instead of an older inline image. */
    internal fun placeholder(linuxPath: String?, bytes: Int): String {
        val kb = ((bytes + 1023) / 1024).coerceAtLeast(1)
        val path = linuxPath?.trim()?.takeIf { it.isNotEmpty() }
            ?.replace('\n', ' ')?.replace('\r', ' ')
        val where = if (path != null) {
            "; original at $path — re-fetch with `read_image $path` if needed"
        } else {
            "; original path unknown — re-attach the image if needed"
        }
        return "$MARKER_PREFIX — $kb KB inline image removed$where]"
    }

    private data class Slot(
        val msgIdx: Int,
        val partIdx: Int,
        val bytes: Int,
        val linuxPath: String?,
    )
}
