package com.openminis.app.engine

import com.openminis.app.data.ToolResultCap

/**
 * [P-27] Stable structured tool-error codes. The enum name is the wire value
 * persisted in the journal and exposed to the UI (P-30); human-readable text
 * stays in the result itself for the model.
 */
enum class ToolErrorCode {
    INVALID_ARGUMENTS,
    SCHEMA_MISMATCH,
    UNKNOWN_TOOL,
    MCP_ERROR,
    APPROVAL_REQUIRED,
    POLICY_DENIED,
    EXECUTION_FAILED,
    TIMEOUT,
    INTERRUPTED,
}

/**
 * [P-27] Unified result contract: the model-facing [output] is a bounded
 * preview (with an artifact note when truncated), while the complete result
 * lives at [artifactPath]. The full bytes are never silently discarded when
 * a store is supplied.
 */
data class ToolResultEnvelope(
    val output: String,
    val success: Boolean,
    val errorCode: ToolErrorCode? = null,
    val truncated: Boolean = false,
    val originalChars: Int = output.length,
    val previewChars: Int = output.length,
    val artifactPath: String? = null,
)

/** [P-27] Result budget for one engine loop (0 = unlimited). */
data class ToolResultBudget(
    val maxChars: Int,
    val store: ToolResultCap.ArtifactStore? = null,
    val shape: ToolResultCap.PreviewShape = ToolResultCap.PreviewShape.HEAD_TAIL,
) {
    companion object {
        val UNLIMITED = ToolResultBudget(0)
    }
}

object ToolResultContract {

    fun envelope(
        fullOutput: String,
        success: Boolean,
        errorCode: ToolErrorCode? = null,
        budget: ToolResultBudget,
    ): ToolResultEnvelope {
        val result = if (budget.store != null) {
            ToolResultCap.capAndStore(
                fullText = fullOutput,
                maxChars = budget.maxChars,
                shape = budget.shape,
                store = budget.store,
            )
        } else {
            ToolResultCap.cap(
                fullText = fullOutput,
                maxChars = budget.maxChars,
                shape = budget.shape,
            )
        }
        return ToolResultEnvelope(
            output = result.output,
            success = success,
            errorCode = errorCode,
            truncated = result.truncated,
            originalChars = result.originalChars,
            previewChars = result.previewChars,
            artifactPath = result.artifactPath,
        )
    }
}
