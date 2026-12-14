package com.openminis.app.provider.openai

import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [W3-D1-body] Seam tests for the native request-body renderer.
 *
 * The VECTORS below are the single stored copy of a cross-language contract:
 * each expected messages stream is exactly the input `body_tests.rs` feeds to
 * the Rust renderer and pins to wire JSON (`kotlin_vectors_render_to_the_pinned_wire_json`).
 * `cargo test` fails if the renderer drifts from those streams; this class
 * fails if [BodyNative.encode] drifts from what Kotlin is supposed to write.
 * Regenerate the hex after a deliberate change:
 *
 *   cargo test regenerate_body_kotlin_vectors -- --ignored --nocapture
 *
 * (from src/native/miniscore), then paste the printed block here.
 */
class BodyNativeTest {

    private val HEADER_EMPTY = "010000000a00000000"

    private class V(val name: String, val expected: String, val encode: () -> BodyNative.Encoded?)

    private fun String.hexToBytes(): ByteArray =
        ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private fun build(
        systemPrompt: String? = null,
        messages: List<LLMMessage> = emptyList(),
        echoReasoning: Boolean = false,
        placeholderAllowed: Boolean = false,
        supportsImages: Boolean = false,
        legacyImageParts: Boolean = false,
        capId: (String) -> String = { it },
        wire: (ByteArray, String) -> Pair<String, String> = { _, m -> m to "QkFTRTY0" },
    ): BodyNative.Encoded? = BodyNative.encode(
        messages = messages,
        systemPrompt = systemPrompt,
        headerMembers = "",
        echoReasoning = echoReasoning,
        placeholderAllowed = placeholderAllowed,
        supportsImages = supportsImages,
        legacyImagePartsNonEmpty = legacyImageParts,
        capId = capId,
        wireImage = wire,
    )

    private val VECTORS = listOf(
        V("empty", "00000000") { build() },

        V(
            "system_text",
            "01000000001a0000006c696e65310a6c696e653220227122205c706174680901656e64",
        ) {
            // must match the Rust vector's text byte-for-byte
            build(systemPrompt = "line1\nline2 \"q\" \\path\t\u0001end")
        },

        V(
            "user_parts",
            "010000000101020000040000006c6f6f6b011f000000646174613a696d6167652f6a7065673b6261736536342c516b465452545930",
        ) {
            build(
                messages = listOf(
                    LLMMessage(
                        role = LLMMessage.Role.USER,
                        content = "",
                        contentParts = listOf(
                            AgentContentPart.Text("look"),
                            AgentContentPart.ImageData(byteArrayOf(1, 2, 3), "image/jpeg"),
                        ),
                    ),
                ),
                supportsImages = true,
            )
        },

        V(
            "assistant_tool_calls",
            "010000000207070000007768792022782204000000646f6e6501000200000063310900000066696c655f726561640d0000007b2270617468223a222f61227d",
        ) {
            build(
                messages = listOf(
                    LLMMessage(
                        role = LLMMessage.Role.ASSISTANT,
                        content = "",
                        contentParts = listOf(
                            AgentContentPart.Text("done"),
                            AgentContentPart.ToolUse(
                                id = "c1",
                                name = "file_read",
                                input = JSONObject("""{"path":"/a"}"""),
                            ),
                        ),
                        reasoningContent = "why \"x\"",
                    ),
                ),
                echoReasoning = true,
                placeholderAllowed = true,
            )
        },

        V(
            "tool_rows",
            "020000000302000000633100020000006f6b03020000006332010d0000007368656c6c5f65786563757465040000006f75740a",
        ) {
            build(
                messages = listOf(
                    LLMMessage(
                        role = LLMMessage.Role.USER,
                        content = "",
                        contentParts = listOf(
                            AgentContentPart.ToolResult(id = "c1", name = "", content = "ok"),
                            AgentContentPart.ToolResult(id = "c2", name = "shell_execute", content = "out\n"),
                        ),
                    ),
                ),
            )
        },

        V(
            "mixed_legacy_assistant",
            "03000000000e000000596f7520617265204d696e69732e02010000000003020000006331000100000072",
        ) {
            build(
                systemPrompt = "You are Minis.",
                messages = listOf(
                    // legacy plain-text assistant with EMPTY content: the wire
                    // still carries content:""
                    LLMMessage(role = LLMMessage.Role.ASSISTANT, content = ""),
                    LLMMessage(
                        role = LLMMessage.Role.USER,
                        content = "",
                        contentParts = listOf(AgentContentPart.ToolResult("c1", "", "r")),
                    ),
                ),
            )
        },
    )

