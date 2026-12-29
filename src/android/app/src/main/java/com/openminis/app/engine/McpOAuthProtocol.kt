package com.openminis.app.engine

import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder
import java.util.Base64
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

private fun parseUriOrNull(raw: String): URI? = try {
    URI(raw)
} catch (_: URISyntaxException) {
    null
}

/** [P-57] OAuth discovery metadata parsing and well-known URL resolution. */
@Suppress("TooManyFunctions")
object McpOAuthDiscovery {
    private const val S256 = "S256"

    fun protectedResourceUrls(serverUrl: String): List<String> {
        val uri = parseUriOrNull(serverUrl.trim())
            ?: throw McpOAuthException("invalid_server_url", "Invalid MCP server URL")
        val origin = origin(uri)
        val path = uri.path.orEmpty().trimEnd('/')
        val root = "$origin/.well-known/oauth-protected-resource"
        return if (path.isEmpty()) {
            listOf(root)
        } else {
            listOf("$root$path", root)
        }
    }

    fun authorizationServerUrls(issuer: String): List<String> {
        val base = issuer.trim().trimEnd('/')
        val uri = parseUriOrNull(base)
            ?: throw McpOAuthException("invalid_issuer", "Invalid authorization server issuer")
        val origin = origin(uri)
        val path = uri.path.orEmpty().trimEnd('/')
        val asMeta = "$origin/.well-known/oauth-authorization-server$path"
        val oidc = if (path.isEmpty()) {
            "$origin/.well-known/openid-configuration"
        } else {
            "$origin/.well-known/openid-configuration$path"
        }
        val fallback = "$base/.well-known/openid-configuration"
        return listOf(asMeta, oidc, fallback).distinct()
    }

    private fun origin(uri: URI): String {
        val scheme = uri.scheme?.lowercase()
        val host = uri.host
        if (scheme != "http" && scheme != "https" || host.isNullOrEmpty()) {
            throw McpOAuthException("invalid_url", "OAuth metadata URL must be absolute http(s)")
        }
        val port = if (uri.port > 0) ":${uri.port}" else ""
        return "$scheme://$host$port"
    }

    fun parseProtectedResource(body: String): McpProtectedResourceMetadata {
        val json = parseObject(body, "protected resource metadata")
        val servers = stringList(json, "authorization_servers")
        if (servers.isEmpty()) {
            throw McpOAuthException(
                "invalid_metadata",
                "protected resource metadata has no authorization_servers",
            )
        }
        return McpProtectedResourceMetadata(
            resource = optionalString(json, "resource"),
            authorizationServers = servers,
            scopesSupported = stringList(json, "scopes_supported"),
            bearerMethodsSupported = stringList(json, "bearer_methods_supported"),
        )
    }

    fun parseAuthorizationServer(
        body: String,
        expectedIssuer: String?,
    ): McpAuthorizationServerMetadata {
        val json = parseObject(body, "authorization server metadata")
        val issuer = requiredString(json, "issuer")
        if (expectedIssuer != null && normalizeIssuer(issuer) != normalizeIssuer(expectedIssuer)) {
            throw McpOAuthException(
                "issuer_mismatch",
                "authorization server issuer '$issuer' does not match '$expectedIssuer'",
            )
        }
        val auth = requiredUrl(json, "authorization_endpoint")
        val token = requiredUrl(json, "token_endpoint")
        val registration = optionalString(json, "registration_endpoint")?.let(::requireUrl)
        val pkceMethods = stringList(json, "code_challenge_methods_supported")
        if (pkceMethods.isNotEmpty() && pkceMethods.none { it.equals(S256, ignoreCase = true) }) {
            throw McpOAuthException("unsupported_pkce", "authorization server does not support S256")
        }
        return McpAuthorizationServerMetadata(
            issuer = issuer,
            authorizationEndpoint = auth,
            tokenEndpoint = token,
            registrationEndpoint = registration,
            scopesSupported = stringList(json, "scopes_supported"),
            codeChallengeMethodsSupported = pkceMethods,
            tokenEndpointAuthMethodsSupported = stringList(
                json,
                "token_endpoint_auth_methods_supported",
            ),
        )
    }

    fun discover(http: McpHttpClient, serverUrl: String): McpOAuthDiscoveryMetadata {
        val prm = fetchProtectedResource(http, serverUrl)
        val issuer = prm.authorizationServers.first()
        val server = fetchAuthorizationServer(http, issuer)
        return McpOAuthDiscoveryMetadata(prm, server)
    }

    private fun fetchProtectedResource(
        http: McpHttpClient,
        serverUrl: String,
    ): McpProtectedResourceMetadata = firstSuccessful(protectedResourceUrls(serverUrl)) { url ->
        parseProtectedResource(responseBody(http.get(url, acceptJson()), url))
    }

