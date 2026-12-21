package com.openminis.app.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-23] Debug request log redaction: only allowlisted headers survive,
 * request/response bodies become structural summaries and media/tokens never
 * appear in diagnostic previews.
 */
class RequestLogRedactionTest {
    private val fakeOpenAiKey = "sk-" + "abcdef0123456789abcdef"
    private val fakeAnthropicKey = "sk-ant-api03-" + "abcdef0123456789abcdef"

    @Test
    fun `sanitizeHeaders keeps only the request-owned allowlist and masks values`() {
        val headers = mapOf(
            "Authorization" to "Bearer $fakeOpenAiKey",
            "x-api-key" to fakeAnthropicKey,
            "Content-Type" to "application/json",
            "anthropic-version" to "2023-06-01",
            "x-request-id" to "req_123",
            "x-custom-secret" to "top-secret-value",
            "User-Agent" to "Minis/1.0",
        )
        val out = RequestLogRedaction.sanitizeHeaders(headers)
        assertEquals(setOf("content-type", "anthropic-version", "x-request-id", "user-agent"), out.keys)
        assertFalse(out.keys.any { it.contains("auth") || it.contains("api-key") || it.contains("secret") })
        assertEquals("application/json", out["content-type"])
        assertEquals("2023-06-01", out["anthropic-version"])
        assertEquals("req_123", out["x-request-id"])
        assertEquals("Minis/1.0", out["user-agent"])
    }

    @Test
    fun `sanitizeHeaders ignores empty and blank header maps`() {
        assertTrue(RequestLogRedaction.sanitizeHeaders(emptyMap()).isEmpty())
    }

    @Test
    fun `summarizeRequestBody strips messages media and tool payloads`() {
        val body = """
            {
              "model": "claude-haiku-4-5",
              "stream": true,
              "system": "secret system prompt",
              "messages": [
                {"role":"user","content":[{"type":"text","text":"private prompt"},
                  {"type":"image","source":{"type":"base64","media_type":"image/png",
                    "data":"QUJDREVGR0hJSktMTU5PUA=="}}]}
              ],
              "input": [
                {"type":"function_call_output","output":"private tool output"}
              ],
              "tools": [{"name":"read_file","description":"reads"}]
            }
        """.trimIndent()
        val summary = org.json.JSONObject(RequestLogRedaction.summarizeRequestBody(body))
        assertTrue(summary.getBoolean("redacted"))
        assertEquals(body.length, summary.getInt("bodyChars"))
        assertEquals("claude-haiku-4-5", summary.getString("model"))
        assertTrue(summary.getBoolean("stream"))
        assertEquals(1, summary.getInt("itemCount"))
        assertEquals(1, summary.getInt("toolCount"))
        assertTrue(summary.getBoolean("hasImages"))
        assertFalse(summary.getBoolean("hasAudio"))
        assertTrue(summary.getBoolean("hasSystem"))
        val rendered = summary.toString()
        assertFalse(rendered.contains("private prompt"))
        assertFalse(rendered.contains("private tool output"))
        assertFalse(rendered.contains("QUJDREVGR0hJSktMTU5PUA=="))
        assertFalse(rendered.contains("secret system prompt"))
    }

    @Test
    fun `summarizeRequestBody handles non-json input by length only`() {
        val raw = "not json $fakeOpenAiKey"
        val summary = org.json.JSONObject(RequestLogRedaction.summarizeRequestBody(raw))
        assertTrue(summary.getBoolean("redacted"))
        assertEquals(raw.length, summary.getInt("bodyChars"))
        assertFalse(summary.toString().contains("sk-"))
        assertEquals("", RequestLogRedaction.summarizeRequestBody(""))
    }

