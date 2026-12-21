package com.openminis.app.logging

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [B14-secret-redaction] Pure-JVM contract of the AppLogger sink mask:
 * high-confidence credentials are masked, normal diagnostic text survives
 * verbatim. Every false positive here would mangle a real log line, so the
 * negative cases are as load-bearing as the positive ones.
 */
class SecretRedactionTest {

    private fun token(prefix: String, count: Int): String = prefix + "A".repeat(count)

    @Test
    fun `bearer masked, original scheme case kept`() {
        val line = "Authorization: Bearer eyJhbGci0iJIUzI1NiJ9.payload-x.abc123"
        assertEquals("Authorization: Bearer ***", SecretRedaction.mask(line))
        val lower = "curl -H 'bearer sk-ignored-0000000000000000000000'"
        assertEquals("curl -H 'bearer ***'", SecretRedaction.mask(lower))
    }

    @Test
    fun `english phrases around bearer survive (no digit, short)`() {
        assertEquals(
            "bearer token rotation happens next week",
            SecretRedaction.mask("bearer token rotation happens next week"),
        )
        assertEquals(
            "Bearer authentication is required for this endpoint",
            SecretRedaction.mask("Bearer authentication is required for this endpoint"),
        )
    }

    @Test
    fun `openai-style sk key masked`() {
        assertEquals("***", SecretRedaction.mask("sk-abcdef0123456789abcdef"))
        // anthropic spelling rides the same prefix
        assertEquals(
            "key=***",
            SecretRedaction.mask("key=sk-ant-api03-abcdef0123456789abcdef"),
        )
    }

    @Test
    fun `words merely containing sk- survive (lookbehind)`() {
        assertEquals(
            "task-abcdefghij0123456789 finished",
            SecretRedaction.mask("task-abcdefghij0123456789 finished"),
        )
    }

    @Test
    fun `github token family masked`() {
        assertEquals("***", SecretRedaction.mask("ghp_0123456789abcdefghijklmnopqrstuv"))
        assertEquals("***", SecretRedaction.mask("gho_0123456789abcdefghijklmnopqrstuv"))
    }

    @Test
    fun `x-minis-token value masked, key kept in both spellings`() {
        assertEquals(
            "x-minis-token: ***",
            SecretRedaction.mask("x-minis-token: abc123def456"),
        )
        assertEquals(
            "X-Minis-Token=***",
            SecretRedaction.mask("X-Minis-Token=abc123def456"),
        )
    }

    @Test
    fun `normal diagnostic line untouched`() {
        val line =
            "session queued_1234567890 loaded, 42 rows, path=/data/logs, mode=group"
        assertEquals(line, SecretRedaction.mask(line))
    }

    @Test
    fun `composed line - both secrets gone, structure intact`() {
        val line = "POST /v1/chat Authorization: Bearer abc123def456ghi789 len=sk-abcdef0123456789abcdef"
        assertEquals("POST /v1/chat Authorization: Bearer *** len=***", SecretRedaction.mask(line))
    }

    @Test
    fun `short and empty inputs are fast-pathed`() {
        assertEquals("", SecretRedaction.mask(""))
        assertEquals("abc", SecretRedaction.mask("abc"))
    }

    @Test
    fun `cloud api and oauth prefixes are masked`() {
        assertEquals("key=***", SecretRedaction.mask("key=" + token("AIza", 35)))
        assertEquals("aws=***", SecretRedaction.mask("aws=" + token("AKIA", 16)))
        assertEquals("oauth=***", SecretRedaction.mask("oauth=" + token("GOCSPX-", 24)))
    }

    @Test
    fun `slack gitlab huggingface and fine-grained github tokens are masked`() {
        assertEquals("slack=***", SecretRedaction.mask("slack=" + token("xoxb-", 12)))
        assertEquals("gitlab=***", SecretRedaction.mask("gitlab=" + token("glpat-", 24)))
        assertEquals("hf=***", SecretRedaction.mask("hf=" + token("hf_", 24)))
        assertEquals(
            "github=***",
            SecretRedaction.mask("github=" + token("github_pat_", 24)),
        )
    }

    @Test
    fun `stripe and underscored openai style keys are masked`() {
        assertEquals("stripe=***", SecretRedaction.mask("stripe=" + token("sk_live_", 24)))
        assertEquals("proj=***", SecretRedaction.mask("proj=" + token("sk-proj-", 24)))
    }

    @Test
    fun `private key markers are masked but normal markers survive`() {
        val pemMarker = "-----BEGIN " + "RSA PRIVATE KEY-----"
        assertEquals("***", SecretRedaction.mask(pemMarker))
        assertEquals(
            "normal message about glpat-notes and hf_short stays",
            SecretRedaction.mask("normal message about glpat-notes and hf_short stays"),
        )
    }

    @Test
    fun `p23 additional credential prefixes are masked`() {
        assertEquals("g=***", SecretRedaction.mask("g=" + "ya29." + "A".repeat(25)))
        assertEquals(
            "sg=***",
            SecretRedaction.mask("sg=SG." + "A".repeat(16) + "." + "B".repeat(16)),
        )
        assertEquals("slack=***", SecretRedaction.mask("slack=" + token("xapp-", 12)))
        assertEquals("npm=***", SecretRedaction.mask("npm=" + token("npm_", 24)))
        assertEquals("pypi=***", SecretRedaction.mask("pypi=" + token("pypi-", 24)))
        assertEquals("pplx=***", SecretRedaction.mask("pplx=" + token("pplx-", 24)))
        assertEquals("groq=***", SecretRedaction.mask("groq=" + token("gsk_", 24)))
        assertEquals("xai=***", SecretRedaction.mask("xai=" + token("xai-", 24)))
        assertEquals("do=***", SecretRedaction.mask("do=" + token("dop_v1_", 24)))
        assertEquals("shopify=***", SecretRedaction.mask("shopify=" + token("shpat_", 24)))
        assertEquals("aws=***", SecretRedaction.mask("aws=ASIA1234567890ABCDEF"))
    }

    @Test
    fun `p23 jwt and quoted x-minis token are masked`() {
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.signature1234567890"
        assertEquals("token=***", SecretRedaction.mask("token=$jwt"))
        val debugSecret = "debug-" + "secret-12345"
        assertEquals(
            """{"x-minis-token":"***"}""",
            SecretRedaction.mask("{\"x-minis-token\":\"$debugSecret\"}"),
        )
        assertEquals(
            "X-Minis-Token='***'",
            SecretRedaction.mask("X-Minis-Token='$debugSecret'"),
        )
    }

    @Test
    fun `request-owned explicit secrets are masked longest first`() {
        assertEquals(
            "line *** end",
            SecretRedaction.mask("line customsecret123 end", listOf("customsecret123")),
        )
        assertEquals(
            "x=***",
            SecretRedaction.mask("x=verysecrettoken", listOf("verysecret", "verysecrettoken")),
        )
        // Too-short explicit values are ignored and short clean text is untouched.
        assertEquals("abc", SecretRedaction.mask("abc", listOf("abc")))
        // Explicit secret replacement works even when the whole input is short.
        assertEquals("***", SecretRedaction.mask("secret123", listOf("secret123")))
        assertEquals(
            "line customsecret123 end",
            SecretRedaction.mask("line customsecret123 end", listOf("")),
        )
    }
}
