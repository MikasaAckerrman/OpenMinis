package com.openminis.app.provider

import android.content.Context
import com.openminis.app.auth.OAuthManager
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.ModelEntry
import com.openminis.app.data.model.ModelGroup
import com.openminis.app.data.model.ProviderInstance
import com.openminis.app.data.repository.ProviderRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** [P-45c] Result of resolving the provider for a session-open path. */
sealed interface ProviderResolution {
    /** Provider built from the current credential/config snapshot. */
    data class Ready(
        val instance: ProviderInstance,
        val entry: ModelEntry,
        val provider: LLMProvider,
        val group: ModelGroup? = null,
        val credentialGeneration: Int,
        val oauthVersion: Long,
        val configRevision: Long,
    ) : ProviderResolution

    /** Resolution stopped before building a provider. No secret is included. */
    data class Unavailable(
        val reason: ProviderResolutionReason,
        val entryId: String? = null,
        val groupId: String? = null,
    ) : ProviderResolution

    /** ProviderFactory threw while building; carries only the exception type. */
    data class Failed(
        val entryId: String?,
        val groupId: String?,
        val errorType: String,
    ) : ProviderResolution

    /**
     * Credential, OAuth or config revision changed during every build attempt.
     * Fail closed instead of returning a provider built from a stale key.
     */
    data class Stale(
        val entryId: String?,
        val groupId: String?,
        val attempts: Int,
    ) : ProviderResolution
}

enum class ProviderResolutionReason {
    MissingGroup,
    NoEnabledMember,
    MissingEntry,
    MissingInstance,
    MissingCredential,
    InvalidBinding,
}

/**
 * [P-45c] Non-UI suspend/IO contract for resolving the provider that opens a
 * session: draft defaults, persisted model bindings, group members, fallback
 * order and credential rebuilds. It mirrors the resolution rules currently in
 * ChatViewModel so P-45u can move main-thread key reads and
 * ProviderFactory.create off Main without changing priority order:
 *
 *  - every config/key read and ProviderFactory.create runs inside
 *    [withContext] on [ioDispatcher], never on the caller's Main dispatcher;
 *  - [ProviderRepository.awaitConfigLoaded] is awaited first;
 *  - credentialGeneration, OAuthManager.authVersion and config revision are
 *    compared around each build; a concurrent change retries once and then
 *    fails as [ProviderResolution.Stale] instead of returning a stale provider;
 *  - group resolution skips disabled instances and honors preferredEntryId
 *    only while it is still an enabled member (else the first enabled one);
 *  - explicit entry binding stays pinned (no silent cross-provider fallback).
 */
class ProviderSessionResolver(
    private val repository: ProviderRepository,
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Test seam: replace ProviderFactory.create (e.g. to mutate generation mid-build). */
    @Volatile
    internal var providerBuilderForTest: ((ProviderInstance, String, LLMModel) -> LLMProvider)? = null

    private val builder = ProviderResolutionBuilder(repository) { instance, apiKey, model ->
        providerBuilderForTest?.invoke(instance, apiKey, model)
            ?: ProviderFactory.create(instance, apiKey, model, context)
    }

    /** Resolve an explicit model entry (persisted "entry" binding / model_id restore). */
    suspend fun resolveEntry(entryId: String): ProviderResolution =
        resolveStable(entryId, null) { resolveEntryOnce(repository, builder, entryId) }

    /** Resolve a group member, honoring [preferredEntryId] only if still enabled. */
    suspend fun resolveGroup(groupId: String, preferredEntryId: String? = null): ProviderResolution =
        resolveStable(null, groupId) { resolveGroupOnce(repository, builder, groupId, preferredEntryId) }

    /** Parse and resolve a persisted model_binding JSON ("group" or "entry"). */
    suspend fun restoreBinding(bindingJson: String?): ProviderResolution =
        resolveStable(null, null) { resolveBindingOnce(repository, builder, bindingJson) }

    /**
     * Draft/new-chat resolution: [initialGroupId] or the default primary
     * group first, then last-used visible entry, then newest text entry.
     */
    suspend fun resolveNewChat(initialGroupId: String? = null): ProviderResolution =
        resolveStable(null, initialGroupId) {
            resolveNewChatOnce(repository, builder, initialGroupId)
        }

    /** Next usable member after [currentEntryId] in declaration order (cyclic). */
    suspend fun resolveNextFallback(groupId: String, currentEntryId: String): ProviderResolution =
        resolveStable(currentEntryId, groupId) {
            resolveNextFallbackOnce(repository, builder, groupId, currentEntryId)
        }

    /**
     * Ordered fallback chain for a group: starts after the current route,
     * deduplicates identical model+endpoint routes, keeps same-model entries
     * on another endpoint, and skips disabled/missing-key/failed candidates.
     * Returns an empty list if the group is missing or its snapshot is stale.
     */
    suspend fun resolveFallbackChain(
        groupId: String,
        currentEntryId: String?,
    ): List<ProviderResolution.Ready> = withContext(ioDispatcher) {
        repository.awaitConfigLoaded()
        var attempts = 0
        var latest: List<ProviderResolution.Ready> = emptyList()
        var stable = false
        while (attempts < MAX_ATTEMPTS && !stable) {
            attempts++
            val before = snapshot()
            latest = resolveFallbackChainOnce(repository, builder, groupId, currentEntryId)
            stable = before == snapshot()
        }
        if (stable) latest else emptyList()
    }

    private data class Snapshot(
        val credentialGeneration: Int,
        val oauthVersion: Long,
        val configRevision: Long,
    )

    private fun snapshot(): Snapshot = Snapshot(
        credentialGeneration = repository.credentialGeneration.value,
        oauthVersion = OAuthManager.authVersion(),
        configRevision = repository.config.value.revision,
    )

    private suspend fun resolveStable(
        entryId: String?,
        groupId: String?,
        block: () -> ProviderResolution,
    ): ProviderResolution = withContext(ioDispatcher) {
        repository.awaitConfigLoaded()
        var attempts = 0
        var result: ProviderResolution? = null
        var stable = false
        while (attempts < MAX_ATTEMPTS && !stable) {
            attempts++
            val before = snapshot()
            result = block()
            stable = before == snapshot()
        }
        if (stable && result != null) {
            result
        } else {
            ProviderResolution.Stale(entryId, groupId, attempts)
        }
    }

    private companion object {
        const val MAX_ATTEMPTS = 2
    }
}
