package com.openminis.app.util

import com.openminis.app.auth.OAuthManager
import com.openminis.app.provider.voice.VoiceProvider
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * [P-49] The non-LLM HTTP clients share one connection pool and dispatcher
 * while keeping their per-site timeout settings.
 */
class AppHttpClientsTest {

    private companion object {
        const val CUSTOM_CONNECT_SECONDS = 7L
        const val CUSTOM_READ_SECONDS = 11L
        const val CUSTOM_CALL_SECONDS = 13L
    }

    private class ConnectionRecorder : EventListener() {
        val connections = mutableListOf<Connection>()

        override fun connectionAcquired(call: Call, connection: Connection) {
            connections += connection
        }
    }

    private fun assertShared(client: OkHttpClient) {
        assertSame("connection pool must be shared", AppHttpClients.connectionPool, client.connectionPool)
        assertSame("dispatcher must be shared", AppHttpClients.dispatcher, client.dispatcher)
    }

    private fun get(client: OkHttpClient, url: okhttp3.HttpUrl): String? =
        client.newCall(Request.Builder().url(url).build()).execute().use { it.body?.string() }

    @Test
    fun `builder shares one connection pool and dispatcher`() {
        val first = AppHttpClients.newBuilder()
            .connectTimeout(CUSTOM_CONNECT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(CUSTOM_READ_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CUSTOM_CALL_SECONDS, TimeUnit.SECONDS)
            .build()
        val second = AppHttpClients.newBuilder().build()

        assertShared(first)
        assertShared(second)
        assertEquals(
            TimeUnit.SECONDS.toMillis(CUSTOM_CONNECT_SECONDS),
            first.connectTimeoutMillis.toLong(),
        )
        assertEquals(
            TimeUnit.SECONDS.toMillis(CUSTOM_READ_SECONDS),
            first.readTimeoutMillis.toLong(),
        )
        assertEquals(
            TimeUnit.SECONDS.toMillis(CUSTOM_CALL_SECONDS),
            first.callTimeoutMillis.toLong(),
        )
    }

    @Test
    fun `two clients reuse the same pooled connection`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("first"))
        server.enqueue(MockResponse().setBody("second"))
        server.start()
        try {
            val firstRecorder = ConnectionRecorder()
            val secondRecorder = ConnectionRecorder()
            val firstClient = AppHttpClients.newBuilder().eventListener(firstRecorder).build()
            val secondClient = AppHttpClients.newBuilder().eventListener(secondRecorder).build()

            assertEquals("first", get(firstClient, server.url("/first")))
            assertEquals("second", get(secondClient, server.url("/second")))

            assertEquals(2, server.requestCount)
            assertEquals(1, firstRecorder.connections.size)
            assertEquals(1, secondRecorder.connections.size)
            assertSame(firstRecorder.connections.single(), secondRecorder.connections.single())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `known service clients use the shared resources`() {
        assertShared(OAuthManager.httpClient)
        assertShared(VoiceProvider.httpClient)
    }

    @Test
    fun `voice provider request runs through the shared client`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("audio-bytes"))
        server.start()
        try {
            val provider = VoiceProvider("test", server.url("/").toString().trimEnd('/'))
            val request = Request.Builder().url(server.url("/v1/audio/speech")).get().build()

            val bytes = provider.executeRequest(request)

            assertEquals("audio-bytes", String(bytes, Charsets.UTF_8))
            assertEquals("/v1/audio/speech", server.takeRequest().path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `evictIdleConnections drops idle sockets from the shared pool`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("ok"))
        server.start()
        try {
            AppHttpClients.evictIdleConnections()
            val client = AppHttpClients.newBuilder().build()

            assertEquals("ok", get(client, server.url("/evict")))
            assertTrue(AppHttpClients.connectionPool.connectionCount() >= 1)

            AppHttpClients.evictIdleConnections()
            assertEquals(0, AppHttpClients.connectionPool.idleConnectionCount())
        } finally {
            server.shutdown()
        }
    }
}