    // ---- the contract: Kotlin writes exactly the streams Rust renders ----

    @Test
    fun `encode writes the exact record streams the rust renderer pins`() {
        for (v in VECTORS) {
            val encoded = v.encode() ?: throw AssertionError("${v.name}: refused")
            assertEquals("${v.name}: header", HEADER_EMPTY, encoded.header.hex())
            assertEquals(v.name, v.expected, encoded.messages.hex())
        }
    }

    // ---- decisions the record format cannot carry keep the legacy path ----

    @Test
    fun `unrepresentable shapes are refused instead of approximated`() {
        // audio parts ride as a content ARRAY the v2 record has no kind for
        assertNull(
            build(
                messages = listOf(
                    LLMMessage(
                        role = LLMMessage.Role.USER,
                        content = "hi",
                        audioParts = listOf(LLMMessage.AudioPart("wav", "AAAA")),
                    ),
                ),
            ),
        )
        // legacy top-level images: the wire attaches them to the LAST user
        // message, so any request that HAS a user message refuses
        assertNull(
            build(
                messages = listOf(LLMMessage(role = LLMMessage.Role.USER, content = "hi")),
                legacyImageParts = true,
            ),
        )
        // …while a list with no USER at all has nothing to attach and stays
        // representable
        assertNotNull(
            build(
                messages = listOf(LLMMessage(role = LLMMessage.Role.ASSISTANT, content = "ok")),
                legacyImageParts = true,
            ),
        )
    }

    @Test
    fun `vision-less model turns an image into the ios parity placeholder`() {
        val encoded = build(
            messages = listOf(
                LLMMessage(
                    role = LLMMessage.Role.USER,
                    content = "",
                    contentParts = listOf(
                        AgentContentPart.ImageData(byteArrayOf(9), "image/png"),
                    ),
                ),
            ),
            supportsImages = false,
        )
        assertNotNull(encoded)
        assertTrue(
            "placeholder bytes are in the record stream",
            encoded!!.messages.containsSub(
                "[Image attached but this model does not support vision input]".toByteArray(),
            ),
        )
        // no data URI was written
        assertFalse(String(encoded.messages, Charsets.UTF_8).contains("data:image"))
    }

    private fun ByteArray.containsSub(needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        for (i in 0..size - needle.size) {
            var ok = true
            for (j in needle.indices) {
                if (this[i + j] != needle[j]) { ok = false; break }
            }
            if (ok) return true
        }
        return false
    }

    // ---- cross-message tool_call_id dedupe mirrors globallyDedupeToolCallIds ----

    /** Minimal reader for the v2 messages stream (little-endian). */
    private class Reader(private val b: ByteArray) {
        var p = 0
        fun u8(): Int = b[p++].toInt() and 0xFF
        fun u16(): Int = u8() or (u8() shl 8)
        fun u32(): Int = u8() or (u8() shl 8) or (u8() shl 16) or (u8() shl 24)
        fun str(): String {
            val n = u32()
            val s = b.copyOfRange(p, p + n).toString(Charsets.UTF_8)
            p += n
            return s
        }
    }

    private fun readIds(encoded: BodyNative.Encoded): List<String> {
        val r = Reader(encoded.messages)
        val out = mutableListOf<String>()
        val count = r.u32()
        repeat(count) {
            when (r.u8()) {
                2 -> { // assistant
                    val flags = r.u8()
                    if (flags and 2 != 0) r.str()
                    if (flags and 1 != 0) r.str()
                    if (flags and 4 != 0) {
                        repeat(r.u16()) {
                            out += r.str()
                            r.str() // name
                            r.str() // args
                        }
                    }
                }
                1 -> { // user
                    val mode = r.u8()
                    if (mode == 0) r.str() else repeat(r.u16()) {
                        if (r.u8() == 0) r.str() else r.str()
                    }
                }
                0 -> r.str() // system
                3 -> {
                    out += r.str() // tool: id first…
                    if (r.u8() == 1) r.str() // …optional name…
                    r.str() // …then content
                }
            }
        }
        return out
    }

    @Test
    fun `duplicate tool call ids get the same suffixes as the org json pass`() {
        fun assistant() = LLMMessage(
            role = LLMMessage.Role.ASSISTANT,
            content = "",
            contentParts = listOf(
                AgentContentPart.ToolUse("c1", "file_read", JSONObject("{}")),
            ),
        )
        fun reply() = LLMMessage(
            role = LLMMessage.Role.USER,
            content = "",
            contentParts = listOf(AgentContentPart.ToolResult("c1", "", "r")),
        )
        val encoded = build(messages = listOf(assistant(), reply(), assistant(), reply()))!!
        // first claim keeps the raw id; the reply picks the latest rename —
        // exactly globallyDedupeToolCallIds' seen / renameForPendingResults
        assertEquals(listOf("c1", "c1", "c1-2", "c1-2"), readIds(encoded))
    }

