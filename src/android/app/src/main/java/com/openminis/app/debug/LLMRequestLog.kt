package com.openminis.app.debug

import com.openminis.app.BuildConfig
import org.json.JSONArray
import org.json.JSONObject

/**
 * Ring buffer that captures recent LLM API requests and responses for debugging.
 * Accessible via debug.llmRequests JSON-RPC method.
 */
object LLMRequestLog {

    private const val MAX_ENTRIES = 20

    /**
     * T302: cap each retained `requestBody` at this many characters. Real
     * agent-loop request bodies can run 30+ MB (full message history with
     * heavy tool outputs); pinning 20 of those in a ring buffer was the
     * direct cause of an OOM crash on a HONOR PTP-AN00 — the JVM heap
     * blew past target footprint trying to hold ~600 MB of transient
     * debug strings. The truncated body is still useful for diagnosing
     * cache-prefix stability and small request shape.
     */
    private const val MAX_BODY_CHARS = 64 * 1024

    data class Entry(
        val provider: String,
        val timestamp: Long = System.currentTimeMillis(),
        val requestURL: String,   // sanitized: userinfo/credential query values masked
        val requestMethod: String = "POST",
        val requestHeaders: Map<String, String>, // [P-23] allowlisted + redacted by add()
        val requestBody: String,      // [P-23] structural summary (never raw messages/media)
        val durationMs: Long = 0,
        val responseStatusCode: Int = 0,
        val responseBody: String = "", // [P-23] error-metadata summary, never raw body
        val usage: JSONObject? = null,
    )

    private val entries = mutableListOf<Entry>()

    @Synchronized
    fun add(entry: Entry) {
        // T302: belt-and-suspenders. Release builds short-circuit the whole
        // log because the only consumer is the debug.llmRequests JSON-RPC
        // surface, which release users never reach — keeping a 20-deep ring
        // buffer of multi-MB request bodies hot for nobody is exactly the
        // OOM the HONOR PTP-AN00 user hit. Debug builds still record, with
        // each entry reduced to a structural summary so even a single
        // retained entry can't hold secrets, headers, media or raw bodies.
        if (!BuildConfig.DEBUG) return
        val safeEntry = entry.copy(
            requestURL = com.openminis.app.logging.RequestLogRedaction.sanitizeUrl(entry.requestURL),
            requestHeaders = com.openminis.app.logging.RequestLogRedaction.sanitizeHeaders(entry.requestHeaders),
            requestBody = com.openminis.app.logging.RequestLogRedaction
                .summarizeRequestBody(entry.requestBody).take(MAX_BODY_CHARS),
            responseBody = com.openminis.app.logging.RequestLogRedaction
                .summarizeResponseBody(entry.responseBody).take(MAX_BODY_CHARS),
        )
        entries.add(safeEntry)
        if (entries.size > MAX_ENTRIES) {
            entries.removeAt(0)
        }
    }

    @Synchronized
    fun getAll(): List<Entry> = entries.toList()

    @Synchronized
    fun getLast(n: Int): List<Entry> = entries.takeLast(n)

    @Synchronized
    fun clear() = entries.clear()

    fun toJSON(last: Int? = null): JSONObject {
        val list = if (last != null) getLast(last) else getAll()
        val array = JSONArray()
        for (entry in list) {
            array.put(JSONObject().apply {
                put("provider", entry.provider)
                put("timestamp", entry.timestamp)
                put("requestURL", entry.requestURL)
                put("requestMethod", entry.requestMethod)
                put("requestHeaders", JSONObject(entry.requestHeaders))
                put("requestBody", try { JSONObject(entry.requestBody) } catch (_: Exception) { entry.requestBody })
                put("durationMs", entry.durationMs)
                put("responseStatusCode", entry.responseStatusCode)
                if (entry.responseBody.isNotEmpty()) {
                    put("responseBody", entry.responseBody)
                }
                if (entry.usage != null) {
                    put("usage", entry.usage)
                }
            })
        }
        return JSONObject().apply {
            put("count", list.size)
            put("requests", array)
        }
    }
}
