package com.openminis.app.provider.gemini

import android.util.Base64
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.LLMFailureCode
import com.openminis.app.provider.StreamIdleTimeout
import com.openminis.app.provider.applyUserAgentOverride
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMMediaAttachment
import com.openminis.app.data.model.LLMResponse
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.LLMUsage
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.provider.LLMProvider
import com.openminis.app.provider.ModelSnapshot
import com.openminis.app.provider.cancelQuietly
import com.openminis.app.provider.closeQuietly
import com.openminis.app.provider.safeOptString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import com.openminis.app.provider.failOnSilentEmptyCompletion

/**
 * [T-android-stale-conn-proactive] TTFB watchdog bound for the Gemini stream
 * header phase (mirrors OpenAIProvider / AnthropicProvider). See those for the
 * stale-pooled-socket rationale.
 */
// [T-android-ttfb-relax] Last-resort cap ONLY — see OpenAIProvider for the
// full rationale. Dead sockets are caught by pingInterval +
// retryOnConnectionFailure (which don't false-fire on a slow-but-alive
// server); a wall-clock TTFB at 15s killed legitimate reasoning first-token
// latency and large agent-history uploads, breaking turns.
// [T-ttfb-60s 2026-10-06] 120s -> 60s (stale-connection hang halved;
// false positive is recoverable via auto-resume on a fresh conn).
private const val GEMINI_STREAM_TTFB_TIMEOUT_MS = 60_000L

// [P2-context-budget] Transport valve, not the working budget — see the
// longer note in OpenAIProvider (P1 diet + ContextWindowBudget T).
private const val REQUEST_BUDGET_PROTECT_TURNS = 24

