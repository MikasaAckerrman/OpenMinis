package com.openminis.app.tools

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-49] WebFetchTool uses the shared OkHttp client and still returns the
 * fetched body over a real MockWebServer round-trip.
 */
class WebFetchToolSharedClientTest {

    @Test
    fun `webfetch returns plain text fetched through the shared client`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/plain")
                .setBody("shared-pool-body"),
        )
        server.start()
        try {
            val result = WebFetchTool.execute("""{"url":"${server.url("/doc.txt")}"}""")

            assertTrue(result.success)
            assertEquals("shared-pool-body", result.output)
            assertEquals("/doc.txt", server.takeRequest().path)
        } finally {
            server.shutdown()
        }
    }
}
