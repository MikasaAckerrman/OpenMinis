@file:Suppress("MagicNumber")

package com.openminis.app.engine

import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-57] OAuth discovery/DCR/two-phase/single-flight/refresh engine coverage. */
class McpOAuthEngineTest {

    private class FakeHttp : McpHttpClient {
        val gets = Collections.synchronizedList(mutableListOf<String>())
        val formPosts = Collections.synchronizedList(mutableListOf<Pair<String, Map<String, String>>>())
        val formHeaders = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val jsonPosts = Collections.synchronizedList(mutableListOf<Pair<String, String>>())

        @Volatile
        var getHandler: (String) -> McpHttpResponse = { McpHttpResponse(404, "") }

        @Volatile
        var formHandler: (String, Map<String, String>) -> McpHttpResponse = { _, _ ->
            McpHttpResponse(404, "")
        }

        @Volatile
        var jsonHandler: (String, String) -> McpHttpResponse = { _, _ ->
            McpHttpResponse(404, "")
        }

        override fun get(url: String, headers: Map<String, String>): McpHttpResponse {
            gets.add(url)
            return getHandler(url)
        }

        override fun postForm(
            url: String,
            fields: Map<String, String>,
            headers: Map<String, String>,
        ): McpHttpResponse {
            formPosts.add(url to LinkedHashMap(fields))
            formHeaders.add(LinkedHashMap(headers))
            return formHandler(url, fields)
        }

        override fun postJson(
            url: String,
            body: String,
            headers: Map<String, String>,
        ): McpHttpResponse {
            jsonPosts.add(url to body)
            return jsonHandler(url, body)
        }
    }

    private fun discoveryHttp(): FakeHttp {
        val http = FakeHttp()
        http.getHandler = { url ->
            when {
                url.contains("oauth-protected-resource") -> McpHttpResponse(
                    200,
                    JSONObject().apply {
                        put("resource", "https://mcp.example.com")
                        put("authorization_servers", JSONArray(listOf("https://auth.example.com")))
                        put("scopes_supported", JSONArray(listOf("read", "write")))
                    }.toString(),
                )
                url.contains("oauth-authorization-server") -> McpHttpResponse(
                    200,
                    JSONObject().apply {
                        put("issuer", "https://auth.example.com")
                        put("authorization_endpoint", "https://auth.example.com/authorize")
                        put("token_endpoint", "https://auth.example.com/token")
                        put("registration_endpoint", "https://auth.example.com/register")
                        put("code_challenge_methods_supported", JSONArray(listOf("S256")))
                    }.toString(),
                )
                else -> McpHttpResponse(404, "")
            }
        }
        return http
    }

    private fun tokenJson(access: String, refresh: String? = null, expiresIn: Long = 3600L): String =
        JSONObject().apply {
            put("access_token", access)
            refresh?.let { put("refresh_token", it) }
            put("expires_in", expiresIn)
            put("token_type", "Bearer")
        }.toString()

    private fun staticConfig(): McpOAuthClientConfig = McpOAuthClientConfig(
        mode = "static",
        clientId = "cid",
        clientSecret = "sec",
        authorizationEndpoint = "https://auth.example.com/authorize",
        tokenEndpoint = "https://auth.example.com/token",
    )

