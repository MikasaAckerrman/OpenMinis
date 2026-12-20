@file:Suppress("TooManyFunctions")

package com.openminis.app.data.model

/**
 * [P-21] Layer order for provider model configuration (ZC-PP-004 adapt):
 *
 *   builtin -> fetched -> user overrides
 *
 * The builtin layer is the provider's seeded catalog. The fetched layer is a
 * `/v1/models` refresh or the models.dev fallback: it introduces models the
 * builtin layer does not have and fills null fields on models it does have,
 * while existing non-null builtin fields remain authoritative (the P-20
 * `/v1/models` merge rule). User overrides are the highest-priority layer and
 * are validated/sanitized here before any request or selection consumes them.
 *
 * Identity is never overridable: a fetched row must carry the same model id as
 * the builtin row it refines, and user overrides cannot change id/provider.
 * Room/JSON resync is untouched: the resolver is pure and derives the
 * effective model from the persisted baseModel + ModelOverrides pair.
 */
object ModelConfigLayers {
    /** Modalities the providers and UI understand after normalization. */
    val SUPPORTED_MODALITIES: Set<String> = linkedSetOf("text", "image", "pdf", "audio", "video")

    /**
     * Resolve the catalog layers for one model id. Builtin fields win where
     * declared; fetched fills null gaps. Returns [fetched] unchanged when no
     * builtin row exists (third-party/provider-discovered model).
     */
    fun resolveBaseModel(builtin: LLMModel?, fetched: LLMModel): LLMModel {
        if (builtin == null) return fetched
        require(builtin.id == fetched.id) {
            "model layer id mismatch: builtin='${builtin.id}' fetched='${fetched.id}'"
        }
        return ModelCatalogMerge.mergeBaseModel(builtin, fetched)
    }

    /**
     * Resolve one refreshed catalog row through the builtin/existing + fetched
     * layers, then apply an authoritative voice-template modality last so a
     * vendor template cannot be overwritten by API-inferred modality.
     */
    fun resolveFetchedEntry(
        existingBase: LLMModel?,
        fetched: LLMModel,
        voiceTemplate: LLMModel?,
    ): LLMModel {
        val base = resolveBaseModel(existingBase, fetched)
        if (voiceTemplate == null) return base
        return base.copy(
            inputModalities = voiceTemplate.inputModalities,
            outputModalities = voiceTemplate.outputModalities,
        )
    }

    /**
     * Apply the user override layer over [base]. Invalid override values are
     * ignored deterministically (the base value remains) and reported by
     * [validateOverrides]; this method never throws for persisted data.
     */
    fun applyOverrides(base: LLMModel, overrides: ModelOverrides): LLMModel {
        if (overrides.isEmpty) return base
        val displayName = overrides.displayName?.takeIf { it.isNotBlank() } ?: base.displayName
        val maxOutputTokens = overrides.maxOutputTokens?.takeIf { it > 0 } ?: base.maxOutputTokens
        val contextWindow = overrides.contextWindow?.takeIf { it > 0 } ?: base.contextWindow
        val inputModalities = sanitizeModalities(overrides.inputModalities) ?: base.inputModalities
        val outputModalities = sanitizeModalities(overrides.outputModalities) ?: base.outputModalities
        return base.copy(
            displayName = displayName,
            maxOutputTokens = maxOutputTokens,
            contextWindow = contextWindow,
            supportsReasoning = overrides.supportsReasoning ?: base.supportsReasoning,
            inputModalities = inputModalities,
            outputModalities = outputModalities,
        )
    }

    /** Validate and resolve one persisted entry; [ResolvedModelConfig.isExecutable] is true when error-free. */
    fun resolveEntry(base: LLMModel, overrides: ModelOverrides = ModelOverrides()): ResolvedModelConfig {
        val issues = validateModel(base) + validateOverrides(base, overrides)
        return ResolvedModelConfig(applyOverrides(base, overrides), issues)
    }

