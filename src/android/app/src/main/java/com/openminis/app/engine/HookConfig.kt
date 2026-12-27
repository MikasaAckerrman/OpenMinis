package com.openminis.app.engine

import java.util.regex.PatternSyntaxException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** [P-52] The seven executable hook events. No prompt/agent/http events exist. */
enum class HookEvent(val wireName: String) {
    SESSION_START("SessionStart"),
    USER_PROMPT_SUBMIT("UserPromptSubmit"),
    PRE_TOOL_USE("PreToolUse"),
    PERMISSION_REQUEST("PermissionRequest"),
    POST_TOOL_USE("PostToolUse"),
    POST_TOOL_USE_FAILURE("PostToolUseFailure"),
    STOP("Stop");

    companion object {
        private val BY_WIRE_NAME: Map<String, HookEvent> =
            entries.associateBy { it.wireName }

        fun fromWireName(name: String): HookEvent? = BY_WIRE_NAME[name]
    }
}

/** [P-52] Only process (argv) and command (shell) hooks are supported. */
enum class HookType { PROCESS, COMMAND }

/** [P-52] What happens when a hook fails before producing a verdict. */
enum class HookOnError { ALLOW, DENY }

/** [P-52] One executable hook declared in hooks.json. */
data class ExecutableHook(
    val type: HookType,
    val command: String,
    val args: List<String> = emptyList(),
    /** Optional command-hook shell override; only whitelisted guest shells. */
    val shell: String? = null,
    val timeoutMs: Long,
    val enabled: Boolean = true,
    val statusMessage: String? = null,
    /** ZCode default is `allow`; only an explicit `deny` blocks PreToolUse. */
    val onError: HookOnError = HookOnError.ALLOW,
)

/** [P-52] Matcher rule: wildcard, exact `a|b` alternatives, or regex. */
data class HookMatcher(
    val matcher: String?,
    val alternatives: Set<String>?,
    val regex: Regex?,
    val hooks: List<ExecutableHook>,
) {
    fun matches(values: List<String>): Boolean {
        val raw = matcher?.trim().orEmpty()
        return when {
            raw.isEmpty() || raw == WILDCARD -> true
            alternatives != null -> values.any { it in alternatives }
            regex != null -> values.any { regex.containsMatchIn(it) }
            else -> false
        }
    }

    companion object {
        const val WILDCARD = "*"
    }
}

/** [P-52] Executable-hooks section of hooks.json (legacy `rules` stays separate). */
data class ExecutableHooksConfig(
    val enabled: Boolean,
    val timeoutMs: Long,
    val maxOutputBytes: Int,
    val events: Map<HookEvent, List<HookMatcher>>,
    val hookCount: Int,
) {
    fun matchersFor(event: HookEvent): List<HookMatcher> = events[event].orEmpty()

    val hasHooks: Boolean get() = hookCount > 0

    companion object {
        fun empty(
            enabled: Boolean = false,
            timeoutMs: Long = HOOK_DEFAULT_TIMEOUT_MS,
            maxOutputBytes: Int = HOOK_DEFAULT_MAX_OUTPUT_BYTES,
        ) = ExecutableHooksConfig(
            enabled = enabled,
            timeoutMs = timeoutMs,
            maxOutputBytes = maxOutputBytes,
            events = emptyMap(),
            hookCount = 0,
        )
    }
}

/** [P-52] Snapshot consumed by the executable hook runtime. */
data class ExecutableHookSnapshot(
    val status: HookRulesetStatus,
    val config: ExecutableHooksConfig?,
    /** Non-null when the executable hooks must fail closed before dispatch. */
    val boundaryMessage: String? = null,
    /** True when usable executable hooks exist but their digest is not trusted yet. */
    val pendingTrust: Boolean = false,
)

internal data class HookRule(
    val tool: String?,
    val regex: Regex?,
    val action: HookEngine.Action,
    val phase: HookEngine.Phase,
    val message: String,
)

internal data class ParsedHookConfig(
    val rules: List<HookRule>,
    val executable: ExecutableHooksConfig,
    val error: String?,
)