    private fun fetchAuthorizationServer(
        http: McpHttpClient,
        issuer: String,
    ): McpAuthorizationServerMetadata = firstSuccessful(authorizationServerUrls(issuer)) { url ->
        parseAuthorizationServer(responseBody(http.get(url, acceptJson()), url), issuer)
    }

    private fun <T> firstSuccessful(urls: List<String>, parse: (String) -> T): T {
        var lastError: McpOAuthException? = null
        for (url in urls) {
            try {
                return parse(url)
            } catch (error: McpOAuthException) {
                lastError = error
            }
        }
        throw lastError ?: McpOAuthException("discovery_failed", "OAuth discovery failed")
    }

    private fun responseBody(response: McpHttpResponse, url: String): String {
        if (!response.ok) {
            throw McpOAuthException(
                "discovery_http_${response.status}",
                "OAuth discovery failed ($url): HTTP ${response.status}",
            )
        }
        return response.body
    }

    private fun acceptJson(): Map<String, String> = mapOf("Accept" to "application/json")

    private fun parseObject(body: String, what: String): JSONObject = try {
        JSONObject(body)
    } catch (_: JSONException) {
        throw McpOAuthException("invalid_metadata", "$what is not valid JSON")
    }

    private fun requiredString(json: JSONObject, key: String): String =
        optionalString(json, key)
            ?: throw McpOAuthException("invalid_metadata", "missing '$key' in OAuth metadata")

    private fun requiredUrl(json: JSONObject, key: String): String =
        requireUrl(requiredString(json, key))

    private fun optionalString(json: JSONObject, key: String): String? =
        json.optString(key, "").trim().ifEmpty { null }

    private fun requireUrl(raw: String): String {
        val uri = parseUriOrNull(raw)
        if (uri?.scheme != "http" && uri?.scheme != "https" || uri?.host.isNullOrEmpty()) {
            throw McpOAuthException("invalid_metadata", "OAuth endpoint is not an absolute URL: $raw")
        }
        return raw
    }

    private fun stringList(json: JSONObject, key: String): List<String> {
        val array = json.optJSONArray(key) ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            array.optString(index, "").trim().ifEmpty { null }
        }
    }

    private fun normalizeIssuer(value: String): String =
        value.trim().trimEnd('/')
}

/** [P-57] RFC 7591 dynamic client registration helpers. */
object McpOAuthDcr {
    fun buildRegistrationJson(
        clientName: String,
        redirectUris: List<String>,
        scopes: String? = null,
    ): String {
        val uris = redirectUris.map { it.trim() }.filter { it.isNotEmpty() }
        if (uris.isEmpty() || uris.any { !isLoopbackRedirect(it) }) {
            throw McpOAuthException("invalid_redirect", "DCR requires loopback redirect URIs")
        }
        val json = JSONObject().apply {
            put("client_name", clientName.trim().ifEmpty { "OpenMinis" })
            put("redirect_uris", JSONArray(uris))
            put("grant_types", JSONArray(listOf("authorization_code", "refresh_token")))
            put("response_types", JSONArray(listOf("code")))
            put("token_endpoint_auth_method", "none")
            scopes?.trim()?.takeIf { it.isNotEmpty() }?.let { put("scope", it) }
        }
        return json.toString()
    }

    fun parseRegistrationResponse(body: String, nowMs: Long): McpDynamicClient {
        val json = parseJson(body)
        val clientId = json.optString("client_id", "").trim()
        if (clientId.isEmpty()) {
            throw McpOAuthException("invalid_dcr", "DCR response has no client_id")
        }
        val method = json.optString("token_endpoint_auth_method", "none")
            .trim().ifEmpty { "none" }
        return McpDynamicClient(
            clientId = clientId,
            clientSecret = json.optString("client_secret", "").ifEmpty { null },
            tokenEndpointAuthMethod = method,
            issuedAtMs = number(json, "client_id_issued_at") ?: nowMs,
            secretExpiresAtMs = number(json, "client_secret_expires_at") ?: 0L,
        )
    }

    fun isUsable(client: McpDynamicClient, nowMs: Long): Boolean =
        client.clientId.isNotBlank() &&
            (client.secretExpiresAtMs <= 0L || nowMs < client.secretExpiresAtMs)

    fun isLoopbackRedirect(raw: String): Boolean {
        val uri = parseUriOrNull(raw) ?: return false
        val host = uri.host?.lowercase().orEmpty()
        val loopback = host == "localhost" || host == "127.0.0.1" || host == "::1"
        return (uri.scheme == "http" || uri.scheme == "https") && loopback
    }

    private fun parseJson(body: String): JSONObject = try {
        JSONObject(body)
    } catch (_: JSONException) {
        throw McpOAuthException("invalid_dcr", "DCR response is not valid JSON")
    }

    private fun number(json: JSONObject, key: String): Long? =
        when (val raw = json.opt(key)) {
            is Number -> if (raw.toDouble().isFinite()) raw.toLong() else null
            is String -> raw.trim().toLongOrNull()
            else -> null
        }
}

