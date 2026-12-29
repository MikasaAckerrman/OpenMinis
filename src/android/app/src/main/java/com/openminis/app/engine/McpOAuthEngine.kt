package com.openminis.app.engine

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val TRANSACTION_ID_CHARS = 16

/**
 * [P-57] OAuth engine for MCP servers: discovery, cached metadata (24 h),
 * Dynamic Client Registration, two-phase PKCE authorization, single-flight
 * refresh (proactive/reactive) and token persistence.
 *
 * A per-server [Mutex] makes start/complete/refresh single-flight inside the
 * process; refresh double-checks the observed access token after acquiring
 * the lock so a waiter reuses the winner's token without a second refresh
 * request (protects refresh-token rotation).
 */
@Suppress("LongParameterList", "TooManyFunctions", "ReturnCount", "ThrowsCount")
class McpOAuthEngine(
    private val http: McpHttpClient,
    private val persistence: McpOAuthPersistence,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val discoveryTtlMs: Long = DEFAULT_DISCOVERY_TTL_MS,
    private val pendingTtlMs: Long = DEFAULT_PENDING_TTL_MS,
    private val nearExpirySkewMs: Long = McpOAuthTokenProtocol.DEFAULT_NEAR_EXPIRY_SKEW_MS,
    private val pkceFactory: () -> McpOAuthPkce.PkceParams = { McpOAuthPkce.newPkce() },
    private val transactionIdFactory: () -> String = { McpOAuthPkce.randomUrlSafe(TRANSACTION_ID_CHARS) },
) {
    private data class CachedDiscovery(val discovery: McpOAuthDiscoveryMetadata, val fetchedAtMs: Long)

    private data class ResolvedClient(
        val clientId: String,
        val clientSecret: String?,
        val authorizationEndpoint: String,
        val tokenEndpoint: String,
        val resource: String?,
        val tokenEndpointAuthMethod: String? = null,
    )

    private val discoveryCache = HashMap<String, CachedDiscovery>()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val pending = ConcurrentHashMap<String, McpOAuthPending>()

    @Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException")
    suspend fun startAuthorization(
        server: String,
        serverUrl: String,
        config: McpOAuthClientConfig,
        redirectUri: String,
        force: Boolean = false,
    ): McpOAuthStartResult = lockFor(server).withLock {
        try {
            startLocked(server, serverUrl, config, redirectUri, force)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            McpOAuthStartResult.Failed(error.message ?: "OAuth authorization failed")
        }
    }

    @Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException")
    suspend fun completeAuthorization(
        server: String,
        transactionId: String,
        code: String?,
        state: String?,
    ): McpOAuthCompleteResult = lockFor(server).withLock {
        try {
            completeLocked(server, transactionId, code, state)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            McpOAuthCompleteResult.Failed(error.message ?: "OAuth token exchange failed")
        }
    }

    /**
     * Refresh [server]'s tokens. [reactive] = triggered by a 401; network/5xx
     * failures then fail hard instead of returning the rejected token.
     */
    @Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException")
    suspend fun refresh(
        server: String,
        serverUrl: String,
        config: McpOAuthClientConfig,
        reactive: Boolean,
    ): McpRefreshResult {
        val observed = persistence.loadTokens(server)?.accessToken
        return lockFor(server).withLock {
            try {
                refreshLocked(server, serverUrl, config, reactive, observed)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                failSoft(server, reactive, "OAuth refresh failed: ${error.message}")
            }
        }
    }

    /** Proactive refresh only when the token is near expiry and has a refresh token. */
    suspend fun ensureFreshToken(
        server: String,
        serverUrl: String,
        config: McpOAuthClientConfig,
    ): McpRefreshResult {
        val current = persistence.loadTokens(server)
            ?: return McpRefreshResult.NeedsAuthorization("no_credentials")
        if (!McpOAuthTokenProtocol.isNearExpiry(current, clock(), nearExpirySkewMs) ||
            current.refreshToken.isNullOrBlank()
        ) {
            return McpRefreshResult.Unchanged(current)
        }
        return refresh(server, serverUrl, config, reactive = false)
    }

    fun clearCachesForTests() {
        synchronized(discoveryCache) { discoveryCache.clear() }
        pending.clear()
    }

    private fun lockFor(server: String): Mutex =
        locks.getOrPut(server.trim().lowercase()) { Mutex() }

    private suspend fun startLocked(
        server: String,
        serverUrl: String,
        config: McpOAuthClientConfig,
        redirectUri: String,
        force: Boolean,
    ): McpOAuthStartResult {
        val now = clock()
        if (!force) {
            val existingTokens = persistence.loadTokens(server)
            if (existingTokens != null &&
                existingTokens.accessToken.isNotEmpty() &&
                !McpOAuthTokenProtocol.isNearExpiry(existingTokens, now, nearExpirySkewMs)
            ) {
                return McpOAuthStartResult.AlreadyAuthorized(existingTokens)
            }
        }
        val previous = pending[server]
        if (previous != null && now - previous.createdAtMs <= pendingTtlMs) {
            return McpOAuthStartResult.NeedsAuthorization(previous)
        }
        pending.remove(server)
        val mode = config.mode.trim().lowercase().ifEmpty { "static" }
        if (mode == "client_credentials") {
            return McpOAuthStartResult.AlreadyAuthorized(
                clientCredentials(server, serverUrl, config, now),
            )
        }
        val resolved = when (mode) {
            "dynamic" -> resolveDynamic(server, serverUrl, config, redirectUri, now)
            else -> resolveStatic(serverUrl, config)
        }
        val pkce = pkceFactory()
        val transactionId = transactionIdFactory()
        val url = McpOAuthPkce.buildAuthorizationUrl(
            authorizationEndpoint = resolved.authorizationEndpoint,
            clientId = resolved.clientId,
            redirectUri = redirectUri,
            pkce = pkce,
            resource = resolved.resource,
            scopes = config.scopes,
        )
        val transaction = McpOAuthPending(
            serverName = server,
            transactionId = transactionId,
            authorizationUrl = url,
            state = pkce.state,
            verifier = pkce.verifier,
            redirectUri = redirectUri,
            tokenEndpoint = resolved.tokenEndpoint,
            clientId = resolved.clientId,
            clientSecret = resolved.clientSecret,
            resource = resolved.resource,
            createdAtMs = now,
            tokenEndpointAuthMethod = resolved.tokenEndpointAuthMethod,
        )
        pending[server] = transaction
        return McpOAuthStartResult.NeedsAuthorization(transaction)
    }

    private fun resolveStatic(
        serverUrl: String,
        config: McpOAuthClientConfig,
    ): ResolvedClient {
        if (config.clientId.isBlank() ||
            config.authorizationEndpoint.isBlank() ||
            config.tokenEndpoint.isBlank()
        ) {
            throw McpOAuthException(
                "invalid_config",
                "OAuth is not fully configured (client id + endpoints required).",
            )
        }
        return ResolvedClient(
            clientId = config.clientId,
            clientSecret = config.clientSecret,
            authorizationEndpoint = config.authorizationEndpoint,
            tokenEndpoint = config.tokenEndpoint,
            resource = McpOAuthPkce.canonicalResourceUri(serverUrl),
            tokenEndpointAuthMethod = if (config.clientSecret.isNullOrEmpty()) {
                "none"
            } else {
                "client_secret_post"
            },
        )
    }

    private fun resolveDynamic(
        server: String,
        serverUrl: String,
        config: McpOAuthClientConfig,
        redirectUri: String,
        now: Long,
    ): ResolvedClient {
        val discovery = discoveryFor(serverUrl, now)
        val client = usableClient(server, config, discovery, redirectUri, now)
        return ResolvedClient(
            clientId = config.clientId.ifBlank { client.clientId },
            clientSecret = config.clientSecret ?: client.clientSecret,
            authorizationEndpoint = config.authorizationEndpoint
                .ifBlank { discovery.server.authorizationEndpoint },
            tokenEndpoint = config.tokenEndpoint.ifBlank { discovery.server.tokenEndpoint },
            resource = McpOAuthPkce.canonicalResourceUri(serverUrl),
            tokenEndpointAuthMethod = client.tokenEndpointAuthMethod,
        )
    }

    private fun usableClient(
        server: String,
        config: McpOAuthClientConfig,
        discovery: McpOAuthDiscoveryMetadata,
        redirectUri: String,
        now: Long,
    ): McpDynamicClient {
        if (config.clientId.isNotBlank()) {
            return McpDynamicClient(
                clientId = config.clientId,
                clientSecret = config.clientSecret,
                tokenEndpointAuthMethod = if (config.clientSecret.isNullOrEmpty()) {
                    "none"
                } else {
                    "client_secret_post"
                },
            )
        }
        val cached = persistence.loadClient(server)
        if (cached != null && McpOAuthDcr.isUsable(cached, now)) return cached
        val registrationEndpoint = discovery.server.registrationEndpoint
            ?: config.registrationEndpoint
            ?: throw McpOAuthException(
                "dcr_unavailable",
                "Authorization server does not advertise dynamic client registration.",
            )
        val scopes = config.scopes ?: discovery.protectedResource.scopesSupported
            .joinToString(" ")
            .ifEmpty { null }
        val body = McpOAuthDcr.buildRegistrationJson(config.clientName, listOf(redirectUri), scopes)
        val response = http.postJson(
            registrationEndpoint,
            body,
            mapOf("Accept" to "application/json", "Content-Type" to "application/json"),
        )
        if (!response.ok) {
            throw McpOAuthException("dcr_failed", "Dynamic client registration failed (${response.status})")
        }
        val client = McpOAuthDcr.parseRegistrationResponse(response.body, now)
        persistence.saveClient(server, client)
        return client
    }

    private fun discoveryFor(serverUrl: String, now: Long): McpOAuthDiscoveryMetadata {
        synchronized(discoveryCache) {
            val cached = discoveryCache[serverUrl]
            if (cached != null && now - cached.fetchedAtMs < discoveryTtlMs) return cached.discovery
        }
        val discovered = McpOAuthDiscovery.discover(http, serverUrl)
        synchronized(discoveryCache) {
            discoveryCache[serverUrl] = CachedDiscovery(discovered, now)
        }
        return discovered
    }

    private fun clientCredentials(
        server: String,
        serverUrl: String,
        config: McpOAuthClientConfig,
        now: Long,
    ): McpOAuthTokens {
        val endpoint = config.tokenEndpoint.ifBlank {
            discoveryFor(serverUrl, now).server.tokenEndpoint
        }
        val clientId = config.clientId.ifBlank {
            persistence.loadClient(server)?.clientId.orEmpty()
        }
        val clientSecret = config.clientSecret
            ?: persistence.loadClient(server)?.clientSecret
            ?: throw McpOAuthException(
                "invalid_config",
                "client_credentials requires a client secret.",
            )
        if (clientId.isBlank() || endpoint.isBlank()) {
            throw McpOAuthException(
                "invalid_config",
                "client_credentials requires client id and token endpoint.",
            )
        }
        val form = McpOAuthTokenProtocol.buildClientCredentialsForm(
            clientId, clientSecret, config.scopes,
        )
        val response = http.postForm(endpoint, form)
        if (!response.ok) {
            throw McpOAuthException(
                "token_failed",
                "Client credentials token request failed (${response.status})",
            )
        }
        val tokens = McpOAuthTokenProtocol.parseTokenResponse(response.body, now)
        persistence.saveTokens(server, tokens)
        return tokens
    }

    private fun completeLocked(
        server: String,
        transactionId: String,
        code: String?,
        state: String?,
    ): McpOAuthCompleteResult {
        val transaction = pending[server]
        if (transaction == null || transaction.transactionId != transactionId) {
            return McpOAuthCompleteResult.Failed("No pending OAuth authorization for '$server'.")
        }
        val now = clock()
        if (now - transaction.createdAtMs > pendingTtlMs) {
            pending.remove(server)
            return McpOAuthCompleteResult.Failed("OAuth authorization timed out.")
        }
        if (state.isNullOrBlank() || state != transaction.state) {
            return McpOAuthCompleteResult.Failed("State mismatch in the OAuth callback.")
        }
        if (code.isNullOrBlank()) {
            return McpOAuthCompleteResult.Failed("OAuth callback has no authorization code.")
        }
        pending.remove(server)
        val basicAuth = McpOAuthTokenProtocol.basicAuthHeader(
            transaction.clientId,
            transaction.clientSecret,
            transaction.tokenEndpointAuthMethod,
        )
        val form = McpOAuthTokenProtocol.buildExchangeForm(
            code = code,
            redirectUri = transaction.redirectUri,
            clientId = transaction.clientId,
            verifier = transaction.verifier,
            clientSecret = if (basicAuth == null) transaction.clientSecret else null,
            resource = transaction.resource,
        )
        val headers = buildMap {
            put("Accept", "application/json")
            basicAuth?.let { put("Authorization", it) }
        }
        val response = http.postForm(
            transaction.tokenEndpoint,
            form,
            headers,
        )
        if (!response.ok) {
            val error = McpOAuthTokenProtocol.parseError(response.body)
            val detail = error.description?.let { ": $it" } ?: ""
            return McpOAuthCompleteResult.Failed(
                "Token exchange failed (${response.status}): ${error.code}$detail",
                needsAuth = true,
            )
        }
        val tokens = McpOAuthTokenProtocol.parseTokenResponse(response.body, now)
        persistence.saveTokens(server, tokens)
        return McpOAuthCompleteResult.Authorized(tokens)
    }

    private fun refreshLocked(
        server: String,
        serverUrl: String,
        config: McpOAuthClientConfig,
        reactive: Boolean,
        observedAccessToken: String?,
    ): McpRefreshResult {
        val current = persistence.loadTokens(server)
            ?: return McpRefreshResult.NeedsAuthorization("no_credentials")
        if (observedAccessToken != null && current.accessToken != observedAccessToken) {
            return McpRefreshResult.Unchanged(current)
        }
        val refreshToken = current.refreshToken
        if (refreshToken.isNullOrBlank()) {
            return if (reactive) {
                McpRefreshResult.NeedsAuthorization("no_refresh_token")
            } else {
                McpRefreshResult.Unchanged(current)
            }
        }
        val endpoint = refreshEndpoint(server, serverUrl, config)
        val storedClient = if (config.clientId.isBlank()) persistence.loadClient(server) else null
        val clientId = config.clientId.ifBlank { storedClient?.clientId.orEmpty() }
        val clientSecret = config.clientSecret ?: storedClient?.clientSecret
        val basicAuth = McpOAuthTokenProtocol.basicAuthHeader(
            clientId,
            clientSecret,
            storedClient?.tokenEndpointAuthMethod,
        )
        val form = McpOAuthTokenProtocol.buildRefreshForm(
            refreshToken = refreshToken,
            clientId = clientId,
            clientSecret = if (basicAuth == null) clientSecret else null,
            resource = McpOAuthPkce.canonicalResourceUri(serverUrl),
            scope = current.scope,
        )
        val headers = buildMap {
            put("Accept", "application/json")
            basicAuth?.let { put("Authorization", it) }
        }
        val response = http.postForm(endpoint, form, headers)
        if (!response.ok) {
            return handleRefreshFailure(server, config, reactive, current, response)
        }
        val parsed = McpOAuthTokenProtocol.parseTokenResponse(response.body, clock())
        val next = parsed.copy(
            refreshToken = parsed.refreshToken ?: current.refreshToken,
            scope = parsed.scope ?: current.scope,
        )
        persistence.saveTokens(server, next)
        return McpRefreshResult.Refreshed(next)
    }

    private fun refreshEndpoint(
        server: String,
        serverUrl: String,
        config: McpOAuthClientConfig,
    ): String {
        if (config.tokenEndpoint.isNotBlank()) return config.tokenEndpoint
        val discovery = discoveryFor(serverUrl, clock())
        return discovery.server.tokenEndpoint.ifBlank {
            throw McpOAuthException("invalid_config", "OAuth token endpoint is missing")
        }
    }

    private fun handleRefreshFailure(
        server: String,
        config: McpOAuthClientConfig,
        reactive: Boolean,
        current: McpOAuthTokens,
        response: McpHttpResponse,
    ): McpRefreshResult {
        val error = McpOAuthTokenProtocol.parseError(response.body)
        return when (error.code) {
            "invalid_grant" -> {
                persistence.clearTokens(server)
                McpRefreshResult.NeedsAuthorization("invalid_grant")
            }
            "invalid_client", "unauthorized_client" -> {
                if (config.clientId.isNotBlank()) {
                    McpRefreshResult.Failed(
                        "MCP OAuth client was rejected by the authorization server (invalid_client).",
                    )
                } else {
                    persistence.clearTokens(server)
                    McpRefreshResult.NeedsAuthorization("invalid_client")
                }
            }
            else -> failSoft(
                server,
                reactive,
                "OAuth refresh failed (${response.status}): ${error.code}",
                current,
            )
        }
    }

    private fun failSoft(
        server: String,
        reactive: Boolean,
        message: String,
        current: McpOAuthTokens? = null,
    ): McpRefreshResult {
        if (!reactive) {
            val tokens = current ?: persistence.loadTokens(server)
            if (tokens != null) return McpRefreshResult.Unchanged(tokens)
        }
        return McpRefreshResult.Failed(message, temporary = true)
    }

    companion object {
        const val DEFAULT_DISCOVERY_TTL_MS = 24 * 60 * 60 * 1000L
        const val DEFAULT_PENDING_TTL_MS = 5 * 60 * 1000L
    }
}
