package com.openminis.app.mcp.oauth

import android.content.Context
import android.content.SharedPreferences
import com.openminis.app.logging.AppLogger
import com.openminis.app.util.EncryptedPrefsFactory
import org.json.JSONException
import org.json.JSONObject

/**
 * [T-android-mcp-oauth] Secret storage for MCP OAuth: the client secret and the
 * issued access / refresh tokens, per server, in EncryptedSharedPreferences —
 * the Android analog of iOS keeping these in the Keychain (distinct from the
 * non-secret [MCPOAuthConfig] that lives in servers.json). All keys are
 * namespaced by server id.
 */
@Suppress("TooManyFunctions")
object MCPOAuthStore {

    private const val TAG = "MCPOAuthStore"
    private const val FILE = "mcp_oauth_secrets"

    /** Issued tokens for a server. [expiresAtMs] is 0 when the server gave no
     *  expires_in (treated as "never proactively refresh"). */
    data class StoredTokens(
        val accessToken: String,
        val refreshToken: String?,
        val expiresAtMs: Long,
        val scope: String? = null,
    )

    /** [P-57] DCR client metadata persisted alongside id/secret. */
    data class StoredClientMeta(
        val tokenEndpointAuthMethod: String,
        val issuedAtMs: Long,
        val secretExpiresAtMs: Long,
    )

    @Volatile
    private var prefsRef: SharedPreferences? = null

    private fun prefs(context: Context): SharedPreferences =
        prefsRef ?: synchronized(this) {
            prefsRef ?: EncryptedPrefsFactory.safeCreate(context.applicationContext, FILE)
                .also { prefsRef = it }
        }

    private fun secretKey(server: String) = "secret::$server"
    private fun tokensKey(server: String) = "tokens::$server"
    private fun clientIdKey(server: String) = "client_id::$server"
    private fun clientMetaKey(server: String) = "client_meta::$server"

    // -- dynamic client (non-secret id; secret kept encrypted) --

    fun setClientId(context: Context, server: String, clientId: String?) {
        val p = prefs(context)
        if (clientId.isNullOrEmpty()) {
            p.edit().remove(clientIdKey(server)).apply()
        } else {
            p.edit().putString(clientIdKey(server), clientId).apply()
        }
    }

    fun clientId(context: Context, server: String): String? =
        prefs(context).getString(clientIdKey(server), null)?.takeIf { it.isNotEmpty() }

    fun setClientMeta(context: Context, server: String, meta: StoredClientMeta?) {
        val p = prefs(context)
        if (meta == null) {
            p.edit().remove(clientMetaKey(server)).apply()
            return
        }
        val json = JSONObject().apply {
            put("token_endpoint_auth_method", meta.tokenEndpointAuthMethod)
            put("issued_at_ms", meta.issuedAtMs)
            put("secret_expires_at_ms", meta.secretExpiresAtMs)
        }
        p.edit().putString(clientMetaKey(server), json.toString()).apply()
    }

    fun clientMeta(context: Context, server: String): StoredClientMeta? {
        val raw = prefs(context).getString(clientMetaKey(server), null) ?: return null
        return try {
            val o = JSONObject(raw)
            StoredClientMeta(
                tokenEndpointAuthMethod = o.optString("token_endpoint_auth_method", "none")
                    .trim()
                    .ifEmpty { "none" },
                issuedAtMs = o.optLong("issued_at_ms", 0L),
                secretExpiresAtMs = o.optLong("secret_expires_at_ms", 0L),
            )
        } catch (_: JSONException) {
            null
        }
    }

    // -- client secret --

    fun setClientSecret(context: Context, server: String, secret: String?) {
        val p = prefs(context)
        if (secret.isNullOrEmpty()) {
            p.edit().remove(secretKey(server)).apply()
        } else {
            p.edit().putString(secretKey(server), secret).apply()
        }
    }

    fun clientSecret(context: Context, server: String): String? =
        prefs(context).getString(secretKey(server), null)?.takeIf { it.isNotEmpty() }

    // -- tokens --

    fun setTokens(context: Context, server: String, tokens: StoredTokens) {
        val json = JSONObject().apply {
            put("access_token", tokens.accessToken)
            tokens.refreshToken?.let { put("refresh_token", it) }
            put("expires_at_ms", tokens.expiresAtMs)
            tokens.scope?.let { put("scope", it) }
        }
        prefs(context).edit().putString(tokensKey(server), json.toString()).apply()
    }

    fun tokens(context: Context, server: String): StoredTokens? {
        val raw = prefs(context).getString(tokensKey(server), null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            StoredTokens(
                accessToken = o.getString("access_token"),
                refreshToken = o.optString("refresh_token", "").ifBlank { null },
                expiresAtMs = o.optLong("expires_at_ms", 0L),
                scope = o.optString("scope", "").ifBlank { null },
            )
        }.onFailure { AppLogger.warning(TAG, "corrupt tokens for $server: ${it.message}") }
            .getOrNull()
    }

    fun isAuthorized(context: Context, server: String): Boolean =
        tokens(context, server)?.accessToken?.isNotEmpty() == true

    /** Forget issued tokens but keep the client secret (sign out, re-auth later). */
    fun signOut(context: Context, server: String) {
        prefs(context).edit().remove(tokensKey(server)).apply()
    }

    /** Forget everything for a server — tokens AND client secret (server deleted). */
    fun purge(context: Context, server: String) {
        prefs(context).edit()
            .remove(tokensKey(server))
            .remove(secretKey(server))
            .remove(clientIdKey(server))
            .remove(clientMetaKey(server))
            .apply()
    }
}