class GeminiProvider(
    private val apiKey: String,
    override val model: LLMModel = LLMModel.gemini25Flash,
    private val basePath: String = "https://generativelanguage.googleapis.com/v1beta",
) : LLMProvider {
    override val name = "Google"

    // [P-20] Frozen model snapshot bound at construction.
    override val modelSnapshot: ModelSnapshot = ModelSnapshot.capture(model)

    // [LlmDispatchGate] throttle key: pace by endpoint host (see OpenAIProvider).
    override val throttleKey: String =
        com.openminis.app.provider.LlmDispatchGate.keyForUrl(basePath)

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        // [P-28] Per-chunk idle timeout replaces the 10-minute read timeout.
        .readTimeout(StreamIdleTimeout.DEFAULT_IDLE_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        // [T-stale-conn-ping] h2 keep-alive ping so a silently-dropped idle
        // connection is detected in ~15s instead of hanging the TTFB watchdog.
        // See OpenAIProvider for the full rationale.
        .pingInterval(15, TimeUnit.SECONDS)
        // [T-android-ttfb-relax] Pin default-true: OkHttp reconnects a stalled
        // call on a fresh socket when the h2 PING proves the pooled one dead.
        .retryOnConnectionFailure(true)
        // [T-android-stale-conn-retry-hang] Shared pool — see NetworkMonitor.
        // Network-transition eviction must reach provider connections.
        .connectionPool(com.openminis.app.network.NetworkMonitor.sharedLLMConnectionPool)
        .build()

    override suspend fun sendMessageClamped(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition>,
        thinkingLevel: ThinkingLevel,
    ): LLMResponse = withContext(Dispatchers.IO) {
        // [429-concurrent-sessions] Direct-socket non-streaming path — the only
        // gate for Gemini's sendMessage. Pace against the per-host bucket and
        // hold a stream permit for the request's duration. (Streaming is gated
        // separately in LLMProvider.streamMessage.)
        com.openminis.app.provider.LlmDispatchGate.awaitRateSlot(throttleKey)
        com.openminis.app.provider.LlmDispatchGate.withStreamPermit {
        val body = buildRequestBody(messages, systemPrompt, maxTokens, temperature, imageParts, tools, thinkingLevel)
        val url = "$basePath/models/${model.id}:generateContent"
        val request = Request.Builder()
            .url(url)
            // [T-provider-secret-in-url] The key travels in a header, not in
            // the query string: a URL ends up in the provider's access logs,
            // in any proxy's logs, and in every error message that prints
            // the request.
            .header("x-goog-api-key", apiKey)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            // [T-android-default-ua] Brand the outbound UA so server logs
            // can trace the request back to the Minis build. Gemini has no
            // SDK-specific UA requirement, so the helper's default kicks in.
            .applyUserAgentOverride(null)
            .build()

        // Read inside use { } so the response is closed on every path. It
        // was not closed at all before: the error path threw out of here
        // with the response still open, and the success path never closed it
        // either. A response that is not closed keeps its connection out of
        // the pool - and the pool is what the next request waits on, so this
        // is a request that never finishes, not just a wasted socket.
        val responseBody = client.newCall(request).execute().use { response ->
            val text = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw mapHttpError(response.code, text, response.header("Retry-After"))
            }
            text
        }

        val json = JSONObject(responseBody)
        val text = extractText(json)
        val finishReason = extractFinishReason(json)
        val usage = extractUsage(json)
        val mediaAttachments = extractInlineMedia(json)
        LLMResponse(text, finishReason ?: "end_turn", usage, mediaAttachments)
        }
    }

    override fun streamMessageClamped(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition>,
        thinkingLevel: ThinkingLevel,
    ): Flow<LLMStreamChunk> = rawStreamMessage(
        messages, systemPrompt, maxTokens, temperature, imageParts, tools, thinkingLevel,
    ).failOnSilentEmptyCompletion(name)

    private fun rawStreamMessage(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition>,
        thinkingLevel: ThinkingLevel,
    ): Flow<LLMStreamChunk> = callbackFlow {
        val body = buildRequestBody(messages, systemPrompt, maxTokens, temperature, imageParts, tools, thinkingLevel)
        val url = "$basePath/models/${model.id}:streamGenerateContent?alt=sse"
        val request = Request.Builder()
            .url(url)
            // [T-provider-secret-in-url] Same reasoning as the non-streaming
            // branch: the key is a header, never part of the URL.
            .header("x-goog-api-key", apiKey)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            // [T-android-default-ua] same intent as the non-streaming
            // branch above — brand outbound requests with Minis/<version>.
            .applyUserAgentOverride(null)
            .build()

        val call = client.newCall(request)
        val response = run {
            // [T-android-stale-conn-proactive] TTFB watchdog — bounds ONLY the
            // header phase; see GEMINI_STREAM_TTFB_TIMEOUT_MS.
            val ttfbTimedOut = java.util.concurrent.atomic.AtomicBoolean(false)
            val headersArrived = java.util.concurrent.atomic.AtomicBoolean(false)
            val ttfbWatchdog = launch {
                delay(GEMINI_STREAM_TTFB_TIMEOUT_MS)
                if (!headersArrived.get()) {
                    ttfbTimedOut.set(true)
                    android.util.Log.w(
                        "GeminiProvider",
                        "[T-android-stale-conn-proactive] no response headers after ${GEMINI_STREAM_TTFB_TIMEOUT_MS / 1000}s — cancelling call (stale pooled connection?)",
                    )
                    call.cancel()
                }
            }
            try {
                // [T-cancel-http] execute() blocks the thread and does not
                // observe coroutine cancellation, so a cancelled turn kept the
                // call alive until the read timeout (10 minutes) and the
                // session's run slot stayed held that whole time. The
                // blocking call runs on its own thread, and the coroutine's
                // cancellation cancels the OkHttp call, so the socket goes
                // down at once.
                suspendCancellableCoroutine<Response> { cont ->
                    cont.invokeOnCancellation {
                        try { call.cancel() } catch (_: Exception) {}
                    }
                    com.openminis.app.provider.BlockingCallExecutor.execute {
                        try {
                            val r = call.execute()
                            if (cont.isActive) cont.resumeWith(Result.success(r))
                        } catch (e: Throwable) {
                            if (cont.isActive) cont.resumeWith(Result.failure(e))
                        }
                    }
                }
            } catch (e: java.io.IOException) {
                if (ttfbTimedOut.get()) {
                    throw LLMError.TransientError(
                        "no response from server (${GEMINI_STREAM_TTFB_TIMEOUT_MS / 1000}s) — check network/proxy",
                        LLMFailureCode.TIMEOUT,
                    )
                }
                throw e
            } finally {
                headersArrived.set(true)
                ttfbWatchdog.cancel()
            }
        }
        if (!response.isSuccessful) {
            val errorBody = response.body?.string() ?: ""
            response.close()
            throw mapHttpError(response.code, errorBody, response.header("Retry-After"))
        }

        val reader = BufferedReader(InputStreamReader(response.body!!.byteStream()))
        try {
            var started = false
            var lastFinishReason: String? = null
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val l = line ?: continue
                if (!l.startsWith("data: ")) continue
                val payload = l.removePrefix("data: ")

                val json = try { JSONObject(payload) } catch (_: Exception) { continue }

                if (!started) {
                    send(LLMStreamChunk.Started)
                    started = true
                }

                // Separate thought parts from text parts
                val (text, thinking) = extractTextAndThinking(json)
                if (thinking.isNotEmpty()) {
                    send(LLMStreamChunk.ThinkingDelta(thinking))
                }
                if (text.isNotEmpty()) {
                    send(LLMStreamChunk.Text(text))
                }

                // Extract function calls from streaming response
                val functionCalls = extractFunctionCalls(json)
                for ((fcName, fcArgs) in functionCalls) {
                    val toolId = "gemini_${System.nanoTime()}"
                    send(LLMStreamChunk.ToolUseStart(toolId, fcName))
                    send(LLMStreamChunk.ToolCallComplete(toolId, fcName, fcArgs))
                }

                extractUsage(json)?.let { usage ->
                    send(LLMStreamChunk.Usage(usage))
                }

                extractFinishReason(json)?.let { reason ->
                    lastFinishReason = reason
                }
            }
            send(LLMStreamChunk.Finished(lastFinishReason ?: "end_turn"))
        } catch (e: CancellationException) {
            // [T-cancel-cooperative] (sprint-2 audit, 2026-11-04) User Stop
            // unwinds as cancellation — a swallowed CE converted the abort
            // into StreamEvent.Error and could trigger fallback chains
            // (paid tokens after Stop). Mirrors OpenAIProvider's loop.
            throw e
        } catch (e: Exception) {
            cancel("Stream error", mapError(e))
        } finally {
            reader.close()
            response.close()
        }
        channel.close()
        awaitClose { call.cancelQuietly(); response.closeQuietly() }
    }

    private fun buildRequestBody(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition> = emptyList(),
        // [T-android-thinking-level-arch] Already clamped to the model ceiling by
        // LLMProvider.streamMessage/sendMessage before reaching here.
        thinkingLevel: ThinkingLevel = ThinkingLevel.OFF,
    ): JSONObject {
        // [T-gemini-request-budget] The Gemini path had NO byte gates at all —
        // no RequestBudget elision, no ImageBudget ladder — while the OpenAI
        // and Anthropic paths grew both. A Gemini-native model (the compaction
        // ladder includes gemini-flash; any user model routed here) sent
        // unlimited bodies: inline b64 screenshots, fat tool_results, oversized
        // transcripts — the exact «запрос отклонен шлюзом» /
        // sensitive_words-in-disguise failure fixed elsewhere on 2026-09-09.
        // Same two-layer gate here now: elision pass + compression ladder.
        // [T-overhead-visible] systemInstruction + tool schemas + legacy
        // imageParts share this body — they count against the ceiling too.
        val overhead = com.openminis.app.data.RequestBudget.estimateOverheadBytes(
            systemPrompt = systemPrompt,
            toolsJsonBytes = tools.sumOf { it.toGeminiJson().toString().toByteArray().size },
            legacyImageParts = imageParts,
        )
        // [P3-image-count-diet] Count view over the outbound history: newest
        // images stay inline (default 5), older ones become path placeholders;
        // current message + current-turn imageParts stay untouched. View only —
        // session history is not mutated. off → same list instance.
        val imageDietMessages = com.openminis.app.data.ImageCountDiet.gate(
            messages, currentImageCount = imageParts.size,
        )
        val budgeted = com.openminis.app.data.RequestBudget.plan(
            messages = imageDietMessages,
            protectRecentUserTextTurns = REQUEST_BUDGET_PROTECT_TURNS,
            overheadBytes = overhead,
        )
        if (budgeted.elidedToolResultCount > 0 || budgeted.elidedImageCount > 0) {
            com.openminis.app.logging.AppLogger.info(
                "GeminiProvider",
                "[RequestBudget] elided ${budgeted.elidedToolResultCount} oversize tool_result(s) + " +
                    "${budgeted.elidedImageCount} old image(s): " +
                    "${budgeted.bytesBefore}B + ${overhead}B overhead → ${budgeted.bytesAfter}B + overhead " +
                    "(ceiling ${com.openminis.app.data.RequestBudget.DEFAULT_MAX_BODY_BYTES}B)",
            )
        }
        val safeMessages = if (budgeted.totalAfter > com.openminis.app.data.RequestBudget.DEFAULT_MAX_BODY_BYTES) {
            com.openminis.app.provider.ImageBudget.compressHistoryImagesUnderBudget(budgeted.messages)
        } else {
            budgeted.messages
        }
        val body = JSONObject()

        val contents = JSONArray()
        val lastUserIndex = safeMessages.indexOfLast { it.role == LLMMessage.Role.USER }
        for ((index, msg) in safeMessages.withIndex()) {
            val role = if (msg.role == LLMMessage.Role.USER) "user" else "model"
            val content = JSONObject()
            content.put("role", role)

            val parts = JSONArray()

            if (msg.contentParts.isNotEmpty()) {
                for (part in msg.contentParts) {
                    when (part) {
                        is AgentContentPart.Text -> {
                            // Gemini rejects {"text": ""} with oneof 400; skip empty text parts.
                            if (part.text.isNotEmpty()) {
                                parts.put(JSONObject().put("text", part.text))
                            }
                        }
                        is AgentContentPart.ToolUse -> {
                            parts.put(JSONObject().apply {
                                put("functionCall", JSONObject().apply {
                                    put("name", part.name)
                                    put("args", part.input)
                                })
                            })
                        }
                        is AgentContentPart.ToolResult -> {
                            val responseObj = JSONObject()
                            responseObj.put("name", part.name)
                            val responseContent = JSONObject()
                            val safeContent = part.content.ifEmpty { " " }
                            responseContent.put("result", safeContent)
                            if (part.isError) responseContent.put("error", true)
                            responseObj.put("response", responseContent)
                            parts.put(JSONObject().put("functionResponse", responseObj))
                        }
                        is AgentContentPart.ImageData -> {
                            parts.put(JSONObject().put("inlineData", JSONObject().apply {
                                put("mimeType", part.mimeType)
                                put("data", Base64.encodeToString(part.data, Base64.NO_WRAP))
                            }))
                        }
                    }
                }
            } else {
                // Legacy: plain text with optional images
                if (index == lastUserIndex && imageParts.isNotEmpty()) {
                    for (part in imageParts) {
                        val inlineData = JSONObject()
                        inlineData.put("mimeType", part.mimeType)
                        inlineData.put("data", Base64.encodeToString(part.data, Base64.NO_WRAP))
                        parts.put(JSONObject().put("inlineData", inlineData))
                    }
                }
                val legacyText = msg.content.ifEmpty { " " }
                parts.put(JSONObject().put("text", legacyText))
            }
            // [T-gemini-empty-part-oneof-400] Parity with iOS convertMessages: a
            // turn whose only content was an empty .Text (skipped above) would
            // otherwise emit an empty parts[] → Gemini 400 ("contents[N].parts
            // must not be empty"). Fall back to a placeholder so parts is never
            // empty. Matches iOS's "(empty)" fallback.
            if (parts.length() == 0) {
                parts.put(JSONObject().put("text", "(empty)"))
            }
            content.put("parts", parts)
            contents.put(content)
        }
        body.put("contents", contents)

        if (systemPrompt != null) {
            body.put("systemInstruction", JSONObject().put(
                "parts", JSONArray().put(JSONObject().put("text", systemPrompt))
            ))
        }

        // Tools
        if (tools.isNotEmpty()) {
            val funcDecls = JSONArray()
            for (tool in tools) {
                funcDecls.put(tool.toGeminiJson())
            }
            body.put("tools", JSONArray().put(JSONObject().put("function_declarations", funcDecls)))
        }

        val config = JSONObject()
        config.put("maxOutputTokens", maxTokens)
        if (temperature != null) {
            config.put("temperature", temperature)
        }

        // Thinking configuration (model-specific)
        buildThinkingConfig(thinkingLevel)?.let { thinkingConfig ->
            config.put("thinkingConfig", thinkingConfig)
        }

        // Response modalities — required for Gemini to actually emit inlineData
        // image/audio parts. Without this, image-generation models return only
        // text tokens and the caller's --output file stays empty. Mirrors iOS
        // GeminiProvider.swift:401-407.
        val outputs = model.outputModalities.orEmpty()
        when {
            "audio" in outputs -> config.put("responseModalities", JSONArray().put("AUDIO"))
            "image" in outputs -> config.put(
                "responseModalities",
                JSONArray().put("TEXT").put("IMAGE"),
            )
        }

        body.put("generationConfig", config)

        return body
    }

    /**
     * Build model-specific thinking config.
     * - Gemini 3.x: uses thinkingLevel string + includeThoughts
     * - Gemini 2.5 Pro: uses thinkingBudget (128-16384)
     * - Gemini 2.5 Flash: uses thinkingBudget (0-8192)
     * - Gemini 2.5 Flash Lite: no thinking support
     */
    private fun buildThinkingConfig(level: ThinkingLevel): JSONObject? {
        val modelId = model.id
        val isGemini3 = modelId.contains("gemini-3")
        val is25Pro = modelId.contains("gemini-2.5-pro")
        val is25Flash = modelId.contains("gemini-2.5-flash") && !modelId.contains("lite")
        val is25FlashLite = modelId.contains("gemini-2.5-flash-lite")

        if (is25FlashLite) return null  // No thinking support

        return when {
            isGemini3 -> {
                JSONObject().apply {
                    if (level == ThinkingLevel.OFF) {
                        // 3.x Pro can't fully disable; use "minimal" for Flash, "low" for Pro
                        put("thinkingLevel", if (modelId.contains("flash")) "minimal" else "low")
                    } else {
                        put("thinkingLevel", when (level) {
                            ThinkingLevel.LOW -> "low"
                            ThinkingLevel.MEDIUM -> "medium"
                            ThinkingLevel.HIGH -> "high"
                            else -> "low"
                        })
                        put("includeThoughts", true)
                    }
                }
            }
            is25Pro -> {
                JSONObject().apply {
                    put("thinkingBudget", when (level) {
                        ThinkingLevel.OFF -> 128      // minimum
                        ThinkingLevel.LOW -> 2048
                        ThinkingLevel.MEDIUM -> 8192
                        ThinkingLevel.HIGH -> 16384
                        // [T-thinking-level-5] Gemini 2.5 Pro caps at 32768;
                        // MAX takes the ceiling.
                        ThinkingLevel.MAX -> 32768
                    })
                    if (level.isEnabled) put("includeThoughts", true)
                }
            }
            is25Flash -> {
                JSONObject().apply {
                    put("thinkingBudget", when (level) {
                        ThinkingLevel.OFF -> 0
                        ThinkingLevel.LOW -> 1024
                        ThinkingLevel.MEDIUM -> 4096
                        ThinkingLevel.HIGH -> 8192
                        // [T-thinking-level-5] Gemini 2.5 Flash caps at 16384;
                        // MAX takes the ceiling.
                        ThinkingLevel.MAX -> 16384
                    })
                    if (level.isEnabled) put("includeThoughts", true)
                }
            }
            else -> null
        }
    }

    /** Extract text from all non-thought parts. */
    private fun extractText(json: JSONObject): String {
        return extractTextAndThinking(json).first
    }

    /** Separate thought parts (thought=true) from regular text parts. */
    private fun extractTextAndThinking(json: JSONObject): Pair<String, String> {
        val candidates = json.optJSONArray("candidates") ?: return "" to ""
        val first = candidates.optJSONObject(0) ?: return "" to ""
        val content = first.optJSONObject("content") ?: return "" to ""
        val parts = content.optJSONArray("parts") ?: return "" to ""

        val textBuilder = StringBuilder()
        val thinkingBuilder = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.getJSONObject(i)
            val text = part.safeOptString("text", "")
            if (text.isEmpty()) continue
            if (part.optBoolean("thought", false)) {
                thinkingBuilder.append(text)
            } else {
                textBuilder.append(text)
            }
        }
        return textBuilder.toString() to thinkingBuilder.toString()
    }

    /**
     * Extract inline binary media (images/audio) from response candidate parts.
     * Mirrors iOS GeminiProvider.extractResponseContent (GeminiProvider.swift:529-549) —
     * Gemini returns generated images as `inlineData: { mimeType, data (base64) }`.
     */
    private fun extractInlineMedia(json: JSONObject): List<LLMMediaAttachment> {
        val candidates = json.optJSONArray("candidates") ?: return emptyList()
        val first = candidates.optJSONObject(0) ?: return emptyList()
        val content = first.optJSONObject("content") ?: return emptyList()
        val parts = content.optJSONArray("parts") ?: return emptyList()

        val out = mutableListOf<LLMMediaAttachment>()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            val inline = part.optJSONObject("inlineData") ?: continue
            val mime = inline.safeOptString("mimeType", "")
            val b64 = inline.safeOptString("data", "")
            if (mime.isEmpty() || b64.isEmpty()) continue
            val bytes = try {
                Base64.decode(b64, Base64.DEFAULT)
            } catch (e: Throwable) {
                android.util.Log.d("ModelUseImage", "gemini inlineData base64 decode failed: ${e.message}")
                continue
            }
            val type = when {
                mime.startsWith("image/") -> LLMMediaAttachment.MediaType.IMAGE
                mime.startsWith("audio/") -> LLMMediaAttachment.MediaType.AUDIO
                mime.startsWith("video/") -> LLMMediaAttachment.MediaType.VIDEO
                else -> LLMMediaAttachment.MediaType.IMAGE  // iOS fallback
            }
            android.util.Log.d("ModelUseImage", "gemini inlineData received: mime=$mime bytes=${bytes.size}")
            out.add(LLMMediaAttachment(type, mime, bytes))
        }
        return out
    }

    private fun extractFunctionCalls(json: JSONObject): List<Pair<String, JSONObject>> {
        val candidates = json.optJSONArray("candidates") ?: return emptyList()
        val first = candidates.optJSONObject(0) ?: return emptyList()
        val content = first.optJSONObject("content") ?: return emptyList()
        val parts = content.optJSONArray("parts") ?: return emptyList()

        val calls = mutableListOf<Pair<String, JSONObject>>()
        for (i in 0 until parts.length()) {
            val part = parts.getJSONObject(i)
            val fc = part.optJSONObject("functionCall") ?: continue
            val name = fc.safeOptString("name", "")
            val args = fc.optJSONObject("args") ?: JSONObject()
            if (name.isNotEmpty()) calls.add(name to args)
        }
        return calls
    }

    private fun extractFinishReason(json: JSONObject): String? {
        val candidates = json.optJSONArray("candidates") ?: return null
        val first = candidates.optJSONObject(0) ?: return null
        val reason = first.safeOptString("finishReason", "").ifEmpty { return null }
        return when (reason) {
            "STOP" -> "end_turn"
            "MAX_TOKENS" -> "max_tokens"
            else -> reason.lowercase()
        }
    }

    private fun extractUsage(json: JSONObject): LLMUsage? {
        val usage = json.optJSONObject("usageMetadata") ?: return null
        return LLMUsage(
            inputTokens = usage.optInt("promptTokenCount", 0),
            outputTokens = usage.optInt("candidatesTokenCount", 0),
        )
    }

    private fun mapHttpError(statusCode: Int, body: String, retryAfterHeader: String? = null): LLMError {
        if (statusCode == 401 || statusCode == 403) {
            // See QuotaErrorDetection: 403 covers both auth failure and
            // balance-too-low pre-charge rejection on relay gateways.
            if (com.openminis.app.provider.QuotaErrorDetection.isQuotaFailure(body)) {
                return LLMError.QuotaExceeded(
                    com.openminis.app.provider.QuotaErrorDetection.describe(body)
                )
            }
            // [T-gateway-downtime-as-transient] A 401 whose body blames the
            // GATEWAY ("temporarily unavailable"), not the key, is the relay's
            // upstream dying — retryable, not a credential problem.
            // See GatewayDowntimeDetection.
            if (com.openminis.app.provider.GatewayDowntimeDetection.isDowntimeFailure(body)) {
                return LLMError.TransientError(
                    "Сервис временно недоступен (не из-за ключа): " +
                        com.openminis.app.provider.GatewayDowntimeDetection.describe(body)
                )
            }
            return LLMError.InvalidApiKey()
        }
        if (statusCode == 429) {
            return LLMError.RateLimited(
                com.openminis.app.provider.RateLimitPolicy.parseRetryAfterMs(retryAfterHeader)
            )
        }
        val message = "Gemini API error $statusCode: ${body.take(200)}"
        val transientCodes = setOf(500, 502, 503, 504, 529)
        if (statusCode in transientCodes) {
            if (com.openminis.app.provider.ContentFilterDetection
                    .isContentFilterRejection(body)
            ) {
                return LLMError.ProviderError(
                    com.openminis.app.provider.ContentFilterDetection.describe(body),
                    LLMFailureCode.CONTENT_FILTER,
                )
            }
            return LLMError.TransientError(message)
        }
        return LLMError.ProviderError(message)
    }

    private fun mapError(error: Throwable): LLMError {
        if (error is LLMError) return error
        if (error is java.io.IOException) return LLMError.NetworkError(error)
        return LLMError.Unknown(error)
    }
}
