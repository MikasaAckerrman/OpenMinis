package com.openminis.app.provider.openai

import com.openminis.app.provider.safeOptString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [W3-D1] Seam tests for the native SSE fast path.
 *
 * The vector list below is the single stored copy of a cross-language
 * contract: each line is a wire payload and the record hex the Rust scanner
 * emits for it. `cargo test` (rustcore CI job) fails if the hex drifts from
 * the scanner; this test fails if the hex decodes to anything other than
 * what org.json keeps of the same payload. Regenerate the hex after a
 * deliberate change:
 *
 *   cargo test regenerate_kotlin_vectors -- --ignored --nocapture
 *
 * (from src/native/miniscore), then paste the printed block here.
 */
class SseNativeTest {

    private class V(val payload: String, val recordHex: String)

    private val VECTORS = listOf(
        V("""{"id":"chatcmpl-1","object":"chat.completion.chunk","created":1700000000,"model":"m","system_fingerprint":"fp","choices":[{"index":0,"delta":{"role":"assistant","content":"Hi"},"logprobs":null,"finish_reason":null}]}""", "010401000000010501000000040200000002040100000003010200000048690700"),
        V("""{"choices":[{"delta":{"content":null,"reasoning_content":"","reasoning":"think"},"finish_reason":null}]}""", "010401000000010501000000040200000002040300000003000401000000000501050000007468696e6b0700"),
        V("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"file_read","arguments":""}}]},"finish_reason":null}]}""", "010401000000010501000000040200000002040100000006050100000004030000000902000000000a010600000063616c6c5f310b04020000000c010900000066696c655f726561640d01000000000700"),
        V("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":null,"type":"function","function":{"arguments":"{\"pa"}}]},"finish_reason":null}]}""", "010401000000010501000000040200000002040100000006050100000004030000000902000000000a000b04010000000d01040000007b2270610700"),
        V("""{"choices":[{"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call_a","type":"function","function":{"name":"a","arguments":"{}"}},{"index":1,"id":"call_b","type":"function","function":{"name":"b","arguments":"["}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15,"completion_tokens_details":{"reasoning_tokens":4}}}""", "010402000000010501000000040200000002040100000006050200000004030000000902000000000a010600000063616c6c5f610b04020000000c0101000000610d01020000007b7d04030000000902010000000a010600000063616c6c5f620b04020000000c0101000000620d01010000005b07010a000000746f6f6c5f63616c6c7308036f0000007b2270726f6d70745f746f6b656e73223a31302c22636f6d706c6574696f6e5f746f6b656e73223a352c22746f74616c5f746f6b656e73223a31352c22636f6d706c6574696f6e5f746f6b656e735f64657461696c73223a7b22726561736f6e696e675f746f6b656e73223a347d7d"),
        V("""{"id":"gen-1","provider":"OpenAI","model":"openai/gpt-4o-mini","choices":[{"index":0,"delta":{"content":"a"},"finish_reason":null}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""", "010402000000010501000000040200000002040100000003010100000061070008033a0000007b2270726f6d70745f746f6b656e73223a312c22636f6d706c6574696f6e5f746f6b656e73223a312c22746f74616c5f746f6b656e73223a327d"),
        V("""{"choices":[{"delta":null,"finish_reason":"length"}]}""", "010401000000010501000000040200000002000701060000006c656e677468"),
        V("""{"choices":[],"usage":{"total_tokens":1}}""", "0104020000000105000000000803120000007b22746f74616c5f746f6b656e73223a317d"),
        V("""{"choices":[{"delta":{"content":"a\nb\"q\\slash 😀 \u00e9 \/ \uD83D\uDE00"}}]}""", "010401000000010501000000040100000002040100000003011a000000610a6222715c736c61736820f09f988020c3a9202f20f09f9880"),
        V("""{"choices":[{"index":0,"delta":{"content":"first"}},{"index":1,"delta":{"content":"second"}}]}""", "01040100000001050100000004010000000204010000000301050000006669727374"),
        V("""{ "choices" : [ { "delta" : { "content" : "x" } , "finish_reason" : "stop" } ] }""", "01040100000001050100000004020000000204010000000301010000007807010400000073746f70"),
        V("""{"choices":[{"delta":{"tool_calls":[{"index":3,"id":"c","type":"function","function":{"name":"n","arguments":"{\"k\":1}"}}]}}],"usage":null}""", "010402000000010501000000040100000002040100000006050100000004030000000902030000000a0101000000630b04020000000c01010000006e0d01070000007b226b223a317d0800"),
    )

    private fun String.hexToBytes(): ByteArray =
        ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun decode(v: V): JSONObject = SseNative.decodeRecord(v.recordHex.hexToBytes())

    /** The loop's reads on an event — the exact call sequence of OpenAIProvider's chat branch. */
    private fun reads(event: JSONObject): List<String> {
        val out = mutableListOf<String>()
        if (event.optJSONObject("error") != null) out += "error"
        val choices = event.optJSONArray("choices")
        if (choices != null && choices.length() > 0) {
            val choice = choices.getJSONObject(0)
            val delta = choice.optJSONObject("delta")
            delta?.let { d ->
                if (d.has("reasoning_content") || d.has("reasoning")) out += "reasoningField"
                out += "rc=" + d.safeOptString("reasoning_content", "").ifEmpty { d.safeOptString("reasoning", "") }
                out += "content=" + d.safeOptString("content", "")
            }
            delta?.optJSONArray("tool_calls")?.let { tcs ->
                for (i in 0 until tcs.length()) {
                    val tc = tcs.getJSONObject(i)
                    out += "idx=" + tc.optInt("index", 0) + " id=" + tc.safeOptString("id", "")
                    tc.optJSONObject("function")?.let { fn ->
                        out += "name=" + fn.safeOptString("name", "") + " args=" + fn.safeOptString("arguments", "")
                    }
                }
            }
            out += "finish=" + choice.safeOptString("finish_reason", "")
        }
        event.optJSONObject("usage")?.let { out += "usage=" + SseNative.canonical(it) }
        return out
    }

    // ---- the contract: Rust record ≡ org.json on the consumed surface ----

    @Test
    fun `rust records mirror exactly what org json keeps of the payload`() {
        for (v in VECTORS) {
            assertEquals(
                v.payload,
                SseNative.canonical(SseNative.prune(JSONObject(v.payload))),
                SseNative.canonical(decode(v)),
            )
        }
    }

    @Test
    fun `the loop reads the same values off either tree`() {
        for (v in VECTORS) {
            assertEquals(v.payload, reads(JSONObject(v.payload)), reads(decode(v)))
        }
    }

    @Test
    fun `decode keeps null string int and raw apart`() {
        // content: null → present and null; the loop's safeOptString gives the fallback
        val d = decode(VECTORS[1]).getJSONArray("choices").getJSONObject(0).getJSONObject("delta")
        assertTrue(d.has("content"))
        assertTrue(d.isNull("content"))
        assertEquals("fallback", d.safeOptString("content", "fallback"))
        assertEquals("", d.safeOptString("content", ""))
        assertEquals("", d.safeOptString("reasoning_content", "fallback"))
        assertEquals("think", d.safeOptString("reasoning", "fallback"))

        // index: an int; id: a string
        val tc = decode(VECTORS[2]).getJSONArray("choices").getJSONObject(0)
            .getJSONObject("delta").getJSONArray("tool_calls").getJSONObject(0)
        assertEquals(0, tc.optInt("index", -1))
        assertEquals("call_1", tc.safeOptString("id", ""))
        assertEquals("file_read", tc.getJSONObject("function").safeOptString("name", ""))

        // usage: a real object, parsed from its verbatim wire text
        val usage = decode(VECTORS[4]).getJSONObject("usage")
        assertEquals(15, usage.getInt("total_tokens"))
        assertEquals(4, usage.getJSONObject("completion_tokens_details").getInt("reasoning_tokens"))

        // usage: null → the loop's optJSONObject sees nothing, exactly as with org.json
        val nullUsage = decode(VECTORS[11])
        assertTrue(nullUsage.has("usage"))
        assertTrue(nullUsage.isNull("usage"))
        assertNull(nullUsage.optJSONObject("usage"))
    }

    // ---- decoder robustness: the record is trusted input, still never trusted ----

    @Test
    fun `every proper prefix of a record is rejected`() {
        for (v in VECTORS) {
            val bytes = v.recordHex.hexToBytes()
            for (n in 0 until bytes.size) {
                try {
                    SseNative.decodeRecord(bytes.copyOf(n))
                    fail("prefix of length $n decoded for ${v.payload}")
                } catch (_: Exception) {
                    // expected
                }
            }
        }
    }

    @Test
    fun `foreign format tags keys and lengths are rejected`() {
        fun le(n: Int) = byteArrayOf(n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte())
        val head = byteArrayOf(0x01, 0x04)
        val good = VECTORS[0].recordHex.hexToBytes()
        fun rejects(bytes: ByteArray, why: String) {
            try {
                SseNative.decodeRecord(bytes)
                fail(why)
            } catch (_: Exception) {
                // expected
            }
        }
        rejects(ByteArray(0), "empty record")
        rejects(good.copyOf().also { it[0] = 0x02 }, "foreign format")
        rejects(good.copyOf().also { it[1] = 0x05 }, "root is not an object")
        rejects(good.copyOf().also { it[7] = 0x04 }, "choices carried as an object")
        rejects(good + byteArrayOf(0), "a trailing byte")
        rejects(head + le(1) + byteArrayOf(3, 0), "a key that has no business at the root")
        rejects(head + le(2) + byteArrayOf(1, 0, 1, 0), "a key twice in one object")
        rejects(head + le(3), "more members than the root has keys")
        rejects(head + le(-1), "a negative member count")
        rejects(head + le(1) + byteArrayOf(8, 0x03) + le(-1), "a negative length")
        rejects(head + le(1) + byteArrayOf(8, 0x03) + le(2) + " 1".toByteArray(), "usage text is not an object")
        rejects(head + le(1) + byteArrayOf(8, 0x03) + le(4) + "{} x".toByteArray(), "junk after the usage object")
        rejects(head + le(1) + byteArrayOf(1, 0x05) + le(1) + byteArrayOf(0x01), "an array element that is not an object")
        rejects(head + le(1) + byteArrayOf(8, 0x01) + le(1) + byteArrayOf(0x7b), "usage carried as a string")
        rejects(byteArrayOf(0x01, 0x7f), "unknown root tag")
    }

    // ---- shadow oracle ----

    @Test
    fun `prune keeps only what the loop reads`() {
        val full = JSONObject("""{"id":"x","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"role":"assistant","content":"Hi","other":[1]},"logprobs":{"content":[]},"finish_reason":null},{"delta":{"content":"tail"}}],"usage":{"total_tokens":1}}""")
        val minimal = JSONObject("""{"choices":[{"delta":{"content":"Hi"},"finish_reason":null}],"usage":{"total_tokens":1}}""")
        assertEquals(SseNative.canonical(SseNative.prune(minimal)), SseNative.canonical(SseNative.prune(full)))

        // a key the loop cannot read INTO still keeps its presence (the
        // record has it too); everything else falls away whatever it carries
        assertEquals("""{"choices":[]}""", SseNative.canonical(SseNative.prune(JSONObject("""{"choices":[],"x":{"delta":{"content":"a"}},"error":{"code":1}}"""))))
        assertEquals("{}", SseNative.canonical(SseNative.prune(JSONObject("""{"x":{"delta":{"content":"a"}},"error":{"code":1}}"""))))
        assertEquals("""{"choices":null,"usage":null}""", SseNative.canonical(SseNative.prune(JSONObject("""{"choices":null,"usage":null,"id":"x"}"""))))
        assertEquals("""{"choices":[{"delta":null,"finish_reason":null}]}""", SseNative.canonical(SseNative.prune(JSONObject("""{"choices":[{"delta":null,"tool_calls":null,"finish_reason":null}]}"""))))
        assertEquals("""{"choices":[{"delta":{"tool_calls":null},"finish_reason":null}]}""", SseNative.canonical(SseNative.prune(JSONObject("""{"choices":[{"delta":{"tool_calls":null},"finish_reason":null}]}"""))))
        assertEquals("""{"choices":[{"delta":{"tool_calls":[{"function":null,"id":null,"index":0}]}}]}""", SseNative.canonical(SseNative.prune(JSONObject("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":null,"function":null,"type":"function"}]}}]}"""))))

        // null stays "present and null": the loop asks has() on the reasoning keys
        val present = JSONObject("""{"choices":[{"delta":{"reasoning_content":null}}]}""")
        assertEquals("""{"choices":[{"delta":{"reasoning_content":null}}]}""", SseNative.canonical(SseNative.prune(present)))
    }

    @Test
    fun `same surface is order blind and escape exact`() {
        val a = JSONObject("""{"choices":[{"delta":{"content":"a","tool_calls":[{"index":0,"id":"c","function":{"name":"n","arguments":"{\"k\":1}"}}]},"finish_reason":"stop"}]}""")
        val b = JSONObject("""{"choices":[{"finish_reason":"stop","delta":{"tool_calls":[{"function":{"arguments":"{\"k\":1}","name":"n"},"id":"c","index":0}],"content":"a"}}]}""")
        assertTrue(SseNative.sameSurface(a, b))
        // a raw-escaped arguments chunk is another string, not another spelling
        val c = JSONObject("""{"choices":[{"delta":{"tool_calls":[{"function":{"arguments":"{\\\"k\\\":1}"}}]}}]}""")
        assertFalse(SseNative.sameSurface(a, c))
        // null and absent differ exactly where the loop asks has()
        val d = JSONObject("""{"choices":[{"delta":{"reasoning_content":null,"content":"a"}}]}""")
        val e = JSONObject("""{"choices":[{"delta":{"content":"a"}}]}""")
        assertFalse(SseNative.sameSurface(d, e))
        // what the loop never reads is invisible to the oracle
        val f = JSONObject("""{"id":"other","model":"m2","choices":[{"index":7,"logprobs":null,"delta":{"role":"user","content":"a"}}],"x":[1,2,3]}""")
        assertTrue(SseNative.sameSurface(e, f))
        // what it does read is not
        assertFalse(SseNative.sameSurface(e, a))
        assertFalse(SseNative.sameSurface(e, JSONObject("""{"choices":[{"delta":{"content":"a"}}],"usage":{"total_tokens":3}}""")))
    }

    // ---- the gate ----

    @Test
    fun `gate parses deny by default`() {
        assertEquals(SseNative.Mode.ON, SseNative.parseMode("on"))
        assertEquals(SseNative.Mode.SHADOW, SseNative.parseMode(" Shadow\n"))
        assertEquals(SseNative.Mode.OFF, SseNative.parseMode("off"))
        assertEquals(SseNative.Mode.OFF, SseNative.parseMode("o"))
        assertEquals(SseNative.Mode.OFF, SseNative.parseMode("yes"))
        assertEquals(SseNative.Mode.OFF, SseNative.parseMode(""))
        assertEquals(SseNative.Mode.OFF, SseNative.parseMode(null))
    }

    @Test
    fun `gate resets on upgrade`() {
        assertFalse(SseNative.mustResetOnUpgrade(120, 120))
        assertTrue(SseNative.mustResetOnUpgrade(119, 120))
        assertTrue(SseNative.mustResetOnUpgrade(121, 120))
        assertTrue(SseNative.mustResetOnUpgrade(Int.MIN_VALUE, 120))
    }

    @Test
    fun `bookkeeping is the same whichever way the gate is set`() {
        val v = VECTORS[0]
        val hex = v.recordHex.hexToBytes()
        fun content(tree: JSONObject?) = tree
            ?.getJSONArray("choices")?.getJSONObject(0)?.getJSONObject("delta")?.getString("content")

        // off: no stats, nothing happens at all
        assertNull(SseNative.parseWith(v.payload, null) { hex })

        // on + record: the native tree feeds the loop, org.json is not needed
        val on = SseNative.Stats(SseNative.Mode.ON)
        val onResolved = SseNative.parseWith(v.payload, on) { hex }
        assertNotNull(onResolved)
        assertEquals("Hi", content(onResolved!!.event))
        assertNull(onResolved.shadow)
        assertEquals(1, on.events)
        assertEquals(1, on.hits)
        assertEquals(0, on.fallbacks)
        assertEquals(v.payload.length.toLong(), on.chars)
        assertEquals(0L, on.orgJsonNs)
        // an on-state stream never times org.json: the parse it skips costs nothing
        assertEquals("Hi", content(SseNative.legacy(v.payload, on)))
        assertEquals(0L, on.orgJsonNs)

        // shadow + record: org.json still drives, the native tree waits for the comparison
        val shadow = SseNative.Stats(SseNative.Mode.SHADOW)
        val shadowResolved = SseNative.parseWith(v.payload, shadow) { hex }
        assertNotNull(shadowResolved)
        assertNull(shadowResolved!!.event)
        assertEquals("Hi", content(shadowResolved.shadow))
        assertEquals(1, shadow.hits)
        shadowResolved.verify(SseNative.legacy(v.payload, shadow), shadow)
        assertEquals(0, shadow.mismatches)
        assertTrue(shadow.orgJsonNs > 0)
        // judged once per event, whatever the caller does
        shadowResolved.verify(JSONObject("""{"choices":[{"delta":{"content":"other"}}]}"""), shadow)
        shadowResolved.dropped(shadow)
        assertEquals(0, shadow.mismatches)
        assertEquals("Hi", content(SseNative.legacy(v.payload, on)))
        assertEquals(0L, on.orgJsonNs)

        // shadow: a native tree that tells another story is exactly one mismatch
        val wrong = SseNative.Stats(SseNative.Mode.SHADOW)
        val wrongResolved = SseNative.parseWith("ignored", wrong) { VECTORS[9].recordHex.hexToBytes() }!!
        wrongResolved.verify(JSONObject(VECTORS[10].payload), wrong)
        assertEquals(1, wrong.mismatches)

        // shadow: org.json refusing an event native had a tree for is a mismatch
        val dropped = SseNative.Stats(SseNative.Mode.SHADOW)
        SseNative.parseWith(v.payload, dropped) { hex }!!.dropped(dropped)
        assertEquals(1, dropped.mismatches)
        // with no native tree there is nothing to hold against it
        SseNative.parseWith("{}", SseNative.Stats(SseNative.Mode.SHADOW)) { null }?.dropped(dropped)
        assertEquals(1, dropped.mismatches)

        // the scanner delegates → the loop's org.json parse, counted
        val delegated = SseNative.Stats(SseNative.Mode.ON)
        assertNull(SseNative.parseWith("{}", delegated) { null })
        assertEquals(1, delegated.events)
        assertEquals(0, delegated.hits)
        assertEquals(1, delegated.fallbacks)
        assertEquals(1, delegated.rejected)

        // a record this decoder refuses → org.json, and it is not silent
        val corrupt = SseNative.Stats(SseNative.Mode.ON)
        assertNull(SseNative.parseWith(v.payload, corrupt) { byteArrayOf(0x01, 0x04, 1) })
        assertEquals(1, corrupt.corrupt)
        assertEquals(1, corrupt.fallbacks)
        assertEquals(0, corrupt.rejected)
        assertTrue(
            corrupt.summary().contains("mode=on events=1 hits=0 fallbacks=1(rejected=0 corrupt=1 bridge=0) mismatches=0")
        )

        // the bridge itself failing → org.json, counted apart
        val bridge = SseNative.Stats(SseNative.Mode.ON)
        assertNull(SseNative.parseWith(v.payload, bridge) { throw IllegalStateException("jni") })
        assertEquals(1, bridge.bridgeErrors)
        assertEquals(1, bridge.fallbacks)
        assertTrue(bridge.summary().contains("fallbacks=1(rejected=0 corrupt=0 bridge=1)"))
    }
}