    @Test
    @Suppress("LongMethod")
    fun `dynamic start discovers registers and completes PKCE flow`() = runBlocking {
        var now = 1_000_000L
        val http = discoveryHttp()
        http.jsonHandler = { url, _ ->
            if (url == "https://auth.example.com/register") {
                McpHttpResponse(
                    201,
                    JSONObject().apply {
                        put("client_id", "dyn-client")
                        put("client_secret", "dyn-secret")
                        put("token_endpoint_auth_method", "client_secret_basic")
                    }.toString(),
                )
            } else {
                McpHttpResponse(404, "")
            }
        }
        val persistence = InMemoryMcpOAuthPersistence()
        val engine = McpOAuthEngine(http, persistence, clock = { now })
        val config = McpOAuthClientConfig(mode = "dynamic", scopes = "read write")
        val redirect = "http://localhost:54546/callback"
        val started = engine.startAuthorization("srv", "https://mcp.example.com", config, redirect)
        val first = (started as McpOAuthStartResult.NeedsAuthorization).transaction
        assertTrue(first.authorizationUrl.startsWith("https://auth.example.com/authorize?"))
        assertTrue(first.authorizationUrl.contains("client_id=dyn-client"))
        assertTrue(first.authorizationUrl.contains("code_challenge_method=S256"))
        assertTrue(first.authorizationUrl.contains("resource=https%3A%2F%2Fmcp.example.com"))
        assertEquals(2, http.gets.size)
        assertEquals(1, http.jsonPosts.size)
        val dcrBody = JSONObject(http.jsonPosts.single().second)
        assertEquals("http://localhost:54546/callback", dcrBody.getJSONArray("redirect_uris").getString(0))
        assertEquals("dyn-client", persistence.loadClient("srv")?.clientId)

        val again = engine.startAuthorization("srv", "https://mcp.example.com", config, redirect)
        assertEquals(first.transactionId, (again as McpOAuthStartResult.NeedsAuthorization).transaction.transactionId)
        assertEquals(1, http.jsonPosts.size)

        val badState = engine.completeAuthorization("srv", first.transactionId, "code-1", "wrong")
        assertTrue(badState is McpOAuthCompleteResult.Failed)
        assertTrue((badState as McpOAuthCompleteResult.Failed).message.contains("State mismatch"))
        assertTrue(http.formPosts.isEmpty())

        val restarted = engine.startAuthorization("srv", "https://mcp.example.com", config, redirect)
        val second = (restarted as McpOAuthStartResult.NeedsAuthorization).transaction
        assertEquals(first.transactionId, second.transactionId)
        assertEquals(2, http.gets.size)
        assertEquals(1, http.jsonPosts.size)
        http.formHandler = { _, _ -> McpHttpResponse(200, tokenJson("at1", "rt1")) }
        val completed = engine.completeAuthorization("srv", second.transactionId, "code-2", second.state)
        assertTrue(completed is McpOAuthCompleteResult.Authorized)
        val form = http.formPosts.single()
        assertEquals("https://auth.example.com/token", form.first)
        assertEquals("authorization_code", form.second["grant_type"])
        assertEquals("code-2", form.second["code"])
        assertEquals(second.verifier, form.second["code_verifier"])
        assertEquals("dyn-client", form.second["client_id"])
        assertNull(form.second["client_secret"])
        assertEquals(
            "Basic " + Base64.getEncoder().encodeToString("dyn-client:dyn-secret".toByteArray()),
            http.formHeaders.single()["Authorization"],
        )
        assertEquals("https://mcp.example.com", form.second["resource"])
        val tokens = persistence.loadTokens("srv")
        assertNotNull(tokens)
        assertEquals("at1", tokens!!.accessToken)
        assertEquals("rt1", tokens.refreshToken)
        assertEquals(now + 3_600_000L, tokens.expiresAtMs)

        val reused = engine.startAuthorization("srv", "https://mcp.example.com", config, redirect)
        assertTrue(reused is McpOAuthStartResult.AlreadyAuthorized)
        val forced = engine.startAuthorization(
            "srv", "https://mcp.example.com", config, redirect, force = true,
        )
        assertTrue(forced is McpOAuthStartResult.NeedsAuthorization)
        assertEquals(2, http.gets.size)
        assertEquals(1, http.jsonPosts.size)
    }

    @Test
    fun `discovery cache is reused and expires after 24 hours`() = runBlocking {
        var now = 5_000L
        val http = discoveryHttp()
        http.jsonHandler = { _, _ ->
            McpHttpResponse(201, JSONObject().put("client_id", "dyn").toString())
        }
        http.formHandler = { _, _ -> McpHttpResponse(200, tokenJson("at")) }
        val engine = McpOAuthEngine(http, InMemoryMcpOAuthPersistence(), clock = { now })
        val config = McpOAuthClientConfig(mode = "dynamic")
        val redirect = "http://localhost:54546/callback"
        suspend fun authorizeOnce() {
            val tx = (engine.startAuthorization(
                "srv", "https://mcp.example.com", config, redirect, force = true,
            ) as McpOAuthStartResult.NeedsAuthorization).transaction
            engine.completeAuthorization("srv", tx.transactionId, "c", tx.state)
        }
        authorizeOnce()
        assertEquals(2, http.gets.size)
        assertEquals(1, http.jsonPosts.size)
        authorizeOnce()
        assertEquals(2, http.gets.size)
        assertEquals(1, http.jsonPosts.size)
        now += McpOAuthEngine.DEFAULT_DISCOVERY_TTL_MS + 1
        authorizeOnce()
        assertEquals(4, http.gets.size)
        assertEquals(1, http.jsonPosts.size)
    }

