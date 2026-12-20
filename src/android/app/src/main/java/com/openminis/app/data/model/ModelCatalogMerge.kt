package com.openminis.app.data.model

/**
 * [P-20] Merge a model returned by `/v1/models` (or models.dev) into an
 * existing `ModelEntry.baseModel`.
 *
 * The refresh must not overwrite an existing base model with a sparse catalog
 * row: every non-null field already present on [existing] wins, while fields it
 * lacks are filled from [fetched]. A different id is a new model and is
 * returned as-is.
 */
object ModelCatalogMerge {

    fun mergeBaseModel(existing: LLMModel, fetched: LLMModel): LLMModel {
        if (existing.id != fetched.id) return fetched
        return existing.copy(
            displayName = existing.displayName.ifBlank { fetched.displayName },
            provider = existing.provider.ifBlank { fetched.provider },
            contextWindow = existing.contextWindow ?: fetched.contextWindow,
            maxOutputTokens = existing.maxOutputTokens ?: fetched.maxOutputTokens,
            supportsReasoning = existing.supportsReasoning ?: fetched.supportsReasoning,
            interleavedReasoningField =
                existing.interleavedReasoningField ?: fetched.interleavedReasoningField,
            inputModalities = existing.inputModalities ?: fetched.inputModalities,
            outputModalities = existing.outputModalities ?: fetched.outputModalities,
            supportsToolCall = existing.supportsToolCall ?: fetched.supportsToolCall,
            supportsJsonSchemaOutput =
                existing.supportsJsonSchemaOutput ?: fetched.supportsJsonSchemaOutput,
        )
    }
}
