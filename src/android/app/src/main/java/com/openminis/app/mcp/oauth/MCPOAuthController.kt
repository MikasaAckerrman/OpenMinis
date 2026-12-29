package com.openminis.app.mcp.oauth

import android.content.Context
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import com.openminis.app.engine.McpOAuthCompleteResult
import com.openminis.app.engine.McpOAuthPending
import com.openminis.app.engine.McpOAuthStartResult
import com.openminis.app.engine.McpOAuthTokenProtocol
import com.openminis.app.engine.McpRefreshResult
import com.openminis.app.auth.OAuthCallbackServer
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.URLEncoder
import kotlin.coroutines.resume

/**
 * [T-android-mcp-oauth][P-57] Android OAuth controller for MCP: drives the
 * two-phase PKCE authorization through the shared [com.openminis.app.engine.McpOAuthEngine]
 * (discovery, DCR, state check, token exchange) and exposes single-flight
 * proactive/reactive refresh. Only the browser callback / Custom Tab stays
 * Android-specific; all protocol logic is pure-JVM tested in the engine.
 */
class MCPOAuthController(private val context: Context) {

    sealed class Result {
        object Success : Result()
        object Cancelled : Result()
        data class Failed(val message: String) : Result()
    }

    private val engine get() = MCPOAuthRuntime.engine(context)

    @Volatile
    private var callbackServer: OAuthCallbackServer? = null

    /**
     * Run the authorization flow for [server] against [oauth]. [serverUrl] is
     * the server's own URL (RFC 8707 resource indicator and discovery base).
     * Opens the authorization page in a Custom Tab, waits (up to 5 min) for
     * the loopback callback, verifies state, exchanges the code, and persists
     * tokens. Never throws — returns a [Result].
     */
    suspend fun authorize(server: String, serverUrl: String?, oauth: MCPOAuthConfig): Result {
        if (!oauth.isConfigured) {
            return Result.Failed("OAuth is not fully configured (client id + endpoints required).")
        }
        val redirect = redirectUri(oauth)
        val redirectHost = runCatching { URI(redirect).host?.lowercase() }.getOrNull()
        if (redirectHost != "localhost" && redirectHost != "127.0.0.1") {
            return Result.Failed("Redirect URI must be a loopback address, e.g. $DEFAULT_REDIRECT_URI.")
        }
        val config = oauth.toEngineConfig(MCPOAuthStore.clientSecret(context, server))
        val started = withContext(Dispatchers.IO) {
            engine.startAuthorization(
                server = server,
                serverUrl = serverUrl.orEmpty(),
                config = config,
                redirectUri = redirect,
                force = true,
            )
        }
        return when (started) {
            is McpOAuthStartResult.AlreadyAuthorized -> Result.Success
            is McpOAuthStartResult.Failed -> Result.Failed(started.message)
            is McpOAuthStartResult.NeedsAuthorization ->
                awaitCallbackAndComplete(server, redirect, started.transaction)
        }
    }

    /** Proactive refresh when near expiry; returns the engine result verbatim. */
    suspend fun refreshIfNeeded(
        server: String,
        serverUrl: String?,
        oauth: MCPOAuthConfig,
    ): McpRefreshResult {
        val config = oauth.toEngineConfig(MCPOAuthStore.clientSecret(context, server))
        return withContext(Dispatchers.IO) {
            engine.ensureFreshToken(server, serverUrl.orEmpty(), config)
        }
    }

    /** Explicit refresh; [reactive] = triggered by a 401 response. */
    suspend fun refresh(
        server: String,
        serverUrl: String?,
        oauth: MCPOAuthConfig,
        reactive: Boolean,
    ): McpRefreshResult {
        val config = oauth.toEngineConfig(MCPOAuthStore.clientSecret(context, server))
        return withContext(Dispatchers.IO) {
            engine.refresh(server, serverUrl.orEmpty(), config, reactive)
        }
    }

    private suspend fun awaitCallbackAndComplete(
        server: String,
        redirect: String,
        transaction: McpOAuthPending,
    ): Result {
        val port = runCatching { URI(redirect).port.takeIf { it > 0 } }.getOrNull() ?: LOOPBACK_PORT
        val callback = try {
            waitForCallback(server, port, transaction) ?: return Result.Cancelled
        } finally {
            callbackServer?.stop()
            callbackServer = null
        }
        val (code, state) = callback
        return when (
            val completed = withContext(Dispatchers.IO) {
                engine.completeAuthorization(server, transaction.transactionId, code, state)
            }
        ) {
            is McpOAuthCompleteResult.Authorized -> Result.Success
            is McpOAuthCompleteResult.Failed -> Result.Failed(completed.message)
        }
    }

    private suspend fun waitForCallback(
        server: String,
        port: Int,
        transaction: McpOAuthPending,
    ): Pair<String, String?>? = withContext(Dispatchers.IO) {
        callbackServer?.stop()
        callbackServer = null
        suspendCancellableCoroutine { cont ->
            val callback = OAuthCallbackServer(port) { code, state ->
                if (cont.isActive) cont.resume(code to state)
            }
            callbackServer = callback
            // If the user dismisses the Custom Tab, stop() fires this so
            // we don't hang until the OS eventually tears the socket down.
            callback.onExternalCancel = { if (cont.isActive) cont.resume(null) }
            callback.start()
            AppLogger.info(TAG, "[Authorize] '$server' callback server on :$port")
            cont.invokeOnCancellation {
                callback.stop()
                callbackServer = null
            }
            // Do NOT set FLAG_ACTIVITY_NEW_TASK — MainActivity is
            // singleTask (matches ClaudeOAuthManager's note about IME).
            CustomTabsIntent.Builder().setShowTitle(true).build()
                .launchUrl(context, Uri.parse(transaction.authorizationUrl))
            AppLogger.info(TAG, "[Authorize] '$server' opened Custom Tab")
        }
    }

    private fun redirectUri(oauth: MCPOAuthConfig): String =
        oauth.redirectUri?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_REDIRECT_URI

    companion object {
        private const val TAG = "MCPOAuthController"

        /**
         * Assemble the form-urlencoded token-exchange body for the
         * authorization_code grant (MCP auth spec / RFC 6749). client_secret is
         * included only when present; the RFC 8707 `resource` only when non-null.
         * Extracted for unit testing. Mirrors iOS authorize()'s token form.
         */
        internal fun buildTokenExchangeBody(
            code: String,
            redirect: String,
            clientId: String,
            verifier: String,
            clientSecret: String?,
            resource: String?,
        ): String = McpOAuthTokenProtocol.buildExchangeForm(
            code = code,
            redirectUri = redirect,
            clientId = clientId,
            verifier = verifier,
            clientSecret = clientSecret,
            resource = resource,
        ).entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }

        /** Fixed loopback port for MCP OAuth — distinct from ClaudeOAuthManager's
         *  54545 so a concurrent login never collides. Mirrors iOS 54546. */
        const val LOOPBACK_PORT = 54546
        const val DEFAULT_REDIRECT_URI = "http://localhost:$LOOPBACK_PORT/callback"
    }
}
