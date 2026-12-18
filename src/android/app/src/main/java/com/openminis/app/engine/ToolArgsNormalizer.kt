package com.openminis.app.engine

import java.math.BigDecimal
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * [P-25] One canonical form of a tool call's arguments, produced BEFORE
 * deny/allowlist/permission/hooks/executor. The same [NormalizedToolCall]
 * is what every step inspects and what the executor receives.
 *
 * Canonical form:
 *  - tool name resolved through [ToolCapabilitiesCatalog.canonicalName];
 *  - top-level argument aliases from the tool's capabilities mapped to
 *    their canonical field (canonical key wins when both are present);
 *  - JSON object keys sorted recursively, compact separators, numbers
 *    normalized (`1.0` -> `1`, `1e3` -> `1000`);
 *  - blank arguments become `{}`; malformed JSON is reported as invalid
 *    rather than rewritten.
 */
data class NormalizedToolCall(
    val requestedName: String,
    val toolName: String,
    val argsJson: String,
    val args: JSONObject?,
    val valid: Boolean,
    val error: String? = null,
)

object ToolArgsNormalizer {

    fun normalize(toolName: String, rawArgsJson: String): NormalizedToolCall {
        val canonicalTool = ToolCapabilitiesCatalog.canonicalName(toolName)
        val trimmed = rawArgsJson.trim()
        return if (trimmed.isEmpty()) {
            NormalizedToolCall(
                requestedName = toolName,
                toolName = canonicalTool,
                argsJson = "{}",
                args = JSONObject(),
                valid = true,
            )
        } else {
            val parsed: JSONObject? = try {
                JSONObject(trimmed)
            } catch (_: JSONException) {
                null
            }
            if (parsed == null) {
                NormalizedToolCall(
                    requestedName = toolName,
                    toolName = canonicalTool,
                    argsJson = trimmed,
                    args = null,
                    valid = false,
                    error = "Malformed JSON arguments",
                )
            } else {
                val aliases = ToolCapabilitiesCatalog.find(canonicalTool)?.argAliases.orEmpty()
                val normalizedObject = applyTopLevelAliases(parsed, aliases)
                NormalizedToolCall(
                    requestedName = toolName,
                    toolName = canonicalTool,
                    argsJson = canonicalJson(normalizedObject),
                    args = normalizedObject,
                    valid = true,
                )
            }
        }
    }

    /** Deterministic compact JSON serialization (sorted keys, canonical numbers). */
    fun canonicalJson(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> canonicalObject(value)
        is JSONArray -> (0 until value.length()).joinToString(
            prefix = "[",
            postfix = "]",
            separator = ",",
        ) { i -> canonicalJson(value.opt(i)) }
        is String -> quote(value)
        is Boolean -> value.toString()
        is Number -> canonicalNumber(value)
        else -> quote(value.toString())
    }

    private fun canonicalObject(obj: JSONObject): String {
        val keys = obj.keys().asSequence().toList().sorted()
        return keys.joinToString(prefix = "{", postfix = "}", separator = ",") { key ->
            quote(key) + ":" + canonicalJson(obj.opt(key))
        }
    }

    private fun applyTopLevelAliases(obj: JSONObject, aliases: Map<String, String>): JSONObject {
        val present = obj.keys().asSequence().toSet()
        val resolved = LinkedHashMap<String, Any?>()
        // Canonical keys first: a canonical field always beats an alias.
        for (key in present.sorted()) {
            if (aliases[key] == null) resolved[key] = obj.get(key)
        }
        // Then aliases in deterministic key order; the first alias wins if
        // several spellings of the same field were sent without canonical.
        val aliasKeys = present.sorted().filter { aliases.containsKey(it) }
        for (key in aliasKeys) {
            val target = aliases.getValue(key)
            if (target !in present && !resolved.containsKey(target)) {
                resolved[target] = obj.get(key)
            }
        }
        val out = JSONObject()
        for (key in resolved.keys.sorted()) out.put(key, copyCanonical(resolved[key]))
        return out
    }

    private fun copyCanonical(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> JSONObject.NULL
        is JSONObject -> applyTopLevelAliases(value, emptyMap())
        is JSONArray -> JSONArray().apply {
            for (i in 0 until value.length()) put(copyCanonical(value.opt(i)))
        }
        else -> value
    }

    private fun canonicalNumber(number: Number): String = when (number) {
        is Int, is Long, is Short, is Byte -> number.toString()
        is BigDecimal -> number.stripTrailingZeros().toPlainString()
        else -> {
            val d = number.toDouble()
            if (!d.isFinite()) {
                quote(number.toString())
            } else {
                BigDecimal.valueOf(d).stripTrailingZeros().toPlainString()
            }
        }
    }

    private fun quote(value: String): String {
        val out = StringBuilder(value.length + 2)
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (ch.code < CONTROL_CHAR_LIMIT) {
                    out.append("\\u").append(ch.code.toString(HEX_RADIX).padStart(HEX_WIDTH, '0'))
                } else {
                    out.append(ch)
                }
            }
        }
        out.append('"')
        return out.toString()
    }

    private const val CONTROL_CHAR_LIMIT = 0x20
    private const val HEX_RADIX = 16
    private const val HEX_WIDTH = 4
}
