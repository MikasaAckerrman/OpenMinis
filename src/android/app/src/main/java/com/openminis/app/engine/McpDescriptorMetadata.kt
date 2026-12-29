package com.openminis.app.engine

import org.json.JSONObject

private const val MILLIS_PER_SECOND = 1000L
private val TIMEOUT_MS_KEYS = listOf("timeoutMs", "timeout_ms", "timeout")
private val TIMEOUT_SEC_KEYS = listOf("timeoutSeconds", "timeout_seconds")

/** [P-31] Parse tool timeout metadata (ms) from the descriptor top level or annotations. */
internal fun mcpTimeoutMs(o: JSONObject, annotations: JSONObject): Long? {
    var found: Long? = null
    for (source in listOf(o, annotations)) {
        if (found != null) break
        found = mcpNumber(source, TIMEOUT_MS_KEYS)
            ?: mcpNumber(source, TIMEOUT_SEC_KEYS)?.times(MILLIS_PER_SECOND)
    }
    return found
}

private fun mcpNumber(source: JSONObject, keys: List<String>): Long? =
    keys.asSequence()
        .filter { source.has(it) && !source.isNull(it) }
        .mapNotNull { key ->
            when (val raw = source.opt(key)) {
                is Number -> if (raw.toDouble().isFinite()) raw.toLong() else null
                is String -> raw.trim().toLongOrNull()
                else -> null
            }
        }
        .firstOrNull()

internal fun mcpMetadataString(o: JSONObject, annotations: JSONObject, key: String): String? =
    sequenceOf(o, annotations)
        .mapNotNull { it.optString(key, "").trim().ifEmpty { null } }
        .firstOrNull()

internal fun mcpMetadataBool(o: JSONObject, annotations: JSONObject, key: String): Boolean =
    sequenceOf(o, annotations).any { mcpBoolHint(it, key) == true }

/** [P-57] Nullable hint lookup: distinguishes an explicit false from absent. */
internal fun mcpMetadataBoolOrNull(o: JSONObject, annotations: JSONObject, key: String): Boolean? =
    sequenceOf(o, annotations).firstNotNullOfOrNull { mcpBoolHint(it, key) }

internal fun mcpBoolHint(o: JSONObject, key: String): Boolean? {
    if (!o.has(key) || o.isNull(key)) return null
    return when (val v = o.opt(key)) {
        is Boolean -> v
        is String -> v.toBooleanStrictOrNull()
        else -> null
    }
}
