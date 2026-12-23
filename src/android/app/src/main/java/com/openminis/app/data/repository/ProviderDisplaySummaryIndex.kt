package com.openminis.app.data.repository

import com.openminis.app.data.model.ProviderCredential
import com.openminis.app.data.model.ProviderInstance
import com.openminis.app.data.model.ProviderType
import java.security.MessageDigest

/**
 * [P-43c] Non-secret per-instance credential metadata index for
 * [ProviderRepository.displaySummaries].
 *
 * The summary rows need only three things: model count, the masked key and
 * whether the instance is configured. Previously every config revision
 * re-read (decrypted) every `apikey_<id>` entry and re-checked OAuth state for
 * all N instances, turning a model refresh into N decrypts. This index keeps
 * only non-secret metadata (masked key, presence flag, SHA-256 fingerprint for
 * change detection, configured flag) and tags each entry with a per-instance
 * credential generation:
 *
 *  - a config-only change reuses the cached metadata (0 key decrypts);
 *  - saving/deleting a key bumps only that instance's generation, so the next
 *    off-main summary pass refreshes only that row;
 *  - the raw key is never stored in the index.
 *
 * All key/OAuth reads in [metadataFor] are expected to run off the main
 * thread (the repository calls it inside `Dispatchers.IO`). [recordSave] runs
 * on the caller thread before the store write and uses the warm index to
 * detect a no-op rewrite without decrypting; only a cold instance (index
 * never populated for it) falls back to one read, preserving the pre-P-43c
 * "identical token rewrite does not churn sessions" contract.
 */