internal const val HOOK_DEFAULT_TIMEOUT_MS = 60_000L
internal const val HOOK_MAX_TIMEOUT_MS = 600_000L
internal const val HOOK_DEFAULT_MAX_OUTPUT_BYTES = 32_768
internal const val HOOK_MAX_OUTPUT_BYTES = 1_048_576
private const val HOOK_MAX_HOOKS_TOTAL = 256
private const val HOOK_MAX_MATCHERS_PER_EVENT = 64
private const val HOOK_MAX_ARGS = 256
private const val HOOK_MAX_TEXT_FIELD_CHARS = 8_192
private const val HOOK_MAX_STATUS_MESSAGE_CHARS = 2_000
private const val HOOK_DEFAULT_MESSAGE = "hook engaged"
private const val HOOK_SECONDS_TO_MS = 1_000L

private val HOOK_SIMPLE_MATCHER = Regex("^[A-Za-z0-9_|]+$")
private val HOOK_SHELL_WHITELIST = setOf("/bin/sh", "/usr/bin/sh", "/bin/ash", "/usr/bin/ash")

@Suppress("TooManyFunctions", "NestedBlockDepth")
internal object HookConfigParser {

    fun parse(text: String): ParsedHookConfig = try {
        parseRoot(text)
    } catch (e: JSONException) {
        ParsedHookConfig(
            emptyList(),
            ExecutableHooksConfig.empty(),
            "invalid JSON: ${e.message}",
        )
    } catch (e: HookConfigException) {
        ParsedHookConfig(
            emptyList(),
            ExecutableHooksConfig.empty(),
            e.message ?: "invalid hooks config",
        )
    }

    private fun parseRoot(text: String): ParsedHookConfig {
        val root = JSONObject(text)
        val hasRules = root.has("rules") && !root.isNull("rules")
        val hasEvents = root.has("events") && !root.isNull("events")
        if (hasRules && root.optJSONArray("rules") == null) {
            fail("ruleset field 'rules' must be an array")
        }
        if (hasEvents && root.optJSONObject("events") == null) {
            fail("ruleset field 'events' must be an object")
        }
        if (!hasRules && !hasEvents) {
            fail("ruleset must contain a 'rules' array or an 'events' object")
        }
        val rules = if (hasRules) parseRules(root.optJSONArray("rules") ?: JSONArray()) else emptyList()
        val executable = parseExecutable(root, if (hasEvents) root.optJSONObject("events") else null)
        return ParsedHookConfig(rules, executable, null)
    }

