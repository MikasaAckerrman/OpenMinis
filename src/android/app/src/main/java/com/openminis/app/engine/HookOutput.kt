package com.openminis.app.engine

import com.openminis.app.logging.SecretRedaction
import org.json.JSONException
import org.json.JSONObject

internal object HookRedaction {
    fun redact(text: String): String = SecretRedaction.mask(text)
}

internal data class ParsedHookOutput(
    val outcome: HookEventOutcome?,
    val error: String?,
    val diagnostics: List<String>,
)

/**
 * [P-52] Parser for the JSON a hook writes to stdout on exit 0. The schema
 * follows the ZCode hook output contract (camelCase plus the snake_case
 * aliases) and is strict about wrong types / wrong event names.
 */
@Suppress("TooManyFunctions", "LongParameterList")
internal object HookOutputParser {

    fun parse(event: HookEvent, stdout: String): ParsedHookOutput {
        val root = try {
            JSONObject(stdout)
        } catch (e: JSONException) {
            return ParsedHookOutput(
                outcome = null,
                error = "invalid hook JSON output: ${e.message}",
                diagnostics = emptyList(),
            )
        }
        return try {
            parseRoot(event, root)
        } catch (e: HookOutputException) {
            ParsedHookOutput(null, e.message, emptyList())
        }
    }

