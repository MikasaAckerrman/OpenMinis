package com.openminis.app.provider.openai

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.nativecore.MinisCore
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * [W3-D1-body] Gate and record writer for the native request-body renderer
 * (miniscore R1 — `body.rs`, A2c record format).
 *
 * What the fast path is: instead of org.json building the FULL request tree
 * (header + one JSONObject per message) and `toString()`-ing it, Kotlin writes
 * a compact record stream for A2c and Rust renders the exact same openai-chat
 * JSON in one pass. The wire shapes are pinned by Rust golden tests; this
 * writer must reproduce the SAME decisions as `buildRequestBody`
 * (OpenAIProvider.kt:1644–2002) — echo rules, capChatToolCallId, tool_result
 * name, image parts order, and the cross-message tool_call_id dedupe
 * (OpenAIProvider.kt:2027–2074).
 *
 * The gate is a file, so it flips with no UI and no rebuild:
 *
 *   files/body_native  →  `off` | `shadow` | `on`    (read once per start)
 *
 *   off     default and anything the file does not spell out. [newStats]
 *           returns null and the provider never touches the writer.
 *   shadow  org.json drives (behaviour is EXACTLY the off state) while the
 *           record streams are also built and rendered natively; the caller
 *           compares both bodies byte-for-byte and logs one line per request.
 *   on      the native bytes become the request body (the org.json body is
 *           still built for the debug logs until a later slice removes it).
 *
 * [T-swap-flag-cross-build] Like the SSE flag, this one is stamped with the
 * versionCode it was armed on and reset to OFF when the app is upgraded — an
 * experiment must not outlive its build.
 *
 * Stats are plain fields: one [Stats] belongs to one request.
 */
internal object BodyNative {

    private const val TAG = "BodyNative"
    private const val FLAG_FILE = "body_native"
    private const val STAMP_FILE = "body_native.vc"

    // Header record kinds (must match body.rs).
    private const val HEADER_VERBATIM = 10

    // Message roles (body.rs).
    private const val ROLE_SYSTEM = 0
    private const val ROLE_USER = 1
    private const val ROLE_ASSISTANT = 2
    private const val ROLE_TOOL = 3

    // Assistant flags (body.rs).
    private const val AS_CONTENT = 1
    private const val AS_REASONING = 2
    private const val AS_TOOL_CALLS = 4

    // User content modes (body.rs).
    private const val USER_STRING = 0
    private const val USER_PARTS = 1
    private const val PART_TEXT = 0
    private const val PART_IMAGE_URL = 1

    /** iOS-parity literal for a vision-less target model (buildRequestBody T264). */
    private const val IMAGE_UNSUPPORTED = "[Image attached but this model does not support vision input]"

    enum class Mode { OFF, SHADOW, ON }

    @Volatile
    private var mode: Mode = Mode.OFF

    // ---- gate ----

    fun init(context: Context) {
        try {
            val dir = context.filesDir
            val flag = File(dir, FLAG_FILE)
            val stamp = File(dir, STAMP_FILE)
            val stored = runCatching { stamp.readText().trim().toInt() }.getOrDefault(Int.MIN_VALUE)
            val current = currentVersionCode(context)
            if (current == Int.MIN_VALUE || mustResetOnUpgrade(stored, current)) {
                // Upgrade (or unknown build): never let an experiment outlive it.
                if (flag.exists()) flag.writeText("off")
                if (current != Int.MIN_VALUE) stamp.writeText(current.toString())
                mode = Mode.OFF
            } else {
                mode = parseMode(if (flag.exists()) flag.readText() else null)
                if (mode != Mode.OFF) stamp.writeText(current.toString())
            }
        } catch (e: Exception) {
            Log.w(TAG, "init failed: ${e.message}")
            mode = Mode.OFF
        }
        Log.i(TAG, "body_native mode=$mode available=${MinisCore.available}")
    }

    fun parseMode(raw: String?): Mode = when (raw?.trim()?.lowercase()) {
        "shadow" -> Mode.SHADOW
        "on" -> Mode.ON
        else -> Mode.OFF
    }

    fun mustResetOnUpgrade(storedArmedAt: Int, currentVersionCode: Int): Boolean =
        storedArmedAt != currentVersionCode

