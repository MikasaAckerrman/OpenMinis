package com.openminis.app.provider

import com.openminis.app.data.ProviderFallbackIdentity
import com.openminis.app.data.model.ModelEntry
import com.openminis.app.data.model.ModelGroup
import com.openminis.app.data.model.ProviderInstance
import com.openminis.app.data.repository.ProviderRepository

/** [P-45c] Fallback-member and fallback-chain rules (called on IO by the resolver). */

internal fun resolveNextFallbackOnce(
    repository: ProviderRepository,
    builder: ProviderResolutionBuilder,
    groupId: String,
    currentEntryId: String,
): ProviderResolution {
    val group = repository.groupById(groupId)
    val memberIds = group?.memberEntryIds?.toList().orEmpty()
    val currentIdx = memberIds.indexOf(currentEntryId)
    val result = if (group != null && currentIdx >= 0) {
        NextFallbackSearch(repository, builder, group).run(memberIds, currentIdx)
    } else {
        NextFallbackResult()
    }
    val missing = result.missingCredentialEntry
    return result.ready ?: result.failure ?: when {
        group == null -> ProviderResolution.Unavailable(
            reason = ProviderResolutionReason.MissingGroup,
            groupId = groupId,
        )
        currentIdx < 0 -> ProviderResolution.Unavailable(
            reason = ProviderResolutionReason.MissingEntry,
            entryId = currentEntryId,
            groupId = groupId,
        )
        missing != null -> ProviderResolution.Unavailable(
            reason = ProviderResolutionReason.MissingCredential,
            entryId = missing,
            groupId = groupId,
        )
        else -> ProviderResolution.Unavailable(
            reason = ProviderResolutionReason.NoEnabledMember,
            groupId = groupId,
        )
    }
}

private class NextFallbackResult {
    var ready: ProviderResolution.Ready? = null
    var failure: ProviderResolution.Failed? = null
    var missingCredentialEntry: String? = null
}

private class NextFallbackSearch(
    private val repository: ProviderRepository,
    private val builder: ProviderResolutionBuilder,
    private val group: ModelGroup,
) {
    fun run(memberIds: List<String>, currentIdx: Int): NextFallbackResult {
        val result = NextFallbackResult()
        for (offset in 1 until memberIds.size) {
            if (result.ready != null) break
            evaluate(memberIds[(currentIdx + offset) % memberIds.size], result)
        }
        return result
    }

    private fun evaluate(candidateId: String, result: NextFallbackResult) {
        val entry = repository.entryById(candidateId)
        val instance = entry?.let { repository.instanceById(it.providerInstanceId) }
        when {
            entry == null || instance == null -> Unit
            !instance.isEnabled -> Unit
            else -> handleEnabled(entry, instance, result)
        }
    }

    private fun handleEnabled(
        entry: ModelEntry,
        instance: ProviderInstance,
        result: NextFallbackResult,
    ) {
        val key = repository.loadApiKey(instance.id)
        if (key.isNullOrEmpty()) {
            result.missingCredentialEntry = result.missingCredentialEntry ?: entry.id
        } else {
            when (val built = builder.buildWithKey(instance, entry, key, group)) {
                is ProviderResolution.Ready -> result.ready = built
                is ProviderResolution.Failed -> result.failure = built
                else -> Unit
            }
        }
    }
}

private class FallbackMember(
    val entry: ModelEntry?,
    val instance: ProviderInstance?,
)

private class FallbackChainContext(
    val repository: ProviderRepository,
    val builder: ProviderResolutionBuilder,
    val group: ModelGroup,
    val members: List<FallbackMember>,
    val current: ProviderFallbackIdentity.Route,
)

internal fun resolveFallbackChainOnce(
    repository: ProviderRepository,
    builder: ProviderResolutionBuilder,
    groupId: String,
    currentEntryId: String?,
): List<ProviderResolution.Ready> {
    val group = repository.groupById(groupId) ?: return emptyList()
    val memberIds = group.memberEntryIds.toList()
    val entries = memberIds.map { repository.entryById(it) }
    val instances = entries.map { entry ->
        entry?.let { repository.instanceById(it.providerInstanceId) }
    }
    val members = entries.indices.map { index -> FallbackMember(entries[index], instances[index]) }
    val routes = memberIds.indices.map { index ->
        ProviderFallbackIdentity.Route(
            modelId = entries[index]?.model?.id.orEmpty(),
            throttleKey = builder.throttleKeyFor(instances[index]),
        )
    }
    val currentEntry = currentEntryId?.let { repository.entryById(it) }
    val currentInstance = currentEntry?.let { repository.instanceById(it.providerInstanceId) }
    val current = ProviderFallbackIdentity.Route(
        modelId = currentEntry?.model?.id.orEmpty(),
        throttleKey = builder.throttleKeyFor(currentInstance),
    )
    val ordered = ProviderFallbackIdentity.orderedCandidates(
        routes = routes,
        values = memberIds,
        currentModelId = current.modelId,
        currentThrottleKey = current.throttleKey,
    )
    val context = FallbackChainContext(repository, builder, group, members, current)
    val ready = mutableListOf<ProviderResolution.Ready>()
    for (candidate in ordered) {
        buildFallbackCandidate(context, candidate.index)?.let { ready.add(it) }
    }
    return ready
}

private fun buildFallbackCandidate(
    context: FallbackChainContext,
    index: Int,
): ProviderResolution.Ready? {
    val member = context.members[index]
    val entry = member.entry
    val instance = member.instance
    val built = when {
        entry == null || instance == null || !instance.isEnabled -> null
        else -> {
            val key = context.repository.loadApiKey(instance.id)
            if (key.isNullOrEmpty()) {
                null
            } else {
                context.builder.buildWithKey(instance, entry, key, context.group)
            }
        }
    }
    val ready = built as? ProviderResolution.Ready
    val usable = ready != null && ProviderFallbackIdentity.isUsableFallback(
        currentModelId = context.current.modelId,
        currentThrottleKey = context.current.throttleKey,
        nextModelId = ready.provider.model.id,
        nextThrottleKey = ready.provider.throttleKey,
    )
    return if (usable) ready else null
}
