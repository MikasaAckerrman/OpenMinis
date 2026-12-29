package com.openminis.app.mcp.oauth

import android.content.Context
import com.openminis.app.engine.McpDynamicClient
import com.openminis.app.engine.McpHttpClient
import com.openminis.app.engine.McpHttpResponse
import com.openminis.app.engine.McpOAuthEngine
import com.openminis.app.engine.McpOAuthPersistence
import com.openminis.app.engine.McpOAuthTokens
import com.openminis.app.util.AppHttpClients
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

private const val OAUTH_HTTP_TIMEOUT_SECONDS = 30L

/** [P-57] OkHttp adapter for the pure OAuth engine HTTP seam. */
internal class OkHttpMcpOAuthHttp(
    private val client: OkHttpClient = AppHttpClients.newBuilder()
        .connectTimeout(OAUTH_HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(OAUTH_HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build(),
) : McpHttpClient {

    override fun get(url: String, headers: Map<String, String>): McpHttpResponse =
        execute(Request.Builder().url(url).applyHeaders(headers).get().build())

    override fun postForm(
        url: String,
        fields: Map<String, String>,
        headers: Map<String, String>,
    ): McpHttpResponse {
        val body = FormBody.Builder().apply {
            for ((key, value) in fields) add(key, value)
        }.build()
        return execute(Request.Builder().url(url).applyHeaders(headers).post(body).build())
    }

    override fun postJson(
        url: String,
        body: String,
        headers: Map<String, String>,
    ): McpHttpResponse {
        val requestBody = body.toRequestBody("application/json".toMediaType())
        return execute(Request.Builder().url(url).applyHeaders(headers).post(requestBody).build())
    }

    private fun Request.Builder.applyHeaders(headers: Map<String, String>): Request.Builder =
        apply { for ((key, value) in headers) header(key, value) }

    private fun execute(request: Request): McpHttpResponse =
        client.newCall(request).execute().use { response ->
            val headerMap = response.headers.names().associateWith { name ->
                response.header(name).orEmpty()
            }
            McpHttpResponse(
                status = response.code,
                body = response.body?.string().orEmpty(),
                headers = headerMap,
            )
        }
}

/** [P-57] EncryptedSharedPreferences persistence for dynamic clients and tokens. */
internal class AndroidMcpOAuthPersistence(private val context: Context) : McpOAuthPersistence {
    override fun loadClient(server: String): McpDynamicClient? {
        val clientId = MCPOAuthStore.clientId(context, server) ?: return null
        val secret = MCPOAuthStore.clientSecret(context, server)
        val meta = MCPOAuthStore.clientMeta(context, server)
        return McpDynamicClient(
            clientId = clientId,
            clientSecret = secret,
            tokenEndpointAuthMethod = meta?.tokenEndpointAuthMethod
                ?: if (secret == null) "none" else "client_secret_post",
            issuedAtMs = meta?.issuedAtMs ?: 0L,
            secretExpiresAtMs = meta?.secretExpiresAtMs ?: 0L,
        )
    }

    override fun saveClient(server: String, client: McpDynamicClient) {
        MCPOAuthStore.setClientId(context, server, client.clientId)
        MCPOAuthStore.setClientSecret(context, server, client.clientSecret)
        MCPOAuthStore.setClientMeta(
            context,
            server,
            MCPOAuthStore.StoredClientMeta(
                tokenEndpointAuthMethod = client.tokenEndpointAuthMethod,
                issuedAtMs = client.issuedAtMs,
                secretExpiresAtMs = client.secretExpiresAtMs,
            ),
        )
    }

    override fun clearClient(server: String) {
        MCPOAuthStore.setClientId(context, server, null)
        MCPOAuthStore.setClientSecret(context, server, null)
        MCPOAuthStore.setClientMeta(context, server, null)
    }

    override fun loadTokens(server: String): McpOAuthTokens? =
        MCPOAuthStore.tokens(context, server)?.let { stored ->
            McpOAuthTokens(
                accessToken = stored.accessToken,
                refreshToken = stored.refreshToken,
                tokenType = "Bearer",
                expiresAtMs = stored.expiresAtMs,
                scope = stored.scope,
            )
        }

    override fun saveTokens(server: String, tokens: McpOAuthTokens) {
        MCPOAuthStore.setTokens(
            context,
            server,
            MCPOAuthStore.StoredTokens(
                accessToken = tokens.accessToken,
                refreshToken = tokens.refreshToken,
                expiresAtMs = tokens.expiresAtMs,
                scope = tokens.scope,
            ),
        )
    }

    override fun clearTokens(server: String) {
        MCPOAuthStore.signOut(context, server)
    }
}

/** [P-57] Process-wide engine so concurrent UI/transport flows share locks. */
internal object MCPOAuthRuntime {
    @Volatile
    private var engineRef: McpOAuthEngine? = null

    fun engine(context: Context): McpOAuthEngine =
        engineRef ?: synchronized(this) {
            engineRef ?: McpOAuthEngine(
                http = OkHttpMcpOAuthHttp(),
                persistence = AndroidMcpOAuthPersistence(context.applicationContext),
            ).also { engineRef = it }
        }

    internal fun resetForTests() {
        engineRef = null
    }
}
