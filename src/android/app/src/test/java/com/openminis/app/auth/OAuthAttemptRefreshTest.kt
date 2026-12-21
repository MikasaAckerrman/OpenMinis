package com.openminis.app.auth

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-23] Forced per-attempt refresh on the base OAuthManager: manual bearer
 * precedence, rejected-token fail-closed and single-flight coalescing across
 * concurrent 401 refreshes. Uses an in-memory fake manager so no Android
 * keystore/preferences are involved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class OAuthAttemptRefreshTest {

    private class FakeOAuthManager(
        context: Context,
        id: String,
    ) : OAuthManager(context, id) {
        var storedAccess: String? = null
        var storedExpireAt: Long = 0L
        var manual: String? = null
        var nextRefresh: String? = null
        var refreshSucceeds: Boolean = true
        var refreshCalls: Int = 0
        var refreshDelayMs: Long = 0L

        override val authURL: String = "https://example.test/auth"
        override val tokenURL: String = "https://example.test/token"
        override val clientId: String = "client"
        override val clientSecret: String? = null
        override val callbackPort: Int = 0
        override val redirectPath: String = ""
        override val scopes: String = ""

        override fun loadManualBearerToken(): String? = manual

        override fun loadStoredTokens(): JSONObject? = storedAccess?.let { access ->
            JSONObject().apply {
                put("access_token", access)
                put("expire_at", storedExpireAt)
            }
        }

        override suspend fun validAccessToken(): String? = storedAccess

        override suspend fun refreshToken(): Boolean {
            refreshCalls++
            if (refreshDelayMs > 0) delay(refreshDelayMs)
            if (!refreshSucceeds) return false
            nextRefresh?.let { storedAccess = it }
            return true
        }
    }

    private fun manager(id: String): FakeOAuthManager =
        FakeOAuthManager(ApplicationProvider.getApplicationContext(), id)

    @Test
    fun `normal attempt returns current token and filters rejected value`() = runBlocking {
        val m = manager("normal")
        m.storedAccess = "tok-current"
        assertEquals("tok-current", m.validAccessTokenForAttempt(forceRefresh = false, rejectedToken = null))
        assertNull(m.validAccessTokenForAttempt(forceRefresh = false, rejectedToken = "tok-current"))
        assertEquals(0, m.refreshCalls)
    }

    @Test
    fun `manual bearer takes precedence and never refreshes`() = runBlocking {
        val m = manager("manual")
        m.storedAccess = "oauth-token"
        m.manual = "manual-bearer-token"
        assertEquals("manual-bearer-token", m.validAccessTokenForAttempt(false, null))
        // A 401 on the static manual token fails closed instead of looping.
        assertNull(m.validAccessTokenForAttempt(true, "manual-bearer-token"))
        assertEquals(0, m.refreshCalls)
    }

    @Test
    fun `forced refresh rotates token and never returns rejected token`() = runBlocking {
        val m = manager("forced")
        m.storedAccess = "old-token"
        m.nextRefresh = "fresh-token"
        assertEquals("fresh-token", m.validAccessTokenForAttempt(true, "old-token"))
        assertEquals(1, m.refreshCalls)

        // If the IdP echoes the rejected token, fail closed.
        m.nextRefresh = "fresh-token"
        assertNull(m.validAccessTokenForAttempt(true, "fresh-token"))
        assertEquals(2, m.refreshCalls)
    }

    @Test
    fun `failed refresh returns null instead of the rejected token`() = runBlocking {
        val m = manager("failed")
        m.storedAccess = "old-token"
        m.refreshSucceeds = false
        assertNull(m.validAccessTokenForAttempt(true, "old-token"))
        assertEquals(1, m.refreshCalls)
    }

    @Test
    fun `concurrent forced refreshes coalesce on the rotated token`() = runBlocking {
        val m = manager("coalesce")
        m.storedAccess = "old-token"
        m.nextRefresh = "fresh-token"
        m.refreshDelayMs = 60
        val values = coroutineScope {
            List(6) {
                async(Dispatchers.Default) { m.validAccessTokenForAttempt(true, "old-token") }
            }.awaitAll()
        }
        assertEquals(List(6) { "fresh-token" }, values)
        assertEquals("only one network refresh", 1, m.refreshCalls)
    }
}