    private fun currentVersionCode(context: Context): Int = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        // [review-F2] longVersionCode is API 28, minSdk is 26: calling it on
        // Android 8.0/8.1 throws NoSuchMethodError — an Error, so the
        // catch (Exception) in init would not save the app. versionCode is an
        // Int and covers every supported API (same pattern as SseNative).
        @Suppress("DEPRECATION")
        info.versionCode
    } catch (_: PackageManager.NameNotFoundException) {
        Int.MIN_VALUE
    }

    fun newStats(): Stats? {
        if (mode == Mode.OFF || !MinisCore.available) return null
        return Stats(mode)
    }

    /**
     * True when `mergeChatExtraBody` will actually touch the body for this
     * request (GH#72 passthrough). The merge appends user keys AFTER
     * `messages` and can overwrite header values in place, so the native
     * header snapshot stops being the truth — the native path is skipped
     * entirely and the legacy org.json body stands alone.
     */
    fun passthroughApplies(
        chatExtraBody: Map<String, Any?>,
        isOAuth: Boolean,
        forceChatCompletions: Boolean,
    ): Boolean = chatExtraBody.isNotEmpty() && !(isOAuth && !forceChatCompletions)

    class Stats internal constructor(val mode: Mode) {
        var requests = 0
        var rendered = 0
        var equal = 0
        var mismatched = 0
        var unsupported = 0
        /** [review-F6] Passthrough requests the native path is not allowed to touch. */
        var skipped = 0
        var nativeNs = 0L
        var legacyNs = 0L
    }

    // ---- record streams ----

    class Encoded(val header: ByteArray, val messages: ByteArray)

    /**
     * Build the A2c record streams for [messages] exactly as `buildRequestBody`
     * would emit them. Returns null for shapes the record format cannot carry
     * (legacy top-level images / audio, legacy tool-role rows, unknown roles) —
     * the caller then keeps the legacy org.json path entirely.
     *
     * [headerMembers] is `body.toString()` at the point BEFORE `messages` was
     * put, without the outer braces (kind 10 rides verbatim). The caller must
     * guarantee `chatExtraBody` has no `messages` key (otherwise the header
     * would be overridden and the shadow compare would diverge).
     */
    fun encode(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        headerMembers: String,
        echoReasoning: Boolean,
        placeholderAllowed: Boolean,
        supportsImages: Boolean,
        legacyImagePartsNonEmpty: Boolean,
        capId: (String) -> String,
        wireImage: (ByteArray, String) -> Pair<String, String>,
    ): Encoded? {
        val lastUserIndex = messages.indexOfLast { it.role == LLMMessage.Role.USER }

        // Pass 1 — plan the rename maps for the cross-message dedupe
        // (OpenAIProvider.globallyDedupeToolCallIds) and count the records.
        val finalId = java.util.IdentityHashMap<AgentContentPart, String>()
        val seen = HashMap<String, Int>()
        val pending = HashMap<String, String>()
        var count = if (systemPrompt != null) 1 else 0
        for ((index, msg) in messages.withIndex()) {
            if (msg.contentParts.isNotEmpty()) {
                when (msg.role) {
                    LLMMessage.Role.ASSISTANT -> {
                        count += 1
                        for (p in msg.contentParts) {
                            if (p !is AgentContentPart.ToolUse) continue
                            val raw = capId(p.id)
                            // globallyDedupeToolCallIds skips an empty id —
                            // it neither claims a suffix nor renames.
                            if (raw.isEmpty()) {
                                finalId[p] = raw
                                continue
                            }
                            val used = seen[raw] ?: 0
                            val fin = if (used == 0) {
                                seen[raw] = 1
                                raw
                            } else {
                                val next = used + 1
                                seen[raw] = next
                                "$raw-$next"
                            }
                            pending[raw] = fin
                            finalId[p] = fin
                        }
                    }
                    LLMMessage.Role.USER -> {
                        val toolResults = msg.contentParts.filterIsInstance<AgentContentPart.ToolResult>()
                        val texts = msg.contentParts.filterIsInstance<AgentContentPart.Text>()
                        val images = msg.contentParts.filterIsInstance<AgentContentPart.ImageData>()
                        count += toolResults.size
                        if (images.isNotEmpty() || texts.isNotEmpty()) count += 1
                        for (tr in toolResults) {
                            val raw = capId(tr.id)
                            finalId[tr] = pending[raw] ?: raw
                        }
                    }
                    else -> Unit // the wire loop emits NOTHING for these roles
                }
            } else {
                // Legacy branch: top-level images/audio are NOT representable.
                if (msg.audioParts.isNotEmpty()) return null
                val attachTopLevelImages = index == lastUserIndex &&
                    msg.role == LLMMessage.Role.USER && legacyImagePartsNonEmpty
                if (attachTopLevelImages) return null
                when (msg.role) {
                    LLMMessage.Role.USER, LLMMessage.Role.ASSISTANT -> count += 1
                    else -> return null // legacy tool row carries no tool_call_id
                }
            }
        }

        // Pass 2 — write the records.
        val header = ByteArrayOutputStream(64)
        header.u32(1)
        header.u8(HEADER_VERBATIM)
        header.putBytes(headerMembers.toByteArray(Charsets.UTF_8))

        val out = ByteArrayOutputStream(1 shl 16)
        out.u32(count)
        if (systemPrompt != null) {
            out.u8(ROLE_SYSTEM)
            out.str(systemPrompt)
        }
        for ((index, msg) in messages.withIndex()) {
            if (msg.contentParts.isNotEmpty()) {
                when (msg.role) {
                    LLMMessage.Role.ASSISTANT -> {
                        val texts = msg.contentParts.filterIsInstance<AgentContentPart.Text>()
                        val toolUses = msg.contentParts.filterIsInstance<AgentContentPart.ToolUse>()
                        val reasoning = if (!echoReasoning) {
                            null
                        } else {
                            msg.reasoningContent ?: if (placeholderAllowed) "" else null
                        }
                        var flags = 0
                        if (texts.isNotEmpty()) flags = flags or AS_CONTENT
                        if (reasoning != null) flags = flags or AS_REASONING
                        if (toolUses.isNotEmpty()) flags = flags or AS_TOOL_CALLS
                        out.u8(ROLE_ASSISTANT)
                        out.u8(flags)
                        // Key order mirrors the wire: reasoning_content, content, tool_calls.
                        if (reasoning != null) out.str(reasoning)
                        if (texts.isNotEmpty()) out.str(texts.joinToString("") { it.text })
                        if (toolUses.isNotEmpty()) {
                            out.u16(toolUses.size)
                            for (tu in toolUses) {
                                out.str(finalId[tu] ?: capId(tu.id))
                                out.str(tu.name)
                                out.str(tu.input.toString())
                            }
                        }
                    }
                    LLMMessage.Role.USER -> {
                        val toolResults = msg.contentParts.filterIsInstance<AgentContentPart.ToolResult>()
                        val texts = msg.contentParts.filterIsInstance<AgentContentPart.Text>()
                        val images = msg.contentParts.filterIsInstance<AgentContentPart.ImageData>()
                        for (tr in toolResults) {
                            out.u8(ROLE_TOOL)
                            out.str(finalId[tr] ?: capId(tr.id))
                            if (tr.name.isNotBlank()) {
                                out.u8(1)
                                out.str(tr.name)
                            } else {
                                out.u8(0)
                            }
                            out.str(tr.content)
                        }
                        if (images.isNotEmpty() || texts.isNotEmpty()) {
                            out.u8(ROLE_USER)
                            if (images.isNotEmpty()) {
                                out.u8(USER_PARTS)
                                // Count text parts that survive the non-empty filter,
                                // plus every image (or its placeholder text part).
                                var parts = 0
                                for (part in msg.contentParts) {
                                    when (part) {
                                        is AgentContentPart.Text -> if (part.text.isNotEmpty()) parts += 1
                                        is AgentContentPart.ImageData -> parts += 1
                                        else -> Unit
                                    }
                                }
                                out.u16(parts)
                                for (part in msg.contentParts) {
                                    when (part) {
                                        is AgentContentPart.Text -> {
                                            if (part.text.isNotEmpty()) {
                                                out.u8(PART_TEXT)
                                                out.str(part.text)
                                            }
                                        }
                                        is AgentContentPart.ImageData -> {
                                            if (supportsImages) {
                                                val (safeMime, b64) = wireImage(part.data, part.mimeType)
                                                out.u8(PART_IMAGE_URL)
                                                out.rawStr("data:$safeMime;base64,$b64")
                                            } else {
                                                out.u8(PART_TEXT)
                                                out.str(IMAGE_UNSUPPORTED)
                                            }
                                        }
                                        else -> Unit
                                    }
                                }
                            } else {
                                out.u8(USER_STRING)
                                out.str(texts.joinToString("") { it.text })
                            }
                        }
                    }
                    else -> Unit // matches the wire: nothing emitted
                }
            } else {
                // Legacy plain-text branch (images/audio were refused in pass 1).
                val reasoning = if (echoReasoning && msg.role == LLMMessage.Role.ASSISTANT) {
                    msg.reasoningContent ?: if (placeholderAllowed) "" else null
                } else {
                    null
                }
                when (msg.role) {
                    LLMMessage.Role.ASSISTANT -> {
                        var flags = AS_CONTENT
                        if (reasoning != null) flags = flags or AS_REASONING
                        out.u8(ROLE_ASSISTANT)
                        out.u8(flags)
                        if (reasoning != null) out.str(reasoning)
                        out.str(msg.content)
                    }
                    LLMMessage.Role.USER -> {
                        out.u8(ROLE_USER)
                        out.u8(USER_STRING)
                        out.str(msg.content)
                    }
                    else -> return null
                }
            }
        }
        return Encoded(header.toByteArray(), out.toByteArray())
    }

    /** Render the body through JNI (null when the native side refuses the stream). */
    fun render(stats: Stats?, encoded: Encoded): ByteArray? {
        if (stats == null) return null
        val t0 = System.nanoTime()
        val bytes = MinisCore.renderBody(encoded.header, encoded.messages)
        val dt = System.nanoTime() - t0
        stats.requests += 1
        stats.nativeNs += dt
        if (bytes != null) stats.rendered += 1
        return bytes
    }

    /** Shadow verdict for one request: byte equality of native vs org.json. */
    fun compare(stats: Stats?, native: ByteArray?, legacy: ByteArray, legacyNs: Long) {
        if (stats == null) return
        stats.legacyNs += legacyNs
        if (native == null) {
            stats.unsupported += 1
            return
        }
        if (native.contentEquals(legacy)) stats.equal += 1 else {
            stats.mismatched += 1
            // One line per mismatch is enough to reproduce from a device log.
            Log.w(TAG, "misMATCH bytes native=${native.size} legacy=${legacy.size}")
        }
    }

    /**
     * [review-F6] A request the native path is DELIBERATELY not run on
     * (passthrough merge would rewrite the body after the header snapshot).
     * Counted apart from [Stats.unsupported], which must mean "the renderer
     * could not represent this shape" — the SHADOW acceptance reads it.
     */
    fun skip(stats: Stats?) {
        if (stats == null) return
        stats.skipped += 1
    }

    fun logSummary(stats: Stats?, model: String) {
        if (stats == null) return
        Log.i(
            TAG,
            "bodyNative mode=${stats.mode} model=$model requests=${stats.requests} " +
                "rendered=${stats.rendered} equal=${stats.equal} mismatched=${stats.mismatched} " +
                "unsupported=${stats.unsupported} skipped=${stats.skipped} " +
                "nativeUs=${stats.nativeNs / 1000} legacyUs=${stats.legacyNs / 1000}",
        )
    }

    // ---- byte sink (little-endian length prefixes, body.rs contract) ----

    private fun ByteArrayOutputStream.u8(v: Int) {
        write(v and 0xFF)
    }

    private fun ByteArrayOutputStream.u16(v: Int) {
        write(v and 0xFF)
        write((v ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.u32(v: Int) {
        write(v and 0xFF)
        write((v ushr 8) and 0xFF)
        write((v ushr 16) and 0xFF)
        write((v ushr 24) and 0xFF)
    }

    /** Length-prefixed UTF-8 (len u32, then bytes). */
    private fun ByteArrayOutputStream.str(s: String) {
        putBytes(s.toByteArray(Charsets.UTF_8))
    }

    /** Length-prefixed RAW payload (already JSON-safe: data URIs). */
    private fun ByteArrayOutputStream.rawStr(s: String) {
        putBytes(s.toByteArray(Charsets.UTF_8))
    }

    private fun ByteArrayOutputStream.putBytes(b: ByteArray) {
        u32(b.size)
        write(b, 0, b.size)
    }
}
