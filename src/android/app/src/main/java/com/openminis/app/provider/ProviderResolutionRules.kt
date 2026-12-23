package com.openminis.app.provider

import com.openminis.app.data.repository.ProviderRepository
import org.json.JSONException
import org.json.JSONObject

/** Pure resolution rules shared by [ProviderSessionResolver] (all calls on IO). */

internal fun resolveEntryOnce(
    repository: ProviderRepository,
    builder: ProviderResolutionBuilder,
    entryId: String,
): ProviderResolution {
    val entry = repository.entryById(entryId)
    val instance = entry?.let { repository.instanceById(it.providerInstanceId) }
    return when {
        entry == null -> ProviderResolution.Unavailable(
            reason = ProviderResolutionReason.MissingEntry,
            entryId = entryId,
        )
        instance == null -> ProviderResolution.Unavailable(
            reason = ProviderResolutionReason.MissingInstance,
            entryId = entryId,
        )
        else -> builder.buildReady(instance, entry, null)
    }
}

internal fun resolveGroupOnce(
    repository: ProviderRepository,
    builder: ProviderResolutionBuilder,
    groupId: String,
    preferredEntryId: String?,
): ProviderResolution {
    val group = repository.groupById(groupId)
    val members = group?.let { repository.enabledMemberEntries(it) }.orEmpty()
    val target = members.firstOrNull { preferredEntryId != null && it.id == preferredEntryId }
        ?: members.firstOrNull()
    val instance = target?.let { repository.instanceById(it.providerInstanceId) }
    return when {
        group == null -> ProviderResolution.Unavailable(
            reason = ProviderResolutionReason.MissingGroup,
            groupId = groupId,
        )
        target == null -> ProviderResolution.Unavailable(
            reason = ProviderResolutionReason.NoEnabledMember,
            groupId = groupId,
        )
        instance == null -> ProviderResolution.Unavailable(
            reason = ProviderResolutionReason.MissingInstance,
            entryId = target.id,
            groupId = groupId,
        )
        else -> builder.buildReady(instance, target, group)
    }
}

internal fun resolveBindingOnce(
    repository: ProviderRepository,
    builder: ProviderResolutionBuilder,
    bindingJson: String?,
): ProviderResolution {
    val obj = parseBinding(bindingJson)
        ?: return ProviderResolution.Unavailable(ProviderResolutionReason.InvalidBinding)
    return when (obj.optString("type")) {
        "group" -> {
            val groupId = obj.optString("groupId").takeIf { it.isNotEmpty() }
            if (groupId == null) {
                ProviderResolution.Unavailable(ProviderResolutionReason.InvalidBinding)
            } else {
                resolveGroupOnce(
                    repository = repository,
                    builder = builder,
                    groupId = groupId,
                    preferredEntryId = obj.optString("lastEntryId").takeIf { it.isNotEmpty() },
                )
            }
        }
        "entry" -> {
            val entryId = obj.optString("entryId").takeIf { it.isNotEmpty() }
            if (entryId == null) {
                ProviderResolution.Unavailable(ProviderResolutionReason.InvalidBinding)
            } else {
                resolveEntryOnce(repository, builder, entryId)
            }
        }
        else -> ProviderResolution.Unavailable(ProviderResolutionReason.InvalidBinding)
    }
}

private fun parseBinding(bindingJson: String?): JSONObject? {
    if (bindingJson.isNullOrBlank()) return null
    return try {
        JSONObject(bindingJson)
    } catch (_: JSONException) {
        null
    }
}

internal fun resolveNewChatOnce(
    repository: ProviderRepository,
    builder: ProviderResolutionBuilder,
    initialGroupId: String?,
): ProviderResolution {
    val effectiveGroupId = initialGroupId ?: repository.defaultPrimaryGroupId
    val groupResult = effectiveGroupId?.let { resolveGroupOnce(repository, builder, it, null) }
    return if (groupResult is ProviderResolution.Ready) groupResult else resolveNewChatFallback(repository, builder)
}

private fun resolveNewChatFallback(
    repository: ProviderRepository,
    builder: ProviderResolutionBuilder,
): ProviderResolution {
    val entry = repository.lastUsedVisibleEntry() ?: repository.newestProviderNewestTextEntry()
    val instance = entry?.let { repository.instanceById(it.providerInstanceId) }
    return when {
        entry == null -> ProviderResolution.Unavailable(ProviderResolutionReason.MissingEntry)
        instance == null -> ProviderResolution.Unavailable(
            reason = ProviderResolutionReason.MissingInstance,
            entryId = entry.id,
        )
        else -> builder.buildReady(instance, entry, null)
    }
}
