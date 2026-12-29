package com.openminis.app.data.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * Provider-agnostic tool definition. Each tool registers with this structure,
 * and providers convert it to their native format (Anthropic input_schema,
 * Gemini function_declarations, OpenAI function calling).
 */
data class AgentToolDefinition(
    val name: String,
    val description: String,
    val parameters: Map<String, AgentToolParam>,
    val required: List<String> = emptyList(),
    val propertyOrdering: List<String>? = null,
    /**
     * [P-57] Raw JSON input schema for dynamic MCP tools whose schema cannot
     * be represented by the flat [parameters] map. When present, provider
     * serializers emit this schema verbatim (Gemini types uppercased) while
     * [parameters]/[required] remain a flat preflight view.
     */
    val inputSchemaJson: String? = null,
) {
    private fun rawSchema(): JSONObject? = inputSchemaJson?.let { raw ->
        try {
            JSONObject(raw)
        } catch (_: org.json.JSONException) {
            null
        }
    }

    /** Anthropic format: {name, description, input_schema: {type:object, properties, required}} */
    fun toAnthropicJson(): JSONObject {
        val props = JSONObject()
        for ((key, param) in parameters) {
            props.put(key, param.toJson())
        }
        val defaultSchema = JSONObject().apply {
            put("type", "object")
            put("properties", props)
            if (required.isNotEmpty()) put("required", JSONArray(required))
        }
        val schema = rawSchema() ?: defaultSchema
        return JSONObject().apply {
            put("name", name)
            put("description", description)
            put("input_schema", schema)
        }
    }

    /** Gemini format: {name, description, parameters: {type:OBJECT, properties, required}} */
    fun toGeminiJson(): JSONObject {
        val props = JSONObject()
        for ((key, param) in parameters) {
            props.put(key, param.toGeminiJson())
        }
        val params = JSONObject().apply {
            put("type", "OBJECT")
            put("properties", props)
            if (required.isNotEmpty()) put("required", JSONArray(required))
            if (propertyOrdering != null) put("propertyOrdering", JSONArray(propertyOrdering))
        }
        val schema = rawSchema()?.let { toGeminiSchema(it) } ?: params
        return JSONObject().apply {
            put("name", name)
            put("description", description)
            put("parameters", schema)
        }
    }

    /** OpenAI format: {type:function, function: {name, description, parameters: {type:object, ...}}} */
    fun toOpenAIJson(): JSONObject {
        val props = JSONObject()
        for ((key, param) in parameters) {
            props.put(key, param.toJson())
        }
        val defaultParams = JSONObject().apply {
            put("type", "object")
            put("properties", props)
            if (required.isNotEmpty()) put("required", JSONArray(required))
        }
        val params = rawSchema() ?: defaultParams
        return JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", name)
                put("description", description)
                put("parameters", params)
            })
        }
    }
}

private fun toGeminiSchema(value: Any?): Any? = when (value) {
    is JSONObject -> JSONObject().apply {
        for (key in value.keys()) {
            val child = value.opt(key)
            put(
                key,
                if (key == "type" && child is String) child.uppercase() else toGeminiSchema(child),
            )
        }
    }
    is JSONArray -> JSONArray().apply {
        for (index in 0 until value.length()) put(toGeminiSchema(value.opt(index)))
    }
    else -> value
}

data class AgentToolParam(
    val type: String,
    val description: String,
    val enumValues: List<String>? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("type", type)
        put("description", description)
        if (enumValues != null) put("enum", JSONArray(enumValues))
    }

    fun toGeminiJson(): JSONObject = JSONObject().apply {
        put("type", type.uppercase())
        put("description", description)
        if (enumValues != null) put("enum", JSONArray(enumValues))
    }
}
