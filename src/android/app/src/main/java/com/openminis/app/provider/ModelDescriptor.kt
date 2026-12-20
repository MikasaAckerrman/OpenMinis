package com.openminis.app.provider

import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.data.model.normalizeModalities

/**
 * [P-20] Complete, immutable capability set for one model. Every field is a
 * required non-null boolean: the nullable catalog fields on [LLMModel] are
 * resolved ONCE in [LLMModel.toModelDescriptor] with the documented rules below
 * instead of being guessed at each request site.
 *
 * Modelled after ZCode's `completeModelPropertiesDataSchema` (ZC-PP-002).
 */
data class ModelCapabilities(
    /** Function/tool calling is available for this model. */
    val supportsToolCall: Boolean,
    /** Structured output (`response_format` / `responseJsonSchema`). */
    val supportsJsonSchemaOutput: Boolean,
    /** Reasoning / extended-thinking mode is available. */
    val supportsReasoning: Boolean,
    /** Signed reasoning blocks can be replayed (Anthropic-class protocol). */
    val supportsReasoningSignature: Boolean,
    /** Native provider-side web search (Minis' web_search is a local tool). */
    val supportsNativeWebSearch: Boolean,
    /** Mid-conversation system messages are accepted. */
    val supportsMidConversationSystem: Boolean,
    val supportsTextInput: Boolean,
    val supportsImageInput: Boolean,
    val supportsPdfInput: Boolean,
    val supportsAudioInput: Boolean,
    val supportsVideoInput: Boolean,
    val supportsTextOutput: Boolean,
    val supportsImageOutput: Boolean,
    val supportsAudioOutput: Boolean,
    val supportsVideoOutput: Boolean,
)

/**
 * [P-20] Immutable model descriptor bound before a request reaches a provider
 * executor. [schemaVersion] and [id] give the snapshot a versioned identity;
 * [capabilities], limits and reasoning ceiling are all mandatory (no nullable
 * capability left to an executor to interpret).
 */
data class ModelDescriptor(
    val schemaVersion: Int = SCHEMA_VERSION,
    val id: String,
    val displayName: String,
    val provider: String,
    val contextWindowTokens: Int,
    /** Declared output limit in tokens; 0 = the catalog did not declare one. */
    val maxOutputTokens: Int,
    /** Highest reasoning tier this model accepts; OFF when it cannot reason. */
    val maxReasoningLevel: ThinkingLevel,
    val capabilities: ModelCapabilities,
) {
    init {
        require(schemaVersion >= SCHEMA_VERSION) {
            "unsupported model descriptor schemaVersion=$schemaVersion"
        }
        require(id.isNotBlank()) { "model descriptor id must not be blank" }
        require(displayName.isNotBlank()) { "model descriptor displayName must not be blank" }
        require(provider.isNotBlank()) { "model descriptor provider must not be blank" }
        require(contextWindowTokens > 0) {
            "contextWindowTokens must be positive (got $contextWindowTokens)"
        }
        require(maxOutputTokens >= 0) {
            "maxOutputTokens must not be negative (got $maxOutputTokens)"
        }
        if (capabilities.supportsReasoning) {
            require(maxReasoningLevel != ThinkingLevel.OFF) {
                "reasoning-capable model $id must declare a non-OFF reasoning ceiling"
            }
        } else {
            require(maxReasoningLevel == ThinkingLevel.OFF) {
                "non-reasoning model $id must have reasoning ceiling OFF"
            }
        }
    }

    companion object {
        const val SCHEMA_VERSION = 1
    }
}

/**
 * [P-20] The frozen per-binding snapshot: the original immutable [LLMModel]
 * plus its resolved [ModelDescriptor]. Providers capture this at construction
 * and [com.openminis.app.engine.ProviderModelGateway] captures it when a turn's
 * gateway is built, so a config/model refresh cannot reshape an in-flight turn.
 */
data class ModelSnapshot(
    val model: LLMModel,
    val descriptor: ModelDescriptor,
) {
    companion object {
        fun capture(model: LLMModel): ModelSnapshot =
            ModelSnapshot(model = model, descriptor = model.toModelDescriptor())
    }
}

/**
 * [P-20] Explicit resolution of the legacy nullable [LLMModel] metadata into a
 * complete [ModelDescriptor].
 *
 * Resolution rules (documented so an unknown model is never a silent guess):
 *  - missing modalities mean text-in/text-out (`LLMModel`'s documented shape);
 *  - `supportsToolCall`: explicit value wins, otherwise true for text-output
 *    models (image/audio-only generators cannot call tools);
 *  - `supportsJsonSchemaOutput`: explicit value wins, otherwise false
 *    (conservative until models.dev reports `structured_output`);
 *  - `supportsReasoning`: only an explicit `false` disables it; `null` keeps the
 *    historical permissive behaviour (`catalogMaxThinkingLevel` treats unknown
 *    as HIGH);
 *  - `supportsReasoningSignature`: Anthropic providers with reasoning;
 *  - native web search and mid-conversation system messages are false because
 *    Minis' current dialect layer does not emit them.
 */
fun LLMModel.toModelDescriptor(): ModelDescriptor {
    val inputs = inputModalities.normalizeModalities() ?: listOf("text")
    val outputs = outputModalities.normalizeModalities() ?: listOf("text")
    val reasoning = supportsReasoning != false
    val textOutput = "text" in outputs
    val capabilities = ModelCapabilities(
        supportsToolCall = supportsToolCall ?: textOutput,
        supportsJsonSchemaOutput = supportsJsonSchemaOutput ?: false,
        supportsReasoning = reasoning,
        supportsReasoningSignature = reasoning && provider.equals("Anthropic", ignoreCase = true),
        supportsNativeWebSearch = false,
        supportsMidConversationSystem = false,
        supportsTextInput = "text" in inputs,
        supportsImageInput = "image" in inputs,
        supportsPdfInput = "pdf" in inputs,
        supportsAudioInput = "audio" in inputs,
        supportsVideoInput = "video" in inputs,
        supportsTextOutput = textOutput,
        supportsImageOutput = "image" in outputs,
        supportsAudioOutput = "audio" in outputs,
        supportsVideoOutput = "video" in outputs,
    )
    val displayName = displayName.ifBlank { id }
    return ModelDescriptor(
        id = id,
        displayName = displayName,
        provider = provider,
        contextWindowTokens = contextWindowTokens,
        maxOutputTokens = maxOutputTokens ?: 0,
        maxReasoningLevel = catalogMaxThinkingLevel,
        capabilities = capabilities,
    )
}
