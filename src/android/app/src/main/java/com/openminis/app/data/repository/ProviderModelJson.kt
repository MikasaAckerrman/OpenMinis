package com.openminis.app.data.repository

import com.openminis.app.data.model.LLMModel
import org.json.JSONObject

/**
 * [P-20 follow-up / P-21] Additive model capability flags for the provider
 * export/import JSON. Older builds ignore unknown keys; import reads each key
 * independently, so a partial/old export still round-trips.
 */
internal fun JSONObject.writeModelCapabilityFlags(model: LLMModel) {
    model.supportsToolCall?.let { put("supportsToolCall", it) }
    model.supportsJsonSchemaOutput?.let { put("supportsJsonSchemaOutput", it) }
}

/** Reads an optional boolean key; a missing key stays null (legacy export). */
internal fun JSONObject.optBooleanOrNull(key: String): Boolean? =
    if (has(key)) optBoolean(key) else null
