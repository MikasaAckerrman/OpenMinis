package com.openminis.app.util

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * [P-49] Process-wide OkHttp connection pool and dispatcher shared by the
 * non-LLM HTTP clients.
 *
 * OAuth managers, update/skill downloads, debug probes, models.dev, weather,
 * voice, web fetch/search and MCP OAuth each used to construct their own
 * [OkHttpClient.Builder], giving every client a separate connection pool and
 * dispatcher thread pool. Clients now start from [newBuilder] and keep only
 * their own timeouts/interceptors while sharing both resources.
 *
 * The three LLM providers and ProviderHttpClients.catalog are protected and
 * stay on their existing pools.
 */
object AppHttpClients {
    private const val MAX_IDLE_CONNECTIONS = 5
    private const val KEEP_ALIVE_SECONDS = 30L

    // 30s keep-alive matches NetworkMonitor.sharedLLMConnectionPool: close idle
    // sockets cleanly before a mobile NAT/VPN proxy can strand them.
    internal val connectionPool: ConnectionPool = ConnectionPool(
        MAX_IDLE_CONNECTIONS,
        KEEP_ALIVE_SECONDS,
        TimeUnit.SECONDS,
    )
    internal val dispatcher: Dispatcher = Dispatcher()

    /** Builder pre-wired with the shared connection pool and dispatcher. */
    fun newBuilder(): OkHttpClient.Builder = OkHttpClient.Builder()
        .connectionPool(connectionPool)
        .dispatcher(dispatcher)

    /** Drops idle sockets after a connectivity or foreground transition. */
    fun evictIdleConnections() {
        connectionPool.evictAll()
    }
}
