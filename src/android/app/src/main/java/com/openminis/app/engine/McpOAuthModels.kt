package com.openminis.app.engine

import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

private const val HTTP_OK_MIN = 200
private const val HTTP_OK_MAX = 299
private const val PKCE_VERIFIER_CHARS = 64
private const val PKCE_STATE_CHARS = 24

/** [P-57] Minimal HTTP seam for OAuth discovery/DCR/token endpoints. */
data class McpHttpResponse(
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
) {
    val ok: Boolean get() = status in HTTP_OK_MIN..HTTP_OK_MAX
}

interface McpHttpClient {
    fun get(url: String, headers: Map<String, String> = emptyMap()): McpHttpResponse
    fun postForm(
        url: String,
        fields: Map<String, String>,
        headers: Map<String, String> = emptyMap(),
    ): McpHttpResponse
    fun postJson(
        url: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
    ): McpHttpResponse
}

data class McpProtectedResourceMetadata(
    val resource: String?,
    val authorizationServers: List<String>,
    val scopesSupported: List<String> = emptyList(),
    val bearerMethodsSupported: List<String> = emptyList(),
)

data class McpAuthorizationServerMetadata(
    val issuer: String,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val registrationEndpoint: String? = null,
    val scopesSupported: List<String> = emptyList(),
    val codeChallengeMethodsSupported: List<String> = emptyList(),
    val tokenEndpointAuthMethodsSupported: List<String> = emptyList(),
)

data class McpOAuthDiscoveryMetadata(
    val protectedResource: McpProtectedResourceMetadata,
    val server: McpAuthorizationServerMetadata,
)

data class McpDynamicClient(
    val clientId: String,
    val clientSecret: String? = null,
    val tokenEndpointAuthMethod: String = "none",
    val issuedAtMs: Long = 0L,
    val secretExpiresAtMs: Long = 0L,
)

data class McpOAuthTokens(
    val accessToken: String,
    val refreshToken: String? = null,
    val tokenType: String = "Bearer",
    val expiresAtMs: Long = 0L,
    val scope: String? = null,
)

data class McpOAuthPending(
    val serverName: String,
    val transactionId: String,
    val authorizationUrl: String,
    val state: String,
    val verifier: String,
    val redirectUri: String,
    val tokenEndpoint: String,
    val clientId: String,
    val clientSecret: String?,
    val resource: String?,
    val createdAtMs: Long,
    val tokenEndpointAuthMethod: String? = null,
)

sealed interface McpOAuthStartResult {
    data class NeedsAuthorization(val transaction: McpOAuthPending) : McpOAuthStartResult
    data class AlreadyAuthorized(val tokens: McpOAuthTokens) : McpOAuthStartResult
    data class Failed(val message: String) : McpOAuthStartResult
}

sealed interface McpOAuthCompleteResult {
    data class Authorized(val tokens: McpOAuthTokens) : McpOAuthCompleteResult
    data class Failed(val message: String, val needsAuth: Boolean = false) : McpOAuthCompleteResult
}

sealed interface McpRefreshResult {
    data class Refreshed(val tokens: McpOAuthTokens) : McpRefreshResult
    data class Unchanged(val tokens: McpOAuthTokens) : McpRefreshResult
    data class NeedsAuthorization(val reason: String) : McpRefreshResult
    data class Failed(val message: String, val temporary: Boolean = false) : McpRefreshResult
}

class McpOAuthException(val code: String, override val message: String) : Exception(message)

/** [P-57] Engine-side OAuth client configuration (pure, no Android types). */
data class McpOAuthClientConfig(
    /** `static` (user client), `dynamic` (discovery + DCR) or `client_credentials`. */
    val mode: String = "static",
    val clientId: String = "",
    val clientSecret: String? = null,
    val authorizationEndpoint: String = "",
    val tokenEndpoint: String = "",
    val registrationEndpoint: String? = null,
    val scopes: String? = null,
    val redirectUri: String? = null,
    val clientName: String = "OpenMinis",
)