data class McpOAuthErrorInfo(val code: String, val description: String?)

/** [P-57] Token endpoint request forms, response parsing and expiry helpers. */
@Suppress("TooManyFunctions", "LongParameterList")
object McpOAuthTokenProtocol {
    const val DEFAULT_NEAR_EXPIRY_SKEW_MS = 300_000L
    private const val MILLIS_PER_SECOND = 1000L
    private const val ERROR_DESCRIPTION_CHARS = 200

    fun buildExchangeForm(
        code: String,
        redirectUri: String,
        clientId: String,
        verifier: String,
        clientSecret: String?,
        resource: String?,
    ): Map<String, String> = linkedMapOf<String, String>().apply {
        put("grant_type", "authorization_code")
        put("code", code)
        put("redirect_uri", redirectUri)
        put("client_id", clientId)
        put("code_verifier", verifier)
        clientSecret?.takeIf { it.isNotEmpty() }?.let { put("client_secret", it) }
        resource?.takeIf { it.isNotEmpty() }?.let { put("resource", it) }
    }

    fun buildRefreshForm(
        refreshToken: String,
        clientId: String,
        clientSecret: String?,
        resource: String?,
        scope: String?,
    ): Map<String, String> = linkedMapOf<String, String>().apply {
        put("grant_type", "refresh_token")
        put("refresh_token", refreshToken)
        put("client_id", clientId)
        clientSecret?.takeIf { it.isNotEmpty() }?.let { put("client_secret", it) }
        resource?.takeIf { it.isNotEmpty() }?.let { put("resource", it) }
        scope?.trim()?.takeIf { it.isNotEmpty() }?.let { put("scope", it) }
    }

    fun buildClientCredentialsForm(
        clientId: String,
        clientSecret: String,
        scope: String?,
    ): Map<String, String> = linkedMapOf<String, String>().apply {
        put("grant_type", "client_credentials")
        put("client_id", clientId)
        clientSecret.takeIf { it.isNotEmpty() }?.let { put("client_secret", it) }
        scope?.trim()?.takeIf { it.isNotEmpty() }?.let { put("scope", it) }
    }

    /**
     * [P-57] RFC 6749 §2.3.1 client_secret_basic header. Returns null unless
     * the client is registered with basic auth and has a secret, so callers
     * keep client_secret_post for static/none clients.
     */
    fun basicAuthHeader(clientId: String, clientSecret: String?, authMethod: String?): String? {
        val isBasic = "client_secret_basic".equals(authMethod?.trim(), ignoreCase = true)
        if (clientSecret == null || !isBasic) return null
        val credentials = "${formEncode(clientId)}:${formEncode(clientSecret)}"
        return "Basic " + Base64.getEncoder()
            .encodeToString(credentials.toByteArray(Charsets.UTF_8))
    }

    private fun formEncode(value: String): String = URLEncoder.encode(value, "UTF-8")

    fun parseTokenResponse(body: String, nowMs: Long): McpOAuthTokens {
        val json = try {
            JSONObject(body)
        } catch (_: JSONException) {
            throw McpOAuthException("invalid_token_response", "token response is not valid JSON")
        }
        val access = json.optString("access_token", "")
        if (access.isEmpty()) {
            throw McpOAuthException("invalid_token_response", "token response has no access_token")
        }
        val expiresIn = number(json, "expires_in")
        val expiresAt = if (expiresIn != null && expiresIn > 0L) {
            nowMs + expiresIn * MILLIS_PER_SECOND
        } else {
            0L
        }
        return McpOAuthTokens(
            accessToken = access,
            refreshToken = json.optString("refresh_token", "").ifEmpty { null },
            tokenType = json.optString("token_type", "Bearer").ifEmpty { "Bearer" },
            expiresAtMs = expiresAt,
            scope = json.optString("scope", "").ifEmpty { null },
        )
    }

    fun parseError(body: String): McpOAuthErrorInfo {
        val json = try {
            JSONObject(body)
        } catch (_: JSONException) {
            null
        }
        val code = json?.optString("error", "")?.trim().orEmpty().ifEmpty { "server_error" }
        val description = json?.optString("error_description", "")?.trim()
            ?.take(ERROR_DESCRIPTION_CHARS)
            ?.ifEmpty { null }
        return McpOAuthErrorInfo(code, description)
    }

    fun isNearExpiry(
        tokens: McpOAuthTokens,
        nowMs: Long,
        skewMs: Long = DEFAULT_NEAR_EXPIRY_SKEW_MS,
    ): Boolean = tokens.expiresAtMs > 0L && tokens.expiresAtMs - nowMs <= skewMs

    private fun number(json: JSONObject, key: String): Long? =
        when (val raw = json.opt(key)) {
            is Number -> if (raw.toDouble().isFinite()) raw.toLong() else null
            is String -> raw.trim().toLongOrNull()
            else -> null
        }
}