    @Test
    fun `static flow and client credentials`() = runBlocking {
        val missing = McpOAuthEngine(FakeHttp(), InMemoryMcpOAuthPersistence())
        val failed = missing.startAuthorization(
            "srv", "https://mcp.example.com", McpOAuthClientConfig(), "http://localhost:54546/callback",
        )
        assertTrue(failed is McpOAuthStartResult.Failed)
        assertTrue((failed as McpOAuthStartResult.Failed).message.contains("not fully configured"))

        val http = FakeHttp()
        http.formHandler = { _, _ ->
            McpHttpResponse(400, """{"error":"invalid_grant","error_description":"bad code"}""")
        }
        val persistence = InMemoryMcpOAuthPersistence()
        val engine = McpOAuthEngine(http, persistence)
        val tx = (engine.startAuthorization(
            "srv", "https://mcp.example.com", staticConfig(), "http://localhost:54546/callback",
        ) as McpOAuthStartResult.NeedsAuthorization).transaction
        assertTrue(tx.authorizationUrl.contains("client_id=cid"))
        assertEquals(0, http.gets.size)
        val bad = engine.completeAuthorization("srv", tx.transactionId, "code", tx.state)
        assertTrue(bad is McpOAuthCompleteResult.Failed)
        assertTrue((bad as McpOAuthCompleteResult.Failed).needsAuth)
        assertTrue(bad.message.contains("invalid_grant"))
        assertNull(persistence.loadTokens("srv"))

        val ccHttp = FakeHttp()
        ccHttp.formHandler = { _, _ -> McpHttpResponse(200, tokenJson("cc-token")) }
        val ccPersistence = InMemoryMcpOAuthPersistence()
        val ccEngine = McpOAuthEngine(ccHttp, ccPersistence)
        val cc = ccEngine.startAuthorization(
            "srv",
            "https://mcp.example.com",
            McpOAuthClientConfig(
                mode = "client_credentials",
                clientId = "cid",
                clientSecret = "sec",
                tokenEndpoint = "https://auth.example.com/token",
            ),
            "http://localhost:54546/callback",
        )
        assertTrue(cc is McpOAuthStartResult.AlreadyAuthorized)
        assertEquals("client_credentials", ccHttp.formPosts.single().second["grant_type"])
        assertEquals("cc-token", ccPersistence.loadTokens("srv")?.accessToken)
    }

    @Test
    fun `proactive refresh rotates tokens and far expiry stays unchanged`() = runBlocking {
        var now = 100_000L
        val http = FakeHttp()
        http.formHandler = { _, _ -> McpHttpResponse(200, tokenJson("at2", "rt2")) }
        val persistence = InMemoryMcpOAuthPersistence()
        persistence.saveTokens(
            "srv",
            McpOAuthTokens("at1", "rt1", expiresAtMs = now + 60_000L, scope = "read"),
        )
        val engine = McpOAuthEngine(http, persistence, clock = { now })
        val refreshed = engine.ensureFreshToken("srv", "https://mcp.example.com", staticConfig())
        assertTrue(refreshed is McpRefreshResult.Refreshed)
        val form = http.formPosts.single().second
        assertEquals("refresh_token", form["grant_type"])
        assertEquals("rt1", form["refresh_token"])
        assertEquals("cid", form["client_id"])
        assertEquals("sec", form["client_secret"])
        assertEquals("read", form["scope"])
        val saved = persistence.loadTokens("srv")!!
        assertEquals("at2", saved.accessToken)
        assertEquals("rt2", saved.refreshToken)
        assertEquals(now + 3_600_000L, saved.expiresAtMs)

        val unchanged = engine.ensureFreshToken("srv", "https://mcp.example.com", staticConfig())
        assertTrue(unchanged is McpRefreshResult.Unchanged)
        assertEquals(1, http.formPosts.size)

        now += 4_000_000L
        val farExpired = engine.ensureFreshToken("srv", "https://mcp.example.com", staticConfig())
        assertTrue("expired token without proactive window still refreshes", farExpired is McpRefreshResult.Refreshed)
        assertEquals(2, http.formPosts.size)
    }