    @Test
    fun `summarizeResponseBody keeps only error metadata`() {
        val body = org.json.JSONObject().apply {
            put(
                "error",
                org.json.JSONObject().apply {
                    put("type", "invalid_request_error")
                    put("code", "invalid_encrypted_content")
                    put("message", "raw secret $fakeOpenAiKey")
                },
            )
        }.toString()
        val summary = org.json.JSONObject(RequestLogRedaction.summarizeResponseBody(body))
        assertTrue(summary.getBoolean("redacted"))
        assertEquals(body.length, summary.getInt("bodyChars"))
        assertEquals("invalid_request_error", summary.getString("errorType"))
        assertEquals("invalid_encrypted_content", summary.getString("errorCode"))
        assertFalse(summary.toString().contains("sk-"))
        assertFalse(summary.toString().contains("raw secret"))
        // Request-owned secret values are masked even in metadata.
        val withSecret = RequestLogRedaction.summarizeResponseBody(
            """{"error":{"type":"custom-token-123456","message":"x"}}""",
            listOf("custom-token-123456"),
        )
        assertFalse(withSecret.contains("custom-token-123456"))
    }

    @Test
    fun `summarizeResponseBody handles plain text and blank bodies`() {
        val plain = org.json.JSONObject(RequestLogRedaction.summarizeResponseBody("upstream exploded"))
        assertTrue(plain.getBoolean("redacted"))
        assertEquals(17, plain.getInt("bodyChars"))
        assertFalse(plain.has("errorType"))
        assertEquals("", RequestLogRedaction.summarizeResponseBody(""))
    }

    @Test
    fun `sanitizeUrl masks userinfo and credential query parameters`() {
        assertEquals(
            "https://api.example.com/v1/messages",
            RequestLogRedaction.sanitizeUrl("https://api.example.com/v1/messages"),
        )
        assertEquals(
            "https://***@api.example.com/v1",
            RequestLogRedaction.sanitizeUrl("https://user:pass@api.example.com/v1"),
        )
        val masked = RequestLogRedaction.sanitizeUrl(
            "https://generativelanguage.googleapis.com/v1beta/models?" +
                "key=AIzaSy" + "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456&alt=sse",
        )
        assertFalse(masked.contains("AIza"))
        assertTrue(masked.contains("key=***"))
        assertTrue(masked.contains("alt=sse"))
        val bearerUrl = RequestLogRedaction.sanitizeUrl("https://x.test/?token=$fakeOpenAiKey")
        assertFalse(bearerUrl.contains("sk-"))
    }

    @Test
    fun `safePreview collapses base64 media and masks tokens`() {
        val payload = "data:image/png;base64," + "A".repeat(200) + " Bearer $fakeOpenAiKey end"
        val preview = RequestLogRedaction.safePreview(payload)
        assertFalse(preview.contains("A".repeat(50)))
        assertFalse(preview.contains("sk-"))
        assertTrue(preview.contains("data:<redacted>"))
        assertTrue(preview.contains("***"))
        // Long raw base64 blobs are collapsed too.
        val blob = RequestLogRedaction.safePreview("blob=" + "QWJD".repeat(80))
        assertTrue(blob.contains("<blob>"))
        assertFalse(blob.contains("QWJD".repeat(20)))
        assertTrue(RequestLogRedaction.safePreview("word ".repeat(100), maxChars = 50).endsWith("…"))
        assertEquals("", RequestLogRedaction.safePreview(""))
    }

    @Test
    fun `headerKeys and counts are deterministic`() {
        val headers = mapOf("X-Request-Id" to "a", "Content-Type" to "b")
        assertEquals(listOf("content-type", "x-request-id"), RequestLogRedaction.headerKeys(headers))
        assertEquals(3, RequestLogRedaction.mediaMarkerCount("""{"input_image":1,"input_image":2,"inline_data":3}"""))
        val tools = org.json.JSONArray("""[{"name":"read_file"},{"function":{"name":"write_file"}}]""")
        assertEquals(listOf("read_file", "write_file"), RequestLogRedaction.summarizeToolNames(tools))
    }
}