    /** Structural validation of the base/catalog layer (the identity and limits). */
    fun validateModel(model: LLMModel): List<ModelConfigIssue> {
        val issues = mutableListOf<ModelConfigIssue>()
        if (model.id.isBlank()) {
            issues += ModelConfigIssue("id", "model id must not be blank")
        }
        if (model.contextWindow != null && model.contextWindow <= 0) {
            issues += ModelConfigIssue("contextWindow", "contextWindow must be positive when declared")
        }
        if (model.maxOutputTokens != null && model.maxOutputTokens <= 0) {
            issues += ModelConfigIssue("maxOutputTokens", "maxOutputTokens must be positive when declared")
        }
        return issues
    }

    /** Validation of the user override layer (invalid values are ignored by [applyOverrides]). */
    fun validateOverrides(base: LLMModel, overrides: ModelOverrides): List<ModelConfigIssue> {
        val issues = mutableListOf<ModelConfigIssue>()
        if (overrides.displayName != null && overrides.displayName.isBlank()) {
            issues += ModelConfigIssue("displayName", "displayName override must not be blank")
        }
        if (overrides.maxOutputTokens != null && overrides.maxOutputTokens <= 0) {
            issues += ModelConfigIssue("maxOutputTokens", "maxOutputTokens override must be positive")
        }
        if (overrides.contextWindow != null && overrides.contextWindow <= 0) {
            issues += ModelConfigIssue("contextWindow", "contextWindow override must be positive")
        }
        modalityIssue("inputModalities", overrides.inputModalities)?.let { issues += it }
        modalityIssue("outputModalities", overrides.outputModalities)?.let { issues += it }
        val effectiveReasoning = overrides.supportsReasoning ?: base.supportsReasoning
        if (effectiveReasoning == false && overrides.maxThinkingLevel?.isEnabled == true) {
            issues += ModelConfigIssue(
                "maxThinkingLevel",
                "maxThinkingLevel cannot be enabled when the model has supportsReasoning=false",
            )
        }
        return issues
    }

    /**
     * [P-21] Cap a user ceiling at the model's capability ceiling. Never raises
     * a ceiling above what the model declares and returns OFF for a
     * non-reasoning model; a null override inherits the capability ceiling.
     */
    fun capThinkingCeiling(capabilityCeiling: ThinkingLevel, override: ThinkingLevel?): ThinkingLevel = when {
        !capabilityCeiling.isEnabled -> ThinkingLevel.OFF
        override == null -> capabilityCeiling
        override.rank <= capabilityCeiling.rank -> override
        else -> capabilityCeiling
    }

    /**
     * [P-21] Strict reasoning validation for selection/request preparation:
     * either an effective level is returned, or [ReasoningResolution.rejection]
     * explains why the request must be rejected. OFF is always valid.
     */
    fun resolveReasoning(
        requested: ThinkingLevel,
        supportsReasoning: Boolean,
        ceiling: ThinkingLevel,
    ): ReasoningResolution = when {
        !requested.isEnabled -> ReasoningResolution(requested, ThinkingLevel.OFF, null)
        !supportsReasoning -> ReasoningResolution(requested, null, "model does not support reasoning")
        !ceiling.isEnabled -> ReasoningResolution(requested, null, "model reasoning ceiling is OFF")
        requested.rank > ceiling.rank ->
            ReasoningResolution(requested, null, "reasoning level $requested exceeds ceiling $ceiling")
        else -> ReasoningResolution(requested, requested, null)
    }

    /**
     * Why [entry] cannot be a new-chat model on [instance], or null when it can.
     * Used by deterministic selection and available to UI/P-24 handoff.
     */
    fun selectionIssues(entry: ModelEntry, instance: ProviderInstance?): String? {
        val resolved = resolveEntry(entry.baseModel, entry.overrides)
        return when {
            instance == null -> "provider instance not found"
            !instance.isEnabled -> "provider is disabled"
            entry.isHidden -> "model is hidden"
            !resolved.isExecutable -> "invalid model: " +
                resolved.issues.joinToString("; ") { "${it.field}: ${it.message}" }
            !resolved.model.isTextOutput -> "model has no text output"
            else -> null
        }
    }

