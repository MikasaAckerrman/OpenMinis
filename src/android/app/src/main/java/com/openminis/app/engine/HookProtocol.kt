package com.openminis.app.engine

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** [P-52] Default guest working directory reported to hook processes. */
const val HOOK_DEFAULT_CWD = "/var/minis/workspace"

internal const val HOOK_PREVIEW_CHARS = 200
internal const val HOOK_STDERR_PREVIEW_CHARS = 4_000
internal const val HOOK_MAX_ADDITIONAL_CONTEXT_CHARS = 10_000

/** [P-52] Common context of one engine turn / tool call. */
data class HookContext(
    val sessionId: String,
    val mode: PermissionMode = PermissionMode.AUTO,
    val cwd: String = HOOK_DEFAULT_CWD,
    val turnId: String? = null,
    val traceId: String? = null,
    val model: String? = null,
    val agentName: String? = null,
)

/** [P-52] Permission decision carried by PreToolUse / PermissionRequest. */
enum class HookPermissionDecision { NONE, ALLOW, ASK, DENY }

/** [P-52] Aggregated result of all executable hooks for one event. */
data class HookEventOutcome(
    val blocked: Boolean = false,
    val reason: String? = null,
    val permissionDecision: HookPermissionDecision = HookPermissionDecision.NONE,
    val updatedInput: String? = null,
    val additionalContext: List<String> = emptyList(),
    val stopContinue: Boolean = false,
    val systemMessage: String? = null,
    val diagnostics: List<String> = emptyList(),
) {
    val denied: Boolean
        get() = blocked || permissionDecision == HookPermissionDecision.DENY

    companion object {
        val NONE = HookEventOutcome()
    }
}

@Suppress("LongParameterList", "TooManyFunctions")
internal object HookPayloads {

    fun riskLevelOf(toolName: String): String =
        (ToolCapabilitiesCatalog.find(toolName)?.risk ?: RiskLevel.HIGH).name.lowercase()

    fun sideEffectScopeOf(toolName: String): String =
        when (val cap = ToolCapabilitiesCatalog.find(toolName)) {
            null -> "unknown"
            else -> cap.effect.name.lowercase()
        }