internal class ProviderDisplaySummaryIndex(
    private val readKey: (String) -> String?,
    private val containsKey: (String) -> Boolean,
    private val oauthConfigured: (ProviderInstance) -> Boolean,
    private val oauthVersion: () -> Long = { 0L },
) {
    data class Metadata(
        val generation: Long,
        val credentialType: ProviderCredential,
        val providerType: ProviderType,
        val maskedKey: String?,
        val hasKey: Boolean,
        val fingerprint: String?,
        val isConfigured: Boolean,
        val configuredReady: Boolean,
        val oauthVersion: Long = 0L,
    )

    private val lock = Any()
    private val generations = HashMap<String, Long>()
    private val metadata = HashMap<String, Metadata>()

    private companion object {
        const val MASK_SHORT_MAX = 8
        const val MASK_EDGE = 4
        const val HEX_SHIFT = 4
        const val HEX_RADIX = 16
        const val NIBBLE_MASK = 0xF
        const val BYTE_MASK = 0xFF
        const val HEX_CHARS_PER_BYTE = 2
    }

    fun generation(instanceId: String): Long = synchronized(lock) {
        generations[instanceId] ?: 0L
    }

    /** Same shape as the UI's maskKey (first 4 + … + last 4). */
    fun maskedKeyFor(key: String): String =
        if (key.length <= MASK_SHORT_MAX) {
            "••••"
        } else {
            key.take(MASK_EDGE) + "…" + key.takeLast(MASK_EDGE)
        }

    private fun fingerprint(key: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * HEX_CHARS_PER_BYTE) {
            for (b in digest) {
                val v = b.toInt() and BYTE_MASK
                append(Character.forDigit(v shr HEX_SHIFT, HEX_RADIX))
                append(Character.forDigit(v and NIBBLE_MASK, HEX_RADIX))
            }
        }
    }

    private fun Metadata.matches(instance: ProviderInstance?, generation: Long): Boolean =
        instance != null &&
            this.generation == generation &&
            credentialType == instance.credentialType &&
            providerType == instance.providerType

    private fun Metadata.isWarm(isOAuth: Boolean, currentOAuthVersion: Long): Boolean =
        configuredReady && (!isOAuth || oauthVersion == currentOAuthVersion)

    // Credential-store reads must never crash a summary pass (keystore
    // unavailable / corrupted prefs); a failed read degrades to the fallback.
    private inline fun <T> safeRead(fallback: T, block: () -> T): T = try {
        block()
    } catch (_: RuntimeException) {
        fallback
    }

    /**
     * Record a key write. MUST be called before the caller persists [key], so
     * the cold fallback reads the previous value. Returns true when the stored
     * value actually changed (callers bump the global credential generation).
     */
    fun recordSave(instance: ProviderInstance?, instanceId: String, key: String): Boolean {
        val fp = fingerprint(key)
        val snapshot = synchronized(lock) {
            val gen = generations[instanceId] ?: 0L
            metadata[instanceId]?.takeIf { it.matches(instance, gen) }
        }
        val changed = if (snapshot != null) {
            snapshot.fingerprint != fp || !snapshot.hasKey
        } else {
            safeRead<String?>(null) { readKey(instanceId) } != key
        }
        synchronized(lock) {
            val currentGen = generations[instanceId] ?: 0L
            if (!changed) {
                if (snapshot == null && instance != null) {
                    val isOAuth = instance.credentialType == ProviderCredential.oauth
                    metadata[instanceId] = Metadata(
                        generation = currentGen,
                        credentialType = instance.credentialType,
                        providerType = instance.providerType,
                        maskedKey = maskedKeyFor(key),
                        hasKey = true,
                        fingerprint = fp,
                        isConfigured = !isOAuth && key.isNotBlank(),
                        configuredReady = !isOAuth,
                    )
                }
            } else {
                val newGen = currentGen + 1
                generations[instanceId] = newGen
                if (instance == null) {
                    metadata.remove(instanceId)
                } else {
                    val isOAuth = instance.credentialType == ProviderCredential.oauth
                    metadata[instanceId] = Metadata(
                        generation = newGen,
                        credentialType = instance.credentialType,
                        providerType = instance.providerType,
                        maskedKey = maskedKeyFor(key),
                        hasKey = true,
                        fingerprint = fp,
                        isConfigured = !isOAuth && key.isNotBlank(),
                        configuredReady = !isOAuth,
                    )
                }
            }
        }
        return changed
    }

    /**
     * Record a key delete. Returns true when a key existed (callers bump the
     * global credential generation). Warm entries answer from the index
     * without touching the credential store.
     */
    fun recordDelete(instance: ProviderInstance?, instanceId: String): Boolean {
        var cached: Metadata? = null
        synchronized(lock) {
            val gen = generations[instanceId] ?: 0L
            val m = metadata[instanceId]
            if (m != null && m.generation == gen) cached = m
        }
        val existed = cached?.hasKey ?: safeRead(false) { containsKey(instanceId) }
        if (!existed) return false
        synchronized(lock) {
            val newGen = (generations[instanceId] ?: 0L) + 1
            generations[instanceId] = newGen
            if (instance != null) {
                val isOAuth = instance.credentialType == ProviderCredential.oauth
                metadata[instanceId] = Metadata(
                    generation = newGen,
                    credentialType = instance.credentialType,
                    providerType = instance.providerType,
                    maskedKey = null,
                    hasKey = false,
                    fingerprint = null,
                    isConfigured = false,
                    configuredReady = !isOAuth,
                )
            } else {
                metadata.remove(instanceId)
            }
            return true
        }
    }

    /** Drop all cached state for a removed instance. */
    fun forget(instanceId: String) {
        synchronized(lock) {
            generations.remove(instanceId)
            metadata.remove(instanceId)
        }
    }

    /**
     * Metadata for one row. Runs on [ProviderRepository]'s IO summary pass:
     * a warm entry is returned as-is (no key decrypt); a cold or OAuth-dirty
     * entry performs the needed read(s) and caches the result. OAuth rows also
     * require the process-wide OAuth auth version to match, so credential-store
     * changes outside [recordSave] (manual bearer, token import, logout, token
     * refresh) re-check only `oauthConfigured` on the next pass without
     * re-reading the API-key mirror.
     */
    fun metadataFor(instance: ProviderInstance): Metadata {
        var cached: Metadata? = null
        var gen = 0L
        synchronized(lock) {
            gen = generations[instance.id] ?: 0L
            cached = metadata[instance.id]?.takeIf { it.matches(instance, gen) }
        }
        val hit = cached
        val isOAuth = instance.credentialType == ProviderCredential.oauth
        val currentOAuthVersion = if (isOAuth) oauthVersion() else 0L
        if (hit?.isWarm(isOAuth, currentOAuthVersion) == true) return hit

        // An OAuth-dirty entry already carries the key-derived fields from
        // recordSave/recordDelete; only the auth check needs a fresh read.
        val key = if (hit != null) null else safeRead<String?>(null) { readKey(instance.id) }
        val configured = if (isOAuth) {
            safeRead(false) { oauthConfigured(instance) }
        } else {
            hit?.isConfigured ?: !key.isNullOrBlank()
        }
        val fresh = if (hit != null) {
            hit.copy(
                isConfigured = configured,
                configuredReady = true,
                oauthVersion = if (isOAuth) currentOAuthVersion else hit.oauthVersion,
            )
        } else {
            Metadata(
                generation = gen,
                credentialType = instance.credentialType,
                providerType = instance.providerType,
                maskedKey = key?.let(::maskedKeyFor),
                hasKey = key != null,
                fingerprint = key?.let(::fingerprint),
                isConfigured = configured,
                configuredReady = true,
                oauthVersion = if (isOAuth) currentOAuthVersion else 0L,
            )
        }
        synchronized(lock) {
            val currentGen = generations[instance.id] ?: 0L
            val current = metadata[instance.id]
            if (currentGen == gen && current == hit) {
                metadata[instance.id] = fresh
            }
        }
        return fresh
    }
}