    private fun parseRules(arr: JSONArray): List<HookRule> {
        val out = ArrayList<HookRule>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i)
                ?: fail("rule[$i] must be an object")
            out.add(parseRule(obj, i))
        }
        return out
    }

    private fun parseRule(obj: JSONObject, index: Int): HookRule {
        val where = "rule[$index]"
        val tool = optionalString(obj, "tool", where)?.trim()?.lowercase()?.ifEmpty { null }
        val pattern = optionalString(obj, "match", where)?.trim().orEmpty()
        val regex = if (pattern.isEmpty()) null else compileRegex(pattern.lowercase(), "$where field 'match'")
        val phase = parsePhase(optionalString(obj, "phase", where), where)
        val action = parseAction(optionalString(obj, "action", where), phase, where)
        val message = optionalString(obj, "message", where)?.ifBlank { HOOK_DEFAULT_MESSAGE }
            ?: HOOK_DEFAULT_MESSAGE
        return HookRule(tool, regex, action, phase, message)
    }

    private fun parsePhase(raw: String?, where: String): HookEngine.Phase =
        when (raw?.trim()?.lowercase()) {
            null, "", "pre" -> HookEngine.Phase.PRE
            "post" -> HookEngine.Phase.POST
            "stop" -> HookEngine.Phase.STOP
            else -> fail("$where has unknown phase '$raw'")
        }

    private fun parseAction(
        raw: String?,
        phase: HookEngine.Phase,
        where: String,
    ): HookEngine.Action = when (raw?.trim()?.lowercase()) {
        null, "", "warn" -> HookEngine.Action.WARN
        "block" -> if (phase == HookEngine.Phase.POST) HookEngine.Action.WARN else HookEngine.Action.BLOCK
        else -> fail("$where has unknown action '$raw'")
    }

    private fun parseExecutable(root: JSONObject, eventsObj: JSONObject?): ExecutableHooksConfig {
        val enabled = optionalBoolean(root, "enabled", "hooks") ?: false
        val timeoutMs = optionalLong(
            root,
            "timeoutMs",
            "hooks",
            1L,
            HOOK_MAX_TIMEOUT_MS,
        ) ?: HOOK_DEFAULT_TIMEOUT_MS
        val maxOutputBytes = optionalLong(
            root,
            "maxOutputBytes",
            "hooks",
            1L,
            HOOK_MAX_OUTPUT_BYTES.toLong(),
        )?.toInt() ?: HOOK_DEFAULT_MAX_OUTPUT_BYTES
        val events = LinkedHashMap<HookEvent, List<HookMatcher>>()
        var totalHooks = 0
        if (eventsObj != null) {
            val keys = eventsObj.keys()
            while (keys.hasNext()) {
                val wireName = keys.next()
                val event = HookEvent.fromWireName(wireName)
                    ?: fail(
                        "unknown hook event '$wireName' (allowed: " +
                            HookEvent.entries.joinToString(", ") { it.wireName } + ")",
                    )
                val arr = eventsObj.optJSONArray(wireName)
                    ?: fail("events.$wireName must be an array")
                if (arr.length() > HOOK_MAX_MATCHERS_PER_EVENT) {
                    fail("events.$wireName has too many matchers (max $HOOK_MAX_MATCHERS_PER_EVENT)")
                }
                val matchers = ArrayList<HookMatcher>(arr.length())
                for (i in 0 until arr.length()) {
                    val matcherObj = arr.optJSONObject(i)
                        ?: fail("events.$wireName[$i] must be an object")
                    val matcher = parseMatcher(matcherObj, "events.$wireName[$i]", timeoutMs)
                    totalHooks += matcher.hooks.size
                    if (totalHooks > HOOK_MAX_HOOKS_TOTAL) {
                        fail("too many executable hooks (max $HOOK_MAX_HOOKS_TOTAL)")
                    }
                    matchers.add(matcher)
                }
                events[event] = matchers
            }
        }
        return ExecutableHooksConfig(enabled, timeoutMs, maxOutputBytes, events, totalHooks)
    }

    private fun parseMatcher(obj: JSONObject, where: String, defaultTimeoutMs: Long): HookMatcher {
        val raw = optionalString(obj, "matcher", where)?.trim()
        val pattern = parseMatcherPattern(raw, where)
        val hooksArr = obj.optJSONArray("hooks")
            ?: fail("$where field 'hooks' must be an array")
        val hooks = ArrayList<ExecutableHook>(hooksArr.length())
        for (i in 0 until hooksArr.length()) {
            val hookObj = hooksArr.optJSONObject(i)
                ?: fail("$where.hooks[$i] must be an object")
            hooks.add(parseHook(hookObj, "$where.hooks[$i]", defaultTimeoutMs))
        }
        return HookMatcher(raw, pattern.first, pattern.second, hooks)
    }

    private fun parseMatcherPattern(
        raw: String?,
        where: String,
    ): Pair<Set<String>?, Regex?> {
        val value = raw.orEmpty()
        return when {
            value.isEmpty() || value == HookMatcher.WILDCARD -> Pair(null, null)
            HOOK_SIMPLE_MATCHER.matches(value) -> {
                val split = value.split('|').filter { it.isNotEmpty() }.toSet()
                if (split.isEmpty()) fail("$where matcher '$value' matches nothing")
                Pair(split, null)
            }
            else -> Pair(null, compileRegex(value, "$where matcher"))
        }
    }

    private fun parseHook(obj: JSONObject, where: String, defaultTimeoutMs: Long): ExecutableHook {
        val typeRaw = optionalString(obj, "type", where)
            ?: fail("$where field 'type' is required")
        val type = when (typeRaw.trim().lowercase()) {
            "process" -> HookType.PROCESS
            "command" -> HookType.COMMAND
            else -> fail(
                "$where type '$typeRaw' is not supported " +
                    "(only process/command; prompt/agent/http are not implemented)",
            )
        }
        val command = optionalString(obj, "command", where)?.trim()
            ?.takeIf { it.isNotEmpty() && !it.contains('\u0000') }
            ?: fail("$where field 'command' must be a non-empty string without NUL")
        if (command.length > HOOK_MAX_TEXT_FIELD_CHARS) {
            fail("$where command is too long (max $HOOK_MAX_TEXT_FIELD_CHARS chars)")
        }
        val args = parseArgs(obj, where, type)
        val shell = parseShell(obj, where, type)
        val timeoutMs = optionalLong(obj, "timeoutMs", where, 1L, HOOK_MAX_TIMEOUT_MS)
            ?: optionalLong(
                obj,
                "timeout",
                where,
                1L,
                HOOK_MAX_TIMEOUT_MS / HOOK_SECONDS_TO_MS,
            )?.times(HOOK_SECONDS_TO_MS)
            ?: defaultTimeoutMs
        val enabled = optionalBoolean(obj, "enabled", where) ?: true
        val statusMessage = optionalString(obj, "statusMessage", where)?.takeIf { it.isNotBlank() }
        if (statusMessage != null && statusMessage.length > HOOK_MAX_STATUS_MESSAGE_CHARS) {
            fail("$where statusMessage is too long (max $HOOK_MAX_STATUS_MESSAGE_CHARS chars)")
        }
        val onError = parseOnError(optionalString(obj, "onError", where), where)
        parseAsync(obj, where)
        return ExecutableHook(type, command, args, shell, timeoutMs, enabled, statusMessage, onError)
    }

    private fun parseArgs(obj: JSONObject, where: String, type: HookType): List<String> {
        if (!obj.has("args") || obj.isNull("args")) return emptyList()
        if (type != HookType.PROCESS) fail("$where field 'args' is only supported for process hooks")
        val arr = obj.optJSONArray("args")
            ?: fail("$where field 'args' must be an array of strings")
        if (arr.length() > HOOK_MAX_ARGS) {
            fail("$where has too many args (max $HOOK_MAX_ARGS)")
        }
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val arg = arr.opt(i)
            if (arg !is String) fail("$where.args[$i] must be a string")
            if (arg.contains('\u0000')) fail("$where.args[$i] must not contain NUL")
            if (arg.length > HOOK_MAX_TEXT_FIELD_CHARS) {
                fail("$where.args[$i] is too long (max $HOOK_MAX_TEXT_FIELD_CHARS chars)")
            }
            out.add(arg)
        }
        return out
    }

    private fun parseShell(obj: JSONObject, where: String, type: HookType): String? {
        if (!obj.has("shell") || obj.isNull("shell")) return null
        if (type != HookType.COMMAND) fail("$where field 'shell' is only supported for command hooks")
        return when (val value = obj.opt("shell")) {
            is Boolean -> if (value) null else fail("$where shell=false is not supported")
            is String -> {
                val path = value.trim()
                if (path !in HOOK_SHELL_WHITELIST) {
                    fail("$where shell '$path' is not in the whitelist")
                }
                path
            }
            else -> fail("$where field 'shell' must be true or a whitelisted shell path")
        }
    }

    private fun parseOnError(raw: String?, where: String): HookOnError =
        when (raw?.trim()?.lowercase()) {
            null, "", "allow" -> HookOnError.ALLOW
            "deny" -> HookOnError.DENY
            else -> fail("$where field 'onError' must be allow or deny")
        }

    private fun parseAsync(obj: JSONObject, where: String) {
        if (!obj.has("async") || obj.isNull("async")) return
        val value = obj.opt("async")
        if (value !is Boolean) fail("$where field 'async' must be a boolean")
        if (value) fail("$where async hooks are not supported")
    }

    private fun compileRegex(pattern: String, where: String): Regex =
        try {
            Regex(pattern)
        } catch (e: PatternSyntaxException) {
            fail("$where has invalid regex '$pattern': ${e.message}")
        }

    private fun optionalString(obj: JSONObject, key: String, where: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.opt(key)
        return if (value is String) value else fail("$where field '$key' must be a string")
    }

    private fun optionalBoolean(obj: JSONObject, key: String, where: String): Boolean? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.opt(key)
        return if (value is Boolean) value else fail("$where field '$key' must be a boolean")
    }

    private fun optionalLong(
        obj: JSONObject,
        key: String,
        where: String,
        min: Long,
        max: Long,
    ): Long? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.opt(key)
        val number = when (value) {
            is Int -> value.toLong()
            is Long -> value
            is Double -> {
                if (!value.isFinite() || value != Math.floor(value)) {
                    fail("$where field '$key' must be an integer")
                }
                value.toLong()
            }
            else -> fail("$where field '$key' must be a number")
        }
        if (number < min || number > max) {
            fail("$where field '$key' is out of range $min..$max")
        }
        return number
    }

    private fun fail(message: String): Nothing = throw HookConfigException(message)
}

private class HookConfigException(message: String) : RuntimeException(message)
