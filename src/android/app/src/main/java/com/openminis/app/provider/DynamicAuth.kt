package com.openminis.app.provider

import com.openminis.app.data.model.LLMError
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * [P-23] A credential resolved for one request attempt. `scope` and
 * `fingerprint` bind the token to the provider instance/account that produced
 * it; a source returning a token from another scope is rejected before it can
 * reach the wire.
 */
data class AuthToken(
    val value: String,
    val fingerprint: String,
    val scope: String,
)

/**
 * Source of per-attempt auth material. `forceRefresh=true` is only used after
 * an auth rejection (401/403 mapped to InvalidApiKey); `rejectedToken` lets
 * the source coalesce concurrent refreshes instead of rotating twice.
 */
fun interface AuthTokenSource {
    suspend fun resolve(forceRefresh: Boolean, rejectedToken: String?): AuthToken?
}

/**
 * [P-23] Per-attempt dynamic auth coordinator.
 *
 *  - every request attempt calls [currentToken], so an engine retry / next
 *    turn picks up a token refreshed or rotated since the previous attempt;
 *  - a 401 maps to one [refreshAfterUnauthorized] call; concurrent 401s on
 *    the same provider share the refreshed token instead of issuing parallel
 *    refreshes (the OAuth manager keeps its own single-flight mutex too);
 *  - scope and fingerprint mismatches fail closed with InvalidApiKey.
 */
class DynamicAuth(
    private val expectedScope: String,
    private val expectedFingerprint: String,
    private val source: AuthTokenSource,
) {
    private val refreshMutex = Mutex()

    @Volatile
    private var cached: AuthToken? = null

    @Volatile
    private var forcedRefreshes: Int = 0

    fun refreshAttempts(): Int = forcedRefreshes

    suspend fun currentToken(): AuthToken {
        val token = source.resolve(forceRefresh = false, rejectedToken = null)
            ?: throw LLMError.InvalidApiKey("auth token unavailable")
        return validate(token)
    }

    /**
     * Refresh once after a rejected token. [rejectedToken] is the credential
     * the failed attempt actually sent; if another attempt already rotated it
     * (cached differs), this returns the replacement without a second refresh.
     * Returns null when the source has no replacement (or returns the same
     * rejected token), which the caller turns into InvalidApiKey instead of
     * retrying forever.
     */
    suspend fun refreshAfterUnauthorized(rejectedToken: String): AuthToken? {
        val snapshot = cached
        if (snapshot != null && snapshot.value != rejectedToken) return snapshot
        return refreshMutex.withLock {
            val current = cached
            if (current != null && current.value != rejectedToken) {
                return@withLock current
            }
            forcedRefreshes += 1
            val fresh = source.resolve(forceRefresh = true, rejectedToken = rejectedToken)
                ?: return@withLock null
            if (fresh.value.isBlank()) return@withLock null
            val validated = validate(fresh)
            if (validated.value == rejectedToken) {
                return@withLock null
            }
            validated
        }
    }

    private fun validate(token: AuthToken): AuthToken {
        val error = when {
            token.value.isBlank() -> "empty auth token"
            token.scope != expectedScope -> "auth scope mismatch"
            token.fingerprint != expectedFingerprint -> "auth fingerprint mismatch"
            else -> null
        }
        if (error != null) throw LLMError.InvalidApiKey(error)
        cached = token
        return token
    }
}