    /**
     * Resolve the persisted last-used id only when it still points at a
     * selectable entry (visible, enabled provider, valid model, text output).
     * Accepts both the current canonical `{instanceId}/{modelId}` id and a
     * legacy/random uuid resolved by [ModelEntry.id]; returns null on any
     * stale/invalid target so callers fall through deterministically.
     */
    fun selectLastUsedEntry(
        entries: List<ModelEntry>,
        instances: List<ProviderInstance>,
        lastUsedId: String?,
    ): ModelEntry? {
        val id = lastUsedId?.takeIf { it.isNotBlank() }
        val instanceById = instances.associateBy { it.id }
        val candidate = id?.let { value ->
            entries.firstOrNull { it.id == value }
                ?: entries.firstOrNull { canonicalAlias(it) == value }
        }
        return candidate?.takeIf { selectionIssues(it, instanceById[it.providerInstanceId]) == null }
    }

    /**
     * Deterministic final-tier default: newest enabled provider by
     * `createdAt` (ties resolved by later position in [instances]), then the
     * last selectable text-output entry in add order. Disabled providers,
     * hidden entries, non-text models and invalid overrides are skipped while
     * older providers are still considered.
     */
    fun selectNewestTextEntry(
        entries: List<ModelEntry>,
        instances: List<ProviderInstance>,
    ): ModelEntry? {
        val ordered = instances.withIndex().sortedWith(
            compareByDescending<IndexedValue<ProviderInstance>> { it.value.createdAt }
                .thenByDescending { it.index },
        )
        for ((_, instance) in ordered) {
            if (!instance.isEnabled) continue
            val candidate = entries.lastOrNull {
                it.providerInstanceId == instance.id && selectionIssues(it, instance) == null
            }
            if (candidate != null) return candidate
        }
        return null
    }

    /** Full new-chat default chain: valid last-used, else deterministic newest text model. */
    fun selectNewChatEntry(
        entries: List<ModelEntry>,
        instances: List<ProviderInstance>,
        lastUsedId: String?,
    ): ModelEntry? = selectLastUsedEntry(entries, instances, lastUsedId)
        ?: selectNewestTextEntry(entries, instances)

    private fun canonicalAlias(entry: ModelEntry): String =
        "${entry.providerInstanceId}/${entry.baseModel.id}"

    private fun sanitizeModalities(raw: List<String>?): List<String>? {
        if (raw == null) return null
        val normalized = raw.map { it.normalizeModalityName() }
            .filter { it in SUPPORTED_MODALITIES }
            .distinct()
        return normalized.takeIf { it.isNotEmpty() }
    }

    private fun modalityIssue(field: String, raw: List<String>?): ModelConfigIssue? {
        val normalized = raw?.map { it.normalizeModalityName() }
        val unknown = normalized
            ?.filter { it !in SUPPORTED_MODALITIES }
            ?.distinct()
            .orEmpty()
        return when {
            raw == null -> null
            normalized.isNullOrEmpty() -> ModelConfigIssue(field, "$field override must not be empty")
            unknown.isNotEmpty() ->
                ModelConfigIssue(field, "unsupported modalities in $field: ${unknown.joinToString(",")}")
            else -> null
        }
    }
}

/** [P-21] Validation findings for the combination of baseModel + overrides. */
data class ModelConfigIssue(val field: String, val message: String)

/** [P-21] Resolved model plus validation findings. */
data class ResolvedModelConfig(
    val model: LLMModel,
    val issues: List<ModelConfigIssue>,
) {
    val isExecutable: Boolean get() = issues.isEmpty()
}

/** [P-21] Explicit reasoning decision; [effective] is null on rejection. */
data class ReasoningResolution(
    val requested: ThinkingLevel,
    val effective: ThinkingLevel?,
    val rejection: String?,
) {
    val isRejected: Boolean get() = effective == null
}