    @Test
    fun `refresh without refresh token and failure classification`() = runBlocking {
        val persistence = InMemoryMcpOAuthPersistence()
        persistence.saveTokens("srv", McpOAuthTokens("at1", null, expiresAtMs = 1L))
        val http = FakeHttp()
        val engine = McpOAuthEngine(http, persistence, clock = { 100_000L })
        val preExpiry = engine.ensureFreshToken("srv", "https://mcp.example.com", staticConfig())
        assertTrue(preExpiry is McpRefreshResult.Unchanged)
        val reactiveMissing = engine.refresh("srv", "https://mcp.example.com", staticConfig(), reactive = true)
        assertTrue(reactiveMissing is McpRefreshResult.NeedsAuthorization)
        assertEquals("no_refresh_token", (reactiveMissing as McpRefreshResult.NeedsAuthorization).reason)
        assertTrue(http.formPosts.isEmpty())

        persistence.saveTokens("srv", McpOAuthTokens("at1", "rt1", expiresAtMs = 1L))
        http.formHandler = { _, _ -> McpHttpResponse(400, """{"error":"invalid_grant"}""") }
        val invalid = engine.refresh("srv", "https://mcp.example.com", staticConfig(), reactive = true)
        assertTrue(invalid is McpRefreshResult.NeedsAuthorization)
        assertEquals("invalid_grant", (invalid as McpRefreshResult.NeedsAuthorization).reason)
        assertNull(persistence.loadTokens("srv"))

        persistence.saveTokens("srv", McpOAuthTokens("at1", "rt1", expiresAtMs = 1L))
        http.formHandler = { _, _ -> McpHttpResponse(500, """{"error":"server_error"}""") }
        val soft = engine.refresh("srv", "https://mcp.example.com", staticConfig(), reactive = false)
        assertTrue(soft is McpRefreshResult.Unchanged)
        assertEquals("at1", (soft as McpRefreshResult.Unchanged).tokens.accessToken)
        val hard = engine.refresh("srv", "https://mcp.example.com", staticConfig(), reactive = true)
        assertTrue(hard is McpRefreshResult.Failed)
        assertTrue((hard as McpRefreshResult.Failed).temporary)
        assertNotNull(persistence.loadTokens("srv"))
    }

    @Test
    fun `invalid client is config error for static client and needs auth for dynamic`() = runBlocking {
        val persistence = InMemoryMcpOAuthPersistence()
        persistence.saveTokens("srv", McpOAuthTokens("at1", "rt1", expiresAtMs = 1L))
        val http = FakeHttp()
        http.formHandler = { _, _ -> McpHttpResponse(400, """{"error":"invalid_client"}""") }
        val engine = McpOAuthEngine(http, persistence, clock = { 100_000L })
        val staticResult = engine.refresh("srv", "https://mcp.example.com", staticConfig(), reactive = true)
        assertTrue(staticResult is McpRefreshResult.Failed)
        assertTrue((staticResult as McpRefreshResult.Failed).message.contains("invalid_client"))
        assertNotNull(persistence.loadTokens("srv"))

        persistence.saveClient("srv", McpDynamicClient("dyn", null))
        val dynamicConfig = McpOAuthClientConfig(
            mode = "dynamic",
            tokenEndpoint = "https://auth.example.com/token",
        )
        val dynamicResult = engine.refresh("srv", "https://mcp.example.com", dynamicConfig, reactive = true)
        assertTrue(dynamicResult is McpRefreshResult.NeedsAuthorization)
        assertEquals("invalid_client", (dynamicResult as McpRefreshResult.NeedsAuthorization).reason)
        assertNull(persistence.loadTokens("srv"))
    }

