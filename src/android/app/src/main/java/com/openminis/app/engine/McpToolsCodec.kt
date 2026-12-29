package com.openminis.app.engine

import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

private data class McpArrayExtract(val array: JSONArray?, val error: String?)

internal fun parseMcpToolsOutput(output: String): McpToolsParseResult {
    val extracted = extractMcpToolsArray(output)
    val arr = extracted.array
        ?: return McpToolsParseResult.Error(extracted.error ?: "invalid tools/list output")
    val errors = ArrayList<String>()
    val parsed = LinkedHashMap<String, McpToolDescriptor>()
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i)
        val name = o?.optString("name", "")?.trim().orEmpty()
        val error = when {
            o == null -> "tool[$i] is not an object"
            name.isEmpty() -> "tool[$i] has no name"
            parsed.containsKey(name) -> "duplicate tool '$name' in tools/list"
            else -> null
        }
        if (error != null) {
            if (errors.isEmpty()) errors.add(error)
        } else if (o != null) {
            parsed[name] = mcpDescriptorOf(name, o)
        }
    }
    return if (errors.isNotEmpty()) {
        McpToolsParseResult.Error(errors.first())
    } else {
        McpToolsParseResult.Ok(
            McpToolsSnapshot(parsed, mcpSnapshotDigest(parsed.values)),
        )
    }
}

private fun extractMcpToolsArray(output: String): McpArrayExtract {
    val trimmed = output.trim()
    if (trimmed.isEmpty()) return McpArrayExtract(null, "empty tools/list output")
    val root = try {
        JSONObject(trimmed)
    } catch (_: JSONException) {
        null
    }
    return if (root != null) extractMcpToolsFromRoot(root) else extractMcpToolsFromArray(trimmed)
}

private fun extractMcpToolsFromRoot(root: JSONObject): McpArrayExtract {
    if (root.has("error")) {
        return McpArrayExtract(null, "MCP error: ${root.optString("error")}")
    }
    val nested = root.optJSONObject("result")
    val arr = root.optJSONArray("tools") ?: nested?.optJSONArray("tools")
    return if (arr != null) {
        McpArrayExtract(arr, null)
    } else {
        McpArrayExtract(null, "tools/list response has no 'tools' array")
    }
}

private fun extractMcpToolsFromArray(trimmed: String): McpArrayExtract {
    val arr = try {
        JSONArray(trimmed)
    } catch (_: JSONException) {
        null
    }
    return if (arr != null) {
        McpArrayExtract(arr, null)
    } else {
        McpArrayExtract(null, "tools/list output is not valid JSON")
    }
}

private fun mcpDescriptorOf(name: String, o: JSONObject): McpToolDescriptor {
    val description = o.optString("description", "")
    val rawSchema = o.optJSONObject("inputSchema")
        ?: o.optJSONObject("input_schema")
        ?: o.optJSONObject("parameters")
        ?: JSONObject()
    val schema = normalizeMcpInputSchema(rawSchema)
    val annotations = o.optJSONObject("annotations")
        ?: o.optJSONObject("toolAnnotations")
        ?: JSONObject()
    val readOnly = mcpBoolHint(annotations, "readOnlyHint")
    val destructive = mcpBoolHint(annotations, "destructiveHint")
    val idempotent = mcpMetadataBoolOrNull(annotations, o, "idempotentHint")
    val catalogOnly = mcpBoolHint(o, "catalogOnly") ?: false
    val classification = if (catalogOnly) {
        McpToolClassification.DESTRUCTIVE
    } else {
        mcpClassify(readOnly, destructive)
    }
    val schemaJson = ToolArgsNormalizer.canonicalJson(schema)
    val signature = JSONObject().apply {
        put("name", name)
        put("description", description)
        put("inputSchema", schema)
        put("annotations", annotations)
        put("classification", classification.name)
        if (idempotent != null) put("idempotentHint", idempotent)
        if (catalogOnly) put("catalogOnly", true)
    }
    return McpToolDescriptor(
        name = name,
        description = description,
        schemaJson = schemaJson,
        schemaDigest = mcpSha256(schemaJson),
        descriptorDigest = mcpSha256(ToolArgsNormalizer.canonicalJson(signature)),
        classification = classification,
        readOnlyHint = readOnly,
        destructiveHint = destructive,
        timeoutMs = mcpTimeoutMs(o, annotations),
        visibility = mcpMetadataString(o, annotations, "visibility"),
        alwaysLoad = mcpMetadataBool(o, annotations, "alwaysLoad"),
        searchHint = mcpMetadataString(o, annotations, "searchHint"),
        idempotentHint = idempotent,
        catalogOnly = catalogOnly,
    )
}

private fun mcpClassify(readOnly: Boolean?, destructive: Boolean?): McpToolClassification =
    when {
        destructive == true -> McpToolClassification.DESTRUCTIVE
        readOnly == true -> McpToolClassification.READ_ONLY
        readOnly == false && destructive == false -> McpToolClassification.MUTATING
        else -> McpToolClassification.UNKNOWN
    }

/** [P-57] ZCode-style schema normalization: always object with object properties. */
internal fun normalizeMcpInputSchema(schema: JSONObject): JSONObject {
    val normalized = JSONObject()
    for (key in schema.keys()) normalized.put(key, schema.opt(key))
    normalized.put("type", "object")
    if (normalized.opt("properties") !is JSONObject) {
        normalized.put("properties", JSONObject())
    }
    return normalized
}

private fun mcpSnapshotDigest(tools: Collection<McpToolDescriptor>): String =
    mcpSha256(
        tools.sortedBy { it.name }
            .joinToString("\n") { "${it.name}:${it.descriptorDigest}" },
    )

private fun mcpSha256(text: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