    private fun parseRoot(event: HookEvent, root: JSONObject): ParsedHookOutput {
        val specific = optionalObject(root, "hookSpecificOutput", "output")
        val specificEvent = specific?.let { optionalString(it, "hookEventName", "hookSpecificOutput") }
        if (specificEvent != null && specificEvent != event.wireName) {
            fail(
                "hookSpecificOutput.hookEventName '$specificEvent' does not match ${event.wireName}",
            )
        }
        val diagnostics = ArrayList<String>()
        val context = ArrayList<String>()
        collectContext(root, "output", context)
        if (specific != null) collectContext(specific, "hookSpecificOutput", context)
        val keepGoing = optionalBoolean(root, "continue", "output")
        val reason = redact(optionalString(root, "reason", "output"))
            ?: redact(optionalString(root, "stopReason", "output"))
        val systemMessage = redact(optionalString(root, "systemMessage", "output"))
        val decision = root.opt("decision").takeIf { it != JSONObject.NULL }
        return when (event) {
            HookEvent.PRE_TOOL_USE -> parsePreToolUse(
                root, specific, keepGoing, decision, reason, systemMessage, context, diagnostics,
            )
            HookEvent.PERMISSION_REQUEST -> parsePermissionRequest(
                root, specific, keepGoing, decision, reason, systemMessage, context, diagnostics,
            )
            HookEvent.USER_PROMPT_SUBMIT ->
                parseBlockingEvent(keepGoing, decision, reason, context, systemMessage, diagnostics)
            HookEvent.STOP ->
                parseStop(keepGoing, decision, additionalOf(context), reason, systemMessage, diagnostics)
            HookEvent.SESSION_START,
            HookEvent.POST_TOOL_USE,
            HookEvent.POST_TOOL_USE_FAILURE ->
                parseBlockingEvent(keepGoing, decision, reason, context, systemMessage, diagnostics)
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun parsePreToolUse(
        root: JSONObject,
        specific: JSONObject?,
        keepGoing: Boolean?,
        decision: Any?,
        reason: String?,
        systemMessage: String?,
        context: List<String>,
        diagnostics: MutableList<String>,
    ): ParsedHookOutput {
        var permission = HookPermissionDecision.NONE
        var denyReason = reason
        val specificDecision = specific?.let {
            optionalString(it, "permissionDecision", "hookSpecificOutput")
        }
        if (specificDecision != null) {
            permission = parsePermissionDecision(specificDecision)
            val specificReason = redact(
                optionalString(specific, "permissionDecisionReason", "hookSpecificOutput"),
            )
            if (!specificReason.isNullOrBlank()) denyReason = specificReason
        }
        when (decision) {
            is String -> {
                when (decision.trim().lowercase()) {
                    "approve", "allow" -> if (permission == HookPermissionDecision.NONE) {
                        permission = HookPermissionDecision.ALLOW
                    }
                    "block", "deny" -> permission = HookPermissionDecision.DENY
                    else -> fail("decision '$decision' is not approve/block")
                }
            }
            is JSONObject -> fail("PreToolUse decision must be a string, not an object")
            null -> Unit
            else -> fail("decision must be a string")
        }
        if (keepGoing == false) {
            permission = HookPermissionDecision.DENY
        }
        val updated = updatedInputOf(specific?.opt("updatedInput"))
            ?: updatedInputOf(root.opt("updatedInput"))
        val blocked = permission == HookPermissionDecision.DENY
        if (blocked && denyReason.isNullOrBlank()) denyReason = "Blocked by PreToolUse hook"
        val outcome = HookEventOutcome(
            blocked = blocked,
            reason = denyReason,
            permissionDecision = permission,
            updatedInput = updated,
            additionalContext = context,
            systemMessage = systemMessage,
            diagnostics = diagnostics.toList(),
        )
        return ParsedHookOutput(outcome, null, diagnostics)
    }

    private fun parsePermissionRequest(
        root: JSONObject,
        specific: JSONObject?,
        keepGoing: Boolean?,
        decision: Any?,
        reason: String?,
        systemMessage: String?,
        context: List<String>,
        diagnostics: MutableList<String>,
    ): ParsedHookOutput {
        var permission = HookPermissionDecision.NONE
        var message = reason
        var updated: String? = updatedInputOf(specific?.opt("updatedInput"))
            ?: updatedInputOf(root.opt("updatedInput"))
        val specificDecision = specific?.opt("decision").takeIf { it != JSONObject.NULL }
        applyPermissionDecision(decision, { permission = it }, { message = it }, { updated = it })
        applyPermissionDecision(specificDecision, { permission = it }, { message = it }, { updated = it })
        if (keepGoing == false) permission = HookPermissionDecision.DENY
        val blocked = permission == HookPermissionDecision.DENY
        if (blocked && message.isNullOrBlank()) message = "Blocked by PermissionRequest hook"
        val outcome = HookEventOutcome(
            blocked = blocked,
            reason = message,
            permissionDecision = permission,
            updatedInput = updated,
            additionalContext = context,
            systemMessage = systemMessage,
            diagnostics = diagnostics.toList(),
        )
        return ParsedHookOutput(outcome, null, diagnostics)
    }

    private fun applyPermissionDecision(
        value: Any?,
        setPermission: (HookPermissionDecision) -> Unit,
        setMessage: (String?) -> Unit,
        setUpdated: (String?) -> Unit,
    ) {
        when (value) {
            null -> Unit
            is String -> {
                when (value.trim().lowercase()) {
                    "allow", "approve" -> setPermission(HookPermissionDecision.ALLOW)
                    "deny", "block" -> setPermission(HookPermissionDecision.DENY)
                    else -> fail("decision '$value' is not allow/deny")
                }
            }
            is JSONObject -> {
                val behavior = optionalString(value, "behavior", "decision")
                    ?: fail("decision.behavior is required")
                when (behavior.trim().lowercase()) {
                    "allow" -> setPermission(HookPermissionDecision.ALLOW)
                    "deny" -> setPermission(HookPermissionDecision.DENY)
                    else -> fail("decision.behavior '$behavior' is not allow/deny")
                }
                redact(optionalString(value, "message", "decision"))?.let(setMessage)
                updatedInputOf(value.opt("updatedInput"))?.let(setUpdated)
            }
            else -> fail("PermissionRequest decision must be a string or object")
        }
    }

    private fun parseBlockingEvent(
        keepGoing: Boolean?,
        decision: Any?,
        reason: String?,
        context: List<String>,
        systemMessage: String?,
        diagnostics: MutableList<String>,
    ): ParsedHookOutput {
        var blocked = keepGoing == false
        if (decision != null) {
            when (decision) {
                is String -> when (decision.trim().lowercase()) {
                    "block", "deny" -> blocked = true
                    "approve", "allow" -> Unit
                    else -> fail("decision '$decision' is not approve/block")
                }
                else -> fail("decision must be a string")
            }
        }
        val outcome = HookEventOutcome(
            blocked = blocked,
            reason = reason,
            additionalContext = context,
            systemMessage = systemMessage,
            diagnostics = diagnostics.toList(),
        )
        return ParsedHookOutput(outcome, null, diagnostics)
    }

    private fun parseStop(
        keepGoing: Boolean?,
        decision: Any?,
        additional: String?,
        reason: String?,
        systemMessage: String?,
        diagnostics: MutableList<String>,
    ): ParsedHookOutput {
        var stopContinue = keepGoing == true
        if (decision != null) {
            when (decision) {
                is String -> when (decision.trim().lowercase()) {
                    "block", "deny" -> stopContinue = true
                    "approve", "allow" -> Unit
                    else -> fail("decision '$decision' is not block/approve")
                }
                else -> fail("Stop decision must be a string")
            }
        }
        val feedback = additional?.takeIf { it.isNotBlank() }
            ?: systemMessage?.takeIf { it.isNotBlank() }
            ?: reason?.takeIf { it.isNotBlank() }
        if (stopContinue && feedback == null) {
            diagnostics.add("Stop hook requested continuation without feedback; ignored")
            stopContinue = false
        }
        val outcome = HookEventOutcome(
            blocked = false,
            reason = feedback,
            additionalContext = if (feedback == null) emptyList() else listOf(feedback),
            stopContinue = stopContinue,
            systemMessage = systemMessage,
            diagnostics = diagnostics.toList(),
        )
        return ParsedHookOutput(outcome, null, diagnostics)
    }

    private fun collectContext(
        obj: JSONObject,
        where: String,
        out: MutableList<String>,
    ) {
        val keys = listOf("additionalContext", "additional_context")
        for (key in keys) {
            val raw = optionalString(obj, key, where) ?: continue
            val clean = HookRedaction.redact(raw).take(HOOK_MAX_ADDITIONAL_CONTEXT_CHARS)
            if (clean.isNotBlank()) out.add(clean)
        }
    }

    private fun additionalOf(context: List<String>): String? = context.lastOrNull()

    private fun parsePermissionDecision(raw: String): HookPermissionDecision =
        when (raw.trim().lowercase()) {
            "allow" -> HookPermissionDecision.ALLOW
            "ask" -> HookPermissionDecision.ASK
            "deny" -> HookPermissionDecision.DENY
            else -> fail("permissionDecision '$raw' is not allow/ask/deny")
        }

    private fun updatedInputOf(value: Any?): String? {
        if (value == null || value == JSONObject.NULL) return null
        val obj = value as? JSONObject ?: fail("'updatedInput' must be an object")
        return obj.toString()
    }

    private fun optionalObject(obj: JSONObject, key: String, where: String): JSONObject? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.opt(key)
        return if (value is JSONObject) value else fail("$where '$key' must be an object")
    }

    private fun optionalString(obj: JSONObject, key: String, where: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.opt(key)
        return if (value is String) value else fail("$where '$key' must be a string")
    }

    private fun optionalBoolean(obj: JSONObject, key: String, where: String): Boolean? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.opt(key)
        return if (value is Boolean) value else fail("$where '$key' must be a boolean")
    }

    private fun redact(raw: String?): String? {
        if (raw == null) return null
        return HookRedaction.redact(raw).take(HOOK_STDERR_PREVIEW_CHARS)
    }

    private fun fail(message: String): Nothing = throw HookOutputException(message)
}

private class HookOutputException(message: String) : RuntimeException(message)
