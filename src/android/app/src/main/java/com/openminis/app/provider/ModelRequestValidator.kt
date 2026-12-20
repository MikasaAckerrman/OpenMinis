package com.openminis.app.provider

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.ThinkingLevel

/**
 * [P-20] Request properties that must be compatible with the bound
 * [ModelDescriptor] BEFORE any provider executor/network call starts.
 *
 * `responseJsonSchema` is part of the contract even though the current
 * provider dialects do not emit it yet (ZC-PP-001); P-21's declarative option
 * maps will drive the wire encoding, and validation already rejects it on a
 * model whose capability says it is unsupported.
 */
data class ModelRequestShape(
    val tools: List<AgentToolDefinition> = emptyList(),
    val thinkingLevel: ThinkingLevel = ThinkingLevel.OFF,
    val maxTokens: Int? = null,
    val responseJsonSchema: String? = null,
    val hasAudioInput: Boolean = false,
    val hasImageInput: Boolean = false,
)

/** How image inputs will be projected for the bound model. */
enum class ImageAttachmentProjection { NONE, NATIVE, TEXT_PLACEHOLDER }

/**
 * [P-20] Deterministic capability projection of one request on one model.
 * Provider dialects keep their existing shaping; this golden-testable record
 * says which of those shapes the capability contract permits.
 */
data class ModelRequestProjection(
    val modelId: String,
    val tools: Int,
    val toolCallEnabled: Boolean,
    val reasoningRequested: ThinkingLevel,
    val reasoningEffective: ThinkingLevel,
    val jsonSchemaRequested: Boolean,
    val jsonSchemaEnabled: Boolean,
    val nativeWebSearch: Boolean,
    val audioInputAccepted: Boolean,
    val imageInput: ImageAttachmentProjection,
)

/**
 * [P-20] Local, non-retryable request validation (ZC-PP-001). A request that
 * asks for a capability the model does not have fails with
 * [LLMError.InvalidRequest] (`INVALID_REQUEST`, retryable=false,
 * fallbackable=false) before the executor is called.
 */
object ModelRequestValidator {

    /** Pure projection without rejecting; callers that need validation use [validate]. */
    fun project(descriptor: ModelDescriptor, request: ModelRequestShape): ModelRequestProjection {
        val caps = descriptor.capabilities
        val schema = request.responseJsonSchema?.takeIf { it.isNotBlank() }
        return ModelRequestProjection(
            modelId = descriptor.id,
            tools = request.tools.size,
            toolCallEnabled = request.tools.isNotEmpty() && caps.supportsToolCall,
            reasoningRequested = request.thinkingLevel,
            reasoningEffective = effectiveReasoningLevel(descriptor, request.thinkingLevel),
            jsonSchemaRequested = schema != null,
            jsonSchemaEnabled = schema != null && caps.supportsJsonSchemaOutput,
            nativeWebSearch = caps.supportsNativeWebSearch,
            audioInputAccepted = request.hasAudioInput && caps.supportsAudioInput,
            imageInput = when {
                !request.hasImageInput -> ImageAttachmentProjection.NONE
                caps.supportsImageInput -> ImageAttachmentProjection.NATIVE
                // Existing provider dialects serialize a text placeholder for
                // models without image input (T264); that projection stays.
                else -> ImageAttachmentProjection.TEXT_PLACEHOLDER
            },
        )
    }

    /**
     * Validate [request] against [descriptor] and return its projection.
     *
     * Rejected combinations:
     *  - tools on a model with `supportsToolCall=false`;
     *  - non-blank `responseJsonSchema` with `supportsJsonSchemaOutput=false`;
     *  - enabled reasoning on `supportsReasoning=false`, or a level above the
     *    descriptor's `maxReasoningLevel`;
     *  - audio input on `supportsAudioInput=false`;
     *  - non-positive `maxTokens`.
     */
    fun validate(descriptor: ModelDescriptor, request: ModelRequestShape): ModelRequestProjection {
        val caps = descriptor.capabilities
        val problems = mutableListOf<String>()
        if (request.maxTokens != null && request.maxTokens <= 0) {
            problems += "maxTokens must be positive (got ${request.maxTokens})"
        }
        if (request.tools.isNotEmpty() && !caps.supportsToolCall) {
            problems += "tool calls are not supported (supportsToolCall=false)"
        }
        val schema = request.responseJsonSchema?.takeIf { it.isNotBlank() }
        if (schema != null && !caps.supportsJsonSchemaOutput) {
            problems += "JSON-schema output is not supported (supportsJsonSchemaOutput=false)"
        }
        if (request.thinkingLevel.isEnabled) {
            if (!caps.supportsReasoning) {
                problems += "reasoning is not supported (supportsReasoning=false)"
            } else if (request.thinkingLevel.rank > descriptor.maxReasoningLevel.rank) {
                problems += "reasoning level ${request.thinkingLevel} exceeds model max " +
                    descriptor.maxReasoningLevel
            }
        }
        if (request.hasAudioInput && !caps.supportsAudioInput) {
            problems += "audio input is not supported (supportsAudioInput=false)"
        }
        if (problems.isNotEmpty()) {
            throw LLMError.InvalidRequest(
                "model '${descriptor.id}' (${descriptor.provider}): " +
                    problems.joinToString("; "),
            )
        }
        return project(descriptor, request)
    }

    /** Clamp a requested level to what the descriptor permits (OFF if no reasoning). */
    fun effectiveReasoningLevel(descriptor: ModelDescriptor, requested: ThinkingLevel): ThinkingLevel {
        if (!descriptor.capabilities.supportsReasoning) return ThinkingLevel.OFF
        return if (requested.rank > descriptor.maxReasoningLevel.rank) {
            descriptor.maxReasoningLevel
        } else {
            requested
        }
    }
}
