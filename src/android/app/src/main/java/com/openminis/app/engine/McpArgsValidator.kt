package com.openminis.app.engine

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal fun validateMcpArguments(descriptor: McpToolDescriptor, argsJson: String): String? {
    val schema = try {
        JSONObject(descriptor.schemaJson)
    } catch (_: JSONException) {
        null
    }
    val args = if (argsJson.isBlank()) {
        JSONObject()
    } else {
        try {
            JSONObject(argsJson)
        } catch (_: JSONException) {
            null
        }
    }
    return when {
        schema == null -> null
        args == null -> "arguments must be a JSON object"
        else -> mcpRequiredError(schema, args) ?: mcpPropertiesError(schema, args)
    }
}

private fun mcpRequiredError(schema: JSONObject, args: JSONObject): String? {
    val required = schema.optJSONArray("required")
    return (0 until (required?.length() ?: 0))
        .mapNotNull { required?.optString(it, "")?.ifEmpty { null } }
        .firstOrNull { key -> !args.has(key) || args.isNull(key) }
        ?.let { "missing required field '$it'" }
}

private fun mcpPropertiesError(schema: JSONObject, args: JSONObject): String? {
    val properties = schema.optJSONObject("properties") ?: return null
    return args.keys().asSequence().toList()
        .mapNotNull { key ->
            val prop = properties.optJSONObject(key)
            if (prop == null) {
                mcpAdditionalError(schema, key)
            } else {
                mcpPropertyError(key, args.opt(key), prop)
            }
        }
        .firstOrNull()
}

private fun mcpAdditionalError(schema: JSONObject, key: String): String? {
    val additional = schema.opt("additionalProperties")
    return if (additional is Boolean && !additional) "unexpected field '$key'" else null
}

private fun mcpPropertyError(key: String, value: Any?, prop: JSONObject): String? {
    if (value == null || value == JSONObject.NULL) {
        val types = mcpTypeSet(prop)
        val allowed = prop.optBoolean("nullable", false) || types.isEmpty() || "null" in types
        return if (allowed) null else "field '$key' must not be null"
    }
    return mcpTypeError(key, value, prop) ?: mcpEnumError(key, value, prop)
}

private fun mcpTypeError(key: String, value: Any?, prop: JSONObject): String? {
    val types = mcpTypeSet(prop)
    return if (types.isNotEmpty() && types.none { mcpMatchesType(value, it) }) {
        "field '$key' must be ${types.joinToString("/")} (got ${mcpJsonType(value)})"
    } else {
        null
    }
}

private fun mcpEnumError(key: String, value: Any?, prop: JSONObject): String? {
    val enum = prop.optJSONArray("enum") ?: return null
    val canonical = ToolArgsNormalizer.canonicalJson(value)
    val allowed = (0 until enum.length()).map {
        ToolArgsNormalizer.canonicalJson(enum.opt(it))
    }
    return if (canonical in allowed) null else "field '$key' is not one of the allowed enum values"
}

private fun mcpTypeSet(prop: JSONObject): Set<String> =
    when (val raw = prop.opt("type")) {
        is String -> setOf(raw)
        is JSONArray -> (0 until raw.length())
            .mapNotNull { raw.optString(it, "").ifEmpty { null } }
            .toSet()
        else -> emptySet()
    }

private fun mcpMatchesType(value: Any?, type: String): Boolean = when (type) {
    "string" -> value is String
    "integer" -> value is Number &&
        value.toDouble().let { it.isFinite() && it == Math.floor(it) }
    "number" -> value is Number
    "boolean" -> value is Boolean
    "array" -> value is JSONArray
    "object" -> value is JSONObject
    "null" -> value == JSONObject.NULL
    else -> true
}

private fun mcpJsonType(value: Any?): String = when (value) {
    null, JSONObject.NULL -> "null"
    is String -> "string"
    is Boolean -> "boolean"
    is Number -> "number"
    is JSONArray -> "array"
    is JSONObject -> "object"
    else -> value.javaClass.simpleName
}