    @Test
    fun `callback without state fails closed and keeps pending transaction`() = runBlocking {
        val http = FakeHttp()
        val persistence = InMemoryMcpOAuthPersistence()
        val engine = McpOAuthEngine(http, persistence)
        val tx = (engine.startAuthorization(
            "srv", "https://mcp.example.com", staticConfig(), "http://localhost:54546/callback",
        ) as McpOAuthStartResult.NeedsAuthorization).transaction
        val omitted = engine.completeAuthorization("srv", tx.transactionId, "code", null)
        assertTrue(omitted is McpOAuthCompleteResult.Failed)
        assertTrue((omitted as McpOAuthCompleteResult.Failed).message.contains("State"))
        assertTrue(http.formPosts.isEmpty())
        val wrong = engine.completeAuthorization("srv", tx.transactionId, "code", "wrong")
        assertTrue(wrong is McpOAuthCompleteResult.Failed)
        assertTrue(http.formPosts.isEmpty())
        assertTrue(engine.startAuthorization(
            "srv", "https://mcp.example.com", staticConfig(), "http://localhost:54546/callback",
        ) is McpOAuthStartResult.NeedsAuthorization)

        http.formHandler = { _, _ -> McpHttpResponse(200, tokenJson("at", "rt")) }
        val authorized = engine.completeAuthorization("srv", tx.transactionId, "code", tx.state)
        assertTrue(authorized is McpOAuthCompleteResult.Authorized)
        assertEquals(1, http.formPosts.size)
        val replay = engine.completeAuthorization("srv", tx.transactionId, "code", tx.state)
        assertTrue(replay is McpOAuthCompleteResult.Failed)
        assertTrue((replay as McpOAuthCompleteResult.Failed).message.contains("No pending"))
    }

    @Test
    fun `dynamic basic client refreshes with basic auth header and no form secret`() = runBlocking {
        val http = FakeHttp()
        http.formHandler = { _, _ -> McpHttpResponse(200, tokenJson("at2", "rt2")) }
        val persistence = InMemoryMcpOAuthPersistence()
        persistence.saveClient("srv", McpDynamicClient("dyn", "s3cr3t", "client_secret_basic"))
        persistence.saveTokens("srv", McpOAuthTokens("at1", "rt1", expiresAtMs = 1L))
        val engine = McpOAuthEngine(http, persistence, clock = { 100_000L })
        val config = McpOAuthClientConfig(
            mode = "dynamic",
            tokenEndpoint = "https://auth.example.com/token",
        )
        val result = engine.refresh("srv", "https://mcp.example.com", config, reactive = true)
        assertTrue(result is McpRefreshResult.Refreshed)
        val post = http.formPosts.single()
        assertEquals("dyn", post.second["client_id"])
        assertNull(post.second["client_secret"])
        assertEquals(
            "Basic " + Base64.getEncoder().encodeToString("dyn:s3cr3t".toByteArray()),
            http.formHeaders.single()["Authorization"],
        )
    }

    @Test
    fun `concurrent refresh is single flight and waiter reuses winner token`() = runBlocking(Dispatchers.Default) {
        val persistence = InMemoryMcpOAuthPersistence()
        persistence.saveTokens("srv", McpOAuthTokens("at1", "rt1", expiresAtMs = 1L))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val http = FakeHttp()
        http.formHandler = { _, _ ->
            calls.incrementAndGet()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            McpHttpResponse(200, tokenJson("at2", "rt2"))
        }
        val engine = McpOAuthEngine(http, persistence)
        try {
            val first = async {
                engine.refresh("srv", "https://mcp.example.com", staticConfig(), reactive = true)
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val second = async {
                engine.refresh("srv", "https://mcp.example.com", staticConfig(), reactive = true)
            }
            delay(200)
            release.countDown()
            val results = listOf(first.await(), second.await())
            assertEquals(1, calls.get())
            assertEquals(1, results.count { it is McpRefreshResult.Refreshed })
            assertEquals(1, results.count { it is McpRefreshResult.Unchanged })
            assertEquals("at2", persistence.loadTokens("srv")?.accessToken)
        } finally {
            release.countDown()
        }
    }
}