    @Test
    fun `empty tool ids are left alone by the dedupe like the org json pass`() {
        fun assistant() = LLMMessage(
            role = LLMMessage.Role.ASSISTANT,
            content = "",
            contentParts = listOf(AgentContentPart.ToolUse("", "t", JSONObject("{}"))),
        )
        fun reply() = LLMMessage(
            role = LLMMessage.Role.USER,
            content = "",
            contentParts = listOf(AgentContentPart.ToolResult("", "", "r")),
        )
        // globallyDedupeToolCallIds skips an empty id entirely: no claim, no
        // suffix — the second empty id must NOT become "-2"
        val encoded = build(messages = listOf(assistant(), reply(), assistant(), reply()))!!
        assertEquals(listOf("", "", "", ""), readIds(encoded))
    }

    @Test
    fun `cap is applied before dedupe exactly once per id`() {
        val long = "x".repeat(90)
        val encoded = build(
            messages = listOf(
                LLMMessage(
                    role = LLMMessage.Role.ASSISTANT,
                    content = "",
                    contentParts = listOf(AgentContentPart.ToolUse(long, "t", JSONObject("{}"))),
                ),
                LLMMessage(
                    role = LLMMessage.Role.USER,
                    content = "",
                    contentParts = listOf(AgentContentPart.ToolResult(long, "", "r")),
                ),
            ),
            capId = { "cap_" + it.length },
        )!!
        // capId ran on both the tool_call and the reply → both become cap_90
        assertEquals(listOf("cap_90", "cap_90"), readIds(encoded))
    }

    // ---- the gate ----

    @Test
    fun `gate parses deny by default`() {
        assertEquals(BodyNative.Mode.ON, BodyNative.parseMode("on"))
        assertEquals(BodyNative.Mode.SHADOW, BodyNative.parseMode(" Shadow\n"))
        assertEquals(BodyNative.Mode.OFF, BodyNative.parseMode("off"))
        assertEquals(BodyNative.Mode.OFF, BodyNative.parseMode("o"))
        assertEquals(BodyNative.Mode.OFF, BodyNative.parseMode(""))
        assertEquals(BodyNative.Mode.OFF, BodyNative.parseMode(null))
    }

    @Test
    fun `gate resets on upgrade`() {
        assertFalse(BodyNative.mustResetOnUpgrade(120, 120))
        assertTrue(BodyNative.mustResetOnUpgrade(119, 120))
        assertTrue(BodyNative.mustResetOnUpgrade(Int.MIN_VALUE, 120))
    }

    @Test
    fun `passthrough merge disables the native path only when it applies`() {
        val extra = mapOf<String, Any?>("top_k" to 5)
        // empty map → merge is a no-op → native path stands
        assertFalse(BodyNative.passthroughApplies(emptyMap(), isOAuth = false, forceChatCompletions = false))
        assertFalse(BodyNative.passthroughApplies(emptyMap(), isOAuth = true, forceChatCompletions = false))
        // non-empty, Codex OAuth exemption → merge skipped → native path stands
        assertFalse(BodyNative.passthroughApplies(extra, isOAuth = true, forceChatCompletions = false))
        // non-empty and the merge WILL run → keys land after messages / may
        // overwrite the header snapshot → legacy only
        assertTrue(BodyNative.passthroughApplies(extra, isOAuth = false, forceChatCompletions = false))
        assertTrue(BodyNative.passthroughApplies(extra, isOAuth = true, forceChatCompletions = true))
    }

    @Test
    fun `stats are absent on the jvm host and when the gate is off`() {
        // no libminiscore in unit tests, and the gate starts OFF — every
        // native branch in the provider must be skipped by null
        assertNull(BodyNative.newStats())
    }

    @Test
    fun `a deliberate passthrough skip is counted apart from unsupported`() {
        // [review-F6] SHADOW acceptance reads `unsupported` as "the renderer
        // could not represent this shape". A passthrough request never reached
        // the renderer on purpose and must not inflate that number.
        val stats = BodyNative.Stats(BodyNative.Mode.SHADOW)
        BodyNative.skip(stats)
        assertEquals(1, stats.skipped)
        assertEquals(0, stats.unsupported)

        BodyNative.compare(stats, native = null, legacy = ByteArray(0), legacyNs = 0)
        assertEquals(1, stats.unsupported)
    }
}
