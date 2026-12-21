package com.openminis.app.logging

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * [P-23] Debug request-log sanitizer. `debug.llmRequests` must be useful for
 * diagnosing request shape without retaining secrets, headers, media bytes or
 * raw message bodies:
 *
 *  - headers are filtered through an explicit allowlist of non-sensitive
 *    names and their values pass through [SecretRedaction] (an unknown header
 *    never lands in the log);
 *  - request bodies are reduced to a structural summary (model, flags,
 *    counts) — message text, tool payloads and base64 media never survive;
 *  - response bodies are reduced to error metadata (status/type/code and
 *    length), never the raw body.
 *
 * Pure JVM so the policy is unit-testable without Robolectric.
 */
private const val MAX_FIELD_CHARS = 80
private val USERINFO = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*://)[^/@]+@""")
private val IMAGE_MARKERS = listOf(
    "\"image_url\"",
    "\"input_image\"",
    "\"inline_data\"",
    "\"type\":\"image\"",
    "\"type\": \"image\"",
    "\"base64\"",
)
private val AUDIO_MARKERS = listOf("\"input_audio\"", "\"audio_url\"")
private val SENSITIVE_QUERY_KEYS = setOf(
    "key", "api_key", "api-key", "token", "access_token", "sig", "signature", "x-goog-api-key",
)

object RequestLogRedaction {
    /** Request-owned allowlist: only these header names may be logged. */
    val SAFE_HEADERS: Set<String> = setOf(
        "accept",
        "anthropic-version",
        "content-type",
        "openai-beta",
        "openai-version",
        "user-agent",
        "x-request-id",
    )

    private val DATA_URI = Regex("""data:[^;,\s]+;base64,[A-Za-z0-9+/=]{32,}""")
    private val LONG_BLOB = Regex("""[A-Za-z0-9+/=_-]{160,}""")
    private val WHITESPACE = Regex("""\s+""")

    /**
     * Bounded, redacted preview for ad-hoc debug logs (SSE lines, small error
     * text). Base64 blobs/media are collapsed, credential formats pass through
     * [SecretRedaction], whitespace collapses to keep one line = one event.
     */
    fun safePreview(text: String, maxChars: Int = 400): String {
        if (text.isEmpty()) return ""
        var s = DATA_URI.replace(text, "data:<redacted>")
        s = LONG_BLOB.replace(s, "<blob>")
        s = SecretRedaction.mask(s)
        s = WHITESPACE.replace(s, " ").trim()
        return if (s.length <= maxChars) s else s.take(maxChars) + "…"
    }

