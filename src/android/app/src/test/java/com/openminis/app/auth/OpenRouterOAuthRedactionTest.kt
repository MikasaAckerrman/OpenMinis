package com.openminis.app.auth

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * [P-23-fix] OpenRouter PKCE exchange must never log raw code/verifier/body or
 * include the upstream response body in an exception.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class OpenRouterOAuthRedactionTest {
    private val tag = "OpenRouterOAuth"

    @Before
    fun clearLogs() {
        ShadowLog.clear()
    }

    private fun capturedLogs(): String =
        ShadowLog.getLogsForTag(tag).joinToString("\n") { it.msg }

    @Test
    fun `successful exchange logs only lengths and status`() {
        val server = MockWebServer()
        server.start()
        try {
            val code = "auth-code-SECRET-123"
            val verifier = "pkce-verifier-SECRET-456"
            val apiKey = "or-api-key-SECRET-789"
            server.enqueue(MockResponse().setBody("""{"key":"$apiKey"}"""))

            val result = OpenRouterOAuthManager.exchangeCodeAt(
                code,
                verifier,
                server.url("/keys").toString(),
            )
            assertEquals(apiKey, result)
            val logs = capturedLogs()
            assertTrue(logs.contains("codeLen=${code.length}"))
            assertTrue(logs.contains("verifierLen=${verifier.length}"))
            assertTrue(logs.contains("Response status: 200"))
            assertFalse(logs.contains(code))
            assertFalse(logs.contains(verifier))
            assertFalse(logs.contains(apiKey))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `failed exchange omits response body from exception and logs`() {
        val server = MockWebServer()
        server.start()
        try {
            val code = "auth-code-SECRET-123"
            val verifier = "pkce-verifier-SECRET-456"
            val responseBody = "upstream-body-SECRET-999"
            server.enqueue(
                MockResponse().setResponseCode(500).setBody(responseBody),
            )

            val error = runCatching {
                OpenRouterOAuthManager.exchangeCodeAt(code, verifier, server.url("/keys").toString())
            }.exceptionOrNull()
            assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
            assertFalse(error?.message.orEmpty().contains(responseBody))
            assertTrue(error?.message.orEmpty().contains("500"))
            val logs = capturedLogs()
            assertFalse(logs.contains(code))
            assertFalse(logs.contains(verifier))
            assertFalse(logs.contains(responseBody))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `generatePKCE logs lengths but never values`() {
        val (verifier, challenge) = OpenRouterOAuthManager.generatePKCE()
        val logs = capturedLogs()
        assertTrue(logs.contains("verifier length: ${verifier.length}"))
        assertTrue(logs.contains("challenge length: ${challenge.length}"))
        assertFalse(logs.contains(verifier))
        assertFalse(logs.contains(challenge))
    }
}
