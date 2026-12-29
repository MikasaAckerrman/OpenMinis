package com.openminis.app.mcp.oauth

import com.openminis.app.engine.McpOAuthClientConfig
import org.json.JSONObject

/**
 * [T-android-mcp-oauth] Non-secret OAuth configuration for an MCP server.
 * Modes: `static` (user-supplied client credentials + endpoints, PKCE
 * Authorization Code), `dynamic` (discovery + RFC 7591 DCR) and
 * `client_credentials` (machine-to-machine). The client SECRET and issued
 * tokens never live here — those go to [MCPOAuthStore]
 * (EncryptedSharedPreferences). Mirrors iOS `MCPOAuthConfig`.
 */
data class MCPOAuthConfig(
    /** `static`, `dynamic` or `client_credentials`. */
    val mode: String = "static",
    val clientId: String = "",
    val authorizationEndpoint: String = "",
    val tokenEndpoint: String = "",
    val registrationEndpoint: String? = null,
    /** Space-separated scopes, e.g. "openid email https://.../calendar". */
    val scopes: String? = null,
    /** Custom redirect URI; defaults to the loopback callback when null. */
    val redirectUri: String? = null,
) {
    val isConfigured: Boolean
        get() = when (normalizedMode()) {
            "dynamic" -> true
            "client_credentials" -> clientId.isNotBlank() && tokenEndpoint.isNotBlank()
            else -> clientId.isNotBlank() &&
                authorizationEndpoint.isNotBlank() &&
                tokenEndpoint.isNotBlank()
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("mode", mode)
        if (clientId.isNotBlank()) put("client_id", clientId)
        if (authorizationEndpoint.isNotBlank()) {
            put("authorization_endpoint", authorizationEndpoint)
        }
        if (tokenEndpoint.isNotBlank()) put("token_endpoint", tokenEndpoint)
        registrationEndpoint?.takeIf { it.isNotBlank() }?.let { put("registration_endpoint", it) }
        scopes?.takeIf { it.isNotBlank() }?.let { put("scopes", it) }
        redirectUri?.takeIf { it.isNotBlank() }?.let { put("redirect_uri", it) }
    }

    internal fun toEngineConfig(clientSecret: String? = null): McpOAuthClientConfig =
        McpOAuthClientConfig(
            mode = normalizedMode(),
            clientId = clientId,
            clientSecret = clientSecret,
            authorizationEndpoint = authorizationEndpoint,
            tokenEndpoint = tokenEndpoint,
            registrationEndpoint = registrationEndpoint,
            scopes = scopes,
            redirectUri = redirectUri,
        )

    private fun normalizedMode(): String = mode.trim().lowercase().ifEmpty { "static" }

    companion object {
        /** Parse from the `oauth` object inside a server entry. Returns null
         *  when the object is absent or is an empty static block. */
        @Suppress("ReturnCount")
        fun fromJson(obj: JSONObject?): MCPOAuthConfig? {
            if (obj == null) return null
            val config = MCPOAuthConfig(
                mode = obj.optString("mode", "static").trim().ifBlank { "static" },
                clientId = obj.optString("client_id", ""),
                authorizationEndpoint = obj.optString("authorization_endpoint", ""),
                tokenEndpoint = obj.optString("token_endpoint", ""),
                registrationEndpoint = obj.optString("registration_endpoint", "")
                    .ifBlank { null },
                scopes = obj.optString("scopes", "").ifBlank { null },
                redirectUri = obj.optString("redirect_uri", "").ifBlank { null },
            )
            val mode = config.normalizedMode()
            val empty = config.clientId.isBlank() &&
                config.authorizationEndpoint.isBlank() &&
                config.tokenEndpoint.isBlank()
            if (mode == "static" && empty) return null
            return config
        }
    }
}
