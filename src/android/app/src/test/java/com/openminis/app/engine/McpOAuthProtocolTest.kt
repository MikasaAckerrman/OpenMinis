@file:Suppress("MagicNumber")

package com.openminis.app.engine

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-57] OAuth discovery URLs, metadata parsing, DCR and token protocol. */
class McpOAuthProtocolTest {

    @Test
    fun `well known URLs cover root and path scoped variants`() {
        assertEquals(
            listOf(
                "https://mcp.example.com/.well-known/oauth-protected-resource",
            ),
            McpOAuthDiscovery.protectedResourceUrls("https://mcp.example.com"),
        )
        assertEquals(
            listOf(
                "https://mcp.example.com/.well-known/oauth-protected-resource/api",
                "https://mcp.example.com/.well-known/oauth-protected-resource",
            ),
            McpOAuthDiscovery.protectedResourceUrls("https://mcp.example.com/api/"),
        )
        val asUrls = McpOAuthDiscovery.authorizationServerUrls("https://auth.example.com/tenant/")
        assertEquals(
            "https://auth.example.com/.well-known/oauth-authorization-server/tenant",
            asUrls.first(),
        )
        assertTrue(asUrls.contains("https://auth.example.com/.well-known/openid-configuration/tenant"))
    }

    @Test
    fun `protected resource metadata requires authorization servers`() {
        val parsed = McpOAuthDiscovery.parseProtectedResource(
            JSONObject().apply {
                put("resource", "https://mcp.example.com")
                put("authorization_servers", JSONArray(listOf("https://auth.example.com")))
                put("scopes_supported", JSONArray(listOf("read")))
            }.toString(),
        )
        assertEquals("https://mcp.example.com", parsed.resource)
        assertEquals(listOf("https://auth.example.com"), parsed.authorizationServers)
        assertEquals(listOf("read"), parsed.scopesSupported)

        val error = assertThrows(McpOAuthException::class.java) {
            McpOAuthDiscovery.parseProtectedResource("{}")
        }
        assertEquals("invalid_metadata", error.code)
    }

    @Test
    fun `authorization server metadata validates issuer urls and S256`() {
        val body = JSONObject().apply {
            put("issuer", "https://auth.example.com")
            put("authorization_endpoint", "https://auth.example.com/authorize")
            put("token_endpoint", "https://auth.example.com/token")
            put("registration_endpoint", "https://auth.example.com/register")
            put("code_challenge_methods_supported", JSONArray(listOf("S256")))
        }.toString()
        val parsed = McpOAuthDiscovery.parseAuthorizationServer(body, "https://auth.example.com/")
        assertEquals("https://auth.example.com/token", parsed.tokenEndpoint)
        assertEquals("https://auth.example.com/register", parsed.registrationEndpoint)

        val mismatch = assertThrows(McpOAuthException::class.java) {
            McpOAuthDiscovery.parseAuthorizationServer(body, "https://other.example.com")
        }
        assertEquals("issuer_mismatch", mismatch.code)

        val noS256 = assertThrows(McpOAuthException::class.java) {
            McpOAuthDiscovery.parseAuthorizationServer(
                JSONObject().apply {
                    put("issuer", "https://auth.example.com")
                    put("authorization_endpoint", "https://auth.example.com/authorize")
                    put("token_endpoint", "https://auth.example.com/token")
                    put("code_challenge_methods_supported", JSONArray(listOf("plain")))
                }.toString(),
                null,
            )
        }
        assertEquals("unsupported_pkce", noS256.code)

        val badUrl = assertThrows(McpOAuthException::class.java) {
            McpOAuthDiscovery.parseAuthorizationServer(
                JSONObject().apply {
                    put("issuer", "https://auth.example.com")
                    put("authorization_endpoint", "/relative")
                    put("token_endpoint", "https://auth.example.com/token")
                }.toString(),
                null,
            )
        }
        assertEquals("invalid_metadata", badUrl.code)
    }