/** [P-57] Durable OAuth state; Android adapter wraps EncryptedSharedPreferences. */
interface McpOAuthPersistence {
    fun loadClient(server: String): McpDynamicClient?
    fun saveClient(server: String, client: McpDynamicClient)
    fun clearClient(server: String)
    fun loadTokens(server: String): McpOAuthTokens?
    fun saveTokens(server: String, tokens: McpOAuthTokens)
    fun clearTokens(server: String)
}

/** Simple in-memory persistence for tests/non-persistent runtimes. */
class InMemoryMcpOAuthPersistence : McpOAuthPersistence {
    private val lock = Any()
    private val clients = HashMap<String, McpDynamicClient>()
    private val tokens = HashMap<String, McpOAuthTokens>()

    override fun loadClient(server: String): McpDynamicClient? =
        synchronized(lock) { clients[server] }

    override fun saveClient(server: String, client: McpDynamicClient) {
        synchronized(lock) { clients[server] = client }
    }

    override fun clearClient(server: String) {
        synchronized(lock) { clients.remove(server) }
    }

    override fun loadTokens(server: String): McpOAuthTokens? =
        synchronized(lock) { tokens[server] }

    override fun saveTokens(server: String, tokens: McpOAuthTokens) {
        synchronized(lock) { this.tokens[server] = tokens }
    }

    override fun clearTokens(server: String) {
        synchronized(lock) { tokens.remove(server) }
    }
}

/** [P-57] PKCE/resource helpers used by the OAuth engine (RFC 7636/8707). */
object McpOAuthPkce {
    private const val URL_SAFE =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
    private val random = SecureRandom()

    data class PkceParams(val verifier: String, val challenge: String, val state: String)

    fun randomUrlSafe(length: Int): String {
        val sb = StringBuilder(length)
        repeat(length) { sb.append(URL_SAFE[random.nextInt(URL_SAFE.length)]) }
        return sb.toString()
    }

    fun codeChallengeS256(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    fun newPkce(): PkceParams {
        val verifier = randomUrlSafe(PKCE_VERIFIER_CHARS)
        return PkceParams(verifier, codeChallengeS256(verifier), randomUrlSafe(PKCE_STATE_CHARS))
    }

    @Suppress("ReturnCount")
    fun canonicalResourceUri(raw: String?): String? {
        var s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        val hash = s.indexOf('#')
        if (hash >= 0) s = s.substring(0, hash)
        while (s.endsWith("/")) s = s.dropLast(1)
        if (s.isEmpty()) return null
        val uri = try {
            URI(s)
        } catch (_: java.net.URISyntaxException) {
            return null
        }
        if (uri.scheme.isNullOrEmpty() || uri.host.isNullOrEmpty()) return null
        return s
    }

    @Suppress("LongParameterList")
    fun buildAuthorizationUrl(
        authorizationEndpoint: String,
        clientId: String,
        redirectUri: String,
        pkce: PkceParams,
        resource: String?,
        scopes: String?,
    ): String {
        val params = buildList {
            add("response_type" to "code")
            add("client_id" to clientId)
            add("redirect_uri" to redirectUri)
            add("state" to pkce.state)
            add("code_challenge" to pkce.challenge)
            add("code_challenge_method" to "S256")
            add("access_type" to "offline")
            add("prompt" to "consent")
            if (!resource.isNullOrEmpty()) add("resource" to resource)
            if (!scopes.isNullOrBlank()) add("scope" to scopes.trim())
        }
        val query = params.joinToString("&") { (k, v) -> "$k=${enc(v)}" }
        val sep = if (authorizationEndpoint.contains('?')) "&" else "?"
        return "$authorizationEndpoint$sep$query"
    }

    private fun enc(v: String): String =
        URLEncoder.encode(v, "UTF-8").replace("+", "%20")
}
