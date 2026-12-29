package com.openminis.app.mcp.oauth

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-57] OAuth config modes (static/dynamic/client_credentials) round-trip. */
class McpOAuthConfigModesTest {

    @Test
    fun `dynamic and client credentials blocks are non-empty configuration`() {
        val dynamic = MCPOAuthConfig.fromJson(JSONObject().put("mode", "dynamic"))
        assertNotNull(dynamic)
        assertTrue(dynamic!!.isConfigured)
        assertEquals("dynamic", dynamic.mode)
        assertEquals("dynamic", MCPOAuthConfig.fromJson(dynamic.toJson())?.mode)

        val cc = MCPOAuthConfig.fromJson(
            JSONObject().apply {
                put("mode", "client_credentials")
                put("client_id", "cid")
                put("token_endpoint", "https://auth.example.com/token")
            },
        )
        assertNotNull(cc)
        assertTrue(cc!!.isConfigured)
        assertTrue(MCPOAuthConfig(mode = "client_credentials", clientId = "cid").isConfigured.not())

        val registration = MCPOAuthConfig.fromJson(
            JSONObject().apply {
                put("mode", "dynamic")
                put("registration_endpoint", "https://auth.example.com/register")
                put("scopes", "read write")
                put("redirect_uri", "http://localhost:54546/callback")
            },
        )
        assertNotNull(registration)
        assertEquals("https://auth.example.com/register", registration!!.registrationEndpoint)
        assertEquals("read write", registration.scopes)
        assertEquals("https://auth.example.com/register", registration.toJson().getString("registration_endpoint"))
    }

    @Test
    fun `static mode still requires complete client configuration`() {
        assertNull(MCPOAuthConfig.fromJson(JSONObject().put("mode", "static")))
        assertFalse(MCPOAuthConfig(clientId = "cid").isConfigured)
        val full = MCPOAuthConfig(
            clientId = "cid",
            authorizationEndpoint = "https://a/authorize",
            tokenEndpoint = "https://a/token",
        )
        assertTrue(full.isConfigured)
        val engine = full.toEngineConfig("secret")
        assertEquals("cid", engine.clientId)
        assertEquals("secret", engine.clientSecret)
        assertEquals("https://a/token", engine.tokenEndpoint)
    }
}