    @Test
    fun `dcr request and response are validated`() {
        val body = JSONObject(
            McpOAuthDcr.buildRegistrationJson(
                "OpenMinis",
                listOf("http://localhost:54546/callback"),
                "read write",
            ),
        )
        assertEquals("OpenMinis", body.getString("client_name"))
        assertEquals("none", body.getString("token_endpoint_auth_method"))
        assertEquals("http://localhost:54546/callback", body.getJSONArray("redirect_uris").getString(0))
        assertTrue(body.getJSONArray("grant_types").toString().contains("refresh_token"))

        val badRedirect = assertThrows(McpOAuthException::class.java) {
            McpOAuthDcr.buildRegistrationJson("x", listOf("https://evil.example.com/cb"))
        }
        assertEquals("invalid_redirect", badRedirect.code)

        val client = McpOAuthDcr.parseRegistrationResponse(
            JSONObject().apply {
                put("client_id", "cid")
                put("client_secret", "sec")
                put("client_secret_expires_at", 0L)
            }.toString(),
            500L,
        )
        assertEquals("cid", client.clientId)
        assertEquals("sec", client.clientSecret)
        assertTrue(McpOAuthDcr.isUsable(client, 600L))
        assertFalse(McpOAuthDcr.isUsable(client.copy(secretExpiresAtMs = 100L), 600L))
        assertThrows(McpOAuthException::class.java) {
            McpOAuthDcr.parseRegistrationResponse("{}", 600L)
        }
    }

    @Test
    fun `token forms and responses follow authorization code refresh and client credentials`() {
        val exchange = McpOAuthTokenProtocol.buildExchangeForm(
            "c", "http://localhost/cb", "cid", "verifier", "sec", "https://mcp.example.com",
        )
        assertEquals("authorization_code", exchange["grant_type"])
        assertEquals("c", exchange["code"])
        assertEquals("verifier", exchange["code_verifier"])
        assertEquals("sec", exchange["client_secret"])
        val refresh = McpOAuthTokenProtocol.buildRefreshForm("rt", "cid", null, "https://mcp.example.com", "read")
        assertEquals("refresh_token", refresh["grant_type"])
        assertEquals("rt", refresh["refresh_token"])
        assertNull(refresh["client_secret"])
        val cc = McpOAuthTokenProtocol.buildClientCredentialsForm("cid", "sec", null)
        assertEquals("client_credentials", cc["grant_type"])

        val tokens = McpOAuthTokenProtocol.parseTokenResponse(
            JSONObject().apply {
                put("access_token", "at")
                put("refresh_token", "rt")
                put("expires_in", 3600)
            }.toString(),
            1_000L,
        )
        assertEquals("at", tokens.accessToken)
        assertEquals("rt", tokens.refreshToken)
        assertEquals(1_000L + 3_600_000L, tokens.expiresAtMs)
        assertTrue(McpOAuthTokenProtocol.isNearExpiry(tokens, 1_000L + 3_300_001L))
        assertFalse(McpOAuthTokenProtocol.isNearExpiry(tokens, 1_000L))
        assertThrows(McpOAuthException::class.java) {
            McpOAuthTokenProtocol.parseTokenResponse("{}", 1_000L)
        }
        val error = McpOAuthTokenProtocol.parseError("""{"error":"invalid_grant","error_description":"expired"}""")
        assertEquals("invalid_grant", error.code)
        assertEquals("expired", error.description)
        assertEquals("server_error", McpOAuthTokenProtocol.parseError("not-json").code)
    }

    @Test
    fun `pkce helpers produce S256 and canonical resource`() {
        val pkce = McpOAuthPkce.PkceParams("v", McpOAuthPkce.codeChallengeS256("v"), "state")
        val url = McpOAuthPkce.buildAuthorizationUrl(
            "https://auth.example.com/authorize",
            "cid",
            "http://localhost:54546/callback",
            pkce,
            "https://mcp.example.com",
            "read write",
        )
        assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("resource=https%3A%2F%2Fmcp.example.com"))
        assertTrue(url.contains("scope=read%20write"))
        assertEquals("https://mcp.example.com", McpOAuthPkce.canonicalResourceUri("https://mcp.example.com/#x"))
        assertNull(McpOAuthPkce.canonicalResourceUri("not a uri"))
    }
}
