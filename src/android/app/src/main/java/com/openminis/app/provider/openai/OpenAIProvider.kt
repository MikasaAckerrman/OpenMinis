package com.openminis.app.provider.openai

import android.util.Base64
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.LLMMediaAttachment
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMResponse
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.LLMUsage
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.provider.ImageBudget
import com.openminis.app.provider.LLMProvider
import com.openminis.app.provider.applyUserAgentOverride
import com.openminis.app.provider.safeOptString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import com.openminis.app.provider.failOnSilentEmptyCompletion

class OpenAIProvider private constructor(
    private val apiKey: String?,
    private val oauthTokenProvider: (suspend () -> String)?,
    override val model: LLMModel = LLMModel.gpt4oMini,
    private val basePath: String = "https://api.openai.com/v1",
    private val extraHeaders: Map<String, String> = emptyMap(),
    /** Codex account ID for OAuth mode (extracted from JWT). */
    var codexAccountId: String? = null,
    /** When true, route through /v1/responses even on API-key providers. */
    private val useResponsesAPI: Boolean = false,
    /**
     * When true, force Chat Completions even when the bearer is provided
     * via OAuth. Set by OAuth-but-not-Codex callers (xAI Grok) — without
     * it the default `usesChatCompletionsAPI = !isOAuth && !useResponsesAPI`
     * heuristic incorrectly drags an OAuth bearer onto the Codex
     * Responses backend at chatgpt.com, where it 404s.
     */
    private val forceChatCompletions: Boolean = false,
    /**
     * [T-provider-custom-user-agent] Per-provider User-Agent override.
     * null/blank → default UA; non-blank → replaces User-Agent on every
     * outbound request (chat + responses). Only set for custom-base
     * OpenAI-compat instances.
     */
    private val customUserAgent: String? = null,
    /**
     * [T-android-azure-openai] Azure OpenAI mode. When true, requests auth with
     * the `api-key:` header (not `Authorization: Bearer`) and the URL is built
     * as {azureBase}/openai/deployments/{model.id}/{path}?api-version=… from
     * [azureBase] (the raw user endpoint, which carries the ?api-version query).
     * Defaults false so every non-Azure path is byte-for-byte unchanged.
     */
    private val isAzure: Boolean = false,
    /**
     * Raw Azure endpoint the user pasted (with any ?api-version query). Only
     * used when [isAzure]; the factory passes instance.customBaseURL verbatim
     * here because [basePath] has been normalized (/v1 appended, query dropped)
     * which is wrong for Azure's deployments-path routing.
     */
    private val azureBase: String? = null,
) : LLMProvider {
    override val name = "OpenAI"
    override val modelSnapshot = com.openminis.app.provider.ModelSnapshot.capture(model)
    // [LlmDispatchGate] throttle key: pace by endpoint host so sessions sharing
    // a provider self-limit against its RPM window; different hosts stay
    // independent. basePath is already normalized (/v1 appended) at this point.
    override val throttleKey: String =
        com.openminis.app.provider.LlmDispatchGate.keyForUrl(basePath)

    /** API Key constructor (Chat Completions API by default; set useResponsesAPI=true for /v1/responses). */
    constructor(
        apiKey: String,
        model: LLMModel = LLMModel.gpt4oMini,
        basePath: String = "https://api.openai.com/v1",
        extraHeaders: Map<String, String> = emptyMap(),
        useResponsesAPI: Boolean = false,
        customUserAgent: String? = null,
        isAzure: Boolean = false,
        azureBase: String? = null,
    ) : this(
        apiKey = apiKey,
        oauthTokenProvider = null,
        model = model,
        basePath = basePath,
        extraHeaders = extraHeaders,
        useResponsesAPI = useResponsesAPI,
        customUserAgent = customUserAgent,
        isAzure = isAzure,
        azureBase = azureBase,
    )

    /** OAuth constructor (Codex Responses API). */
    constructor(
        oauthTokenProvider: suspend () -> String,
        model: LLMModel = LLMModel.codexMini,
        codexAccountId: String? = null,
    ) : this(apiKey = null, oauthTokenProvider = oauthTokenProvider, model = model, codexAccountId = codexAccountId)

    companion object {
        /**
         * [T-request-byte-budget] Trailing user-text turns kept verbatim by the
         * provider-boundary byte gate. Matches ChatViewModel's
         * COMPACT_KEEP_RECENT_USER_TURNS so the protected window is the same one
         * the compact/offload logic treats as the live working context.
         */
        // [T-postanchor-preserve-live-context] 6 → 24, matching
        // ChatViewModel.COMPACT_KEEP_RECENT_USER_TURNS.
        // [P2-context-budget] This is a TRANSPORT valve, not the working
        // budget: 900 KB of part bytes is ~220–250K tokens (above every
        // 128K/200K window) and 24 protected user turns means it fires almost
        // never. The working diet is ContextLiveDiet (P1); the working limit
        // is ContextWindowBudget `T = W − reserve − 13K`, logged as
        // `[Context]`. Kept deliberately as the relay-body last resort.
        private const val REQUEST_BUDGET_PROTECT_TURNS = 24

        /**
         * [T-android-thinking-level-arch] Codex OAuth client version advertised
         * in the Version / User-Agent headers. Bumped 0.142.3 → 0.144.1 to
         * match the CLIProxyAPI/sub2api upstream (fixes a gpt-5.6-luna 404 seen
         * on the older client). Shared constant so future bumps touch one place.
         */
        private const val CODEX_CLIENT_VERSION = "0.144.1"
        /**
         * [T-android-stale-conn-retry-hang] Streaming time-to-first-byte
         * budget: response HEADERS must arrive within this window. Does NOT
         * bound the SSE body — a flowing stream stays unlimited.
         */
        // [T-android-ttfb-relax] Last-resort cap ONLY. Dead sockets are
        // detected by pingInterval (h2 PING/PONG) + retryOnConnectionFailure,
        // which — unlike a wall-clock timer — do NOT false-fire on a slow but
        // alive server (reasoning models answer PINGs while thinking). A fixed
        // TTFB budget conflated "dead socket" with "server still thinking /
        // request still uploading": at 15-30s it killed legitimate reasoning
        // first-token latency and multi-MB agent-history uploads on mobile,
        // breaking every turn. 120s only guards the rare transparent-proxy
        // stall (proxy PONGs but never forwards), capping it at 2min instead
        // of the 10min readTimeout, without touching real slow-start traffic.
        // [T-ttfb-60s 2026-10-06] Lowered 120s -> 60s: the user's device log
        // showed a stale pooled connection burning the FULL 120s on a retry
        // (perceived as a hang). Two things changed since the 15-30s era:
        // (1) the request diet (ReasoningElider + ToolResultCompressor) cut
        // the upload body several-fold, so legit slow-start fits in 60s with
        // ~4x margin; (2) a false positive is now RECOVERABLE — the TTFB
        // cancel surfaces as a transport failure and the auto-resume policy
        // restarts the turn on a fresh connection, where the old era broke
        // the turn outright.
        private const val STREAM_TTFB_TIMEOUT_MS = 60_000L

        /**
         * Factory for OAuth-bearer OpenAI-compatible providers that aren't
         * Codex (e.g. xAI Grok). Same dynamic bearer plumbing, but the
         * wire format stays Chat Completions and the endpoint is the
         * caller-supplied base URL — not chatgpt.com's Responses API.
         *
         * Implemented as a factory (not a secondary ctor) because the
         * JVM erases the signature down to
         * `(Function1, LLMModel, String)` which collides with the Codex
         * ctor's `(oauthTokenProvider, model, codexAccountId)` overload.
         */
        fun oauthOpenAICompat(
            oauthTokenProvider: suspend () -> String,
            model: LLMModel,
            basePath: String,
        ): OpenAIProvider = OpenAIProvider(
            apiKey = null,
            oauthTokenProvider = oauthTokenProvider,
            model = model,
            basePath = basePath,
            forceChatCompletions = true,
        )
    }

    private val isOAuth: Boolean get() = oauthTokenProvider != null

    // MARK: - Image passthrough [T-android-model-use-image-passthrough GH#62]

    /**
     * Arbitrary extra fields merged into the /images/generations JSON body, so
     * `minis-model-use` can pass provider-specific params our fixed schema never
     * modeled (e.g. Volcengine Seedream's `image` for image-to-image,
     * `watermark`, `tools`). User keys WIN over our defaults (response_format)
     * but never replace the resolved `model`. Empty = no passthrough. Set
     * per-call by ModelUseOffloadHandler on a freshly-built provider; never
     * persisted. Values are raw JSON (String/Number/Boolean/JSONObject/JSONArray).
     */
    var imageExtraBody: Map<String, Any?> = emptyMap()
    /**
     * Extra HTTP headers merged into the /images/generations request (added, not
     * replacing the ctor extraHeaders). Per-call, never persisted.
     */
    var imageExtraHeaders: Map<String, String> = emptyMap()

    /**
     * Optional endpoint-path override for the image request (e.g. a non-standard
     * `/api/v3/images/generations`). When set, replaces the hardcoded
     * `/images/generations` path (base URL + this verbatim). null = default path.
     */
    var imagePathOverride: String? = null

    // MARK: - Chat passthrough [T-android-model-use-passthrough-mode / GH#72]

    /**
     * Arbitrary extra fields merged into the chat/completions AND responses
     * request bodies, mirroring [imageExtraBody] on the image path. Populated
     * per-call by ModelUseOffloadHandler from the input JSON's explicit
     * `extra_body` / `passthrough.body` envelope (never from implicit top-level
     * keys — the chat schema owns its top level). User keys WIN over our
     * defaults (e.g. `plugins`, `web_search_options`, provider-specific knobs)
     * but `model` is force-restored after the merge. Empty = no passthrough.
     * Mirrors iOS OpenAIProvider.chatExtraBody.
     */
    var chatExtraBody: Map<String, Any?> = emptyMap()
    /**
     * Extra HTTP headers merged into chat/completions and /responses requests,
     * applied AFTER the default set → same-name REPLACE semantics over every
     * default (including Authorization/Content-Type). Per-call, never persisted.
     * Mirrors iOS OpenAIProvider.extraHeaders (promoted to all endpoints).
     */
    var chatExtraHeaders: Map<String, String> = emptyMap()

    /**
     * Absolute-path endpoint override. When set (must start with "/"), it
     * replaces the ENTIRE URL path after scheme+host — unlike [imagePathOverride],
     * which is joined after `basePath` and therefore can never escape a base-URL
     * prefix like `/compatible-mode/v1` (proven by iOS device baseline p03).
     * Applies to chat/completions, responses, and images/generations builders.
     * Never applies to Codex OAuth (hardcoded backend). Per-call, never
     * persisted. Mirrors iOS OpenAIProvider.absoluteEndpointOverride.
     */
    var absoluteEndpointOverride: String? = null

    /**
     * [T-android-model-use-passthrough-mode] Build a URL from the provider's
     * scheme+host(+port) ONLY, with [path] replacing the entire URL path.
     * [path] must start with "/" and may carry a query string. Credentials stay
     * bound to the instance's host — callers can never point this at a different
     * host. Returns null if the base URL can't be parsed. Mirrors iOS
     * OpenAIProvider.hostRootURL.
     */
    fun hostRootURL(path: String): String? {
        val base = basePath.toHttpUrlOrNull() ?: return null
        val qIdx = path.indexOf('?')
        val pathPart = if (qIdx >= 0) path.substring(0, qIdx) else path
        val queryPart = if (qIdx >= 0) path.substring(qIdx + 1) else null
        val builder = base.newBuilder()
            .encodedPath(pathPart)
            .fragment(null)
        builder.encodedQuery(queryPart)
        return builder.build().toString()
    }

    /**
     * Resolve the effective URL for a modeled endpoint, honoring the
     * absolute-path override when present. [defaultPath] is joined after
     * [basePath] (which is already normalized to base + /v1). Mirrors iOS
     * OpenAIProvider.endpointURL.
     */
    private fun endpointURL(defaultPath: String): String {
        val abs = absoluteEndpointOverride
        if (abs != null && abs.startsWith("/")) {
            hostRootURL(abs)?.let { return it }
        }
        return "$basePath$defaultPath"
    }

    // MARK: - Azure helpers [T-android-azure-openai]

    /**
     * Set the API-key auth header on a request builder. Azure uses the `api-key`
     * header; every other OpenAI-compatible endpoint uses `Authorization:
     * Bearer`. Centralized so the Azure branch can't accidentally set the wrong
     * one. Mirrors iOS OpenAIProvider.applyKeyAuth.
     */
    private fun Request.Builder.applyKeyAuth(token: String): Request.Builder =
        if (isAzure) header("api-key", token) else header("Authorization", "Bearer $token")

    /**
     * Build the request URL for Azure OpenAI, mirroring the official AzureOpenAI
     * SDK shape (and iOS azureURL, T-ios-azure-openai-deployments):
     *
     *   {azure_endpoint}/openai/deployments/{model.id}/{path}?api-version=…
     *
     * The user pastes the resource endpoint as the custom base — typically the
     * bare `https://x.openai.azure.com`, optionally already including `/openai`,
     * with the `?api-version=…` query on it. We (1) split off the query, (2)
     * strip a trailing `/`, a stray `/v1` (Azure has no /v1), and a trailing
     * `/openai` (re-added), then (3) assemble the deployments path. [path] is
     * e.g. "/chat/completions". Returns null when no Azure base is configured.
     */
    private fun azureUrl(path: String): String? {
        val raw = azureBase?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val qIdx = raw.indexOf('?')
        val query = if (qIdx >= 0) raw.substring(qIdx) else ""
        var p = (if (qIdx >= 0) raw.substring(0, qIdx) else raw).trimEnd('/')
        if (p.endsWith("/v1")) p = p.dropLast(3).trimEnd('/')
        if (p.endsWith("/openai")) p = p.dropLast("/openai".length).trimEnd('/')
        val endpointPath = path.removePrefix("/")
        return "$p/openai/deployments/${model.id}/$endpointPath$query"
    }

    /**
     * Whether this provider uses Chat Completions API (vs Responses API).
     * Responses API is used when OAuth (Codex) OR when the user explicitly
     * flipped the per-instance `useResponsesAPI` switch.
     */
    private val usesChatCompletionsAPI: Boolean get() = forceChatCompletions || (!isOAuth && !useResponsesAPI)

    /**
     * [T-android-tool-splits-reply-fix] Chat Completions streams ONE
     * monolithic `content` string per assistant response — qwen endpoints
     * flush trailing content chunks AFTER tool_calls deltas (chunking
     * artifact), and those must merge back into the single pre-tool text
     * block instead of becoming a post-tool block (which split sentences
     * mid-word in the chat UI). The Responses API streams genuinely ordered
     * output items, so it keeps chronological reconstruction.
     */
    override val streamTextIsMonolithic: Boolean get() = usesChatCompletionsAPI

    /**
     * [T-codex-gpt-image2-oauth-android] gpt-image-2 is a special image-
     * generation model driven through the Codex OAuth backend's built-in
     * image_generation tool (wire model gpt-5.5, tools=[{type:image_generation}]).
     * Only meaningful on the Codex OAuth path; everything else (the GPT-5.x
     * Codex models and their existing OAuth flow) is untouched by this gate.
     */
    private val isCodexImageModel: Boolean get() = isOAuth && model.id == "gpt-image-2"

    private suspend fun getToken(): String {
        oauthTokenProvider?.let { return it() }
        return apiKey ?: throw LLMError.InvalidApiKey()
    }

    // T-android-openai-codex-timeout: [P-28] readTimeout matches iOS at 300s,
    // also enforced per-chunk; T171's 180s cut rested on the theory that GPT-5.x
    // thinking warm-up tops out around 60-90s, but the Codex Responses
    // OAuth path on gpt-5.5 with a real-world agent body (440KB, 20
    // messages, 8 tools) routinely sits silent on the SSE stream for
    // 2:50-3:10 between the reasoning `response.output_item.added`
    // event and the burst of text deltas after the reasoning step
    // completes — server-side it's still working, no keep-alive bytes
    // arrive in between, and OkHttp's idle-data-read counter trips.
    // The 180s cap turned that normal reasoning silence into a hard
    // SocketTimeoutException (observed in 0.10-preview, log file
    // minis-2026-05-27.log around 13:28 — 3:00 of silence then trip).
    // [P-28] 300s covers the 3:10 reasoning silence and per-chunk idle
    // timeout enforces it; the cancel-race concern T171 hedged against
    // (OkHttp call.cancel() racing a thread inside execute()) is
    // covered by the outer coroutine cancellation chain — Job.cancel
    // propagates down through the agent loop and the socket gets
    // closed via Call.cancel() from the coroutine's invokeOnCancellation,
    // so a stuck OAuth read never lingers past the agent turn.
    //
    // T-android-openai-codex-timeout: also attach an OkHttp EventListener
    // so future timeout reports show WHICH leg of the network path
    // stalled — DNS, proxy connect, TLS handshake, idle-after-headers,
    // or mid-stream silence. Previous OAuth-streaming logs only printed
    // request/response envelopes; when a SocketTimeoutException fired
    // we had no way to tell whether the upstream proxy went away
    // (idle-close after 3min, common with clash/v2ray), TLS renegotiated,
    // or the server itself stopped emitting bytes. Each milestone goes
    // through AppLogger.info at the OkHttpEvents tag with the call's
    // identity hash so concurrent streams can be disambiguated.
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(com.openminis.app.provider.StreamIdleTimeout.DEFAULT_IDLE_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        // [T-dns-pin] Mobile CGNAT resolvers are slow and lossy for the
        // API hosts we talk to (measured: dashscope 34/48 lookups >300ms,
        // outliers 3.7s-53s). Pin successful resolutions for 5 minutes so
        // every pooled-connection rebuild doesn't re-pay the lookup.
        .dns(com.openminis.app.network.CachedDns)
        // [T-stale-conn-ping] Proactive dead-socket detection. Foreground
        // eviction (MinisApp) + network-transition eviction (NetworkMonitor)
        // only cover lifecycle/connectivity CHANGES; they miss the common case
        // where the app stays foregrounded (user browsing the chat list) while
        // an idle pooled h2 connection is silently dropped by the far end or a
        // local proxy. The next send then writes into a corpse and hangs the
        // full 30s TTFB watchdog ("no response from server"). An h2 PING every
        // 15s keeps live connections warm AND surfaces a dead one as a failed
        // ping within ~15s — OkHttp then evicts it and retryOnConnectionFailure
        // reconnects, so a stale socket costs ~15s at worst instead of 30s, and
        // usually nothing because the ping kept it alive.
        .pingInterval(15, TimeUnit.SECONDS)
        // [T-android-ttfb-relax] Explicit (default is true, pin it): when the
        // h2 PING above marks a pooled socket dead, OkHttp transparently
        // reconnects a stalled call on a FRESH socket instead of surfacing an
        // error. This is the robust dead-socket recovery — it fires only on a
        // proven-dead connection, never on a slow-but-alive one.
        .retryOnConnectionFailure(true)
        // [T-android-stale-conn-retry-hang] Shared pool so NetworkMonitor's
        // network-transition eviction reaches THIS client's connections —
        // a per-client pool was never evicted, and a dead h2 tunnel through
        // a local proxy got reused on every retry (silent infinite hang).
        .connectionPool(com.openminis.app.network.NetworkMonitor.sharedLLMConnectionPool)
        .eventListenerFactory { OkHttpNetTraceListener() }
        .build()

    /** Detect OpenRouter base URL. */
    private val isOpenRouter: Boolean = basePath.contains("openrouter.ai")

    /** Detect DashScope (Alibaba Qwen) base URL. */
    private val isDashScope: Boolean = basePath.contains("dashscope")

    /**
     * [T-unified-reasoning-effort] Whether this endpoint applies OpenAI's
     * `reasoning_effort` (Chat) / `reasoning.effort` (Responses) uniformly to
     * EVERY model it hosts — including third-party families (GLM / Kimi /
     * DeepSeek / MiniMax) that, at their vendor-native endpoint, would instead
     * use a `thinking:{}` object or self-reason with no toggle.
     *
     * Two known such gateways (mirrors iOS OpenAIProvider.usesUnifiedReasoningEffort):
     *   • Volcengine Ark (`ark.` / `volces` in the base URL) — re-exposes
     *     doubao/deepseek/glm/kimi through a single OpenAI-compatible surface
     *     where thinking is controlled ONLY by `reasoning_effort` (min tier
     *     `minimal`); the vendor-native `thinking:{}` shape is not honored.
     *   • Azure OpenAI ([isAzure]) — reasoning is `reasoning_effort` for every
     *     model surfaced through the deployment.
     *
     * Gated tightly so official direct endpoints (DeepSeek/GLM/Kimi native,
     * which DO want their own thinking shape) are never mis-routed.
     */
    private val usesUnifiedReasoningEffort: Boolean =
        isAzure || basePath.lowercase().let { it.contains("volces") || it.contains("ark.") }

    /**
     * [T-thinking-off-explicit] The wire value for "thinking OFF", or null to
     * keep the historical omit-the-field behavior. ALLOWLIST, not blanket
     * (mirrors iOS OpenAIAgentProvider.explicitOffEffort): only vendors whose
     * off tier is DOCUMENTED get an explicit value —
     *   • official OpenAI base (non-Azure) → "none" (documented off tier);
     *   • Volcano Ark (volces/ark bases, seed/doubao families) → "minimal"
     *     (their smallest tier — Ark's non-off default is what motivated this).
     * Everyone else (relays, NIM, xAI, MiMo, …) keeps field omission = the
     * vendor's own default. Azure stays omission too: its off tier is
     * model-dependent ('none' on gpt-5.1+, 'minimal' on original gpt-5,
     * unsupported on o1/o3), so an explicit value risks a 400.
     */
    private fun explicitOffEffort(): String? {
        if (isAzure) return null
        val base = basePath.lowercase()
        if (base.startsWith("https://api.openai.com")) return "none"
        val lid = model.id.lowercase()
        if (base.contains("volces") || base.contains("ark.") ||
            lid.contains("seed-") || lid.contains("doubao")
        ) {
            return "minimal"
        }
        return null
    }

    /**
     * Non-streaming entry point. Some providers (e.g. GPT-5.x via certain
     * gateways, Codex Responses backend) reject `stream=false` outright with
     * `[400] Stream must be set to true`. To keep this method usable across
     * all providers we always issue a streaming request internally and
     * concatenate the deltas back into a single [LLMResponse]. Callers that
     * actually want incremental delivery should use [streamMessage] instead.
     */
    /**
     * [T-provider-prefetch] One cheap authenticated GET into the SAME
     * OkHttpClient the streams use — lands a live TLS+h2 connection in
     * the provider's own pool. Called on session open (IO); the 15s h2
     * PING keeps it warm until the user's first send, which then skips
     * the ~2.3s handshake. Never throws; any response code counts (the
     * goal is the connection, not the payload).
     */
    override suspend fun warmConnection() {
        runCatching {
            val req = Request.Builder()
                .url(endpointURL("/models"))
                .get()
                .applyKeyAuth(getToken())
                .header("Content-Type", "application/json")
                .build()
            withContext(Dispatchers.IO) {
                client.newCall(req).execute().use { resp ->
                    com.openminis.app.logging.AppLogger.info(
                        "OpenAIProvider",
                        "[T-provider-prefetch] warm GET /models → ${resp.code}",
                    )
                }
            }
        }.onFailure {
            com.openminis.app.logging.AppLogger.warning(
                "OpenAIProvider",
                "[T-provider-prefetch] warmup failed (ignored): ${it.message}",
            )
        }
    }

    override suspend fun sendMessageClamped(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition>,
        thinkingLevel: ThinkingLevel,
    ): LLMResponse = withContext(Dispatchers.IO) {
        val textBuf = StringBuilder()
        var stopReason: String? = null
        var usage: LLMUsage? = null
        // [T-codex-gpt-image2-oauth-android] Collect model-generated media
        // (gpt-image-2 images) so non-streaming callers — notably
        // minis-model-use (ModelUseOffloadHandler) — get them on
        // LLMResponse.mediaAttachments and can write the image to --output.
        val media = mutableListOf<LLMMediaAttachment>()
        streamMessage(
            messages = messages,
            systemPrompt = systemPrompt,
            maxTokens = maxTokens,
            temperature = temperature,
            imageParts = imageParts,
            tools = tools,
            thinkingLevel = thinkingLevel,
        ).collect { chunk ->
            when (chunk) {
                is LLMStreamChunk.Text -> textBuf.append(chunk.text)
                is LLMStreamChunk.Usage -> usage = chunk.usage
                is LLMStreamChunk.Finished -> stopReason = chunk.stopReason
                is LLMStreamChunk.MediaAttachment -> media.add(chunk.attachment)
                else -> Unit
            }
        }
        LLMResponse(textBuf.toString(), stopReason, usage, media)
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
        // [Э4-round-cost] The window starts here: budget+plan+message-tree.
        val bodyBuildStart = System.currentTimeMillis()
        // [W3-D1-body] Only the chat/completions path has a native renderer;
        // the other two leave both null (no `body_native` work done).
        var bodyStats: BodyNative.Stats? = null
        var nativeEncoded: BodyNative.Encoded? = null
        val body = if (isCodexImageModel) {
            // [T-gpt-image2-codex-backend-route-android] gpt-image-2 on an
            // OpenAI OAuth (Codex) instance is driven through the Codex backend
            // image_generation tool (chatgpt.com/backend-api/codex/responses),
            // NOT the public /v1/images/generations Images API — a Codex OAuth
            // token lacks the api.model.images.request scope and the Images API
            // 401s with "Missing scopes: api.model.images.request" (see
            // codex_oauth_image_generation_summary.md §11.1). Aligns with iOS
            // commit 2dd35a14. The Codex-backend route is selected purely by
            // `isCodexImageModel` (isOAuth + model id) — it does NOT require a
            // codexAccountId (the Chatgpt-Account-Id header is optional and its
            // absence doesn't 401), which is exactly the iOS fall-through bug
            // this avoids. Android has no Images-API path at all, so an OAuth
            // gpt-image-2 request can never reach /v1/images/generations.
            //
            // Special image-generation body — not Chat Completions, not the
            // normal Responses tool shape.
            com.openminis.app.logging.AppLogger.info(
                "OpenAIProvider",
                "[ModelUseRoute] gpt-image-2 → route=codex-backend " +
                    "url=chatgpt.com/backend-api/codex/responses isOAuth=$isOAuth " +
                    "hasAccountId=${codexAccountId != null}",
            )
            buildCodexImageBody(messages)
        } else if (usesChatCompletionsAPI) {
            val built = buildRequestBody(messages, systemPrompt, maxTokens, stream = true, temperature = temperature, imageParts = imageParts, tools = tools, thinkingLevel = thinkingLevel)
            bodyStats = built.stats
            nativeEncoded = built.encoded
            built.json
        } else {
            buildResponsesAPIBody(messages, systemPrompt, maxTokens, stream = true, tools = tools, thinkingLevel = thinkingLevel)
        }
        // [Э4-round-cost] Phase timings for the round-turnaround window (the
        // gap between the previous round's last log and "→ REQ"): budget+plan
        // +message-tree = buildMs, the 248KB-class toString = toStringMs. The
        // next device run attributes the measured 2.18s median precisely.
        val buildMs = System.currentTimeMillis() - bodyBuildStart
        // T302: serialize the request body exactly once. Pre-T302 we called
        // body.toString() three times per request (debug log + OAuth byte
        // build + non-OAuth RequestBody), each materialising a fresh 30+ MB
        // string for long agent loops with heavy tool outputs. Stacked, that
        // pushed memory-tight devices (HONOR PTP-AN00) past the OOM line.
        val toStringStart = System.currentTimeMillis()
        val legacyBodyStr = body.toString()
        val toStringMs = System.currentTimeMillis() - toStringStart
        // [W3-D1-body] Render this request from the record streams (one JNI
        // call, messages only). SHADOW: legacy still drives; the native bytes
        // are compared against the legacy string byte-for-byte and counted in
        // the single `bodyNative` summary line. ON: the native bytes ARE the
        // body. A null render (unsupported shape) keeps legacy untouched.
        val nativeBytes = if (bodyStats != null && nativeEncoded != null) {
            BodyNative.render(bodyStats, nativeEncoded)
        } else {
            null
        }
        val bodyStr: String = if (nativeBytes != null && bodyStats?.mode == BodyNative.Mode.ON) {
            String(nativeBytes, Charsets.UTF_8)
        } else {
            legacyBodyStr
        }
        if (bodyStats != null) {
            if (bodyStats.mode == BodyNative.Mode.SHADOW) {
                // [review-F6] Passthrough requests are not a renderer failure:
                // the native path was skipped on purpose (the merge rewrites
                // the body after the header snapshot), so count them apart —
                // `unsupported` must mean "the renderer could not represent
                // this shape", which is what the SHADOW acceptance reads.
                if (nativeEncoded == null && BodyNative.passthroughApplies(
                        chatExtraBody, isOAuth, forceChatCompletions,
                    )
                ) {
                    BodyNative.skip(bodyStats)
                } else {
                    BodyNative.compare(
                        bodyStats,
                        nativeBytes,
                        legacyBodyStr.toByteArray(Charsets.UTF_8),
                        toStringMs * 1_000_000L,
                    )
                }
            }
            BodyNative.logSummary(bodyStats, model.id)
        }
        val request = buildRequest(bodyStr)
        // [W1-headermap-lazy] The map's only consumers (LLMRequestLog entries)
        // live inside BuildConfig.DEBUG blocks — build on demand instead of
        // allocating per request in release.
        fun debugHeaderMap(): Map<String, String> =
            request.headers.names().associateWith { request.headers[it] ?: "" }

        val startTime = System.currentTimeMillis()

        // T321: request-side diagnostic log. Header *keys* + Authorization
        // presence (no token values), and a body summary (counts only — never
        // the message text/images/tool-result bytes).
        run {
            val authPresent = request.headers["Authorization"] != null
            val msgsLen = body.optJSONArray("messages")?.length()
                ?: body.optJSONArray("input")?.length() ?: 0
            val toolsLen = body.optJSONArray("tools")?.length() ?: 0
            val temp = if (body.has("temperature")) body.optDouble("temperature") else null
            val maxTok = body.optInt("max_completion_tokens", body.optInt("max_tokens", -1))
            // [W2-29] The system-message answer is known at build time:
            // buildRequestBody emits a role:"system" row iff systemPrompt !=
            // null, and the Responses body carries it as `instructions`. The
            // old scan walked EVERY message and wrapped each in a JSONObject
            // (1 000-message histories → 1 000 allocations per request) to
            // answer it for one log line.
            val hasSystem = body.has("instructions") || systemPrompt != null
            com.openminis.app.logging.AppLogger.info(
                "OpenAIProvider",
                "[T321] → REQ url=${request.url} model=${model.id} stream=${body.optBoolean("stream", false)} " +
                    "headerKeys=${request.headers.names()} authPresent=$authPresent " +
                    "messages=$msgsLen tools=$toolsLen temp=$temp maxTokens=$maxTok hasSystem=$hasSystem " +
                    "useResponsesAPI=${!usesChatCompletionsAPI} bodyLen=${bodyStr.length} " +
                    "buildMs=$buildMs toStringMs=$toStringMs"
            )
        }

        val call = client.newCall(request)
        // [T-cancel-http] OkHttp's execute() blocks the thread and does not
        // observe coroutine cancellation. The awaitClose block below - the
        // only place that cancels the call - therefore could not run until
        // execute() returned, which is up to the 600s read timeout: a
        // cancelled turn kept its HTTP call and the session's run slot alive
        // for ten minutes, and the next message could only start after that.
        // The blocking call now runs on its own thread, and the coroutine's
        // cancellation cancels the OkHttp call, which tears the socket down
        // at once.
        // [T-android-stale-conn-retry-hang] Time-to-first-byte watchdog. A
        // request written into a dead pooled h2 tunnel (local proxy socket
        // survives a network flap) produces NO further events — no headers,
        // no failure — until the 600s read timeout, so the UI showed
        // "thinking" forever. Bound ONLY the header phase: if response
        // headers haven't arrived within STREAM_TTFB_TIMEOUT_MS, cancel the
        // call and surface a normal retryable error (auto-retry then gets a
        // fresh connection — NetworkMonitor now evicts the shared pool on
        // transitions). Once execute() returns, the watchdog is cancelled and
        // a flowing SSE stream has NO total-duration limit, as before.
        val ttfbTimedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        val headersArrived = java.util.concurrent.atomic.AtomicBoolean(false)
        val ttfbWatchdog = launch {
            delay(STREAM_TTFB_TIMEOUT_MS)
            if (!headersArrived.get()) {
                ttfbTimedOut.set(true)
                com.openminis.app.logging.AppLogger.warning(
                    "OpenAIProvider",
                    "[T-android-stale-conn-retry-hang] no response headers after ${STREAM_TTFB_TIMEOUT_MS / 1000}s — cancelling call (stale pooled connection?)",
                )
                call.cancel()
            }
        }
        val response = try {
            // [T-cancel-http] execute() blocks, so it runs on its own thread
            // and the coroutine's cancellation cancels the OkHttp call.
            // Without this the call lived until the read timeout (600s).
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
        } catch (e: IOException) {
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
        // T321: response-side diagnostic log (status + select header values).
        run {
            val rh = response.headers
            val ct = rh["content-type"] ?: ""
            val rid = rh["x-request-id"] ?: rh["openai-request-id"] ?: ""
            val openAiHdrs = rh.names().filter { it.lowercase().startsWith("openai-") }
            com.openminis.app.logging.AppLogger.info(
                "OpenAIProvider",
                "[T321] ← RSP status=${response.code} content-type=$ct x-request-id=$rid " +
                    "headerKeys=${rh.names()} openAiHeaders=${openAiHdrs.associateWith { rh[it] ?: "" }}"
            )
        }
        if (!response.isSuccessful) {
            val errorBody = response.body?.string() ?: ""
            // T321: full error body — debug-only, but kept unconditional here
            // since non-2xx is rare and the body is critical for diagnosis.
            com.openminis.app.logging.AppLogger.error(
                "OpenAIProvider",
                "[T321] ← HTTP ${response.code} error body: $errorBody"
            )
            response.close()
            // T302: skip the LLMRequestLog write entirely on release builds —
            // not just to avoid the (already-truncated) retention cost, but to
            // dodge constructing the Entry / headerMap copies that go with it.
            if (com.openminis.app.BuildConfig.DEBUG) {
                com.openminis.app.debug.LLMRequestLog.add(
                    com.openminis.app.debug.LLMRequestLog.Entry(
                        provider = "openai",
                        requestURL = request.url.toString(),
                        requestHeaders = debugHeaderMap(),
                        requestBody = bodyStr,
                        durationMs = System.currentTimeMillis() - startTime,
                        responseStatusCode = response.code,
                        responseBody = errorBody.take(2000),
                    )
                )
            }
            throw mapHttpError(response.code, errorBody, response.header("Retry-After"))
        }
        if (com.openminis.app.BuildConfig.DEBUG) {
            com.openminis.app.debug.LLMRequestLog.add(
                com.openminis.app.debug.LLMRequestLog.Entry(
                    provider = "openai",
                    requestURL = request.url.toString(),
                    requestHeaders = debugHeaderMap(),
                    requestBody = bodyStr,
                    durationMs = System.currentTimeMillis() - startTime,
                    responseStatusCode = response.code,
                )
            )
        }

        val reader = BufferedReader(InputStreamReader(response.body!!.byteStream()))

        // [T-codex-gpt-image2-oauth-android] gpt-image-2: the Codex backend
        // streams the image as a base64 blob (PNG / JPEG / WebP) inside the SSE
        // `image_generation_call` output item; there's no incremental text/tool
        // stream to parse. handleCodexImageStream parses the SSE line-by-line,
        // pulls the image (or a structured failure), emits a MediaAttachment
        // chunk, and finishes — bypassing the chat/tool SSE state machine below.
        if (isCodexImageModel) {
            try {
                handleCodexImageStream(reader) { chunk -> trySend(chunk) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                cancel("Image stream error", mapError(e))
            } finally {
                reader.close()
                response.close()
            }
            channel.close()
            awaitClose {
                try { call.cancel() } catch (_: Exception) {}
                try { response.close() } catch (_: Exception) {}
            }
            return@callbackFlow
        }

        // Chat Completions: tool calls are streamed as deltas keyed by index.
        data class ToolCallAccumulator(var id: String = "", var name: String = "", val args: StringBuilder = StringBuilder(), var started: Boolean = false)
        val toolCallAccumulators = mutableMapOf<Int, ToolCallAccumulator>()
        // Responses API: function_call items are keyed by their item_id (fc_…). We store
        // the call_id separately because the agent loop needs the call_id to correlate
        // tool results, but the next request must echo back the item_id verbatim — so we
        // emit a combined "callId|fcId" identifier that splitResponsesAPIIds() unpacks.
        data class ResponsesToolCallAccumulator(var callId: String = "", var name: String = "", val args: StringBuilder = StringBuilder(), var started: Boolean = false)
        val responsesToolCalls = mutableMapOf<String, ResponsesToolCallAccumulator>()
        // One-shot info log the first time the Responses API streams a reasoning
        // delta — useful for confirming the Thinking pipeline is wired up when
        // diagnosing "I set thinking high but see nothing" reports.
        var sawReasoningDelta = false
        // Accumulates the opaque reasoning_content blob across SSE deltas so we
        // can echo the exact server-emitted value back on the next turn. Tracked
        // separately from ThinkingDelta concatenation because DeepSeek V4 emits
        // `reasoning_content: ""` legitimately (non-thinking turns) and the
        // empty string must round-trip — fabricating placeholder text causes
        // the model to in-context-learn it (see T249 / T257 history).
        val reasoningAccum = StringBuilder()
        var sawReasoningField = false
        var hasThinkTags = isDashScope || model.id.contains("qwen")
        val thinkState = ThinkTagState()

        // T321: turn-level SSE counters for empty-response triage.
        var sseEventCount = 0
        // [T-perf-sse-delta-aggregate] Aggregate the per-delta debug line
        // into one summary per 2s: with file logging on, the per-token
        // emit produced thousands of log lines and string allocations per
        // streamed minute (measured: 249 MB freed / 19 s turn) — a real GC
        // storm behind "chat lags". Off-state stays zero-cost.
        var lastSseDeltaLogMs = 0L
        var contentLen = 0
        var reasoningLen = 0
        var toolCallEventCount = 0
        var sawFinishReason = false
        var sawUsageBlock = false
        // [Y1-silent-truncation] Relay/proxy outages (morphllm 29.10): server
        // streams the first phrase, then closes the socket with NO
        // finish_reason, NO response.completed and NO [DONE]. Without this
        // flag the EOF path below treated the fragment as a complete answer
        // ("COMPLETE with one phrase" subagent failures — see network journal:
        // zero transport errors for those spawns).
        var sawCompletionMarker = false
        // [W3-D1] Native SSE fast path — gated by files/sse_native
        // (off | shadow | on, default off). Null = off, and the loop below
        // runs the org.json parse it always has. Responses API stays out:
        // its events are typed, the scanner reasons about chat deltas only.
        val sseStats = if (usesChatCompletionsAPI) SseNative.newStats() else null

        try {
            send(LLMStreamChunk.Started)
            var line: String?
            var finishReason: String? = null

            // Branch streaming parser based on API format
            val isResponsesAPI = !usesChatCompletionsAPI

            while (reader.readLine().also { line = it } != null) {
                val l = line ?: continue
                // Tolerate `data:` with or without the optional space — the
                // HTML5 SSE spec only treats one leading space as ignorable,
                // and some OpenAI-compatible servers (e.g. China Telecom's
                // eaichat.ctyun.cn deepseek-v4-oc endpoint) emit `data:{...}`
                // with no space. Strict `data: ` matching dropped every
                // chunk on those providers, surfacing as empty-stream errors.
                if (!l.startsWith("data:")) continue
                val payload = l.removePrefix("data:").let {
                    if (it.startsWith(" ")) it.removePrefix(" ") else it
                }
                if (payload == "[DONE]") {
                    sawCompletionMarker = true
                    // Flush any remaining buffered content from think tag extraction
                    if (hasThinkTags && thinkState.buffer.isNotEmpty()) {
                        val remaining = thinkState.buffer.toString()
                        thinkState.buffer = StringBuilder()
                        if (thinkState.inside) {
                            send(LLMStreamChunk.ThinkingDelta(remaining))
                        } else {
                            send(LLMStreamChunk.Text(remaining))
                        }
                    }
                    if (sawReasoningField) {
                        send(LLMStreamChunk.ReasoningContent(reasoningAccum.toString()))
                    }
                    send(LLMStreamChunk.Finished(finishReason))
                    break
                }

                // [W3-D1] Rust mirrors the ~12 keys the chat branch reads and
                // Kotlin rebuilds the tree without parsing (on), or org.json
                // still drives and the native tree is held against it
                // (shadow). Null = off / delegated: the plain org.json parse.
                val native = SseNative.parse(payload, sseStats)
                val event = try {
                    native?.event ?: SseNative.legacy(payload, sseStats)
                } catch (e: Exception) {
                    com.openminis.app.logging.AppLogger.warning(
                        "OpenAIProvider",
                        "[T321] SSE JSON parse failed: ${e.message} payload=${payload.take(300)}"
                    )
                    native?.dropped(sseStats)
                    continue
                }
                native?.verify(event, sseStats)
                // [T-perf-raw-sse-gate] RAW payload logging was unconditional —
                // hundreds of full-JSON log lines per streamed second eat
                // CPU+IO on slow devices and flood logcat. Keep the raw
                // dump behind the debug flag; the T321 summaries below stay
                // always-on (counts/lengths only).
                if (com.openminis.app.logging.AppLogger.isDebugEnabled) {
                    android.util.Log.d("ToolChain[Provider]", "RAW SSE: ${payload.take(400)}")
                }
                sseEventCount++

                // T321: per-event delta-field summary. Only counts/lengths,
                // never the actual delta text — keeps log volume bounded.
                // [W1-t321-gate] The WHOLE navigation block now sits behind the
                // debug gate: the per-event JSONObject walk (choices[0].delta +
                // 5 optString) runs at token rate and previously paid for a log
                // line that was itself debug-gated — the extraction ran, the
                // line didn't. Off-state is zero-cost.
                if (com.openminis.app.logging.AppLogger.isDebugEnabled) run {
                    val ev = event
                    val delta = ev.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
                    val type = ev.optString("type", "")
                    if (delta != null) {
                        val cLen = delta.optString("content", "").length
                        val rcLen = delta.optString("reasoning_content", "").length
                        val rLen = delta.optString("reasoning", "").length
                        val tcLen = delta.optJSONArray("tool_calls")?.length() ?: 0
                        val role = delta.optString("role", "")
                        if (cLen + rcLen + rLen + tcLen > 0 || delta.has("role")) {
                            // [T-perf-sse-delta-aggregate] see the counters above:
                            // one aggregated line per 2s instead of one per token.
                            if (com.openminis.app.logging.AppLogger.isDebugEnabled) {
                                val nowMs = System.currentTimeMillis()
                                if (nowMs - lastSseDeltaLogMs >= 2000) {
                                    lastSseDeltaLogMs = nowMs
                                    com.openminis.app.logging.AppLogger.debug(
                                        "OpenAIProvider",
                                        "[T321] SSE delta agg: events=$sseEventCount contentLen=$contentLen reasoningLen=$reasoningLen toolCallEvents=$toolCallEventCount"
                                    )
                                }
                            }
                        }
                        contentLen += cLen
                        reasoningLen += rcLen + rLen
                        if (tcLen > 0) toolCallEventCount += tcLen
                    } else if (type.isNotEmpty()) {
                        // Responses API event-typed diagnostics
                        val dLen = ev.optString("delta", "").length
                        if (type.contains("delta") || type == "response.completed" || type == "response.output_item.added" || type == "response.output_item.done") {
                            // [T-sse-debug-hot-path] Same gate as the SSE delta
                            // log above: per-event diagnostics, UI thread, token rate.
                            if (com.openminis.app.logging.AppLogger.isDebugEnabled) {
                                com.openminis.app.logging.AppLogger.debug(
                                    "OpenAIProvider",
                                    "[T321] SSE responses type=$type deltaLen=$dLen"
                                )
                            }
                        }
                        if (type == "response.output_text.delta") contentLen += dLen
                        if (type.startsWith("response.reasoning_")) reasoningLen += dLen
                    }
                }

                if (isResponsesAPI) {
                    // Responses API SSE parsing
                    val type = event.optString("type", "")
                    when {
                        // Reasoning text deltas — both event variants the API emits.
                        // For Codex OAuth the actual content is encrypted (echoed via
                        // include=reasoning.encrypted_content), so the .delta value
                        // is typically empty; for non-Codex Responses (forceResponsesAPI
                        // or custom base) it streams plaintext we can render.
                        // Mirrors iOS OpenAIAgentProvider.swift:374-382.
                        type == "response.reasoning_text.delta" ||
                            type == "response.reasoning_summary_text.delta" -> {
                            val delta = event.optString("delta", "")
                            if (delta.isNotEmpty()) {
                                if (!sawReasoningDelta) {
                                    com.openminis.app.logging.AppLogger.info(
                                        "OpenAIProvider",
                                        "Responses API: first reasoning delta arrived (type=$type) — streaming Thinking content"
                                    )
                                    sawReasoningDelta = true
                                }
                                send(LLMStreamChunk.ThinkingDelta(delta))
                            }
                        }
                        type == "response.output_text.delta" -> {
                            val delta = event.optString("delta", "")
                            if (delta.isNotEmpty()) send(LLMStreamChunk.Text(delta))
                        }
                        // function_call item announced — capture call_id + name, start accumulator.
                        type == "response.output_item.added" -> {
                            val item = event.optJSONObject("item") ?: continue
                            val itemType = item.optString("type", "")
                            if (itemType == "function_call") {
                                val itemId = item.optString("id", "")
                                val callId = item.optString("call_id", "")
                                val name = item.optString("name", "")
                                if (itemId.isNotEmpty() && callId.isNotEmpty() && name.isNotEmpty()) {
                                    responsesToolCalls[itemId] = ResponsesToolCallAccumulator(callId = callId, name = name)
                                    val combined = combineResponsesAPIIds(callId, itemId)
                                    android.util.Log.d("ToolChain[Provider]", "→ ToolUseStart (Responses) id=$combined name=$name")
                                    send(LLMStreamChunk.ToolUseStart(combined, name))
                                    responsesToolCalls[itemId]?.started = true
                                }
                            }
                        }
                        type == "response.function_call_arguments.delta" -> {
                            val itemId = event.optString("item_id", "")
                            val delta = event.optString("delta", "")
                            val acc = responsesToolCalls[itemId]
                            if (acc != null && delta.isNotEmpty()) {
                                acc.args.append(delta)
                                val combined = combineResponsesAPIIds(acc.callId, itemId)
                                // [T-perf-toolinput-partial] fragment only — no
                                // per-delta full-buffer copy, no per-delta log.
                                send(LLMStreamChunk.ToolInputDelta(combined, delta))
                            } else if (acc == null) {
                                // Pre-T107 this branch silently dropped the entire tool call
                                // because no accumulator was set up — leaving the model with
                                // no real tool channel and provoking <tool_call>{...} text
                                // hallucinations. Keep a warn so any future regression here
                                // surfaces in the daily log instead of a silent failure.
                                com.openminis.app.logging.AppLogger.warning(
                                    "OpenAIProvider",
                                    "Responses API: function_call_arguments.delta for unknown item_id=$itemId — dropping"
                                )
                            }
                        }
                        // The accumulator is finalized at response.output_item.done, when the
                        // arguments stream has flushed. The completed item carries `arguments`
                        // as a JSON string — we prefer that authoritative value over our own
                        // streamed buffer in case the API ever emits a corrected payload.
                        type == "response.output_item.done" -> {
                            val item = event.optJSONObject("item") ?: continue
                            val itemType = item.optString("type", "")
                            if (itemType == "function_call") {
                                val itemId = item.optString("id", "")
                                val acc = responsesToolCalls.remove(itemId) ?: continue
                                val argsStr = item.optString("arguments", acc.args.toString())
                                val args = try { JSONObject(argsStr) } catch (_: Exception) { JSONObject() }
                                val combined = combineResponsesAPIIds(acc.callId, itemId)
                                // [W2-32] Log the already-materialised args
                                // string (300 chars), not a second full
                                // serialization of the parsed object.
                                if (android.util.Log.isLoggable("ToolChain[Provider]", android.util.Log.DEBUG)) {
                                    android.util.Log.d("ToolChain[Provider]", "→ ToolCallComplete (Responses) id=$combined name=${acc.name} args=${com.openminis.app.provider.toolArgsLogPreview(argsStr)}")
                                }
                                send(LLMStreamChunk.ToolCallComplete(combined, acc.name, args))
                            }
                        }
                        type == "response.failed" -> {
                            // [T-responses-terminal-events] Explicit terminal
                            // handling instead of the generic fallthrough: pull
                            // the structured error off the response object so
                            // the thrown LLMError carries the real reason (and
                            // so retry/fallback classification can act on it).
                            // Official shape: response.status == "failed",
                            // response.error = {code, message}. Mirrors iOS 637cd890.
                            val resp = event.optJSONObject("response")
                            val err = resp?.optJSONObject("error")
                            val code = err?.optString("code")?.takeIf { it.isNotEmpty() } ?: "unknown"
                            val message = err?.optString("message")?.takeIf { it.isNotEmpty() }
                                ?: "response.failed with no error detail"
                            com.openminis.app.logging.AppLogger.error(
                                "OpenAIProvider",
                                "Responses API response.failed — code=$code message=$message"
                            )
                            if (code == "server_error" || code == "rate_limit_exceeded") {
                                // Transient family: retry on the same model
                                // rather than falling back through the group.
                                throw LLMError.TransientError("[$code] $message")
                            }
                            throw LLMError.ProviderError("[$code] $message")
                        }
                        type == "response.incomplete" -> {
                            // [T-responses-terminal-events] The server ended the
                            // response early; incomplete_details.reason is
                            // "max_output_tokens" or "content_filter". Partial
                            // output has already been streamed — surface WHY it
                            // stopped instead of silently ending the stream.
                            val reason = event.optJSONObject("response")
                                ?.optJSONObject("incomplete_details")
                                ?.optString("reason")?.takeIf { it.isNotEmpty() }
                                ?: "unknown"
                            com.openminis.app.logging.AppLogger.error(
                                "OpenAIProvider",
                                "Responses API response.incomplete — reason=$reason"
                            )
                            throw LLMError.ProviderError(
                                "Response ended incomplete (reason: $reason)" +
                                    if (reason == "max_output_tokens") {
                                        " — output hit max_output_tokens; raise the model's Max Output Tokens or shorten the request."
                                    } else ""
                            )
                        }
                        type == "response.completed" -> {
                            val resp = event.optJSONObject("response")
                            val status = resp?.optString("status", "")
                            // When the model emitted tool calls the API returns status=completed
                            // with no stop_reason; surface "tool_use" so the agent loop knows to
                            // dispatch the calls instead of treating the turn as final.
                            val sawToolCalls = responsesToolCalls.isNotEmpty() ||
                                (resp?.optJSONArray("output")?.let { out ->
                                    var found = false
                                    for (i in 0 until out.length()) {
                                        if (out.optJSONObject(i)?.optString("type") == "function_call") { found = true; break }
                                    }
                                    found
                                } ?: false)
                            finishReason = when {
                                sawToolCalls -> "tool_use"
                                status == "completed" -> "stop"
                                else -> status
                            }
                            if (!sawFinishReason) {
                                sawFinishReason = true
                                // [T-codex-fast-mode] The response object inside
                                // response.completed echoes the EFFECTIVE
                                // service_tier — "priority" here is definitive
                                // proof Fast Mode was honored; "default"/absent
                                // means requested-but-downgraded (OpenAI silently
                                // downgrades ineligible accounts). Mirrors iOS
                                // 63a71146.
                                val serviceTier = resp?.optString("service_tier", "")
                                    ?.takeIf { it.isNotEmpty() } ?: "n/a"
                                com.openminis.app.logging.AppLogger.info(
                                    "OpenAIProvider",
                                    "[T321] Responses finish_reason=$finishReason status=$status service_tier=$serviceTier contentLen=$contentLen reasoningLen=$reasoningLen toolCallAccumulators=${responsesToolCalls.size}"
                                )
                            }
                            resp?.optJSONObject("usage")?.let { usage ->
                                sawUsageBlock = true
                                com.openminis.app.logging.AppLogger.info(
                                    "OpenAIProvider",
                                    "[T321] Responses usage block: $usage"
                                )
                                send(LLMStreamChunk.Usage(parseResponsesAPIUsage(usage)))
                            }
                        }
                        type == "response.output_text.done" -> {
                            // Text output complete, no action needed
                        }
                    }
                } else {
                    // Chat Completions API SSE parsing
                    // Check for inline error (OpenRouter sends error inside SSE with empty choices)
                    val inlineError = event.optJSONObject("error")
                    if (inlineError != null) {
                        val code = inlineError.optInt("code", 0)
                        val msg = inlineError.optString("message", "Unknown SSE error")
                        val err = mapHttpError(code, event.toString())
                        throw err
                    }
                    val choices = event.optJSONArray("choices")
                    if (choices != null && choices.length() > 0) {
                        val choice = choices.getJSONObject(0)
                        val delta = choice.optJSONObject("delta")

                        // Reasoning / thinking content (DeepSeek, Kimi, etc.)
                        delta?.let { d ->
                            // Track presence of either field — even an empty string
                            // counts so we can round-trip DeepSeek V4's `reasoning_content: ""`.
                            val hasRcKey = d.has("reasoning_content")
                            val hasReasoningKey = d.has("reasoning")
                            if (hasRcKey || hasReasoningKey) {
                                sawReasoningField = true
                            }
                            val rc = d.safeOptString("reasoning_content", "")
                                .ifEmpty { d.safeOptString("reasoning", "") }
                            if (rc.isNotEmpty()) {
                                reasoningAccum.append(rc)
                                if (!sawReasoningDelta) {
                                    sawReasoningDelta = true
                                    com.openminis.app.logging.AppLogger.info(
                                        "OpenAIProvider",
                                        "Chat Completions: first reasoning_content delta arrived on ${model.id} — streaming Thinking content"
                                    )
                                }
                                send(LLMStreamChunk.ThinkingDelta(rc))
                            }
                        }

                        // Text content (with <think> tag extraction for Qwen/DashScope)
                        delta?.safeOptString("content", "")?.let { text ->
                            if (text.isNotEmpty()) {
                                if (hasThinkTags) {
                                    val extracted = extractThinkTags(text, thinkState)
                                    if (extracted.thinking.isNotEmpty()) send(LLMStreamChunk.ThinkingDelta(extracted.thinking))
                                    if (extracted.visible.isNotEmpty()) send(LLMStreamChunk.Text(extracted.visible))
                                } else {
                                    // Check if think tags start appearing
                                    if (text.contains("<think>")) {
                                        hasThinkTags = true
                                        val extracted = extractThinkTags(text, thinkState)
                                        if (extracted.thinking.isNotEmpty()) send(LLMStreamChunk.ThinkingDelta(extracted.thinking))
                                        if (extracted.visible.isNotEmpty()) send(LLMStreamChunk.Text(extracted.visible))
                                    } else {
                                        send(LLMStreamChunk.Text(text))
                                    }
                                }
                            }
                        }

                        // Tool calls (parallel: keyed by index)
                        val toolCalls = delta?.optJSONArray("tool_calls")
                        if (toolCalls != null) {
                            for (i in 0 until toolCalls.length()) {
                                val tc = toolCalls.getJSONObject(i)
                                val idx = tc.optInt("index", 0)
                                val acc = toolCallAccumulators.getOrPut(idx) { ToolCallAccumulator() }

                                tc.safeOptString("id", "").let { if (it.isNotEmpty()) acc.id = it }
                                var argDelta = ""
                                tc.optJSONObject("function")?.let { fn ->
                                    fn.safeOptString("name", "").let { if (it.isNotEmpty()) acc.name = it }
                                    argDelta = fn.safeOptString("arguments", "")
                                    if (argDelta.isNotEmpty()) acc.args.append(argDelta)
                                }

                                // Emit start exactly once per tool call
                                if (!acc.started && acc.id.isNotEmpty() && acc.name.isNotEmpty()) {
                                    acc.started = true
                                    android.util.Log.d("ToolChain[Provider]", "→ ToolUseStart id=${acc.id} name=${acc.name}")
                                    send(LLMStreamChunk.ToolUseStart(acc.id, acc.name))
                                }
                                // Emit input delta — [T-perf-toolinput-partial]
                                // fragment only: the receiver accumulates; the
                                // old toString() per delta was quadratic garbage.
                                if (acc.id.isNotEmpty() && argDelta.isNotEmpty()) {
                                    send(LLMStreamChunk.ToolInputDelta(acc.id, argDelta))
                                }
                            }
                        }

                        // Finish reason
                        choice.safeOptString("finish_reason", "").let {
                            if (it.isNotEmpty()) {
                                finishReason = it
                                if (!sawFinishReason) {
                                    sawFinishReason = true
                                    com.openminis.app.logging.AppLogger.info(
                                        "OpenAIProvider",
                                        "[T321] finish_reason=$it contentLen=$contentLen reasoningLen=$reasoningLen toolCallEvents=$toolCallEventCount accumulators=${toolCallAccumulators.size}"
                                    )
                                }
                            }
                        }
                    }

                    event.optJSONObject("usage")?.let { usage ->
                        sawUsageBlock = true
                        com.openminis.app.logging.AppLogger.info(
                            "OpenAIProvider",
                            "[T321] usage block: $usage"
                        )
                        send(LLMStreamChunk.Usage(parseChatCompletionsUsage(usage)))
                    }
                }
            }

            // Flush any remaining buffered content
            if (hasThinkTags && thinkState.buffer.isNotEmpty()) {
                val remaining = thinkState.buffer.toString()
                thinkState.buffer = StringBuilder()
                if (thinkState.inside) {
                    send(LLMStreamChunk.ThinkingDelta(remaining))
                } else {
                    send(LLMStreamChunk.Text(remaining))
                }
            }

            // Emit ToolCallComplete for all accumulated tool calls
            for ((_, acc) in toolCallAccumulators) {
                if (acc.id.isNotEmpty() && acc.name.isNotEmpty()) {
                    val args = try { JSONObject(acc.args.toString()) } catch (_: Exception) { JSONObject() }
                    // [W2-32] Preview the streamed buffer prefix; serializing
                    // the parsed JSONObject re-copied the whole arguments blob
                    // for a 300-char debug line.
                    if (android.util.Log.isLoggable("ToolChain[Provider]", android.util.Log.DEBUG)) {
                        android.util.Log.d("ToolChain[Provider]", "→ ToolCallComplete id=${acc.id} name=${acc.name} args=${com.openminis.app.provider.toolArgsLogPreview(acc.args)}")
                    }
                    send(LLMStreamChunk.ToolCallComplete(acc.id, acc.name, args))
                }
            }
            // Drain Responses-API tool accumulators that didn't get an output_item.done
            // before the stream closed. Without this, mid-tool-call truncation (server
            // closes connection while function_call_arguments is still streaming) leaves
            // ChatViewModel.toolCalls empty: the agent loop sees no tool calls, exits,
            // and the UI hangs with the tool thumbnail spinning while the stop button
            // disappears (T247 root cause; same path hit by T237 DeepSeek truncation).
            for ((itemId, acc) in responsesToolCalls) {
                if (acc.callId.isNotEmpty() && acc.name.isNotEmpty()) {
                    val args = try { JSONObject(acc.args.toString()) } catch (_: Exception) { JSONObject() }
                    val combined = combineResponsesAPIIds(acc.callId, itemId)
                    com.openminis.app.logging.AppLogger.warning(
                        "OpenAIProvider",
                        "Stream ended mid-tool-call id=$combined name=${acc.name} argsLen=${acc.args.length} — flushing as ToolCallComplete (T248)",
                    )
                    send(LLMStreamChunk.ToolCallComplete(combined, acc.name, args))
                }
            }
            responsesToolCalls.clear()

            // T321: stream ended — final tally + warning if we never saw a
            // finish_reason. The latter is the strongest signal of a server-
            // side truncation / connection-dropped scenario.
            if (!sawFinishReason) {
                com.openminis.app.logging.AppLogger.warning(
                    "OpenAIProvider",
                    "[T321] stream ended WITHOUT finish_reason: events=$sseEventCount " +
                        "contentLen=$contentLen reasoningLen=$reasoningLen " +
                        "toolCallEvents=$toolCallEventCount sawUsage=$sawUsageBlock model=${model.id}"
                )
            } else {
                com.openminis.app.logging.AppLogger.info(
                    "OpenAIProvider",
                    "[T321] stream complete: events=$sseEventCount contentLen=$contentLen " +
                        "reasoningLen=$reasoningLen toolCallEvents=$toolCallEventCount sawUsage=$sawUsageBlock"
                )
            }
        // [Y1-silent-truncation] EOF WITHOUT any completion marker (no
        // finish_reason chunk, no response.completed, no [DONE]) is a
        // server-side truncation, not a finished answer. Historically this
        // path only emitted the T321 warning above and the accumulated
        // fragment became a "successful" reply — subagent graph nodes then
        // reported COMPLETE with a one-phrase answer. Make it retryable:
        // cancel() maps the channel to a TransientError, the existing
        // RETRY/GIVEUP budget handles the rest.
        if (!sawFinishReason && !sawCompletionMarker) {
            cancel(
                "Stream truncated without completion marker",
                LLMError.TransientError(
                    "Stream ended after $sseEventCount events / $contentLen chars " +
                        "without finish_reason, response.completed or [DONE] — " +
                        "probable server-side stream truncation",
                    com.openminis.app.data.model.LLMFailureCode.STREAM_TRUNCATED,
                ),
            )
        }
        } catch (e: CancellationException) {
            // [T-cancel-cooperative] (sprint-2 audit, 2026-11-04) A user Stop
            // must unwind as cancellation, not as a stream error: a swallowed
            // CE here turned the abort into StreamEvent.Error, letting
            // mapError() mark it retryable and fire fallback chains (paid
            // tokens after Stop). Mirrors the CodexImage branch above.
            throw e
        } catch (e: Exception) {
            // T321: never silently swallow — log message + top-3 stack frames.
            val frames = e.stackTrace.take(3).joinToString(" | ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
            com.openminis.app.logging.AppLogger.error(
                "OpenAIProvider",
                "[T321] stream parse exception: ${e.javaClass.simpleName}: ${e.message} @ $frames " +
                    "(events=$sseEventCount contentLen=$contentLen reasoningLen=$reasoningLen)"
            )
            cancel("Stream error", mapError(e))
        } finally {
            reader.close()
            response.close()
            // [W3-D1] One line per stream while the SSE gate is armed — the
            // shadow/on numbers the default has to be earned on. Nothing is
            // logged while the gate is off.
            sseStats?.let { SseNative.logSummary(it, model.id) }
        }
        channel.close()
        // T171: when the coroutine is cancelled (user tapped stop), the
        // reader loop above is suspended inside the OkHttp source — only
        // call.cancel() will tear the socket down promptly. response.close()
        // is also explicit so connection-pool leaks are impossible if cancel
        // races with the finally block.
        awaitClose {
            try { call.cancel() } catch (_: Exception) {}
            try { response.close() } catch (_: Exception) {}
        }
    }

    // MARK: - Raw Passthrough [T-android-model-use-passthrough-mode]

    /**
     * Result of a raw passthrough call: unparsed response bytes + HTTP status +
     * the fully-assembled URL that was actually hit (surfaced to the caller per
     * the passthrough-mode contract). Mirrors iOS RawPassthroughResult.
     */
    class RawPassthroughResult(
        val data: ByteArray,
        val status: Int,
        val contentType: String?,
        val url: String,
    )

    /**
     * Execute a verbatim request against this provider instance's base URL with
     * the instance's credentials. The response is returned UNPARSED — passthrough
     * mode's output contract is raw bytes; the caller (agent or follow-up script)
     * owns interpretation. Mirrors iOS OpenAIProvider.rawPassthroughRequest.
     *
     * - endpoint: absolute path ("/x/y?q=1", replaces the whole URL path) or
     *   relative segment (joined after basePath like modeled endpoints). null →
     *   the default chat/completions path.
     * - headers: applied LAST → same-name REPLACE semantics over every default
     *   (including Authorization/Content-Type), per design.
     */
    suspend fun rawPassthroughRequest(
        endpoint: String?,
        method: String,
        headers: Map<String, String>,
        bodyObject: JSONObject?,
    ): RawPassthroughResult = withContext(Dispatchers.IO) {
        val url: String = when {
            endpoint != null && endpoint.startsWith("/") ->
                hostRootURL(endpoint)
                    ?: throw LLMError.ProviderError("Invalid passthrough endpoint: $endpoint")
            endpoint != null -> "$basePath/${endpoint.trimStart('/')}"
            else -> endpointURL("/chat/completions")
        }

        val verb = method.uppercase()
        val builder = Request.Builder().url(url)
        if (verb != "GET" && bodyObject != null) {
            val jsonMediaType = "application/json".toMediaType()
            val bodyBytes = bodyObject.toString().toByteArray(Charsets.UTF_8)
            val requestBody = object : okhttp3.RequestBody() {
                override fun contentType() = jsonMediaType
                override fun contentLength() = bodyBytes.size.toLong()
                override fun writeTo(sink: okio.BufferedSink) { sink.write(bodyBytes) }
            }
            builder.method(verb, requestBody)
        } else {
            builder.method(verb, null)
        }
        val token = getToken()
        builder.applyKeyAuth(token)
        builder.header("Content-Type", "application/json")
        // ctor extraHeaders, then user headers LAST — replace semantics.
        for ((k, v) in extraHeaders) builder.header(k, v)
        for ((k, v) in headers) builder.header(k, v)

        com.openminis.app.logging.AppLogger.info(
            "OpenAIProvider",
            "[ModelUseRoute] route=raw-passthrough method=$verb url=$url " +
                "bodyKeys=[${bodyObject?.keys()?.asSequence()?.sorted()?.joinToString(",") ?: ""}] " +
                "headerOverrides=[${headers.keys.sorted().joinToString(",")}]",
        )

        val response = client.newCall(builder.build()).execute()
        response.use { resp ->
            RawPassthroughResult(
                data = resp.body?.bytes() ?: ByteArray(0),
                status = resp.code,
                contentType = resp.header("Content-Type"),
                url = url,
            )
        }
    }

    /**
     * [T-android-image-endpoint-mode] Generate an image via the OpenAI Images
     * API (`POST $basePath/images/generations`). Mirrors iOS
     * OpenAIProvider.generateImage. Used only by ModelUseOffloadHandler's
     * image-output routing for API-key OpenAI-compat instances — the Codex
     * OAuth gpt-image-2 path goes through the existing isCodexImageModel branch
     * and never reaches here.
     *
     * Request body: `{ model, prompt, n, size?, quality?, response_format:
     * "b64_json" }`. Some gateways (e.g. xAI) reject `response_format` — on a
     * 400 mentioning it, we retry once without the field (iOS parity).
     *
     * On a non-2xx response throws [mapHttpError]'s result. A route-missing
     * error (404 / "got chat completions response") surfaces as
     * LLMError.ProviderError whose message the handler matches with
     * looksLikeEndpointMissing() to drive the auto-mode fallback.
     */
    suspend fun generateImage(
        prompt: String,
        n: Int = 1,
        size: String? = null,
        quality: String? = null,
    ): LLMResponse = withContext(Dispatchers.IO) {
        val token = getToken()
        // [T-android-model-use-image-passthrough GH#62] Honor an explicit
        // endpoint-path override (non-standard providers); default otherwise.
        val imagePath = imagePathOverride?.takeIf { it.isNotBlank() } ?: "/images/generations"
        // [T-android-model-use-passthrough-mode] The absolute-path override wins
        // over the legacy relative imagePathOverride (which is joined after
        // basePath and can't escape base prefixes — iOS baseline p03).
        // [T-android-azure-openai] Azure image generation routes via the
        // deployments path + api-key header; falls back to basePath otherwise.
        val abs = absoluteEndpointOverride
        val url = when {
            abs != null && abs.startsWith("/") -> hostRootURL(abs) ?: "$basePath$imagePath"
            isAzure -> azureUrl(imagePath) ?: "$basePath$imagePath"
            else -> "$basePath$imagePath"
        }

        // [T-android-model-use-image-passthrough GH#62] When the user explicitly
        // supplies response_format, respect it and skip the b64_json auto-probe.
        val userSetResponseFormat = imageExtraBody.containsKey("response_format")
        var triedWithoutFormat = userSetResponseFormat
        while (true) {
            val body = JSONObject()
                .put("model", model.id)
                .put("prompt", prompt)
                .put("n", n)
            if (size != null) body.put("size", size)
            if (quality != null) body.put("quality", quality)
            if (!triedWithoutFormat) body.put("response_format", "b64_json")
            // [T-android-model-use-image-passthrough GH#62] Merge user-supplied
            // passthrough fields. User keys WIN over our defaults (they can
            // override prompt/size or add Seedream's `image`/`watermark`), but
            // `model` is force-kept to the resolved id afterward so a stray
            // override can't misroute the request.
            for ((k, v) in imageExtraBody) body.put(k, v ?: JSONObject.NULL)
            body.put("model", model.id)

            val bodyStr = body.toString()
            val jsonMediaType = "application/json".toMediaType()
            val bodyBytes = bodyStr.toByteArray(Charsets.UTF_8)
            val requestBody = object : okhttp3.RequestBody() {
                override fun contentType() = jsonMediaType
                override fun contentLength() = bodyBytes.size.toLong()
                override fun writeTo(sink: okio.BufferedSink) { sink.write(bodyBytes) }
            }
            val builder = Request.Builder()
                .url(url)
                .post(requestBody)
                .applyKeyAuth(token)
                .header("Content-Type", "application/json")
            for ((key, value) in extraHeaders) {
                builder.header(key, value)
            }
            // [T-android-model-use-image-passthrough GH#62] Per-call passthrough
            // headers, merged after the ctor extraHeaders so they can add/override.
            for ((key, value) in imageExtraHeaders) {
                builder.header(key, value)
            }
            builder.applyUserAgentOverride(customUserAgent)
            val request = builder.build()

            com.openminis.app.logging.AppLogger.info(
                "OpenAIProvider",
                "[ModelUseRoute] → images/generations url=$url model=${model.id} n=$n " +
                    "size=$size quality=$quality respFormat=${if (triedWithoutFormat) "<none>" else "b64_json"}",
            )

            // use { } rather than a close() call: reading the body can
            // throw, and then the close was skipped and the connection was
            // never returned to the pool.
            // Retry-After is read inside the block: once the response has
            // been closed it is gone, and the header is only there while it
            // is open.
            val (statusCode, responseBody, retryAfter) = client.newCall(request).execute().use { response ->
                Triple(response.code, response.body?.string() ?: "", response.header("Retry-After"))
            }

            // Some providers (xAI) don't support b64_json — retry without it once.
            if (!triedWithoutFormat && statusCode == 400 &&
                (responseBody.lowercase().contains("response_format") || responseBody.contains("b64_json"))
            ) {
                com.openminis.app.logging.AppLogger.info(
                    "OpenAIProvider",
                    "[ModelUseRoute] images/generations rejected b64_json — retrying without response_format",
                )
                triedWithoutFormat = true
                continue
            }

            if (statusCode !in 200..299) {
                com.openminis.app.logging.AppLogger.warning(
                    "OpenAIProvider",
                    "[ModelUseRoute] images/generations HTTP $statusCode body=${responseBody.take(300)}",
                )
                throw mapHttpError(statusCode, responseBody, retryAfter)
            }

            val json = try {
                JSONObject(responseBody)
            } catch (e: Exception) {
                throw LLMError.ProviderError("images/generations returned non-JSON body: ${e.message}")
            }
            return@withContext parseImageGenerationsResult(json)
        }
        @Suppress("UNREACHABLE_CODE")
        throw LLMError.ProviderError("images/generations: unreachable")
    }

    /**
     * Parse the `/images/generations` response into an [LLMResponse] carrying
     * the decoded image bytes as [LLMMediaAttachment]s. Supports `b64_json`
     * (inline) and `url` (downloaded) item shapes. Mirrors iOS
     * parseImageGenerationsResult. When the body has no `data` array but DOES
     * carry `choices`, a proxy silently rerouted us to chat completions — throw
     * a route-missing error so auto-mode falls back instead of caching the
     * wrong endpoint.
     */
    private fun parseImageGenerationsResult(json: JSONObject): LLMResponse {
        val dataArray = json.optJSONArray("data")
        if (dataArray == null) {
            if (json.has("choices")) {
                throw LLMError.ProviderError(
                    "[404] /images/generations not supported (got chat completions response)",
                )
            }
            return LLMResponse("", "end_turn", null, emptyList())
        }

        val attachments = mutableListOf<LLMMediaAttachment>()
        val revisedPrompts = mutableListOf<String>()
        for (i in 0 until dataArray.length()) {
            val item = dataArray.optJSONObject(i) ?: continue
            val hintMime = item.safeOptString("mime_type", "").ifEmpty { null } // xAI extension
            val b64 = item.safeOptString("b64_json", "")
            if (b64.isNotEmpty()) {
                val bytes = try {
                    Base64.decode(b64, Base64.DEFAULT)
                } catch (e: IllegalArgumentException) {
                    com.openminis.app.logging.AppLogger.warning(
                        "OpenAIProvider",
                        "[ModelUseRoute] images/generations b64 decode failed: ${e.message}",
                    )
                    continue
                }
                val mime = hintMime ?: detectImageMime(bytes)
                attachments.add(LLMMediaAttachment(LLMMediaAttachment.MediaType.IMAGE, mime, bytes))
            } else {
                val urlStr = item.safeOptString("url", "")
                if (urlStr.isNotEmpty()) {
                    try {
                        val dlReq = Request.Builder().url(urlStr).get().build()
                        val (dlBytes, ctMime) = client.newCall(dlReq).execute().use { dlResp ->
                            dlResp.body?.bytes() to dlResp.header("Content-Type")
                        }
                        if (dlBytes != null && dlBytes.isNotEmpty()) {
                            val mime = hintMime ?: ctMime ?: detectImageMime(dlBytes)
                            attachments.add(LLMMediaAttachment(LLMMediaAttachment.MediaType.IMAGE, mime, dlBytes))
                        }
                    } catch (e: Exception) {
                        com.openminis.app.logging.AppLogger.warning(
                            "OpenAIProvider",
                            "[ModelUseRoute] failed to download image from $urlStr: ${e.message}",
                        )
                    }
                }
            }
            val revised = item.safeOptString("revised_prompt", "")
            if (revised.isNotEmpty()) revisedPrompts.add(revised)
        }

        val text = revisedPrompts.joinToString("\n")
        return LLMResponse(text, "end_turn", null, attachments)
    }

    /**
     * [W3-D1-body] The chat/completions body plus this request's native-render
     * inputs. [stats] is null when the `body_native` gate is off (or the native
     * library is absent) — then [encoded] is null too and the caller must not
     * touch the native path at all.
     */
    private class BuiltRequestBody(
        val json: JSONObject,
        val stats: BodyNative.Stats?,
        val encoded: BodyNative.Encoded?,
    )

    private fun buildRequestBody(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        stream: Boolean,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition> = emptyList(),
        thinkingLevel: ThinkingLevel = ThinkingLevel.OFF,
    ): BuiltRequestBody {
        // [W3-D1-body] Null unless files/body_native says shadow|on and
        // libminiscore is loaded — every native branch below is skipped then.
        val bodyStats = BodyNative.newStats()
        // [T-request-byte-budget] Final size gate at the provider boundary.
        // A tool-heavy session accumulates large file_read / grep / shell
        // tool_results in history; ImageBudget already caps image bytes here,
        // but nothing capped TEXT — measured live, that pushed bodies to 1.28 MB
        // and strict relays rejected them with a misleading
        // `sensitive_words_detected` code. Elide OLD, large tool_results (id
        // preserved, content → a short re-fetchable placeholder) until the body
        // fits, while the freshest working turns are always sent verbatim. The
        // full output stays in agentHistory (and on disk when offloaded), so
        // nothing is lost — the model can file_read it back.
        // [T-overhead-visible] Everything riding in the SAME body but outside
        // message parts must count against the ceiling: system prompt, tool
        // schemas, legacy top-level imageParts. A 60 KB system prompt made the
        // "fits" verdict a lie before this existed.
        val overhead = com.openminis.app.data.RequestBudget.estimateOverheadBytes(
            systemPrompt = systemPrompt,
            // [Э4-round-cost] Serialized once per distinct tool list —
            // ToolWireCache, not per round.
            toolsJsonBytes = ToolWireCache.wire(tools).totalBytes,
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
                "OpenAIProvider",
                "[RequestBudget] elided ${budgeted.elidedToolResultCount} oversize tool_result(s) + " +
                    "${budgeted.elidedImageCount} old image(s): " +
                    "${budgeted.bytesBefore}B + ${overhead}B overhead → ${budgeted.bytesAfter}B + overhead " +
                    "(ceiling ${com.openminis.app.data.RequestBudget.DEFAULT_MAX_BODY_BYTES}B)",
            )
        }
        // [T-image-bytes-visible] Still over after elision → the weight is in
        // the FRESHEST images (current-turn screenshots), which elision must
        // not touch. Compress them down the ImageBudget ladder instead — a
        // 1.3 MB body of 3 screenshots becomes a few hundred KB without
        // losing the model's ability to see them.
        val budgetedMessages = if (budgeted.totalAfter > com.openminis.app.data.RequestBudget.DEFAULT_MAX_BODY_BYTES) {
            ImageBudget.compressHistoryImagesUnderBudget(budgeted.messages)
        } else {
            budgeted.messages
        }
        // T264: cross-provider image sanitization, mirrors iOS
        // OpenAIAgentProvider.swift:744-768 / 900-918. When the target model
        // doesn't declare "image" in inputModalities (e.g. DeepSeek V4 after
        // user sent image to GPT-5.5 then switched provider), serialize a
        // text placeholder instead of an image_url block — otherwise the
        // server returns "400 unknown variant `image_url`". Decided once
        // here so the structured-contentParts loop and the legacy
        // imageParts loop below stay consistent.
        val supportsImages = "image" in (model.inputModalities ?: emptyList())
        val body = JSONObject()
        body.put("model", model.id)
        if (isOpenRouter) {
            body.put("max_tokens", maxTokens)
        } else {
            body.put("max_completion_tokens", maxTokens)
        }
        body.put("stream", stream)

        if (temperature != null) {
            body.put("temperature", temperature)
        }

        if (stream && !isOpenRouter) {
            body.put("stream_options", JSONObject().put("include_usage", true))
        }

        // Provider-specific thinking params. We always call this — some
        // models (e.g. DeepSeek V4) reason by default and need an explicit
        // `disabled` signal when the user toggles thinking off.
        injectThinkingParams(body, thinkingLevel, maxTokens)

        // Tools
        if (tools.isNotEmpty()) {
            // [Э4-round-cost] Shared read-only cached array — serialized once
            // per distinct tool list, reused across rounds.
            body.put("tools", ToolWireCache.wire(tools).schemas)
            body.put("tool_choice", "auto")
        }

        val messagesArray = JSONArray()
        if (systemPrompt != null) {
            messagesArray.put(JSONObject().apply {
                put("role", "system")
                put("content", systemPrompt)
            })
        }

        // Mirror iOS OpenAIAgentProvider.flattenChatCompletionsMessages —
        // echo reasoning_content on prior assistant turns when:
        //   - user requested thinking this turn, OR the model always reasons (forced); AND
        //   - the model isn't explicitly known to reject reasoning.
        // Prevents 400s from Kimi / DeepSeek / GLM / QwQ that reject
        // multi-turn history missing reasoning_content once thinking is on.
        val modelAlwaysReasons = model.supportsReasoning == true
        val modelMayReason = model.supportsReasoning ?: true
        val includeReasoning = (thinkingLevel.isEnabled || modelAlwaysReasons) && modelMayReason
        val echoReasoning = includeReasoning
        // T-mimo-reasoning-echo-34671: Mimo V2.5 returns 400 Param Incorrect on
        // multi-turn tool-call history when any prior assistant turn (especially
        // a tool_calls-bearing one) omits `reasoning_content`. Mimo's docs say
        // the field MUST be present (empty string OK) whenever thinking is on
        // and a tool call is in history. We drop the previous interleaved-only
        // gate and always emit reasoning_content (possibly "") whenever the
        // echo gate (includeReasoning) is true. OpenAI o-series ignores
        // unknown message-level `reasoning_content` so this stays harmless
        // there; non-reasoning models gate this off via includeReasoning=false.
        val placeholderAllowed = includeReasoning

        val lastUserIndex = budgetedMessages.indexOfLast { it.role == LLMMessage.Role.USER }
        for ((index, msg) in budgetedMessages.withIndex()) {
            if (msg.contentParts.isNotEmpty()) {
                // Structured content parts
                when {
                    // Assistant with tool_use → emit assistant message with tool_calls
                    msg.role == LLMMessage.Role.ASSISTANT -> {
                        val obj = JSONObject()
                        obj.put("role", "assistant")
                        if (echoReasoning) {
                            val rc = msg.reasoningContent
                            if (rc != null) {
                                // Round-trip exactly what the server emitted,
                                // including empty strings. DeepSeek V4 emits
                                // `reasoning_content: ""` on non-thinking turns
                                // and accepts the same shape on input — the empty
                                // value is the field-presence guarantee that
                                // prevents 400s once thinking is on.
                                obj.put("reasoning_content", rc)
                            } else if (placeholderAllowed) {
                                // No captured reasoning for this turn (e.g. fallback
                                // to a non-thinking model, or message persisted before
                                // thinking was enabled). Send "" rather than a synthetic
                                // marker: prior placeholders ("[no prior reasoning]",
                                // T249; single space, T257) were in-context-learned by
                                // DeepSeek V4 and echoed back as the model's own
                                // reasoning. Empty string satisfies the field-presence
                                // check with no learnable pattern.
                                obj.put("reasoning_content", "")
                            }
                        }
                        val textParts = msg.contentParts.filterIsInstance<AgentContentPart.Text>()
                        if (textParts.isNotEmpty()) {
                            obj.put("content", textParts.joinToString("") { it.text })
                        }
                        val toolUseParts = msg.contentParts.filterIsInstance<AgentContentPart.ToolUse>()
                        if (toolUseParts.isNotEmpty()) {
                            val toolCallsArr = JSONArray()
                            for (tu in toolUseParts) {
                                toolCallsArr.put(JSONObject().apply {
                                    put("id", capChatToolCallId(tu.id))
                                    put("type", "function")
                                    put("function", JSONObject().apply {
                                        put("name", tu.name)
                                        put("arguments", tu.input.toString())
                                    })
                                })
                            }
                            obj.put("tool_calls", toolCallsArr)
                        }
                        messagesArray.put(obj)
                    }
                    // User with tool_results → emit separate tool messages
                    msg.role == LLMMessage.Role.USER -> {
                        val toolResults = msg.contentParts.filterIsInstance<AgentContentPart.ToolResult>()
                        val textParts = msg.contentParts.filterIsInstance<AgentContentPart.Text>()
                        val imageParts = msg.contentParts.filterIsInstance<AgentContentPart.ImageData>()

                        for (tr in toolResults) {
                            messagesArray.put(JSONObject().apply {
                                put("role", "tool")
                                put("tool_call_id", capChatToolCallId(tr.id))
                                // [T-kimi-tool-name] litellm Hosted-vLLM
                                // (Kimi K3 via e-infra) 400s any tool message
                                // that carries only tool_call_id:
                                //   "need a resolvable tool name: carry
                                //   `tool`/`name`, or match a preceding
                                //   assistant tool_call by order."
                                // Order-matching is fragile here — a compact
                                // boundary or cross-model fallback can leave a
                                // tool result whose assistant tool_call was
                                // elided upstream. The ToolResult part always
                                // knows the function name; emit it (OpenAI
                                // tool-message schema allows `name`, every
                                // lenient provider ignores it, and the strict
                                // vLLM adapter now resolves it).
                                if (tr.name.isNotBlank()) put("name", tr.name)
                                put("content", tr.content)
                            })
                        }
                        // T132: emit text + image_url parts as a structured user
                        // message. The previous structured-contentParts branch
                        // dropped AgentContentPart.ImageData entirely — only the
                        // legacy non-contentParts path knew how to encode images,
                        // and that path is unreachable once contentParts is
                        // populated (which is always now). Mirrors iOS
                        // OpenAIAgentProvider.swift L732-738.
                        val hasImages = imageParts.isNotEmpty()
                        if (hasImages || textParts.isNotEmpty()) {
                            if (hasImages) {
                                val contentArray = JSONArray()
                                // Walk contentParts in original order so the
                                // [attached image: …] text caption that
                                // precedes each ImageData part stays adjacent
                                // to the right image, matching iOS.
                                for (part in msg.contentParts) {
                                    when (part) {
                                        is AgentContentPart.Text -> {
                                            if (part.text.isNotEmpty()) {
                                                contentArray.put(JSONObject().apply {
                                                    put("type", "text")
                                                    put("text", part.text)
                                                })
                                            }
                                        }
                                        is AgentContentPart.ImageData -> {
                                            if (supportsImages) {
                                                // T-imgsize: backstop — re-encode oversize
                                                // history image bytes before base64-inlining.
                                                // [W1-image-memo] compress+base64 memoized per image bytes
                                                // (identity) — the ladder + ~800KB String re-ran per round.
                                                val (safeMime, b64) = com.openminis.app.provider.ImageBudget.wire(part.data, part.mimeType)
                                                contentArray.put(JSONObject().apply {
                                                    put("type", "image_url")
                                                    put("image_url", JSONObject().apply {
                                                        put("url", "data:$safeMime;base64,$b64")
                                                    })
                                                })
                                            } else {
                                                // T264: target model has no vision modality
                                                // — emit text placeholder (iOS-parity literal).
                                                contentArray.put(JSONObject().apply {
                                                    put("type", "text")
                                                    put("text", "[Image attached but this model does not support vision input]")
                                                })
                                            }
                                        }
                                        else -> Unit  // ToolUse/ToolResult never appear on user role here
                                    }
                                }
                                messagesArray.put(JSONObject().apply {
                                    put("role", "user")
                                    put("content", contentArray)
                                })
                            } else {
                                messagesArray.put(JSONObject().apply {
                                    put("role", "user")
                                    put("content", textParts.joinToString("") { it.text })
                                })
                            }
                        }
                    }
                }
            } else {
                // Legacy: plain text messages
                val obj = JSONObject()
                obj.put("role", msg.role.value)

                if (echoReasoning && msg.role == LLMMessage.Role.ASSISTANT) {
                    val rc = msg.reasoningContent
                    if (rc != null) {
                        // Round-trip exactly what the server emitted (including "").
                        // See structured-content branch above for the full rationale.
                        obj.put("reasoning_content", rc)
                    } else if (placeholderAllowed) {
                        // No captured reasoning — empty string satisfies the field-
                        // presence check without giving DeepSeek V4 a learnable
                        // marker to imitate (T249 / T257 history).
                        obj.put("reasoning_content", "")
                    }
                }

                val attachTopLevelImages =
                    index == lastUserIndex && msg.role == LLMMessage.Role.USER && imageParts.isNotEmpty()
                if (attachTopLevelImages || msg.audioParts.isNotEmpty()) {
                    val contentArray = JSONArray()
                    if (attachTopLevelImages) {
                        for (part in imageParts) {
                            if (supportsImages) {
                                // T-imgsize: provider-boundary backstop.
                                // [W1-image-memo] memoized per image bytes (identity).
                                val (safeMime, b64) = com.openminis.app.provider.ImageBudget.wire(part.data, part.mimeType)
                                val imageUrl = JSONObject()
                                imageUrl.put("url", "data:$safeMime;base64,$b64")
                                contentArray.put(JSONObject().apply {
                                    put("type", "image_url")
                                    put("image_url", imageUrl)
                                })
                            } else {
                                // T264: target model has no vision modality —
                                // emit text placeholder (iOS-parity literal).
                                contentArray.put(JSONObject().apply {
                                    put("type", "text")
                                    put("text", "[Image attached but this model does not support vision input]")
                                })
                            }
                        }
                    }
                    // [GH#67] Official Chat Completions audio-input shape,
                    // forwarded verbatim (modality is gated at the call site).
                    for (audio in msg.audioParts) {
                        contentArray.put(JSONObject().apply {
                            put("type", "input_audio")
                            put("input_audio", JSONObject().apply {
                                put("data", audio.base64Data)
                                put("format", audio.format)
                            })
                        })
                    }
                    // Preserve the pre-GH#67 image-path behavior (text part
                    // always present); for audio-only messages skip an empty
                    // text block some servers reject.
                    if (attachTopLevelImages || msg.content.isNotEmpty()) {
                        contentArray.put(JSONObject().apply {
                            put("type", "text")
                            put("text", msg.content)
                        })
                    }
                    obj.put("content", contentArray)
                } else {
                    obj.put("content", msg.content)
                }

                messagesArray.put(obj)
            }
        }
        // [T-dedupe-toolcallid follow-up] Cross-message defense-in-depth:
        // rename any tool_call_id that collides with one already seen
        // elsewhere in this request. 9421990 covers the stream-time
        // collision; historical messages reloaded from the DB — or
        // messages produced by a different provider before the user
        // switched — bypass that pass, and DeepSeek (plus several
        // OpenAI-compat gateways) reject the assembled request with
        // "Duplicate value for tool_call_id ... in message[N]" whenever
        // any id repeats across the full messages array.
        globallyDedupeToolCallIds(messagesArray)
        // [W3-D1-body] Snapshot the header as org.json would serialize it —
        // WITHOUT `messages` — and hand the record writer the same inputs the
        // loop above used. The snapshot is what makes the native body
        // `{header + native messages}` byte-comparable with `body.toString()`:
        // org.json emits members in insertion order and `messages` is last.
        // Passthrough merge (below) can append keys after `messages`, so it
        // (and only it) disables the native path for the request.
        var bodyEncoded: BodyNative.Encoded? = null
        if (bodyStats != null &&
            !BodyNative.passthroughApplies(chatExtraBody, isOAuth, forceChatCompletions)
        ) {
            val headerJson = body.toString()
            val headerMembers = if (headerJson.length >= 2) {
                headerJson.substring(1, headerJson.length - 1)
            } else {
                ""
            }
            bodyEncoded = BodyNative.encode(
                messages = budgetedMessages,
                systemPrompt = systemPrompt,
                headerMembers = headerMembers,
                echoReasoning = echoReasoning,
                placeholderAllowed = placeholderAllowed,
                supportsImages = supportsImages,
                legacyImagePartsNonEmpty = imageParts.isNotEmpty(),
                capId = ::capChatToolCallId,
                wireImage = { data, mime ->
                    val wire = com.openminis.app.provider.ImageBudget.wire(data, mime)
                    wire.mime to wire.base64
                },
            )
        }
        body.put("messages", messagesArray)

        // [T-android-model-use-passthrough-mode GH#72] Merge user-supplied extra
        // body fields verbatim (no OpenAI→native conversion — callers own the
        // shape). User keys win over our defaults, but `model` is force-kept so a
        // stray override can't misroute. Mirrors generateImage's merge + iOS.
        mergeChatExtraBody(body)

        return BuiltRequestBody(body, bodyStats, bodyEncoded)
    }

    /**
     * [T-android-model-use-passthrough-mode GH#72] Shared verbatim merge of
     * [chatExtraBody] into a request body, applied by BOTH the chat/completions
     * and responses builders so no endpoint can forget the passthrough. User
     * keys overwrite; `model` is force-restored last. Skipped for Codex OAuth
     * (its body is part of the client fingerprint and must stay untouched).
     */
    private fun mergeChatExtraBody(body: JSONObject) {
        if (chatExtraBody.isEmpty()) return
        if (isOAuth && !forceChatCompletions) return  // Codex OAuth exemption
        for ((k, v) in chatExtraBody) body.put(k, v ?: JSONObject.NULL)
        body.put("model", model.id)
    }

    /**
     * Walk every assistant.tool_calls entry and every role:"tool"
     * tool_call_id in order, renaming any duplicate id to `{id}-{N}`.
     * The first occurrence keeps the raw id; subsequent collisions get
     * a numeric suffix starting at 2. Renames propagate to each pair's
     * matching role:"tool" reply by remembering the latest rename per
     * raw id (the reply is required to immediately follow its claiming
     * assistant tool_calls on this provider).
     */
    private fun globallyDedupeToolCallIds(messagesArray: JSONArray) {
        // raw id → max suffix already issued (0 = unused, 1 = raw kept,
        // 2+ = renamed copies).
        val seen = HashMap<String, Int>()
        // raw id → latest renamed id, so the next role:"tool" reply
        // claiming this raw id can pick up the same rewrite.
        val renameForPendingResults = HashMap<String, String>()
        var renamedCount = 0
        val n = messagesArray.length()
        for (i in 0 until n) {
            val msg = messagesArray.optJSONObject(i) ?: continue
            val role = msg.optString("role")
            when (role) {
                "assistant" -> {
                    val toolCalls = msg.optJSONArray("tool_calls") ?: continue
                    for (j in 0 until toolCalls.length()) {
                        val call = toolCalls.optJSONObject(j) ?: continue
                        val rawId = call.optString("id", "")
                        if (rawId.isEmpty()) continue
                        val used = seen[rawId] ?: 0
                        val renamedId: String
                        if (used == 0) {
                            renamedId = rawId
                            seen[rawId] = 1
                        } else {
                            val next = used + 1
                            renamedId = "$rawId-$next"
                            seen[rawId] = next
                            renamedCount += 1
                            call.put("id", renamedId)
                        }
                        renameForPendingResults[rawId] = renamedId
                    }
                }
                "tool" -> {
                    val rawId = msg.optString("tool_call_id", "")
                    if (rawId.isEmpty()) continue
                    val renamedId = renameForPendingResults[rawId] ?: continue
                    if (renamedId != rawId) {
                        msg.put("tool_call_id", renamedId)
                    }
                }
            }
        }
        if (renamedCount > 0) {
            android.util.Log.w("OpenAIProvider", "[dedupe-tool-call-id] renamed $renamedCount duplicate tool_call_id(s) across messages — likely DB-loaded history or cross-provider switch")
        }
    }

    /**
     * T302: takes the pre-serialized body string instead of the JSONObject so
     * the caller can serialize once and reuse the result for the debug log,
     * the OAuth byte build, and the OkHttp RequestBody. Per-call peak heap
     * dropped by ~2× the body size (often tens of MB on long agent loops).
     */
    private suspend fun buildRequest(bodyStr: String): Request {
        val token = getToken()

        if (isOAuth && !forceChatCompletions) {
            // Codex OAuth — use ChatGPT backend Responses API
            // Use MediaType without charset — ChatGPT backend rejects "application/json; charset=utf-8"
            val jsonMediaType = "application/json".toMediaType()
            val bodyBytes = bodyStr.toByteArray(Charsets.UTF_8)
            val requestBody = object : okhttp3.RequestBody() {
                override fun contentType() = jsonMediaType
                override fun contentLength() = bodyBytes.size.toLong()
                override fun writeTo(sink: okio.BufferedSink) { sink.write(bodyBytes) }
            }
            val builder = Request.Builder()
                .url("https://chatgpt.com/backend-api/codex/responses")
                .post(requestBody)
                .header("Authorization", "Bearer $token")
                .header("Version", CODEX_CLIENT_VERSION)
                .header("Openai-Beta", "responses=experimental")
                .header("User-Agent", "codex_cli_rs/$CODEX_CLIENT_VERSION (Android; arm64)")
                .header("Originator", "codex_cli_rs")
            codexAccountId?.let { builder.header("Chatgpt-Account-Id", it) }
            // [T-provider-custom-user-agent] Applied last so a non-blank
            // override wins over the Codex default UA. In practice null on
            // this OAuth path (the UI only exposes it for custom-base
            // instances), so this is a no-op there.
            // [T-android-default-ua] `defaultUserAgent = null` — keep the
            // codex_cli_rs fingerprint set above when no per-provider
            // override is configured. We must NOT fall back to the branded
            // Minis UA here: the ChatGPT OAuth backend validates the
            // client identity against this header.
            builder.applyUserAgentOverride(customUserAgent, defaultUserAgent = null)
            return builder.build()
        }

        val endpointPath = if (useResponsesAPI) "/responses" else "/chat/completions"
        // [T-android-azure-openai] Azure routes via the deployments path and
        // auths with the api-key header. azureUrl() returns null when not in
        // Azure mode / no base, so the standard basePath join stays the default.
        // [T-android-model-use-passthrough-mode] endpointURL() honors an
        // absolute-path override ("/...") that replaces the whole path on the
        // provider host; otherwise Azure/basePath as before.
        val requestUrl = when {
            absoluteEndpointOverride?.startsWith("/") == true -> endpointURL(endpointPath)
            isAzure -> azureUrl(endpointPath) ?: "$basePath$endpointPath"
            else -> "$basePath$endpointPath"
        }
        // T-responses-include: match iOS bare `application/json` Content-Type
        // by using a custom RequestBody (same workaround the OAuth branch
        // above already does). OkHttp's `String.toRequestBody(MediaType)`
        // helper attaches the MediaType to the body and several proxies/
        // backends end up seeing `application/json; charset=utf-8`. iOS sends
        // bare `application/json`; some third-party Responses-API proxies are
        // stricter and reject the charset suffix.
        val jsonMediaType = "application/json".toMediaType()
        val bodyBytes = bodyStr.toByteArray(Charsets.UTF_8)
        val requestBody = object : okhttp3.RequestBody() {
            override fun contentType() = jsonMediaType
            override fun contentLength() = bodyBytes.size.toLong()
            override fun writeTo(sink: okio.BufferedSink) { sink.write(bodyBytes) }
        }
        val builder = Request.Builder()
            .url(requestUrl)
            .post(requestBody)
            .applyKeyAuth(token)
            .header("Content-Type", "application/json")
        for ((key, value) in extraHeaders) {
            builder.header(key, value)
        }
        // [T-android-model-use-passthrough-mode] Per-call chat header overrides,
        // applied AFTER the ctor extraHeaders → same-name REPLACE over any
        // default (incl. Authorization/Content-Type). Empty on normal calls.
        for ((key, value) in chatExtraHeaders) {
            builder.header(key, value)
        }
        // [T-provider-custom-user-agent] Covers both chat/completions and
        // /responses (this builder serves both). Applied after extraHeaders
        // so the per-provider override wins. null/blank → default UA.
        builder.applyUserAgentOverride(customUserAgent)
        return builder.build()
    }

    private fun parseChatCompletionsUsage(usage: JSONObject): LLMUsage {
        val promptTokens = usage.optInt("prompt_tokens", 0)
        // DeepSeek reports cache hits at `usage.prompt_cache_hit_tokens` instead
        // of the OpenAI-native `prompt_tokens_details.cached_tokens`. Mirrors
        // iOS OpenAIProvider.swift:629-630. Without this fallback, DeepSeek V4
        // looked like it never cached even when it did, masking T122's win.
        val cacheRead = usage.optJSONObject("prompt_tokens_details")
            ?.optInt("cached_tokens")?.takeIf { it > 0 }
            ?: usage.optInt("prompt_cache_hit_tokens", 0).takeIf { it > 0 }
        // OpenAI/DeepSeek `prompt_tokens` is the FULL input (cached + fresh), so
        // subtract the cached portion to keep `inputTokens` meaning fresh-only —
        // matching the Anthropic convention. Otherwise the cached tokens are
        // counted twice in `input + cacheRead` (deflates the cache-hit rate;
        // DeepSeek 99% hit showed as ~48%). Guard: only subtract when it stays
        // non-negative; no cache field (cacheRead == null) → unchanged.
        // latestContextTokens stays the full prompt (that IS the context size).
        val freshInput = cacheRead?.let { (promptTokens - it).takeIf { d -> d >= 0 } } ?: promptTokens
        return LLMUsage(
            inputTokens = freshInput,
            outputTokens = usage.optInt("completion_tokens", 0),
            cacheReadInputTokens = cacheRead,
            latestContextTokens = promptTokens,
        )
    }

    /**
     * Inject provider-specific thinking parameters into the request body.
     * - OpenRouter: `reasoning: {effort: ...}` (omitted when off so
     *   forced-reasoning models keep their default)
     * - OpenAI o-series / GPT-5.x: `reasoning_effort: ...` (off → skip)
     * - Qwen3 (DashScope): `enable_thinking: true/false, thinking_budget: N`
     *   — Qwen3 thinks by default, so OFF needs an explicit disable.
     * - DeepSeek V4 (deepseek-v4-flash / deepseek-v4-pro): `thinking` object —
     *   V4 thinks by default and rejects requests without an explicit toggle
     *   when reasoning_content is missing. Distinct from deepseek-reasoner /
     *   deepseek-chat which keep the no-params path below.
     * - DeepSeek (pre-V4) / GLM / Kimi / MiniMax: no params (model decides).
     */
    /**
     * [T-android-xhigh-effort-clamp] Clamp the reasoning-effort string for
     * model families whose backend only accepts low/medium/high and 400/422 on
     * our `xhigh` tier: MiMo-2.5/Pro and Agnes. For these, `xhigh` → `high`;
     * every other value passes through untouched, and every other model is
     * unaffected. Applied at the single point where each branch would emit an
     * effort string (Chat Completions reasoning_effort / reasoning.effort AND
     * the Responses API reasoning.effort) so no branch can leak a raw xhigh.
     * lowercase-contains match, mirroring the T-reasoning-effort-fallback keys.
     */
    private fun clampEffortForModel(effort: String): String {
        val lid = model.id.lowercase()
        // [T-fallback-thinking-preclamp] Match the FAMILY substring, not one
        // spelling: catalog docs say "MiMo-2.5" but the live API returns
        // "mimo-v2.5" / "mimo-v2.5-pro", which the old "mimo-2.5" match missed
        // (mirrors iOS 72968c4f).
        return if (effort == "xhigh" && (lid.contains("mimo") || lid.contains("agnes"))) "high" else effort
    }

    private fun injectThinkingParams(body: JSONObject, level: ThinkingLevel, maxTokens: Int) {
        // [T-android-thinking-level-arch] `level` is already clamped to the model
        // ceiling by LLMProvider.streamMessage/sendMessage — do NOT re-clamp.
        val lid = model.id.lowercase()

        if (isOpenRouter) {
            if (!level.isEnabled) return
            val effort = clampEffortForModel(when (level) {
                ThinkingLevel.LOW -> "low"
                ThinkingLevel.MEDIUM -> "medium"
                ThinkingLevel.HIGH -> "high"
                // [T-thinking-level-5] MAX → "max" — the only effort above
                // "high", and only for models whose catalog ceiling allows it.
                ThinkingLevel.MAX -> "max"
                ThinkingLevel.OFF -> return
            })
            body.put("reasoning", JSONObject().put("effort", effort))
            return
        }

        // DeepSeek V4 — explicit thinking toggle required (mirrors iOS
        // OpenAIAgentProvider.injectThinkingParams). High/xhigh map to
        // "max", everything else lands on "high".
        // [T-unified-reasoning-effort] On Volcengine Ark / Azure, deepseek-v4
        // is controlled by the platform's uniform `reasoning_effort` field, NOT
        // the vendor-native `thinking:{}` object — sending the latter leaves
        // thinking uncontrolled. Skip this branch there and fall through to the
        // generic reasoning_effort path below (mirrors iOS ba055121).
        if (lid.contains("deepseek-v4") && !usesUnifiedReasoningEffort) {
            if (level.isEnabled) {
                val effort = when (level) {
                    // [T-thinking-level-5] DeepSeek V4 tops out at "max";
                    // every high-and-above tier collapses onto it.
                    ThinkingLevel.HIGH, ThinkingLevel.MAX -> "max"
                    else -> "high"
                }
                body.put("thinking", JSONObject().apply {
                    put("type", "enabled")
                    put("reasoning_effort", effort)
                })
                com.openminis.app.logging.AppLogger.info(
                    "OpenAIProvider",
                    "DeepSeek V4 thinking enabled (level=${level.name} → effort=$effort) on $lid"
                )
            } else {
                body.put("thinking", JSONObject().put("type", "disabled"))
                com.openminis.app.logging.AppLogger.info(
                    "OpenAIProvider",
                    "DeepSeek V4 thinking disabled on $lid"
                )
            }
            return
        }

        // [T-thinking-off-explicit] Thinking OFF on a reasoning-capable model:
        // send the ALLOWLISTED explicit off tier instead of omitting the field —
        // omission lets the vendor default kick in (Ark defaults to thinking ON).
        // Vendors outside the allowlist keep the historical omission. MiMo/Agnes
        // are exempt as defense in depth: their backends validate
        // reasoning_effort against a STRICT low/medium/high enum and reject the
        // whole request on "none"/"minimal" (mirrors iOS ff60c818 + c5efeb1e).
        if (!level.isEnabled) {
            val offEffort = explicitOffEffort() ?: return
            if (lid.contains("mimo") || lid.contains("agnes")) return
            when {
                lid.startsWith("o") || lid.startsWith("gpt-5") ->
                    body.put("reasoning_effort", offEffort)
                // Qwen/DashScope keep their native enable_thinking mechanism —
                // never route them through reasoning_effort.
                lid.contains("qwen") || isDashScope -> return
                lid.contains("deepseek") || lid.contains("glm") ||
                    lid.contains("kimi") || lid.contains("minimax") -> {
                    // Native self-reasoning families: only the unified-effort
                    // gateways (Ark/Azure) understand an off tier for them.
                    if (usesUnifiedReasoningEffort) body.put("reasoning_effort", offEffort)
                }
                model.supportsReasoning != false ->
                    body.put("reasoning_effort", offEffort)
            }
            return
        }

        // [T-android-xhigh-effort-clamp] Clamp once here so BOTH the o-series/
        // gpt-5 branch and the generic reasoning_effort fallback below emit a
        // backend-accepted value for MiMo/Agnes (xhigh → high).
        val effortStr = clampEffortForModel(when (level) {
            ThinkingLevel.LOW -> "low"
            ThinkingLevel.MEDIUM -> "medium"
            ThinkingLevel.HIGH -> "high"
            // [T-thinking-level-5] MAX → "max" — the only effort above "high".
            ThinkingLevel.MAX -> "max"
            ThinkingLevel.OFF -> return
        })

        when {
            lid.startsWith("o") || lid.startsWith("gpt-5") -> {
                body.put("reasoning_effort", effortStr)
            }
            // [T-dashscope-nonqwen-thinking-budget-400] Qwen3's
            // enable_thinking/thinking_budget pair is a QWEN-family contract —
            // DashScope re-hosts other families (glm-5.3 via OpenAI 36
            // proved it live: 400 "Parameter thinking_budget is not
            // supported"). Gate on the model id, not the endpoint: qwen
            // anywhere gets the budget path; non-qwen models on DashScope
            // (glm/kimi/deepseek) fall through to their native no-param
            // branch below — DashScope rejects their thinking params too.
            lid.contains("qwen") -> {
                var budget = when (level) {
                    ThinkingLevel.LOW -> 4096
                    ThinkingLevel.MEDIUM -> 16384
                    ThinkingLevel.HIGH -> 32768
                    // [T-thinking-level-5] Budget mode is "higher is better,
                    // capped to maxTokens" — MAX reuses the ceiling.
                    ThinkingLevel.MAX -> 65536
                    ThinkingLevel.OFF -> 0
                }
                // [T-android-qwen3-thinking-budget-max-tokens-constraint] (issue #35, #641)
                // DashScope/Bailian enforces a STRICT `thinking_budget <
                // max_completion_tokens` and 400s otherwise — equal values are
                // rejected too ("[16384] must be greater than [16384]"). Our
                // budget ladder is independent of maxTokens, so xhigh=65536 vs a
                // 64000 max, or medium=16384 vs a 16384 max, both violate it.
                // Clamp strictly below max_completion_tokens (== maxTokens) with a
                // margin for the answer after thinking. The margin and ceiling are
                // computed relative to maxTokens (which varies per qwen model —
                // 64000, 16384, …), never a hardcoded threshold, and the ceiling
                // is forced to at least maxTokens-1 so a tiny maxTokens can't leave
                // the budget >= max. maxTokens<=0 means "not provided" (e.g. the
                // title-gen reference) — skip the clamp then. Mirrors iOS #640.
                if (budget > 0 && maxTokens > 0) {
                    val margin = maxOf(2048, maxTokens / 8)
                    // Stay strictly below max; never let the ceiling collapse to
                    // <=0 when maxTokens is small — fall back to maxTokens-1.
                    val ceiling = maxOf(1, minOf(maxTokens - margin, maxTokens - 1))
                    if (budget >= ceiling) {
                        budget = ceiling
                    }
                }
                body.put("enable_thinking", true)
                if (budget > 0) body.put("thinking_budget", budget)
                body.put("extra_body", JSONObject().apply {
                    put("enable_thinking", true)
                    if (budget > 0) put("thinking_budget", budget)
                })
            }
            // DeepSeek, GLM, Kimi, MiniMax — no params needed, model always reasons.
            // [T-unified-reasoning-effort] EXCEPTION: on Volcengine Ark / Azure
            // these families are re-hosted behind a uniform OpenAI surface that
            // controls thinking ONLY via `reasoning_effort` — omitting it there
            // means the gateway applies its own default and the user's level is
            // ignored. Fall through to the generic reasoning_effort branch below
            // in that case; keep the native skip for direct vendor endpoints.
            (lid.contains("deepseek") || lid.contains("glm") ||
                lid.contains("kimi") || lid.contains("minimax")) &&
                !usesUnifiedReasoningEffort -> {}
            // [T-reasoning-effort-fallback] Generic fallback for OpenAI-compatible
            // third-party reasoning models whose IDs match none of the branches
            // above (e.g. Volcano/Ark "seed" models): inject the standard Chat
            // Completions `reasoning_effort` field (mirrors iOS
            // OpenAIAgentProvider.injectThinkingParams). Tri-state
            // supportsReasoning: only a hard `false` blocks injection — null
            // (unknown) lets the user enable thinking in the UI, so the request
            // must honor that here too. OFF already returned via effortStr above.
            model.supportsReasoning != false -> {
                body.put("reasoning_effort", effortStr)
            }
        }
    }

    /**
     * Extract `<think>...</think>` tags from content text (used by Qwen, DeepSeek, etc.).
     * Returns thinking content and visible text separately.
     */
    private data class ThinkExtractResult(val visible: String, val thinking: String)

    /**
     * [W1-think-state] Per-stream think-tag scanner state. These were two
     * PROVIDER instance fields: with N concurrent streams on one provider
     * instance (compact fan-out windows > distinct routes; parallel pool
     * children) every stream mutated the SAME buffer/flag — cross-stream
     * text leaked into ThinkingDelta/Text and <think> boundaries corrupted
     * each other. Streams are isolated now: each stream call owns its own
     * [ThinkTagState] (declared next to reasoningAccum, stream scope).
     */
    private class ThinkTagState {
        var buffer = StringBuilder()
        var inside = false
    }

    private fun extractThinkTags(text: String, st: ThinkTagState): ThinkExtractResult {
        val visibleBuilder = StringBuilder()
        val thinkingBuilder = StringBuilder()
        st.buffer.append(text)

        val buf = st.buffer.toString()
        var i = 0
        while (i < buf.length) {
            if (!st.inside) {
                val openIdx = buf.indexOf("<think>", i)
                if (openIdx == -1) {
                    // Keep last 7 chars buffered for potential tag boundary
                    val safe = if (buf.length - i > 7) buf.length - 7 else i
                    visibleBuilder.append(buf, i, safe)
                    st.buffer = StringBuilder(buf.substring(safe))
                    return ThinkExtractResult(visibleBuilder.toString(), thinkingBuilder.toString())
                } else {
                    visibleBuilder.append(buf, i, openIdx)
                    st.inside = true
                    i = openIdx + 7 // skip "<think>"
                }
            } else {
                val closeIdx = buf.indexOf("</think>", i)
                if (closeIdx == -1) {
                    thinkingBuilder.append(buf, i, buf.length)
                    st.buffer = StringBuilder()
                    return ThinkExtractResult(visibleBuilder.toString(), thinkingBuilder.toString())
                } else {
                    thinkingBuilder.append(buf, i, closeIdx)
                    st.inside = false
                    i = closeIdx + 8 // skip "</think>"
                }
            }
        }
        st.buffer = StringBuilder()
        return ThinkExtractResult(visibleBuilder.toString(), thinkingBuilder.toString())
    }

    // MARK: - Codex image generation (gpt-image-2)

    /**
     * [T-codex-gpt-image2-oauth-android] Build the Codex image_generation
     * request body. The wire model is gpt-5.5 (the Codex backend invokes the
     * underlying gpt-image-2 via the built-in image_generation tool); the user
     * turn is the fixed "Use the image generation tool to create: <prompt>"
     * instruction. The <prompt> is the latest user text — plain string content
     * or the concatenated text parts of the last user message.
     */
    private fun buildCodexImageBody(messages: List<LLMMessage>): JSONObject {
        val lastUser = messages.lastOrNull { it.role == LLMMessage.Role.USER }
        val prompt = lastUser?.let { m ->
            m.content.takeIf { it.isNotBlank() }
                ?: m.contentParts.filterIsInstance<AgentContentPart.Text>()
                    .joinToString(" ") { it.text }.trim()
        }.orEmpty()
        return JSONObject().apply {
            put("model", "gpt-5.5")
            put("instructions", "You are a helpful assistant. Use tools when available.")
            put("input", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("content", "Use the image generation tool to create: $prompt")
            }))
            put("store", false)
            put("tools", JSONArray().put(JSONObject().put("type", "image_generation")))
            put("reasoning", JSONObject().put("effort", "low"))
            put("include", JSONArray())
            put("tool_choice", "auto")
            put("parallel_tool_calls", true)
            put("stream", true)
        }
    }

    /**
     * [T-android-codex-image-stream-parse-fix #617] Consume the Codex Responses
     * SSE stream and extract the generated image, emitting it as a
     * MediaAttachment chunk followed by Finished.
     *
     * Structurally aligned with iOS `consumeCodexImageStream` (1225ec0b /
     * 2dd35a14): parse each `data:` SSE line as JSON and pull the base64 from
     * the `image_generation_call` output item's `result` field — NOT a blind
     * regex over the raw body. The previous regex `iVBOR[A-Za-z0-9+/=]{1000,}`
     * only matched PNG base64 (iVBOR is the base64 of the PNG \x89PNG header),
     * so a WebP (UklGR…) or JPEG (/9j/…) image — which gpt-image-2 routinely
     * returns — never matched and the method threw "no image data" even though
     * the Codex backend had returned a full ~8 MB valid image (#615 diagnosis).
     *
     * Failure modes, each a distinct LLMError (mirrors iOS):
     *   - auth (401/403): surfaced earlier by the non-2xx branch → mapHttpError,
     *     never reaches here.
     *   - safety refusal: `image_generation_call` status=failed and/or a refusal
     *     message instead of an image → ProviderError("rejected by safety…").
     *   - no image: stream completed with neither image nor refusal →
     *     ProviderError("No image data…"). Only reported in this genuine case —
     *     not on a successfully-decoded non-PNG image.
     *   - network/interface: read throws (IOException) → caller maps to
     *     NetworkError.
     *
     * Streams line-by-line (no 8 MB StringBuilder + regex backtracking): only
     * the one `result` base64 string is retained, decoded once at the end.
     * Never logs the token (the SSE body carries no Authorization).
     */
    private suspend fun handleCodexImageStream(
        reader: BufferedReader,
        emit: (LLMStreamChunk) -> Unit,
    ) {
        var b64Result: String? = null
        var revisedPrompt: String? = null
        var imageCallFailed = false
        var refusalText: String? = null

        // Pull the base64 result / failure / revised prompt out of one output
        // item. Used both for streamed `response.output_item.done` items and,
        // as a fallback, for every item in the final `response.completed`
        // payload (matches iOS scanItem).
        fun scanItem(item: JSONObject) {
            when (item.optString("type")) {
                "image_generation_call" -> {
                    if (item.optString("status") == "failed") imageCallFailed = true
                    item.optString("result").takeIf { it.isNotEmpty() }?.let { b64Result = it }
                    item.optString("revised_prompt").takeIf { it.isNotEmpty() }?.let { revisedPrompt = it }
                }
                "message", "output_text" -> {
                    // Refusal / explanation text the model emits when it declines.
                    val content = item.optJSONArray("content")
                    if (content != null) {
                        for (i in 0 until content.length()) {
                            val c = content.optJSONObject(i) ?: continue
                            if (c.optString("type").contains("text")) {
                                c.optString("text").takeIf { it.isNotEmpty() }?.let { refusalText = it }
                            }
                        }
                    } else {
                        item.optString("text").takeIf { it.isNotEmpty() }?.let { refusalText = it }
                    }
                }
            }
        }

        var line: String?
        while (reader.readLine().also { line = it } != null) {
            val l = line ?: continue
            // Tolerate both `data: {…}` and `data:{…}` (same as the chat path).
            if (!l.startsWith("data:")) continue
            val payload = l.removePrefix("data:").let { if (it.startsWith(" ")) it.removePrefix(" ") else it }
            if (payload == "[DONE]") break

            val event = try { JSONObject(payload) } catch (e: Exception) { continue }
            when (event.optString("type")) {
                "response.output_item.done" -> {
                    event.optJSONObject("item")?.let { scanItem(it) }
                }
                "response.output_text.done", "response.output_text.delta" -> {
                    event.optString("text").takeIf { it.isNotEmpty() }?.let { refusalText = it }
                        ?: event.optString("delta").takeIf { it.isNotEmpty() }
                            ?.let { refusalText = (refusalText ?: "") + it }
                }
                "response.completed" -> {
                    if (b64Result == null) {
                        val output = event.optJSONObject("response")?.optJSONArray("output")
                        if (output != null) {
                            for (i in 0 until output.length()) {
                                output.optJSONObject(i)?.let { scanItem(it) }
                            }
                        }
                    }
                }
                "response.failed", "error" -> {
                    val msg = event.optJSONObject("response")?.optJSONObject("error")?.optString("message")
                        ?.takeIf { it.isNotEmpty() }
                        ?: event.optJSONObject("error")?.optString("message")?.takeIf { it.isNotEmpty() }
                        ?: "Codex image generation failed"
                    throw LLMError.ProviderError(msg)
                }
            }
        }

        // Success: base64 image extracted. Detect the real format from the
        // decoded bytes (PNG / JPEG / WebP / GIF) instead of assuming PNG.
        val b64 = b64Result
        if (b64 != null) {
            val bytes = try {
                Base64.decode(b64, Base64.DEFAULT)
            } catch (e: Exception) {
                throw LLMError.ProviderError("Failed to decode generated image: ${e.message}")
            }
            if (bytes.isNotEmpty()) {
                emit(
                    LLMStreamChunk.MediaAttachment(
                        LLMMediaAttachment(
                            type = LLMMediaAttachment.MediaType.IMAGE,
                            mimeType = detectImageMime(bytes),
                            data = bytes,
                        ),
                    ),
                )
                emit(LLMStreamChunk.Finished("end_turn"))
                return
            }
        }

        // Safety refusal: the image call explicitly failed and/or the model
        // returned a refusal message instead of an image.
        if (imageCallFailed || refusalText != null) {
            val reason = refusalText?.trim()
            throw LLMError.ProviderError(
                "Image generation was rejected by the safety system" +
                    (reason?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "."),
            )
        }

        // Stream completed with neither an image nor a refusal.
        throw LLMError.ProviderError("No image data in Codex response")
    }

    /**
     * [T-android-codex-image-stream-parse-fix] Detect an image's MIME type from
     * its magic bytes. Mirrors iOS `detectImageMime`. gpt-image-2 can return
     * PNG, JPEG, or WebP, so the previous hardcoded "image/png" mislabeled
     * non-PNG output. Falls back to image/png when too short / unrecognized.
     */
    private fun detectImageMime(data: ByteArray): String {
        if (data.size < 4) return "image/png"
        // [W1-mime-index] The map{} boxed the ENTIRE byte array into
        // List<Int> (an 8MB image = 8M boxed Integers) to read four bytes.
        val b0 = data[0].toInt() and 0xFF
        val b1 = data[1].toInt() and 0xFF
        val b2 = data[2].toInt() and 0xFF
        val b3 = data[3].toInt() and 0xFF
        return when {
            b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47 -> "image/png"
            b0 == 0xFF && b1 == 0xD8 -> "image/jpeg"
            b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 -> "image/webp" // RIFF (WebP)
            b0 == 0x47 && b1 == 0x49 && b2 == 0x46 -> "image/gif"
            else -> "image/png"
        }
    }

    // MARK: - Responses API (Codex OAuth)

    /**
     * Build request body for the Responses API format (used by Codex OAuth).
     * Uses `input` instead of `messages`, `instructions` instead of system prompt.
     */
    private fun buildResponsesAPIBody(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        stream: Boolean,
        tools: List<AgentToolDefinition> = emptyList(),
        thinkingLevel: ThinkingLevel = ThinkingLevel.OFF,
    ): JSONObject {
        // T264: same vision-capability gate as buildRequestBody. Responses API
        // path (Codex OAuth) is currently always wired to a vision-capable
        // GPT-5.x so this branch is defensive rather than load-bearing, but
        // keeping the two paths symmetric prevents future regressions when
        // a non-vision model gets routed through Responses (e.g. via
        // forceResponsesAPI on a custom provider).
        val supportsImages = "image" in (model.inputModalities ?: emptyList())
        // [T-request-byte-budget] Same provider-boundary byte gate as
        // buildRequestBody — the Responses API path serializes the same history
        // and is just as exposed to oversize tool_result bloat.
        // [T-overhead-visible] system prompt + tool schemas share this body —
        // they count against the ceiling too. (This path has no legacy
        // imageParts parameter — attachments ride in contentParts here.)
        val overhead = com.openminis.app.data.RequestBudget.estimateOverheadBytes(
            systemPrompt = systemPrompt,
            // [Э4-round-cost] Same cache as the chat-completions path.
            toolsJsonBytes = ToolWireCache.wire(tools).totalBytes,
        )
        // [P3-image-count-diet] Same count view on the Responses path (no
        // legacy imageParts here — attachments ride in contentParts).
        val imageDietMessages = com.openminis.app.data.ImageCountDiet.gate(messages)
        val budgeted = com.openminis.app.data.RequestBudget.plan(
            messages = imageDietMessages,
            protectRecentUserTextTurns = REQUEST_BUDGET_PROTECT_TURNS,
            overheadBytes = overhead,
        )
        if (budgeted.elidedToolResultCount > 0 || budgeted.elidedImageCount > 0) {
            com.openminis.app.logging.AppLogger.info(
                "OpenAIProvider",
                "[RequestBudget/responses] elided ${budgeted.elidedToolResultCount} oversize tool_result(s) + " +
                    "${budgeted.elidedImageCount} old image(s): " +
                    "${budgeted.bytesBefore}B + ${overhead}B overhead → ${budgeted.bytesAfter}B + overhead",
            )
        }
        // [T-image-bytes-visible] Same as buildRequestBody: still-over body →
        // compress the freshest images down the ladder instead of failing.
        val messages = if (budgeted.totalAfter > com.openminis.app.data.RequestBudget.DEFAULT_MAX_BODY_BYTES) {
            ImageBudget.compressHistoryImagesUnderBudget(budgeted.messages)
        } else {
            budgeted.messages
        }
        val body = JSONObject()
        body.put("model", model.id)
        body.put("stream", stream)
        body.put("store", false)
        body.put("parallel_tool_calls", true)
        // Stable per-conversation cache key so the Responses API can hit prompt
        // cache across turns. Codex CLI sets this to its conversation_id; at
        // this layer we don't have one, so we hash the first user message —
        // re-sent verbatim every turn of the same chat → stable across turns,
        // distinct between chats. iOS does the same in
        // OpenAIAgentProvider.swift:325 + derivePromptCacheKey() at line 515.
        // Without this, each turn was treated as a separate prompt by the
        // Responses-API cache regardless of how byte-stable the prefix was —
        // that's the missing piece between Android (~70%) and iOS (90%+) on
        // the Codex OAuth / forceResponsesAPI path.
        body.put("prompt_cache_key", derivePromptCacheKey(messages))
        // T-responses-include: `include: ["reasoning.encrypted_content"]` is a
        // ChatGPT-backend-only field. Third-party Responses-API-compatible
        // proxies (non-OpenAI) don't recognize it and reject the request with
        // 400. Mirrors iOS OpenAIAgentProvider.swift:404 which gates this
        // strictly behind isCodexOAuth. OpenAI's first-party Responses API
        // also accepts the field, so we keep it on for OAuth (Codex) only —
        // the encrypted reasoning content is what lets the ChatGPT backend
        // re-attach prior reasoning across turns without store=true.
        if (isOAuth) {
            body.put("include", JSONArray().put("reasoning.encrypted_content"))
        }
        // Thinking level → Responses API `reasoning.effort`. Mirrors iOS
        // OpenAIAgentProvider.swift:327-338. Pre-T119 this was hardcoded to
        // "low" regardless of the user's setting, so toggling Thinking
        // High/Medium/Off had no effect on GPT-5.x via the Responses path.
        // - When the user has thinking enabled → map their level to the
        //   matching effort string.
        // - When off but using Codex OAuth → fall back to "low" because the
        //   ChatGPT backend rejects requests without a `reasoning` object.
        // - Else → omit the field so the upstream applies its own default.
        // [T-android-codex-thinking-summary] `summary: "auto"` opts in to
        // streaming the human-readable reasoning SUMMARY (delivered as
        // `response.reasoning_summary_text.delta` SSE events with non-empty
        // `delta`). Without it the Responses API / Codex backend returns ONLY
        // `encrypted_content` — the reasoning deltas arrive empty, so the
        // Thinking region never renders even though the model reasoned (token
        // usage shows it did). This was the Codex-OAuth "thinking on but UI
        // shows nothing" bug (XIN). Mirrors iOS OpenAIAgentProvider.swift:415
        // (`["effort": effort, "summary": "auto"]`). OpenAI ignores the variant
        // it doesn't support and falls back to an auto-equivalent, so it's safe
        // on every Responses-flavor endpoint.
        // [T-android-xhigh-effort-clamp] Also clamp on the Responses API path:
        // the reasoning.effort field is the same name/values as Chat Completions
        // and would send xhigh too. MiMo-2.5/Agnes normally use Chat Completions
        // (the reported 400/422), but a user could flip useResponsesAPI on, so
        // guard it here as well — only xhigh for those two families is affected.
        // [T-android-thinking-level-arch] `thinkingLevel` is already clamped by
        // LLMProvider.streamMessage/sendMessage before reaching here.
        val effort = if (thinkingLevel.isEnabled) {
            mapThinkingLevelToResponsesEffort(thinkingLevel)?.let { clampEffortForModel(it) }
        } else null
        when {
            effort != null -> body.put(
                "reasoning",
                JSONObject().put("effort", effort).put("summary", "auto"),
            )
            isOAuth -> body.put(
                "reasoning",
                JSONObject().put("effort", "low").put("summary", "auto"),
            )
            // [T-thinking-off-explicit] Thinking OFF on a reasoning-capable
            // model: send the explicit off tier instead of omitting `reasoning`
            // — omission lets the vendor default kick in. Same ALLOWLIST as the
            // Chat path (official OpenAI → "none", Volcano Ark → "minimal");
            // vendors with undocumented off semantics keep the historical
            // omission. No summary/include: nothing should stream back.
            // Mirrors iOS OpenAIAgentProvider ff60c818's Responses off branch.
            !thinkingLevel.isEnabled && model.supportsReasoning == true &&
                !model.id.lowercase().let { it.contains("mimo") || it.contains("agnes") } -> {
                explicitOffEffort()?.let { offEffort ->
                    body.put("reasoning", JSONObject().put("effort", offEffort))
                }
            }
        }

        // [T-responses-max-output-tokens] The builder received maxTokens but
        // never wrote it into the body, so Responses-flavor vendors fell back
        // to their (often tiny) defaults and truncated. Same guard as iOS
        // 637cd890/5f148144: maxTokens > 0, and Codex OAuth excluded — the
        // codex_cli_rs body shape is a client fingerprint and must not carry
        // fields the real CLI doesn't send.
        if (maxTokens > 0 && !isOAuth) {
            body.put("max_output_tokens", maxTokens)
        }

        // [T-codex-fast-mode] Fast tier injection (mirrors iOS fb671083 +
        // 838ba929). Wire value verified against openai/codex source
        // (codex-rs/protocol config_types.rs): ServiceTier::Fast sends
        // service_tier="priority" — "fast" is only the UI name, so this stays
        // inside the codex_cli_rs client fingerprint on the OAuth route. Gate
        // is toggle + gpt-family model only: this builder IS the Responses
        // path, and Responses relays (e.g. sub2api) normalize/pass the tier
        // through, so no isOAuth narrowing. Ineligible upstreams ignore the
        // field or silently downgrade (receipt visible via the
        // response.completed service_tier log).
        if (com.openminis.app.data.FastModePrefs.isEnabled() &&
            model.id.contains("gpt", ignoreCase = true)
        ) {
            body.put("service_tier", "priority")
        }

        if (systemPrompt != null) {
            body.put("instructions", systemPrompt)
        }

        // Tools — flat shape required by Responses API ({type, name, description,
        // parameters}), distinct from Chat Completions' wrapped {type, function:{...}}.
        // Until this branch existed, Responses-API requests went out with no `tools`
        // field at all, so the model invented its own <tool_call>{...} text format.
        if (tools.isNotEmpty()) {
            val toolsArray = JSONArray()
            for (tool in tools) {
                toolsArray.put(tool.toResponsesAPIJson())
            }
            body.put("tools", toolsArray)
            body.put("tool_choice", "auto")
        }

        // Mirrors iOS convertMessagesResponsesAPI (OpenAIAgentProvider.swift:895):
        // structured content parts become typed input items — function_call /
        // function_call_output — instead of free-text role/content pairs.
        val input = JSONArray()
        for (msg in messages) {
            if (msg.contentParts.isNotEmpty()) {
                when (msg.role) {
                    LLMMessage.Role.ASSISTANT -> {
                        val textParts = msg.contentParts.filterIsInstance<AgentContentPart.Text>()
                        if (textParts.isNotEmpty()) {
                            val text = textParts.joinToString("") { it.text }
                            if (text.isNotEmpty()) {
                                input.put(JSONObject().apply {
                                    put("role", "assistant")
                                    put("content", text)
                                })
                            }
                        }
                        for (tu in msg.contentParts.filterIsInstance<AgentContentPart.ToolUse>()) {
                            val (callId, fcId) = splitResponsesAPIIds(tu.id)
                            val safeCallId = capResponsesId(callId)
                            // Responses API requires both `id` (fc_…) and `call_id` (call_…).
                            // When the message was synthesized outside a Responses round-trip
                            // (e.g. injected from Chat Completions history) the fcId is null —
                            // generate a deterministic synthetic so the API still accepts it.
                            val safeFcId = fcId?.let { capResponsesId(it) }
                                ?: "fc_syn_${safeCallId.takeLast(24)}"
                            input.put(JSONObject().apply {
                                put("type", "function_call")
                                put("id", safeFcId)
                                put("call_id", safeCallId)
                                put("name", tu.name)
                                put("arguments", tu.input.toString())
                            })
                        }
                    }
                    LLMMessage.Role.USER -> {
                        for (tr in msg.contentParts.filterIsInstance<AgentContentPart.ToolResult>()) {
                            val (callId, _) = splitResponsesAPIIds(tr.id)
                            input.put(JSONObject().apply {
                                put("type", "function_call_output")
                                put("call_id", capResponsesId(callId))
                                put("output", tr.content)
                            })
                        }
                        // T132: emit text + input_image content for the user
                        // turn so vision-capable Responses-API models actually
                        // see the bytes. Without the input_image branch the
                        // outer `content` was a flat concatenated string and
                        // image bytes never reached the wire (the textual
                        // [attached image: …] caption was the only hint, and
                        // the model fell back to read_image / shell_execute
                        // groping for a path it could see). Mirrors iOS
                        // convertMessagesResponsesAPI's image handling.
                        val textParts = msg.contentParts.filterIsInstance<AgentContentPart.Text>()
                        val imgParts = msg.contentParts.filterIsInstance<AgentContentPart.ImageData>()
                        if (imgParts.isNotEmpty()) {
                            val contentArray = JSONArray()
                            for (part in msg.contentParts) {
                                when (part) {
                                    is AgentContentPart.Text -> {
                                        if (part.text.isNotEmpty()) {
                                            contentArray.put(JSONObject().apply {
                                                put("type", "input_text")
                                                put("text", part.text)
                                            })
                                        }
                                    }
                                    is AgentContentPart.ImageData -> {
                                        if (supportsImages) {
                                            // T-imgsize: backstop for Responses API path.
                                            // [W1-image-memo] memoized per image bytes (identity).
                                            val (safeMime, b64) = com.openminis.app.provider.ImageBudget.wire(part.data, part.mimeType)
                                            contentArray.put(JSONObject().apply {
                                                put("type", "input_image")
                                                // Responses API takes image_url
                                                // as a *string*, not the
                                                // {"url":...} object shape used
                                                // by Chat Completions.
                                                put("image_url", "data:$safeMime;base64,$b64")
                                            })
                                        } else {
                                            // T264: target model has no vision modality —
                                            // emit text placeholder (iOS-parity literal).
                                            // Note: Responses API uses "input_text" type
                                            // (vs "text" on Chat Completions, see Text
                                            // branch above at line 1038).
                                            contentArray.put(JSONObject().apply {
                                                put("type", "input_text")
                                                put("text", "[Image attached but this model does not support vision input]")
                                            })
                                        }
                                    }
                                    else -> Unit
                                }
                            }
                            input.put(JSONObject().apply {
                                put("role", "user")
                                put("content", contentArray)
                            })
                        } else if (textParts.isNotEmpty()) {
                            input.put(JSONObject().apply {
                                put("role", "user")
                                put("content", textParts.joinToString("") { it.text })
                            })
                        }
                    }
                    else -> {
                        input.put(JSONObject().apply {
                            put("role", msg.role.value)
                            put("content", msg.content)
                        })
                    }
                }
            } else if (msg.audioParts.isNotEmpty()) {
                // [GH#67] Legacy (non-contentParts) message carrying audio —
                // the minis-model-use path. The Responses API keeps the SAME
                // nested input_audio shape as Chat Completions ({data,
                // format}), unlike input_image which flattens image_url to a
                // string. Text rides along as input_text.
                val contentArray = JSONArray()
                for (audio in msg.audioParts) {
                    contentArray.put(JSONObject().apply {
                        put("type", "input_audio")
                        put("input_audio", JSONObject().apply {
                            put("data", audio.base64Data)
                            put("format", audio.format)
                        })
                    })
                }
                if (msg.content.isNotEmpty()) {
                    contentArray.put(JSONObject().apply {
                        put("type", "input_text")
                        put("text", msg.content)
                    })
                }
                input.put(JSONObject().apply {
                    put("role", msg.role.value)
                    put("content", contentArray)
                })
            } else {
                input.put(JSONObject().apply {
                    put("role", msg.role.value)
                    put("content", msg.content)
                })
            }
        }
        body.put("input", input)

        // [T-android-model-use-passthrough-mode GH#72] Same verbatim merge as the
        // chat-completions builder. Skipped for Codex OAuth inside mergeChatExtraBody.
        mergeChatExtraBody(body)

        return body
    }

    /**
     * Combine Responses-API call_id + item_id into a single string the agent loop
     * can carry through tool_use/tool_result blocks. The next request splits it
     * back apart so the API sees the original ids verbatim.
     */
    private fun combineResponsesAPIIds(callId: String, fcId: String): String =
        if (fcId.isEmpty()) callId else "$callId|$fcId"

    private fun splitResponsesAPIIds(combined: String): Pair<String, String?> {
        val sep = combined.indexOf('|')
        return if (sep < 0) combined to null
        else combined.substring(0, sep) to combined.substring(sep + 1)
    }

    /** Responses-API ids must be ≤64 chars; truncate defensively to avoid 400s. */
    private fun capResponsesId(id: String): String =
        if (id.length <= 64) id else id.substring(0, 64)

    /**
     * [T-android-tool-call-id-too-long] Chat-Completions `tool_calls[].id` /
     * `tool_call_id` must be ≤64 chars — OpenAI-compatible endpoints reject longer
     * ids with a 400 ("string too long. Expected a string with maximum length 64").
     * Two ways an id gets over 64 here:
     *   - a Responses-origin history turn stores the combined "call_…|fc_…" id
     *     (splitResponsesAPIIds' form) which is replayed verbatim on a Chat
     *     Completions request;
     *   - memory-tool / synthetic ids that are long by construction.
     * We keep only the call_-id half (before any '|') and, if still >64, replace
     * it with a deterministic SHA-256-derived id. Determinism matters: the SAME
     * raw id must map to the SAME capped id so the assistant tool_call and its
     * matching tool result still pair up (a mismatch is its own 400). The
     * downstream dedupe pass then guarantees uniqueness within the request.
     */
    private fun capChatToolCallId(id: String): String {
        val callHalf = id.substringBefore('|')
        if (callHalf.length <= 64) return callHalf
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(callHalf.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        // "call_" + 56 hex chars = 61 chars, safely under 64 and clearly a call id.
        return "call_${hex.take(56)}"
    }

    /**
     * Derives a stable per-conversation `prompt_cache_key` for the Responses
     * API. Mirrors iOS derivePromptCacheKey (OpenAIAgentProvider.swift:515).
     * The first user message is re-sent verbatim on every turn → its hash is
     * stable across turns within the same chat, distinct between chats.
     * Falls back to a random UUID when there is no user text yet (first
     * turn with attachments-only input, etc.).
     */
    // [W1-cache-key-memo] The first user message is CONSTANT per session, so
    // the SHA-256 + hex re-hash per round was pure churn. Memoized by content
    // equality: an O(n) string compare replaces the O(n) byte copy + SHA over
    // the same bytes. Cache lives on the instance — a session switch that
    // re-resolves currentProvider gets a fresh instance.
    private var cacheKeyMemoSrc: String? = null
    private var cacheKeyMemoVal: String? = null

    private fun derivePromptCacheKey(messages: List<LLMMessage>): String {
        for (msg in messages) {
            if (msg.role != LLMMessage.Role.USER) continue
            val text = msg.contentParts
                .filterIsInstance<AgentContentPart.Text>()
                .joinToString("") { it.text }
                .ifEmpty { msg.content }
            if (text.isNotEmpty()) {
                cacheKeyMemoSrc?.let { src ->
                    if (src == text) return cacheKeyMemoVal!!
                }
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.toByteArray(Charsets.UTF_8))
                val hex = digest.joinToString("") { "%02x".format(it) }
                val key = "minis-${hex.take(32)}"
                cacheKeyMemoSrc = text
                cacheKeyMemoVal = key
                return key
            }
        }
        return "minis-${java.util.UUID.randomUUID().toString().lowercase()}"
    }

    /**
     * Map ThinkingLevel → Responses API `reasoning.effort` string. Mirrors
     * iOS reasoningEffort(for:level:) (OpenAIAgentProvider.swift:531).
     * Returns null when the level is OFF — caller decides whether to omit
     * the `reasoning` field entirely or fall back to "low" (Codex requires it).
     */
    private fun mapThinkingLevelToResponsesEffort(level: ThinkingLevel): String? = when (level) {
        ThinkingLevel.OFF -> null
        ThinkingLevel.LOW -> "low"
        ThinkingLevel.MEDIUM -> "medium"
        ThinkingLevel.HIGH -> "high"
        // [T-thinking-level-5] MAX → "max" — the only effort above "high";
        // the Responses/Codex endpoint rejects anything nonstandard.
        ThinkingLevel.MAX -> "max"
    }

    /**
     * Responses-API tool shape — flat {type, name, description, parameters},
     * NOT the Chat Completions wrapper {type, function:{...}}. Mirrors iOS
     * convertToolsResponsesAPI (OpenAIAgentProvider.swift:977).
     */
    private fun AgentToolDefinition.toResponsesAPIJson(): JSONObject {
        val props = JSONObject()
        for ((key, param) in parameters) {
            props.put(key, param.toJson())
        }
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", props)
            if (required.isNotEmpty()) put("required", JSONArray(required))
        }
        return JSONObject().apply {
            put("type", "function")
            put("name", name)
            put("description", description)
            put("parameters", params)
        }
    }

    /** Parse usage from Responses API format. */
    private fun parseResponsesAPIUsage(usage: JSONObject): LLMUsage {
        val inputTokens = usage.optInt("input_tokens", 0)
        // Responses API reports cache hits at `input_tokens_details.cached_tokens`
        // (distinct from Chat Completions' `prompt_tokens_details.cached_tokens`).
        // Mirrors iOS OpenAIProvider.swift:640. Without this, even a perfectly
        // cached Responses-API request showed cacheRead=0 in usage stats —
        // making T126's prompt_cache_key wiring look like it had no effect.
        val cacheRead = usage.optJSONObject("input_tokens_details")
            ?.optInt("cached_tokens")?.takeIf { it > 0 }
        // `input_tokens` is the FULL input (cached subset included); subtract the
        // cached portion so `inputTokens` is fresh-only, matching Anthropic — else
        // the cache is counted twice in `input + cacheRead` (deflates hit rate).
        // Guard: only subtract when non-negative; no cache field → unchanged.
        // latestContextTokens stays the full input (that IS the context size).
        val freshInput = cacheRead?.let { (inputTokens - it).takeIf { d -> d >= 0 } } ?: inputTokens
        return LLMUsage(
            inputTokens = freshInput,
            outputTokens = usage.optInt("output_tokens", 0),
            cacheReadInputTokens = cacheRead,
            latestContextTokens = inputTokens,
        )
    }

    private fun mapHttpError(statusCode: Int, body: String, retryAfterHeader: String? = null): LLMError {
        if (statusCode == 401 || statusCode == 403) {
            // Relays answer 403 for BOTH "credential rejected" and "balance
            // too low to pre-charge this request"; only the body separates
            // them. Route the balance case to QuotaExceeded so the user isn't
            // told to fix a key that works. See QuotaErrorDetection.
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

        val message = try {
            val json = JSONObject(body)
            val error = json.optJSONObject("error")
            val errorMessage = error?.safeOptString("message", "") ?: body
            "[$statusCode] $errorMessage"
        } catch (_: Exception) {
            "HTTP $statusCode: ${body.take(500)}"
        }

        val transientCodes = setOf(500, 502, 503, 504, 529)
        if (statusCode in transientCodes) {
            // A moderation rejection arrives as 500 but is DETERMINISTIC: the
            // same body trips the same keyword filter every time. Retrying it
            // three times is exactly what the user saw ("Transient error:
            // [500] sensitive words detected — retrying (2/3)"). Route it to
            // ProviderError so the model group falls back to a provider whose
            // blocklist differs — or has none. See ContentFilterDetection.
            if (com.openminis.app.provider.ContentFilterDetection
                    .isContentFilterRejection(body)
            ) {
                return LLMError.ProviderError(
                    com.openminis.app.provider.ContentFilterDetection.describe(body),
                    com.openminis.app.data.model.LLMFailureCode.CONTENT_FILTER,
                )
            }
            // 503 with permanent failure indicators → ProviderError (trigger group fallback)
            // "no upstream account available" / "no_channel" mean the relay has
            // no upstream provider with credit for this model — retrying the SAME
            // gateway is three doomed round-trips (user saw "[503] No upstream
            // account available — retrying (2/3)"), so route to fallback like the
            // other permanent-shape 503s.
            val lower = body.lowercase()
            val permanent503 = lower.contains("no_available_providers") ||
                lower.contains("model_not_found") ||
                lower.contains("no upstream account") ||
                lower.contains("no upstream") ||
                lower.contains("no available channel") ||
                lower.contains("nodes exhausted") ||
                lower.contains("no_channel")
            if (statusCode == 503 && permanent503) {
                return LLMError.ProviderError(message)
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

/**
 * [T-android-openai-codex-timeout]
 * Network-leg trace listener for OpenAIProvider's OkHttpClient. Logs every
 * OkHttp call lifecycle event with timestamps so a future SocketTimeout
 * report can be triaged to a specific leg:
 *
 *   - dnsStart / dnsEnd          : was the host resolvable, how long
 *   - proxySelect{Start,End}     : which proxy (or DIRECT) routed this
 *   - connectStart / -End / -Failed : TCP connect to proxy or origin
 *   - secureConnect{Start,End}   : TLS handshake duration + cipher / alpn
 *   - connectionAcquired/Released: which physical connection served the
 *                                  call — repeated calls reusing the
 *                                  same Connection identityHash mean
 *                                  the OkHttp pool is recycling, useful
 *                                  for spotting "stale-proxy-mid-stream"
 *   - requestHeaders/BodyEnd     : when the request was fully sent
 *   - responseHeadersStart/End   : time to first server byte (the TFB
 *                                  number tells us whether the proxy
 *                                  was slow vs. the origin)
 *   - responseBodyStart/End      : SSE stream lifecycle — `End` firing
 *                                  with a SocketTimeout root cause is
 *                                  the classic "mid-stream silence" case
 *   - callFailed                 : terminal — pairs the failure to the
 *                                  earliest leg that completed cleanly
 *
 * One instance per call (the factory in OpenAIProvider). Holds a
 * monotonic start timestamp so all log lines carry a relative offset
 * from callStart.
 */
private class OkHttpNetTraceListener : EventListener() {
    private val tag = "OkHttpNetTrace"
    private val t0 = System.nanoTime()
    private fun ms(): Long = (System.nanoTime() - t0) / 1_000_000L
    private fun callTag(call: Call): String {
        val id = System.identityHashCode(call).toString(16)
        return "call#$id"
    }

    override fun callStart(call: Call) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms callStart url=${call.request().url}"
        )
    }

    override fun proxySelectStart(call: Call, url: HttpUrl) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms proxySelectStart host=${url.host}"
        )
    }

    override fun proxySelectEnd(call: Call, url: HttpUrl, proxies: List<Proxy>) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms proxySelectEnd host=${url.host} chain=${proxies.joinToString(",") { it.toString() }}"
        )
    }

    override fun dnsStart(call: Call, domainName: String) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms dnsStart host=$domainName"
        )
    }

    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms dnsEnd host=$domainName resolved=${inetAddressList.size} addrs=${inetAddressList.take(3).joinToString(",") { it.hostAddress ?: "?" }}"
        )
    }

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms connectStart target=$inetSocketAddress proxy=$proxy"
        )
    }

    override fun secureConnectStart(call: Call) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms tlsStart"
        )
    }

    override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms tlsEnd version=${handshake?.tlsVersion} cipher=${handshake?.cipherSuite}"
        )
    }

    override fun connectEnd(
        call: Call,
        inetSocketAddress: InetSocketAddress,
        proxy: Proxy,
        protocol: Protocol?,
    ) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms connectEnd target=$inetSocketAddress proxy=$proxy proto=$protocol"
        )
    }

    override fun connectFailed(
        call: Call,
        inetSocketAddress: InetSocketAddress,
        proxy: Proxy,
        protocol: Protocol?,
        ioe: IOException,
    ) {
        com.openminis.app.logging.AppLogger.warning(
            tag,
            "[${callTag(call)}] +${ms()}ms connectFailed target=$inetSocketAddress proxy=$proxy proto=$protocol err=${ioe.javaClass.simpleName}:${ioe.message}"
        )
    }

    override fun connectionAcquired(call: Call, connection: Connection) {
        val conn = System.identityHashCode(connection).toString(16)
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms connectionAcquired conn#$conn route=${connection.route()} proto=${connection.protocol()}"
        )
    }

    override fun connectionReleased(call: Call, connection: Connection) {
        val conn = System.identityHashCode(connection).toString(16)
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms connectionReleased conn#$conn"
        )
    }

    override fun requestHeadersStart(call: Call) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms requestHeadersStart"
        )
    }

    override fun requestHeadersEnd(call: Call, request: Request) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms requestHeadersEnd"
        )
    }

    override fun requestBodyStart(call: Call) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms requestBodyStart"
        )
    }

    override fun requestBodyEnd(call: Call, byteCount: Long) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms requestBodyEnd bytes=$byteCount"
        )
    }

    override fun responseHeadersStart(call: Call) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms responseHeadersStart (server first byte)"
        )
    }

    override fun responseHeadersEnd(call: Call, response: Response) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms responseHeadersEnd status=${response.code} proto=${response.protocol}"
        )
    }

    override fun responseBodyStart(call: Call) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms responseBodyStart"
        )
    }

    override fun responseBodyEnd(call: Call, byteCount: Long) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms responseBodyEnd bytes=$byteCount"
        )
    }

    override fun callEnd(call: Call) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms callEnd"
        )
    }

    override fun callFailed(call: Call, ioe: IOException) {
        // The most diagnostic of all: pairs the failure with whatever
        // milestone WAS reached before it. Read alongside the listener's
        // earlier lines to localize the stall.
        com.openminis.app.logging.AppLogger.warning(
            tag,
            "[${callTag(call)}] +${ms()}ms callFailed err=${ioe.javaClass.simpleName}:${ioe.message}"
        )
    }

    override fun canceled(call: Call) {
        com.openminis.app.logging.AppLogger.info(
            tag,
            "[${callTag(call)}] +${ms()}ms canceled"
        )
    }
}