    fun sanitizeHeaders(headers: Map<String, String>): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((name, rawValue) in headers) {
            val lower = name.lowercase()
            if (lower !in SAFE_HEADERS) continue
            out[lower] = SecretRedaction.mask(rawValue.take(MAX_FIELD_CHARS))
        }
        return out
    }

    /**
     * Structural request summary. Returns a JSON string with only allowlisted
     * metadata fields; on non-JSON input returns a length-only marker.
     */
    fun summarizeRequestBody(body: String, requestSecrets: Collection<String> = emptyList()): String {
        if (body.isBlank()) return ""
        val obj = try {
            JSONObject(body)
        } catch (_: JSONException) {
            null
        }
        return if (obj == null) {
            JSONObject().apply {
                put("redacted", true)
                put("bodyChars", body.length)
            }.toString()
        } else {
            summarizeJsonBody(body, obj, requestSecrets)
        }
    }

    /** Response summary: error metadata only; no raw body / media / secrets. */
    fun summarizeResponseBody(body: String, requestSecrets: Collection<String> = emptyList()): String {
        if (body.isBlank()) return ""
        val summary = JSONObject().apply {
            put("redacted", true)
            put("bodyChars", body.length)
        }
        val json = try {
            JSONObject(body)
        } catch (_: JSONException) {
            null
        }
        if (json != null) {
            val error = json.optJSONObject("error")
            val type = error?.optString("type", "").orEmpty().ifEmpty {
                json.optString("type", "")
            }
            val code = error?.optString("code", "").orEmpty().ifEmpty {
                json.optString("code", "")
            }
            if (type.isNotEmpty()) {
                summary.put("errorType", SecretRedaction.mask(type.take(MAX_FIELD_CHARS), requestSecrets))
            }
            if (code.isNotEmpty()) {
                summary.put("errorCode", SecretRedaction.mask(code.take(MAX_FIELD_CHARS), requestSecrets))
            }
        }
        return summary.toString()
    }

    /**
     * URL for diagnostics: userinfo and credential-looking query values
     * (`key`, `api_key`, `token`, `access_token`, `sig`, `signature`) are
     * masked, and the whole string passes through [SecretRedaction].
     */
    fun sanitizeUrl(url: String): String {
        if (url.isEmpty()) return url
        val q = url.indexOf('?')
        val baseAndPath = if (q >= 0) url.substring(0, q) else url
        val withoutUserInfo = USERINFO.replace(baseAndPath, "$1***@")
        val sanitized = if (q < 0) {
            withoutUserInfo
        } else {
            val query = url.substring(q + 1).split('&').joinToString("&") { maskQueryPart(it) }
            "$withoutUserInfo?$query"
        }
        return SecretRedaction.mask(sanitized)
    }

    /** Header names only (for diagnostics lines that must not print values). */
    fun headerKeys(headers: Map<String, String>): List<String> = headers.keys.map { it.lowercase() }.sorted()

    /** Redacts a response/request header map for ad-hoc logs, preserving keys. */
    fun redactedHeaderMap(headers: Map<String, String>): Map<String, String> =
        headers.mapValues { (_, value) -> SecretRedaction.mask(value) }

    /** Count media markers without exposing payload bytes. */
    fun mediaMarkerCount(body: String): Int {
        if (body.isEmpty()) return 0
        var count = 0
        for (marker in listOf("\"image_url\"", "\"input_image\"", "\"inline_data\"", "\"input_audio\"")) {
            var idx = body.indexOf(marker)
            while (idx >= 0) {
                count++
                idx = body.indexOf(marker, idx + marker.length)
            }
        }
        return count
    }

    /** JSONArray helper kept for callers that capture tool arrays. */
    fun summarizeToolNames(tools: JSONArray?): List<String> {
        if (tools == null) return emptyList()
        val out = ArrayList<String>(tools.length())
        for (i in 0 until tools.length()) {
            val obj = tools.optJSONObject(i) ?: continue
            val name = obj.optString("name", "").ifEmpty {
                obj.optJSONObject("function")?.optString("name", "").orEmpty()
            }
            if (name.isNotEmpty()) out.add(SecretRedaction.mask(name.take(MAX_FIELD_CHARS)))
        }
        return out
    }
}

private fun summarizeJsonBody(
    body: String,
    obj: JSONObject,
    requestSecrets: Collection<String>,
): String {
    val tools = obj.optJSONArray("tools")
    val itemCount = obj.optJSONArray("messages")?.length()
        ?: obj.optJSONArray("input")?.length()
        ?: 0
    return JSONObject().apply {
        put("redacted", true)
        put("bodyChars", body.length)
        put("model", SecretRedaction.mask(obj.optString("model", "").take(MAX_FIELD_CHARS), requestSecrets))
        put("stream", obj.optBoolean("stream", false))
        put("itemCount", itemCount)
        put("toolCount", tools?.length() ?: 0)
        put("hasImages", IMAGE_MARKERS.any { body.contains(it) })
        put("hasAudio", AUDIO_MARKERS.any { body.contains(it) })
        put("hasSystem", obj.has("system") || obj.has("instructions"))
    }.toString()
}

private fun maskQueryPart(part: String): String {
    val eq = part.indexOf('=')
    if (eq < 0) return part
    val key = part.substring(0, eq)
    return if (key.lowercase() in SENSITIVE_QUERY_KEYS) "$key=***" else part
}
