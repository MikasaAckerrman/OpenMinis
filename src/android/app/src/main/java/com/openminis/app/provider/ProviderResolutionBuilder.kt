package com.openminis.app.provider

import com.openminis.app.auth.OAuthManager
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.ModelEntry
import com.openminis.app.data.model.ModelGroup
import com.openminis.app.data.model.ProviderInstance
import com.openminis.app.data.repository.ProviderRepository

/** [P-45c] Builds a provider binding and captures the credential/config snapshot. */
internal class ProviderResolutionBuilder(
    private val repository: ProviderRepository,
    private val factory: (ProviderInstance, String, LLMModel) -> LLMProvider,
) {
    fun buildReady(
        instance: ProviderInstance,
        entry: ModelEntry,
        group: ModelGroup?,
    ): ProviderResolution {
        val apiKey = repository.loadApiKey(instance.id)
        return if (apiKey.isNullOrEmpty()) {
            ProviderResolution.Unavailable(
                reason = ProviderResolutionReason.MissingCredential,
                entryId = entry.id,
                groupId = group?.id,
            )
        } else {
            buildWithKey(instance, entry, apiKey, group)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    fun buildWithKey(
        instance: ProviderInstance,
        entry: ModelEntry,
        apiKey: String,
        group: ModelGroup?,
    ): ProviderResolution {
        val provider = try {
            factory(instance, apiKey, entry.model)
        } catch (e: RuntimeException) {
            return ProviderResolution.Failed(
                entryId = entry.id,
                groupId = group?.id,
                errorType = e.javaClass.simpleName,
            )
        }
        return ProviderResolution.Ready(
            instance = instance,
            entry = entry,
            provider = provider,
            group = group,
            credentialGeneration = repository.credentialGeneration.value,
            oauthVersion = OAuthManager.authVersion(),
            configRevision = repository.config.value.revision,
        )
    }

    fun throttleKeyFor(instance: ProviderInstance?): String =
        instance?.effectiveBaseURL?.let { LlmDispatchGate.keyForUrl(it) }.orEmpty()
}
