package com.openminis.app.provider.anthropic

import android.util.Base64
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.sanitizeToolId
import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMResponse
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.LLMUsage
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.provider.ImageBudget
import com.openminis.app.provider.LLMProvider
import com.openminis.app.provider.applyUserAgentOverride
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

class AnthropicProvider(
    private val apiKey: String,
    override val model: LLMModel = LLMModel.claudeHaiku45,
    private val basePath: String = "https://api.anthropic.com",
    /** Whether this provider uses OAuth credentials (Bearer + beta header). */
    val isOAuth: Boolean = false,
    /**
     * [T-provider-custom-user-agent] Per-provider User-Agent override.
     * null/blank → default UA; non-blank → replaces User-Agent on the chat
     * request. Only set for custom-base Anthropic-compat instances.
     */
    private val customUserAgent: String? = null,
) : LLMProvider {
    override val name = "Anthropic"
    override val modelSnapshot = com.openminis.app.provider.ModelSnapshot.capture(model)
    // [LlmDispatchGate] throttle key: pace by endpoint host (see OpenAIProvider).
    override val throttleKey: String =
        com.openminis.app.provider.LlmDispatchGate.keyForUrl(basePath)
    override val defaultMaxOutputTokens: Int get() = 64_000

    /**
     * [T-android-enhanced-cache] Enhanced Cache toggle — when true, every
     * `cache_control: ephemeral` breakpoint carries `ttl:"1h"` (1-hour cache
     * TTL) instead of the default 5-minute TTL, and the
     * `extended-cache-ttl-2025-04-11` beta flag is attached to API-key requests
     * (OAuth already carries it). Set per chat turn from
     * `ChatViewModel.enhancedCacheEnabled`; defaults off so existing behaviour
     * is unchanged. Mirrors iOS `RequestBodyPatcher.setExtendedCacheTTL`.
     */
    var enhancedCache: Boolean = false

    /**
     * Build a `cache_control` object honoring [enhancedCache]. Default 5-minute
     * TTL is `{"type":"ephemeral"}`; enhanced is `{"type":"ephemeral","ttl":"1h"}`.
     * Every ephemeral breakpoint in the request body routes through here.
     */
    private fun ephemeralCacheControl(): JSONObject =
        JSONObject().put("type", "ephemeral").apply {
            if (enhancedCache) put("ttl", "1h")
        }

    /** Use Bearer auth for custom (non-Anthropic) base URLs or OAuth. */
    private val isCustomEndpoint: Boolean = basePath != "https://api.anthropic.com"

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(com.openminis.app.provider.StreamIdleTimeout.DEFAULT_IDLE_MS, TimeUnit.MILLISECONDS)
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
        // gate for Anthropic's sendMessage. Pace against the per-host bucket and
        // hold a stream permit for the request's duration. (Streaming is gated
        // separately in LLMProvider.streamMessage.)
        com.openminis.app.provider.LlmDispatchGate.awaitRateSlot(throttleKey)
        com.openminis.app.provider.LlmDispatchGate.withStreamPermit {
        val body = buildRequestBody(messages, systemPrompt, maxTokens, stream = false, temperature = temperature, imageParts = imageParts, tools = tools, thinkingLevel = thinkingLevel)
        val request = buildRequest(body.toString(), body)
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
        parseResponse(json)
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
        val body = buildRequestBody(messages, systemPrompt, maxTokens, stream = true, temperature = temperature, imageParts = imageParts, tools = tools, thinkingLevel = thinkingLevel)
        // T302: serialize the body exactly once and pass the string to
        // buildRequest. Pre-T302 body.toString() ran twice per call (once
        // here, once inside buildRequest); each emitted string was tens of
        // MB on long agent loops and stacked under GC pressure.
        val bodyStr = body.toString()
        val request = buildRequest(bodyStr, body)
        val startTime = System.currentTimeMillis()
        // [W1-headermap-lazy] Consumers (LLMRequestLog entries) live inside
        // BuildConfig.DEBUG blocks — build on demand instead of allocating
        // per request in release.
        fun debugHeaderMap(): Map<String, String> =
            request.headers.names().associateWith { request.headers[it] ?: "" }
        val call = client.newCall(request)
        val response = run {
            // [T-android-stale-conn-proactive] TTFB watchdog — see companion
            // STREAM_TTFB_TIMEOUT_MS. Bounds ONLY the header phase.
            val ttfbTimedOut = java.util.concurrent.atomic.AtomicBoolean(false)
            val headersArrived = java.util.concurrent.atomic.AtomicBoolean(false)
            val ttfbWatchdog = launch {
                delay(STREAM_TTFB_TIMEOUT_MS)
                if (!headersArrived.get()) {
                    ttfbTimedOut.set(true)
                    android.util.Log.w(
                        "AnthropicProvider",
                        "[T-android-stale-conn-proactive] no response headers after ${STREAM_TTFB_TIMEOUT_MS / 1000}s — cancelling call (stale pooled connection?)",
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
                        "no response from server (${STREAM_TTFB_TIMEOUT_MS / 1000}s) — check network/proxy",
                        com.openminis.app.data.model.LLMFailureCode.TIMEOUT,
                    )
                }
                throw e
            } finally {
                headersArrived.set(true)
                ttfbWatchdog.cancel()
            }
        }
        val durationMs = System.currentTimeMillis() - startTime

        if (!response.isSuccessful) {
            val errorBody = response.body?.string() ?: ""
            response.close()
            // T302: skip the LLMRequestLog write entirely on release builds —
            // see OpenAIProvider for the full rationale (release users never
            // reach debug.llmRequests, so retaining multi-MB request bodies
            // there is pure OOM risk for zero benefit).
            if (com.openminis.app.BuildConfig.DEBUG) {
                com.openminis.app.debug.LLMRequestLog.add(
                    com.openminis.app.debug.LLMRequestLog.Entry(
                        provider = "anthropic",
                        requestURL = request.url.toString(),
                        requestHeaders = debugHeaderMap(),
                        requestBody = bodyStr,
                        durationMs = durationMs,
                        responseStatusCode = response.code,
                        responseBody = errorBody.take(2000),
                    )
                )
            }
            android.util.Log.e("AnthropicProvider", "Stream failed: ${response.code} isOAuth=$isOAuth body=${errorBody.take(300)}")
            throw mapHttpError(response.code, errorBody, response.header("Retry-After"))
        }

        // Log successful request (debug builds only — see above)
        if (com.openminis.app.BuildConfig.DEBUG) {
            com.openminis.app.debug.LLMRequestLog.add(
                com.openminis.app.debug.LLMRequestLog.Entry(
                    provider = "anthropic",
                    requestURL = request.url.toString(),
                    requestHeaders = debugHeaderMap(),
                    requestBody = bodyStr,
                    durationMs = durationMs,
                    responseStatusCode = response.code,
                )
            )
        }

        val reader = BufferedReader(InputStreamReader(response.body!!.byteStream()))
        // Track current tool_use block being streamed
        var currentToolId: String? = null
        var currentToolName: String? = null
        val toolInputBuffer = StringBuilder()
        // [Y2-silent-truncation] Same class of failure as OpenAIProvider Y1:
        // relays under load stream the first phrase and close the socket with
        // no message_delta / message_stop / [DONE] — the old EOF path let the
        // accumulated fragment pass as a complete answer.
        var sawTerminalMarker = false
        try {
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val l = line ?: continue
                // [W1-sse-prefix] Tolerate `data:` with or without the optional
                // space — the strict form silently dropped EVERY chunk on relays
                // emitting the no-space shape (the exact bug OpenAIProvider fixed
                // in its own loop), surfacing as empty-stream TransientError →
                // a wasted paid retry round.
                if (!l.startsWith("data:")) continue
                val payload = l.removePrefix("data:").let {
                    if (it.startsWith(" ")) it.removePrefix(" ") else it
                }
                if (payload == "[DONE]") {
                    sawTerminalMarker = true
                    break
                }

                val event = try { JSONObject(payload) } catch (_: Exception) { continue }
                // [T-perf-raw-sse-gate] see OpenAIProvider — raw payload
                // dumps only under the debug flag, bounded to 400 chars.
                if (com.openminis.app.logging.AppLogger.isDebugEnabled) {
                    android.util.Log.d("ToolChain[Provider]", "RAW SSE: ${payload.take(400)}")
                }
                val eventType = event.safeOptString("type", "")

                // [T-anthropic-instream-error] Anthropic's SSE can carry an
                // error EVENT mid-generation (`event: error` + a
                // {"type":"error","error":{...}} payload — overloaded_error
                // is the common one). The when() below had no "error" branch:
                // the payload parsed, matched nothing and was silently
                // dropped, so the stream just ended with no stop_reason and
                // the user saw "empty response" instead of the real cause.
                // Map to a TransientError (retryable) — the send path's
                // fallback/retry ladder owns the decision.
                if (eventType == "error") {
                    val err = event.optJSONObject("error")
                    val type = err?.safeOptString("type", "") ?: "error"
                    val msg = (err?.safeOptString("message", "") ?: "").ifEmpty { "in-stream error" }
                    cancel(
                        "Anthropic stream error [$type]",
                        com.openminis.app.data.model.LLMError.TransientError(
                            "Provider stream error ($type): $msg"
                        ),
                    )
                    break
                }

                when (eventType) {
                    "message_start" -> {
                        send(LLMStreamChunk.Started)
                        event.optJSONObject("message")?.optJSONObject("usage")?.let { usage ->
                            send(LLMStreamChunk.Usage(parseUsage(usage)))
                        }
                    }
                    "content_block_start" -> {
                        val contentBlock = event.optJSONObject("content_block")
                        if (contentBlock?.safeOptString("type", "") == "tool_use") {
                            currentToolId = contentBlock.safeOptString("id", "")
                            currentToolName = contentBlock.safeOptString("name", "")
                            toolInputBuffer.clear()
                            android.util.Log.d("ToolChain[Provider]", "→ ToolUseStart id=$currentToolId name=$currentToolName")
                            send(LLMStreamChunk.ToolUseStart(currentToolId!!, currentToolName!!))
                        }
                    }
                    "content_block_delta" -> {
                        val delta = event.optJSONObject("delta") ?: continue
                        when (delta.safeOptString("type", "")) {
                            "text_delta" -> {
                                val text = delta.safeOptString("text", "")
                                if (text.isNotEmpty()) send(LLMStreamChunk.Text(text))
                            }
                            "thinking_delta" -> {
                                val thinking = delta.safeOptString("thinking", "")
                                if (thinking.isNotEmpty()) send(LLMStreamChunk.ThinkingDelta(thinking))
                            }
                            "input_json_delta" -> {
                                val partial = delta.safeOptString("partial_json", "")
                                if (partial.isNotEmpty() && currentToolId != null) {
                                    toolInputBuffer.append(partial)
                                    // [T-perf-toolinput-partial] emit the fragment only;
                                    // the receiver owns accumulation. The old
                                    // toString() per delta re-copied the whole buffer
                                    // each time (quadratic garbage), and the
                                    // unconditional Log.d burned a line per token.
                                    send(LLMStreamChunk.ToolInputDelta(currentToolId!!, partial))
                                }
                            }
                        }
                    }
                    "content_block_stop" -> {
                        if (currentToolId != null && currentToolName != null) {
                            val args = try {
                                JSONObject(toolInputBuffer.toString())
                            } catch (_: Exception) {
                                JSONObject()
                            }
                            // [W2-32] The buffer prefix is the wire payload; a
                            // full JSONObject.toString() here copied the whole
                            // arguments blob for a 300-char debug line.
                            if (android.util.Log.isLoggable("ToolChain[Provider]", android.util.Log.DEBUG)) {
                                android.util.Log.d("ToolChain[Provider]", "→ ToolCallComplete id=$currentToolId name=$currentToolName args=${com.openminis.app.provider.toolArgsLogPreview(toolInputBuffer)}")
                            }
                            send(LLMStreamChunk.ToolCallComplete(currentToolId!!, currentToolName!!, args))
                            currentToolId = null
                            currentToolName = null
                            toolInputBuffer.clear()
                        }
                    }
                    "message_delta" -> {
                        sawTerminalMarker = true
                        event.optJSONObject("usage")?.let { usage ->
                            send(LLMStreamChunk.Usage(parseUsage(usage)))
                        }
                        val stopReason = event.optJSONObject("delta")
                            ?.safeOptString("stop_reason", "")?.ifEmpty { null }
                        send(LLMStreamChunk.Finished(stopReason))
                    }
                    "message_stop" -> {
                        // [Y2-silent-truncation] Anthropic's own terminal SSE
                        // event. Relays may send ONLY message_stop (skipping
                        // message_delta): mark termination so the EOF guard
                        // below does not flag a normal finish as truncation.
                        sawTerminalMarker = true
                    }
                }
            }
            // [Y2-silent-truncation] EOF without message_delta / message_stop /
            // [DONE] is a server-side truncation, not a finished answer:
            // route it into the retryable TransientError path instead of
            // closing the channel "successfully" with a fragment payload.
            if (!sawTerminalMarker) {
                cancel(
                    "Stream truncated without completion marker",
                    com.openminis.app.data.model.LLMError.TransientError(
                        "Anthropic stream ended without message_delta, message_stop or [DONE] — " +
                            "probable server-side stream truncation",
                        com.openminis.app.data.model.LLMFailureCode.STREAM_TRUNCATED,
                    ),
                )
            }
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

    /**
     * Build the `system` field as a JSON array of content blocks.
     * Mirrors iOS AnthropicProvider.resolveSystemPrompt — two authentication paths:
     *
     * - **OAuth (isOAuth=true)**: must start with the Claude Code prefix block (uncached)
     *   so Anthropic's server-side OAuth check sees the exact expected prompt. Any user
     *   tail is emitted as a second block with `cache_control: ephemeral` for cache hits.
     *   If the caller already embedded the prefix, strip it before splitting; if not,
     *   force-prepend the prefix so OAuth never fails the server-side gate.
     *
     * - **API key (isOAuth=false)**: single user-prompt block with `cache_control: ephemeral`.
     *   Returns null when the prompt is null/empty (iOS parity — no empty `system` field).
     */
    internal fun resolveSystemPrompt(userPrompt: String?): JSONArray? {
        // [T-anthropic-oauth-prompt-guard] The OAuth identifier getter THROWS when
        // the build was not customized (public mirror ships an empty
        // ANTHROPIC_OAUTH_IDENTIFIER_PROMPT), so it may only be read on the path
        // that actually needs it. Reading it eagerly here — before the isOAuth
        // branch — aborted EVERY Anthropic request built from a mirror APK,
        // including plain API-key providers on a custom base URL (any relay): the
        // throw escaped `sendMessage`, surfaced as an LLMError and killed both
        // chat sends and `minis-model-use`. The five ChatViewModel call sites
        // already guard behind `isOAuth == true`; this was the one that did not.
        if (isOAuth) {
            val claudeCodePrefix = com.openminis.app.auth.ClaudeOAuthManager.ANTHROPIC_OAUTH_IDENTIFIER_PROMPT
            // Strip the prefix if the caller already prepended it; the tail is the real user prompt.
            val tail = when {
                userPrompt == null -> ""
                userPrompt.startsWith(claudeCodePrefix) ->
                    userPrompt.removePrefix(claudeCodePrefix).trimStart('\n')
                else -> userPrompt
            }
            val arr = JSONArray()
            // Block 1: Claude Code base prompt — NO cache_control (iOS parity).
            arr.put(JSONObject().apply {
                put("type", "text")
                put("text", claudeCodePrefix)
            })
            // Block 2 (optional): user tail with ephemeral cache_control for max cache hits.
            if (tail.isNotEmpty()) {
                arr.put(JSONObject().apply {
                    put("type", "text")
                    put("text", tail)
                    put("cache_control", ephemeralCacheControl())
                })
            }
            return arr
        }
        // API key path: single cached block, or null when prompt is missing/empty.
        if (userPrompt.isNullOrEmpty()) return null
        return JSONArray().put(JSONObject().apply {
            put("type", "text")
            put("text", userPrompt)
            put("cache_control", ephemeralCacheControl())
        })
    }

    private fun buildRequestBody(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        stream: Boolean,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition> = emptyList(),
        // [T-android-thinking-level-arch] Already clamped to the model ceiling by
        // LLMProvider.streamMessage/sendMessage before reaching here.
        thinkingLevel: ThinkingLevel = ThinkingLevel.OFF,
    ): JSONObject {
        val body = JSONObject()
        body.put("model", model.id)
        body.put("max_tokens", maxTokens)
        body.put("stream", stream)
        if (temperature != null && !thinkingLevel.isEnabled && !modelRejectsTemperature(model.id)) {
            body.put("temperature", temperature)
        }

        // Thinking / extended thinking. Two protocol shapes:
        //   - Claude 4.6+ (adaptive): thinking.type="adaptive" + output_config.effort.
        //     The legacy budget_tokens form is silently ignored on the wire, which is
        //     the exact "thinking enabled but no thoughts" symptom seen on 4.7.
        //   - Claude <=4.5 (legacy): thinking.type="enabled" + budget_tokens. For these
        //     Anthropic also requires temperature=1 on the request.
        // Claude 4.6+ rejects temperature outright (handled by the temperature guard
        // above; we don't re-inject it here).
        if (thinkingLevel.isEnabled) {
            if (modelUsesAdaptiveThinking(model.id)) {
                // [T-anthropic-thinking-display] Explicitly request summarized
                // thinking. This is the SECOND half of the "thinking on but no
                // thoughts shown" fix (first half: dropping the redact-thinking
                // beta, f24e3f07). adaptive thinking has a separate `display`
                // field: "summarized" returns readable thinking text; "omitted"
                // leaves the thinking block empty (only a signature) — identical
                // to being redacted. Newer models default `display` to "omitted"
                // (Opus 4.7+ / Fable-tier), so without setting it Claude Sonnet 5
                // etc. still show no thinking text even after the beta was
                // removed. Pin it to "summarized" regardless of the model default.
                body.put("thinking", JSONObject().apply {
                    put("type", "adaptive")
                    put("display", "summarized")
                })
                body.put("output_config", JSONObject().apply {
                    put("effort", thinkingEffort(thinkingLevel))
                })
            } else {
                val budgetTokens = thinkingBudget(maxTokens, thinkingLevel)
                if (budgetTokens > 0) {
                    body.put("thinking", JSONObject().apply {
                        put("type", "enabled")
                        put("budget_tokens", budgetTokens)
                    })
                    if (!modelRejectsTemperature(model.id)) {
                        body.put("temperature", 1)
                    }
                }
            }
        } else if (modelUsesAdaptiveThinking(model.id)) {
            // Adaptive-generation models (4.6+/5) think by DEFAULT when the
            // request carries no thinking field at all — "off" must be sent
            // explicitly, or small-maxTokens calls burn the whole budget on
            // thinking_tokens and return zero text (iOS ea86dd8a observed:
            // max_tokens=256 → stop_reason=max_tokens, thinking_tokens=256/256,
            // empty body). Legacy (<=4.5) models default to no thinking, so
            // absence is fine there.
            body.put("thinking", JSONObject().put("type", "disabled"))
        }

        // System prompt blocks — mirrors iOS AnthropicProvider.resolveSystemPrompt.
        val systemArray = resolveSystemPrompt(systemPrompt)
        if (systemArray != null) {
            body.put("system", systemArray)
        }

        // Tools: enable eager_input_streaming on every tool (GA feature, no beta
        // header required) so the SDK streams partial tool input JSON as it's
        // generated — mirrors iOS `RequestBodyPatcher.injectEagerInputStreaming`.
        // cache_control: ephemeral goes on the *last* tool, matching the first of
        // the four prompt-cache breakpoints Anthropic honors.
        if (tools.isNotEmpty()) {
            val toolsArray = JSONArray()
            for ((i, tool) in tools.withIndex()) {
                val toolJson = tool.toAnthropicJson()
                toolJson.put("eager_input_streaming", true)
                if (i == tools.lastIndex) {
                    toolJson.put("cache_control", ephemeralCacheControl())
                }
                toolsArray.put(toolJson)
            }
            body.put("tools", toolsArray)
            body.put("tool_choice", JSONObject().put("type", "auto"))
        }

        // [T-request-byte-budget] Final size gate at the provider boundary —
        // elide OLD, large tool_results (id preserved, content → re-fetchable
        // placeholder) until the serialized body fits, keeping the freshest
        // working turns verbatim. ImageBudget caps image bytes; this caps text.
        // Full output stays in agentHistory / on disk, so nothing is lost.
        // [T-overhead-visible] The Anthropic `system` field and tool schemas
        // share this body — they count against the ceiling too.
        val overhead = com.openminis.app.data.RequestBudget.estimateOverheadBytes(
            systemPrompt = systemPrompt,
            toolsJsonBytes = tools.sumOf { it.toAnthropicJson().toString().toByteArray().size },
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
                "AnthropicProvider",
                "[RequestBudget] elided ${budgeted.elidedToolResultCount} oversize tool_result(s) + " +
                    "${budgeted.elidedImageCount} old image(s): " +
                    "${budgeted.bytesBefore}B + ${overhead}B overhead → ${budgeted.bytesAfter}B + overhead (ceiling ${com.openminis.app.data.RequestBudget.DEFAULT_MAX_BODY_BYTES}B)",
            )
        }
        // [T-image-bytes-visible] Still over → compress the freshest inline
        // images down the ladder (elision must not touch current-turn pics).
        val budgetedMessages = if (budgeted.totalAfter > com.openminis.app.data.RequestBudget.DEFAULT_MAX_BODY_BYTES) {
            ImageBudget.compressHistoryImagesUnderBudget(budgeted.messages)
        } else {
            budgeted.messages
        }

        // Build and merge messages
        val rawMessages = buildMessages(budgetedMessages, imageParts)
        val merged = mergeConsecutiveSameRole(rawMessages)

        // Inject cache_control on last 2 user messages
        injectMessageCacheControl(merged)

        body.put("messages", merged)

        return body
    }

    /**
     * Drop `tool_result` parts whose `tool_use_id` does not match a `tool_use`
     * in the most recent assistant message. Anthropic rejects orphan
     * tool_results with 400 (`unexpected tool_use_id ... no corresponding
     * tool_use block`). Operates on a copy so the caller's stored history
     * (DB rows / in-memory state) is untouched — only the outbound payload
     * is sanitized. Mirrors iOS AnthropicAgentProvider.stripOrphanToolResults.
     */
    private fun stripOrphanToolResults(messages: List<LLMMessage>): List<LLMMessage> {
        var liveToolUseIds: Set<String> = emptySet()
        val result = ArrayList<LLMMessage>(messages.size)
        for ((i, msg) in messages.withIndex()) {
            when (msg.role) {
                LLMMessage.Role.ASSISTANT -> {
                    liveToolUseIds = msg.contentParts
                        .filterIsInstance<AgentContentPart.ToolUse>()
                        .map { it.id }
                        .toSet()
                    result.add(msg)
                }
                LLMMessage.Role.USER -> {
                    val original = msg.contentParts
                    if (original.isEmpty()) {
                        result.add(msg)
                    } else {
                        val kept = original.filter { part ->
                            if (part is AgentContentPart.ToolResult) {
                                liveToolUseIds.contains(part.id)
                            } else true
                        }
                        if (kept.size != original.size) {
                            val dropped = original.size - kept.size
                            android.util.Log.i(
                                "AnthropicProvider",
                                "Stripped $dropped orphan tool_result block(s) from outbound payload (idx=$i)"
                            )
                            result.add(msg.copy(contentParts = kept))
                        } else {
                            result.add(msg)
                        }
                    }
                    // Clear so a later user turn can't match a stale assistant.
                    liveToolUseIds = emptySet()
                }
            }
        }
        // Drop user messages that became empty (only orphan tool_results).
        // An empty content array is itself a 400.
        return result.filter { m ->
            // Keep messages that still have either non-empty contentParts or a
            // non-empty `content` string (string-only messages never had parts
            // to strip in the first place).
            m.contentParts.isNotEmpty() || m.content.isNotEmpty()
        }
    }

    /**
     * [T-android-anthropic-thinking-echo] (issue #70) Whether to echo prior
     * assistant `thinking` content blocks back into the history.
     *
     * Anthropic-compat proxies that speak the Anthropic protocol but reason
     * with interleaved (unsigned) thinking — DeepSeek V4 / GLM-4.5+ / Kimi
     * K2.5+ / Nemotron etc. — reject a multi-turn tool-use history where a
     * previous assistant turn produced thinking but that block isn't passed
     * back: 400 `content[].thinking in the thinking mode must be passed back
     * to the API`. The captured reasoning already lives on
     * `LLMMessage.reasoningContent`; we replay it as a synthesized
     * `{"type":"thinking","thinking":…}` block (no `signature` — we never
     * capture one off the wire).
     *
     * Mirrors iOS AnthropicAgentProvider's `echoReasoning` gate exactly:
     *   echo = supportsReasoning != false        (model may reason)
     *          AND interleavedReasoningField != null  (needs + tolerates
     *              UNSIGNED interleaved echo)
     *          AND !official Anthropic endpoint.
     * The `interleavedReasoningField` gate is load-bearing: the real
     * api.anthropic.com and strict Claude-class proxies verify the
     * `signature` field and reject an unsigned thinking block with
     * `thinking.signature: invalid_request_error`, so we must NOT echo there
     * even when supportsReasoning=true. Independent of the user's thinking
     * toggle — DeepSeek V4 emits thinking even when we don't request it.
     */
    private fun shouldEchoInterleavedThinking(): Boolean {
        val modelMayReason = model.supportsReasoning != false
        val modelRequiresInterleave = model.interleavedReasoningField != null
        return modelMayReason && modelRequiresInterleave && isCustomEndpoint
    }

    /** Build the messages JSONArray from LLMMessage list. */
    private fun buildMessages(
        rawMessages: List<LLMMessage>,
        imageParts: List<LLMMessage.ImagePart>,
    ): JSONArray {
        // Sanitize orphan tool_results before serialization. Operates on a
        // copy — caller's stored history is untouched.
        val messages = stripOrphanToolResults(rawMessages)
        // [T-android-anthropic-thinking-echo] (issue #70) Compute once — the
        // gate depends only on the model + endpoint, not the message.
        val echoThinking = shouldEchoInterleavedThinking()
        val messagesArray = JSONArray()
        for ((index, msg) in messages.withIndex()) {
            val obj = JSONObject()
            obj.put("role", msg.role.value)

            if (msg.contentParts.isNotEmpty()) {
                val contentArray = JSONArray()
                // [T-android-anthropic-thinking-echo] (issue #70) Prepend the
                // synthesized thinking block FIRST so it precedes text/tool_use
                // (Anthropic requires the thinking block to lead the assistant
                // turn). Replay captured reasoning verbatim; fall back to an
                // empty string as a field-presence placeholder for turns whose
                // reasoning was never captured (interrupted stream, history from
                // before thinking was on, cross-provider session) — without it
                // the compat proxy still 400s. Mirrors iOS
                // injectThinkingBlocksForCompatProxy (unsigned block, no
                // signature). User turns never carry thinking.
                if (echoThinking && msg.role == LLMMessage.Role.ASSISTANT) {
                    contentArray.put(JSONObject().apply {
                        put("type", "thinking")
                        put("thinking", msg.reasoningContent ?: "")
                    })
                }
                for (part in msg.contentParts) {
                    when (part) {
                        is AgentContentPart.Text -> {
                            contentArray.put(JSONObject().apply {
                                put("type", "text")
                                put("text", part.text)
                            })
                        }
                        is AgentContentPart.ToolUse -> {
                            // Anthropic requires tool ids to match ^[a-zA-Z0-9_-]+$.
                            // OpenAI Responses can emit ids like `call_abc|fc_def`
                            // (pipe), so echo every id through sanitizeToolId.
                            contentArray.put(JSONObject().apply {
                                put("type", "tool_use")
                                put("id", sanitizeToolId(part.id))
                                put("name", part.name)
                                put("input", part.input)
                            })
                        }
                        is AgentContentPart.ToolResult -> {
                            val resultContent = JSONArray()
                            resultContent.put(JSONObject().apply {
                                put("type", "text")
                                put("text", part.content)
                            })
                            if (part.imageData != null && part.imageMimeType != null) {
                                // T-imgsize: belt-and-braces — history tool-result
                                // screenshots can be raw 12-megapixel PNGs that
                                // never went through the composer's budget pass.
                                // Re-encode in-place if a single part already blows
                                // the per-image cap so we don't 413 on replay.
                                // [W1-image-memo] memoized per image bytes (identity).
                                val (safeMime, b64) = ImageBudget.wire(part.imageData, part.imageMimeType)
                                resultContent.put(JSONObject().apply {
                                    put("type", "image")
                                    put("source", JSONObject().apply {
                                        put("type", "base64")
                                        put("media_type", safeMime)
                                        put("data", b64)
                                    })
                                })
                            }
                            contentArray.put(JSONObject().apply {
                                put("type", "tool_result")
                                put("tool_use_id", sanitizeToolId(part.id))
                                put("content", resultContent)
                                if (part.isError) put("is_error", true)
                            })
                        }
                        is AgentContentPart.ImageData -> {
                            // T-imgsize: provider-boundary backstop for history
                            // image bytes that bypassed the composer budget
                            // (restored sessions, retry-after-edit, agent-emitted
                            // ImageData). Composer already capped fresh sends.
                            // [W1-image-memo] memoized per image bytes (identity).
                            val (safeMime, b64) = ImageBudget.wire(part.data, part.mimeType)
                            contentArray.put(JSONObject().apply {
                                put("type", "image")
                                put("source", JSONObject().apply {
                                    put("type", "base64")
                                    put("media_type", safeMime)
                                    put("data", b64)
                                })
                            })
                        }
                    }
                }
                obj.put("content", contentArray)
            } else {
                val isLastUser = msg.role == LLMMessage.Role.USER &&
                    index == messages.indexOfLast { it.role == LLMMessage.Role.USER }
                if (isLastUser && imageParts.isNotEmpty()) {
                    val contentArray = JSONArray()
                    for (part in imageParts) {
                        // T-imgsize: backstop for the legacy ImagePart path used
                        // when contentParts is empty (older user-message shape
                        // pre-T132). Composer already runs ImageBudget but this
                        // arm is also reached on session restore where
                        // contentParts may not be populated.
                        // [W1-image-memo] memoized per image bytes (identity).
                        val (safeMime, b64) = ImageBudget.wire(part.data, part.mimeType)
                        contentArray.put(JSONObject().apply {
                            put("type", "image")
                            put("source", JSONObject().apply {
                                put("type", "base64")
                                put("media_type", safeMime)
                                put("data", b64)
                            })
                        })
                    }
                    contentArray.put(JSONObject().apply {
                        put("type", "text")
                        put("text", msg.content)
                    })
                    obj.put("content", contentArray)
                } else if (echoThinking && msg.role == LLMMessage.Role.ASSISTANT) {
                    // [T-android-anthropic-thinking-echo] (issue #70) Assistant
                    // turn with no structured parts (plain-text reply, or history
                    // rehydrated without contentParts). Still must carry its
                    // thinking block, so materialize the string content into an
                    // array with the thinking block first.
                    val contentArray = JSONArray()
                    contentArray.put(JSONObject().apply {
                        put("type", "thinking")
                        put("thinking", msg.reasoningContent ?: "")
                    })
                    if (msg.content.isNotEmpty()) {
                        contentArray.put(JSONObject().apply {
                            put("type", "text")
                            put("text", msg.content)
                        })
                    }
                    obj.put("content", contentArray)
                } else {
                    obj.put("content", msg.content)
                }
            }

            messagesArray.put(obj)
        }
        return messagesArray
    }

    /**
     * Merge consecutive messages with the same role.
     * Anthropic API requires alternating user/assistant messages.
     * For assistant messages, reorder: text/image first, then tool_use (Anthropic
     * rejects text appearing after tool_use in the same message).
     */
    private fun mergeConsecutiveSameRole(messages: JSONArray): JSONArray {
        if (messages.length() <= 1) return messages
        val result = JSONArray()
        var i = 0
        while (i < messages.length()) {
            val current = messages.getJSONObject(i)
            val role = current.getString("role")
            // Collect all consecutive messages with same role
            val contentBlocks = mutableListOf<JSONObject>()
            collectContentBlocks(current, contentBlocks)
            var j = i + 1
            while (j < messages.length() && messages.getJSONObject(j).getString("role") == role) {
                collectContentBlocks(messages.getJSONObject(j), contentBlocks)
                j++
            }
            if (j > i + 1 || contentBlocks.isNotEmpty()) {
                // Reorder assistant content: thinking first, then text/image,
                // then tool_use last. Anthropic rejects text before thinking and
                // text after tool_use in the same turn; when several assistant
                // messages merge (T-android-anthropic-thinking-echo, issue #70)
                // this hoists every synthesized thinking block ahead of the text
                // so the merged turn still leads with thinking.
                if (role == "assistant") {
                    val thinking = contentBlocks.filter { it.optString("type") == "thinking" }
                    val other = contentBlocks.filter {
                        val t = it.optString("type")
                        t != "thinking" && t != "tool_use"
                    }
                    val toolUse = contentBlocks.filter { it.optString("type") == "tool_use" }
                    contentBlocks.clear()
                    contentBlocks.addAll(thinking)
                    contentBlocks.addAll(other)
                    contentBlocks.addAll(toolUse)
                }
                val merged = JSONObject().apply {
                    put("role", role)
                    put("content", JSONArray(contentBlocks.map { it }))
                }
                result.put(merged)
            } else {
                result.put(current)
            }
            i = j
        }
        return result
    }

    /** Extract content blocks from a message into a flat list. */
    private fun collectContentBlocks(msg: JSONObject, out: MutableList<JSONObject>) {
        val content = msg.opt("content")
        when (content) {
            is JSONArray -> {
                for (k in 0 until content.length()) {
                    out.add(content.getJSONObject(k))
                }
            }
            is String -> {
                out.add(JSONObject().apply {
                    put("type", "text")
                    put("text", content)
                })
            }
        }
    }

    /** Inject cache_control on the last 2 user messages' last content block. */
    private fun injectMessageCacheControl(messages: JSONArray) {
        var userCount = 0
        for (i in messages.length() - 1 downTo 0) {
            val msg = messages.getJSONObject(i)
            if (msg.getString("role") != "user") continue
            userCount++
            if (userCount > 2) break
            val content = msg.opt("content")
            if (content is JSONArray && content.length() > 0) {
                val lastBlock = content.getJSONObject(content.length() - 1)
                lastBlock.put("cache_control", ephemeralCacheControl())
            }
        }
    }

    companion object {
        /**
         * [T-android-stale-conn-proactive] Time-to-first-byte watchdog bound
         * for the streaming header phase (mirrors OpenAIProvider). A request
         * written into a NAT/proxy-reaped pooled socket yields no headers and
         * no error until the 10-minute read timeout, so the UI hangs on
         * "thinking" forever. If headers don't arrive within this window, the
         * call is cancelled and surfaced as a retryable TransientError with
         * the shared stale-connection marker, so the retry path evicts the
         * pool and dials fresh. Once headers arrive the watchdog is cancelled
         * and a flowing SSE stream has no total-duration limit.
         */
        // [T-android-ttfb-relax] Last-resort cap ONLY — see OpenAIProvider for
        // the full rationale. Dead sockets are caught by pingInterval +
        // retryOnConnectionFailure (which don't false-fire on a slow-but-alive
        // server); a wall-clock TTFB at 15s killed legitimate reasoning
        // first-token latency and large agent-history uploads, breaking turns.
        // [T-ttfb-60s 2026-10-06] 120s -> 60s (stale-connection hang halved;
        // false positive is recoverable via auto-resume on a fresh conn).
        private const val STREAM_TTFB_TIMEOUT_MS = 60_000L

        /**
         * [T-request-byte-budget] Trailing user-text turns kept verbatim by the
         * provider-boundary byte gate — matches ChatViewModel's
         * COMPACT_KEEP_RECENT_USER_TURNS so the protected window is the same one
         * compact/offload treats as the live working context.
         */
        // [T-postanchor-preserve-live-context] 6 → 24, matching
        // ChatViewModel.COMPACT_KEEP_RECENT_USER_TURNS.
        // [P2-context-budget] Transport valve, not the working budget — see
        // the longer note in OpenAIProvider (P1 diet + ContextWindowBudget T).
        private const val REQUEST_BUDGET_PROTECT_TURNS = 24

        /**
         * Parse the `-<major>-<minor>` (or `/<major>.<minor>`) version out of a Claude id.
         * [T-anthropic-temp-claude5-android] The minor segment is OPTIONAL and
         * defaults to 0: single-segment ids (claude-fable-5, claude-opus-5,
         * future claude-*-6) parse as (major, 0). Previously they returned
         * null, so modelRejectsTemperature said false and the API answered
         * 400 "temperature is deprecated for this model"; the same null also
         * blinded modelUsesAdaptiveThinking and supportsThinking for the
         * whole 5-series. The optional group is greedy, so a real pair like
         * claude-3-5-sonnet still wins as (3,5) — never (3,0).
         * Returns null for non-Claude ids or ids without any version digits.
         */
        // [W1-regex-hoist] Compiled per call before — modelRejectsTemperature
        // + modelUsesAdaptiveThinking both hit this in buildRequestBody (2+
        // compiles per round).
        private val CLAUDE_VERSION_REGEX = Regex("""[-/]?(\d+)(?:[-.](\d+))?(?:$|[^0-9])""")

        private fun parseClaudeVersion(modelId: String): Pair<Int, Int>? {
            val lower = modelId.lowercase()
            if (!lower.contains("claude")) return null
            val match = CLAUDE_VERSION_REGEX.find(lower) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: 0
            return major to minor
        }

        /**
         * Claude models from 4.6 onward reject the `temperature` parameter.
         * Returns true when the model id parses as Claude version >= 4.6.
         */
        fun modelRejectsTemperature(modelId: String): Boolean {
            val (major, minor) = parseClaudeVersion(modelId) ?: return false
            return major > 4 || (major == 4 && minor >= 6)
        }

        /**
         * Claude 4.6 and later use *adaptive* thinking (`thinking.type="adaptive"` plus
         * `output_config.effort = low|medium|high|xhigh|max`) and silently ignore the
         * older `thinking.type="enabled" + budget_tokens` form. Older Claude models still
         * need the legacy budget-based form.
         */
        fun modelUsesAdaptiveThinking(modelId: String): Boolean {
            val (major, minor) = parseClaudeVersion(modelId) ?: return false
            return major > 4 || (major == 4 && minor >= 6)
        }

        /**
         * [T-android-claude-opus48-thinking-toggle] (Sow Sow 38845/38850) True
         * when this Claude model supports extended thinking — i.e. the Deep
         * Thinking toggle should appear for it. Anthropic added extended thinking
         * with Claude 3.7; every 4.x model (opus / sonnet / haiku) supports it.
         * Used to stamp `supportsReasoning = true` on models fetched from
         * `/v1/models` (which returns no capability metadata), so the toggle shows
         * on a direct-Anthropic instance even when models.dev hasn't catalogued
         * the model yet (e.g. brand-new Opus 4.8). The provider already builds the
         * correct `thinking` request for any such model (see
         * modelUsesAdaptiveThinking / the legacy budget path), so this is purely
         * the UI-capability flag those request paths assumed.
         */
        fun supportsThinking(modelId: String): Boolean {
            val (major, minor) = parseClaudeVersion(modelId) ?: return false
            return major > 4 || major == 4 || (major == 3 && minor >= 7)
        }

        /** Calculate thinking budget tokens based on level (legacy <=4.5 protocol). */
        fun thinkingBudget(maxTokens: Int, level: ThinkingLevel): Int {
            val cap = when (level) {
                ThinkingLevel.OFF -> 0
                ThinkingLevel.LOW -> 8192
                ThinkingLevel.MEDIUM -> 32768
                ThinkingLevel.HIGH -> minOf(maxTokens, 65536)
                // [T-thinking-level-5] MAX takes the full token budget
                // (already capped to maxTokens below).
                ThinkingLevel.MAX -> maxTokens
            }
            // Anthropic requires budget_tokens STRICTLY LESS THAN max_tokens; an
            // equal value is a 400 ("thinking.budget_tokens must be less than
            // max_tokens"). HIGH's min(maxTokens, 65536) and the top tiers both
            // clamp to exactly maxTokens, so pull back to maxTokens-1 when they
            // hit the ceiling. Affects the legacy budget_tokens path (pre-4.6
            // Claude + Anthropic-compatible relays without adaptive thinking).
            val clamped = minOf(cap, maxTokens)
            return if (clamped >= maxTokens && maxTokens > 1) maxTokens - 1 else clamped
        }

        /**
         * Map ThinkingLevel onto Anthropic adaptive thinking effort strings (Claude 4.6+).
         * `xhigh` maps to "max" — both 4.6 and 4.7 advertise "max" universally; 4.7 also
         * lists "xhigh" but we standardize on "max" for cross-version compatibility.
         */
        fun thinkingEffort(level: ThinkingLevel): String = when (level) {
            ThinkingLevel.OFF -> "low"  // unreached: caller checks isEnabled
            ThinkingLevel.LOW -> "low"
            ThinkingLevel.MEDIUM -> "medium"
            ThinkingLevel.HIGH -> "high"
            // [T-thinking-level-5] Anthropic tops out at "max"; MAX is
            // the honest top of the five-tier scale.
            ThinkingLevel.MAX -> "max"
        }
    }

    /**
     * T302: takes the pre-serialized body string AND the JSONObject. The
     * string is used directly for the OkHttp RequestBody so we don't pay
     * for a second `body.toString()` (each call is tens of MB on long
     * agent loops). The JSONObject is still needed for header logic that
     * inspects fields like `thinking`. See OpenAIProvider.buildRequest
     * for the same pattern.
     */
    private fun buildRequest(bodyStr: String, body: JSONObject): Request {
        // T192: `basePath` may already end in `/v1` because
        // `ProviderInstance.effectiveBaseURL` appends `/v1` when
        // `appendV1Suffix=true` and the user-entered base doesn't end in `/v1`.
        // Without stripping here we'd produce `…/v1/v1/messages` for Anthropic-
        // compatible endpoints (DeepSeek, Bailian, etc.). Mirrors
        // `AnthropicProvider.swift::stripV1Suffix` (iOS) so the same custom
        // base URL works on both platforms.
        val cleanBase = basePath.trimEnd('/').let {
            if (it.endsWith("/v1")) it.dropLast(3).trimEnd('/') else it
        }
        val builder = Request.Builder()
            .url("$cleanBase/v1/messages")
            .post(bodyStr.toRequestBody("application/json".toMediaType()))
            .header("anthropic-version", "2023-06-01")
            .header("content-type", "application/json")

        // OkHttp forbids multiple values for the same header slot via `.header(...)`,
        // so build a combined anthropic-beta string and set it once.
        //
        // For OAuth (Claude Code) credentials we mimic the real CLI as closely as
        // possible — Anthropic's backend uses the *combination* of anthropic-beta,
        // User-Agent, and X-Stainless-* headers to decide whether the request is
        // coming from the official CLI or a third-party client. Non-CLI requests
        // get downgraded (extra-usage billing, silently-disabled thinking on 4.7).
        // Aligned with sub2api FullClaudeCodeMimicryBetas / DefaultHeaders
        // (Wei-Shaw/sub2api backend/internal/pkg/claude/constants.go).
        //
        // For API-key / custom endpoints we only carry the betas actually needed
        // by the request body; we must NOT include oauth-2025-04-20 or
        // claude-code-20250219 there because those signal Claude-Code-only
        // surface and get rejected on plain API-key auth.
        val betaFlags = mutableListOf<String>()
        if (isOAuth) {
            // [T-anthropic-redact-thinking] Deliberately OMIT
            // "redact-thinking-2026-02-12" from the Claude-Code mimicry betas.
            // When present, Anthropic redacts the plaintext of `thinking` content
            // blocks (returns an empty `thinking` string with only a `signature`),
            // so a reasoning model runs (usage.thinking_tokens > 0) but the App
            // can't show any thinking text. The official Claude Code CLI only adds
            // this beta when `showThinkingSummaries` is unset/false (confirmed via
            // CLI de-obfuscation, anthropics/claude-code#31326, and the
            // code.claude.com model-config docs); omitting it is equivalent to
            // `showThinkingSummaries: true` — pure UI visibility, no effect on
            // reasoning quality or token budget. All other mimicry betas stay.
            betaFlags.addAll(listOf(
                "claude-code-20250219",
                "oauth-2025-04-20",
                "interleaved-thinking-2025-05-14",
                "prompt-caching-scope-2026-01-05",
                "effort-2025-11-24",
                "context-management-2025-06-27",
                "extended-cache-ttl-2025-04-11",
            ))
        } else if (body.has("thinking")) {
            val isAdaptive = body.optJSONObject("thinking")?.optString("type") == "adaptive"
            if (isAdaptive) {
                betaFlags.add("effort-2025-11-24")
            } else {
                betaFlags.add("interleaved-thinking-2025-05-14")
            }
        }
        // [T-android-enhanced-cache] API-key path only carries the betas the
        // body needs; the 1-hour cache TTL requires this flag. OAuth already
        // lists it above, so guard on !isOAuth to avoid a duplicate token.
        if (enhancedCache && !isOAuth) {
            betaFlags.add("extended-cache-ttl-2025-04-11")
        }
        if (betaFlags.isNotEmpty()) {
            builder.header("anthropic-beta", betaFlags.joinToString(","))
        }

        // Stainless / CLI fingerprint headers — only on OAuth; bump in lockstep
        // with sub2api when the real CLI version moves.
        if (isOAuth) {
            builder.header("User-Agent", "claude-cli/2.1.195 (external, cli)")
            builder.header("X-Stainless-Lang", "js")
            builder.header("X-Stainless-Package-Version", "0.106.0")
            builder.header("X-Stainless-OS", "Linux")
            builder.header("X-Stainless-Arch", "arm64")
            builder.header("X-Stainless-Runtime", "node")
            builder.header("X-Stainless-Runtime-Version", "v24.18.0")
            builder.header("X-Stainless-Retry-Count", "0")
            builder.header("X-Stainless-Timeout", "600")
            builder.header("X-App", "cli")
            builder.header("Anthropic-Dangerous-Direct-Browser-Access", "true")
        }

        if (isOAuth) {
            builder.header("Authorization", "Bearer $apiKey")
        } else if (isCustomEndpoint) {
            builder.header("Authorization", "Bearer $apiKey")
        } else {
            builder.header("x-api-key", apiKey)
        }

        // [T-provider-custom-user-agent] Applied last so a non-blank override
        // wins over the OAuth claude-cli UA above. null/blank → fall back to
        // the branded Minis UA on the regular apiKey path, but on the OAuth
        // path keep the claude-cli/2.1.195 fingerprint set at line ~779 (the
        // Anthropic OAuth backend pairs UA + X-Stainless-* and rejects calls
        // whose UA doesn't match the registered client identity). T-android-
        // default-ua: pass defaultUserAgent=null on OAuth, branded default
        // everywhere else.
        builder.applyUserAgentOverride(
            customUserAgent,
            defaultUserAgent = if (isOAuth) null else com.openminis.app.provider.MinisUserAgent.DEFAULT,
        )
        return builder.build()
    }

    private fun parseResponse(json: JSONObject): LLMResponse {
        val content = json.optJSONArray("content")
        val text = buildString {
            if (content != null) {
                for (i in 0 until content.length()) {
                    val block = content.getJSONObject(i)
                    if (block.safeOptString("type", "") == "text") {
                        append(block.safeOptString("text", ""))
                    }
                }
            }
        }
        val stopReason = json.safeOptString("stop_reason", "").ifEmpty { null }
        val usage = json.optJSONObject("usage")?.let { parseUsage(it) }
        return LLMResponse(text, stopReason, usage)
    }

    private fun parseUsage(json: JSONObject): LLMUsage {
        val inputTokens = json.optInt("input_tokens", 0)
        return LLMUsage(
            inputTokens = inputTokens,
            outputTokens = json.optInt("output_tokens", 0),
            cacheCreationInputTokens = json.optInt("cache_creation_input_tokens").takeIf { it > 0 },
            cacheReadInputTokens = json.optInt("cache_read_input_tokens").takeIf { it > 0 },
            latestContextTokens = inputTokens,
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
            // upstream dying — not the user's credential. Surface it as a
            // retryable TransientError so Minis does not tell them to fix a key
            // that works. See GatewayDowntimeDetection.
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

        val message = try {
            val json = JSONObject(body)
            val error = json.optJSONObject("error")
            val errorType = error?.safeOptString("type", "") ?: "error"
            val errorMessage = error?.safeOptString("message", "") ?: body
            "[$errorType] $errorMessage"
        } catch (_: Exception) {
            "HTTP $statusCode: ${body.take(500)}"
        }

        val transientCodes = setOf(500, 502, 503, 504, 529)
        if (statusCode in transientCodes) {
            // Same trap as in OpenAIProvider: relays that expose an
            // Anthropic-shaped endpoint run the same keyword filter and report
            // it as 500. A moderation verdict is deterministic, so retrying is
            // three doomed round-trips; fall back to another provider instead.
            if (com.openminis.app.provider.ContentFilterDetection
                    .isContentFilterRejection(body)
            ) {
                return LLMError.ProviderError(
                    com.openminis.app.provider.ContentFilterDetection.describe(body),
                    com.openminis.app.data.model.LLMFailureCode.CONTENT_FILTER,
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
