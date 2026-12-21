package com.openminis.app.data.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-23] Round-trip bytes for structured reasoning blocks. A signature,
 * redacted payload or opaque item must survive codec encode/decode verbatim —
 * re-deriving or trimming them would produce a provider 400 on the next turn.
 */
class ReasoningBlockCodecTest {

    @Test
    fun `thinking block preserves text and signature bytes`() {
        val block = ReasoningBlock.Thinking(
            text = "line one\nline two <&> \u00e9",
            signature = "sig-AB+/=_-09\nxyz",
            provider = ReasoningProviders.ANTHROPIC,
            modelId = "claude-haiku-4-5",
        )
        val decoded = ReasoningBlockCodec.decode(ReasoningBlockCodec.encode(listOf(block)))
        assertEquals(listOf(block), decoded)
        assertEquals(block.signature, (decoded.single() as ReasoningBlock.Thinking).signature)
    }

    @Test
    fun `redacted block preserves opaque base64 data`() {
        val data = "ErUBCkYIBRgCIkC+/=AbCdEf0123456789==\n"
        val block = ReasoningBlock.Redacted(
            data = data,
            provider = ReasoningProviders.ANTHROPIC,
            modelId = "claude-sonnet-4-6",
        )
        val decoded = ReasoningBlockCodec.decode(ReasoningBlockCodec.encode(listOf(block)))
        assertEquals(listOf(block), decoded)
        assertEquals(data, (decoded.single() as ReasoningBlock.Redacted).data)
    }

    @Test
    fun `opaque responses item keeps raw json strings and helpers`() {
        val raw =
            "{\"type\":\"reasoning\",\"id\":\"rs_abc\"," +
                "\"summary\":[{\"type\":\"summary_text\",\"text\":\"s\"}]," +
                "\"encrypted_content\":\"ENC+/=0123\"}"
        val block = ReasoningBlock.Opaque(
            rawJson = raw,
            provider = ReasoningProviders.OPENAI_RESPONSES,
            modelId = "gpt-5.5",
        )
        val encoded = ReasoningBlockCodec.encode(listOf(block))
        val decoded = ReasoningBlockCodec.decode(encoded).single() as ReasoningBlock.Opaque
        assertEquals(raw, decoded.rawJson)
        assertEquals("rs_abc", decoded.itemId())
        assertEquals("ENC+/=0123", decoded.encryptedContent())
        assertTrue(JSONObject(raw).similar(decoded.rawObject()))
        assertEquals("gpt-5.5", decoded.modelId)
    }

    @Test
    fun `decode ignores malformed and unknown entries`() {
        assertTrue(ReasoningBlockCodec.decode(null).isEmpty())
        assertTrue(ReasoningBlockCodec.decode("  ").isEmpty())
        assertTrue(ReasoningBlockCodec.decode("not-json").isEmpty())
        assertTrue(ReasoningBlockCodec.decode("""[{"kind":"unknown"},{"kind":"opaque","rawJson":""}]""").isEmpty())
    }

    @Test
    fun `thinking without signature round-trips as unsigned`() {
        val block = ReasoningBlock.Thinking(text = "plain")
        val decoded = ReasoningBlockCodec.decode(ReasoningBlockCodec.encode(listOf(block)))
        assertEquals(listOf(block), decoded)
        assertNull((decoded.single() as ReasoningBlock.Thinking).signature)
    }

    @Test
    fun `opaque rawObject returns null for invalid payload`() {
        val block = ReasoningBlock.Opaque(rawJson = "{broken")
        assertNull(block.rawObject())
        assertNull(block.itemId())
        assertNull(block.encryptedContent())
    }
}