    fun envFor(context: HookContext, event: HookEvent): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        env["CLAUDE_CODE_SESSION_ID"] = context.sessionId
        env["CLAUDE_SESSION_ID"] = context.sessionId
        env["ZCODE_SESSION_ID"] = context.sessionId
        env["CLAUDE_PROJECT_DIR"] = context.cwd
        env["ZCODE_PROJECT_DIR"] = context.cwd
        env["MINIS_HOOK_EVENT"] = event.wireName
        return env
    }

    fun base(
        context: HookContext,
        event: HookEvent,
        timestamp: Long,
    ): JSONObject = JSONObject().apply {
        put("hookEventName", event.wireName)
        put("hook_event_name", event.wireName)
        put("sessionId", context.sessionId)
        put("session_id", context.sessionId)
        put("cwd", context.cwd)
        val mode = context.mode.name.lowercase()
        put("mode", mode)
        put("permission_mode", mode)
        put("timestamp", timestamp)
        context.turnId?.let { put("turnId", it) }
        context.traceId?.let { put("traceId", it) }
        context.model?.let { put("model", it) }
        context.agentName?.let {
            put("agentName", it)
            put("agent_type", it)
        }
    }

    fun sessionStart(
        context: HookContext,
        source: String,
        model: String?,
        timestamp: Long,
    ): JSONObject = base(context, HookEvent.SESSION_START, timestamp).apply {
        put("source", source)
        model?.let { put("model", it) }
    }

    fun userPromptSubmit(
        context: HookContext,
        prompt: String,
        attachmentsSummary: String?,
        timestamp: Long,
    ): JSONObject = base(context, HookEvent.USER_PROMPT_SUBMIT, timestamp).apply {
        put("prompt", prompt)
        attachmentsSummary?.let { put("attachmentsSummary", it) }
    }

    fun preToolUse(
        context: HookContext,
        toolName: String,
        toolCallId: String,
        argsJson: String,
        timestamp: Long,
    ): JSONObject = base(context, HookEvent.PRE_TOOL_USE, timestamp).apply {
        put("toolName", toolName)
        put("tool_name", toolName)
        put("toolCallId", toolCallId)
        put("tool_use_id", toolCallId)
        put("toolInput", toolInputOf(argsJson))
        put("tool_input", toolInputOf(argsJson))
        put("riskLevel", riskLevelOf(toolName))
        put("sideEffectScope", sideEffectScopeOf(toolName))
    }

    fun permissionRequest(
        context: HookContext,
        reason: String,
        requestId: String,
        toolName: String,
        argsJson: String,
        permissionSuggestions: List<String>,
        timestamp: Long,
    ): JSONObject = base(context, HookEvent.PERMISSION_REQUEST, timestamp).apply {
        put("reason", reason)
        put("requestId", requestId)
        put("toolName", toolName)
        put("tool_name", toolName)
        put("toolInput", toolInputOf(argsJson))
        put("tool_input", toolInputOf(argsJson))
        put("riskLevel", riskLevelOf(toolName))
        put("sideEffectScope", sideEffectScopeOf(toolName))
        put("permissionSuggestions", JSONArray(permissionSuggestions))
        put("permission_suggestions", JSONArray(permissionSuggestions))
    }

    fun postToolUse(
        context: HookContext,
        toolName: String,
        toolCallId: String,
        argsJson: String,
        toolResponse: String,
        artifactRefs: List<String>,
        timestamp: Long,
    ): JSONObject = base(context, HookEvent.POST_TOOL_USE, timestamp).apply {
        put("toolName", toolName)
        put("tool_name", toolName)
        put("toolCallId", toolCallId)
        put("tool_use_id", toolCallId)
        put("toolInput", toolInputOf(argsJson))
        put("tool_input", toolInputOf(argsJson))
        put("toolResponse", toolResponse)
        put("tool_response", toolResponse)
        put("toolResultPreview", toolResponse.take(HOOK_PREVIEW_CHARS))
        put("artifactRefs", JSONArray(artifactRefs))
    }

    fun postToolUseFailure(
        context: HookContext,
        toolName: String,
        toolCallId: String,
        argsJson: String,
        errorMessage: String,
        errorType: String,
        isInterrupt: Boolean,
        timestamp: Long,
    ): JSONObject = base(context, HookEvent.POST_TOOL_USE_FAILURE, timestamp).apply {
        put("toolName", toolName)
        put("tool_name", toolName)
        put("toolCallId", toolCallId)
        put("tool_use_id", toolCallId)
        put("toolInput", toolInputOf(argsJson))
        put("tool_input", toolInputOf(argsJson))
        val error = JSONObject().apply {
            put("message", errorMessage)
            put("type", errorType)
        }
        put("error", error)
        put("error_details", error)
        put("isInterrupt", isInterrupt)
        put("is_interrupt", isInterrupt)
    }

    fun stop(
        context: HookContext,
        responseText: String,
        stopHookActive: Boolean,
        toolCallCount: Int,
        timestamp: Long,
    ): JSONObject = base(context, HookEvent.STOP, timestamp).apply {
        put("responsePreview", responseText.take(HOOK_PREVIEW_CHARS))
        put("responseText", responseText)
        put("last_assistant_message", responseText)
        put("stopHookActive", stopHookActive)
        put("stop_hook_active", stopHookActive)
        put("toolCallCount", toolCallCount)
    }

    @Suppress("SwallowedException")
    private fun toolInputOf(argsJson: String): Any =
        try {
            JSONObject(argsJson)
        } catch (e: JSONException) {
            argsJson
        }
}
