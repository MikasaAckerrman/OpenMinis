package com.openminis.app.data

import android.app.Application
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * [P-45c] BPETokenizer image cache contract: the iOS-parity token formula is
 * unchanged (scale long edge to 2048, 32px grid, floor 85, failure 1000) and
 * repeated counts reuse a bounded LRU instead of re-running bounds decoding.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BPETokenizerImageCacheTest {

    private val decodeCalls = AtomicInteger(0)

    @Before
    fun setUp() {
        BPETokenizer.resetImageCacheForTest()
        decodeCalls.set(0)
        BPETokenizer.imageBoundsDecoderForTest = { data ->
            decodeCalls.incrementAndGet()
            val token = data.decodeToString()
            val dims = token.split("x")
            if (dims.size != 2) 0 to 0 else dims[0].toInt() to dims[1].toInt()
        }
    }

    @After
    fun tearDown() {
        BPETokenizer.imageBoundsDecoderForTest = null
        BPETokenizer.resetImageCacheForTest()
    }

    @Test
    fun `formula matches documented iOS grid scale floor and failure fallback`() {
        assertEquals(0, BPETokenizer.countImageTokens(ByteArray(0)))
        assertEquals(0, decodeCalls.get())

        assertEquals(1024, BPETokenizer.countImageTokens("1024x1024".encodeToByteArray()))
        assertEquals(85, BPETokenizer.countImageTokens("100x100".encodeToByteArray()))
        assertEquals(2048, BPETokenizer.countImageTokens("4096x2048".encodeToByteArray()))
        assertEquals(4096, BPETokenizer.countImageTokens("2048x2048".encodeToByteArray()))
        assertEquals(256, BPETokenizer.countImageTokens("4096x256".encodeToByteArray()))
        assertEquals(1000, BPETokenizer.countImageTokens("0x0".encodeToByteArray()))
        assertEquals(1000, BPETokenizer.countImageTokens("bad".encodeToByteArray()))
    }

    @Test
    fun `repeated image bytes hit cache across distinct arrays and failed decode is cached`() {
        val first = "1200x800".encodeToByteArray()
        val copy = "1200x800".encodeToByteArray()
        assertEquals(950, BPETokenizer.countImageTokens(first))
        assertEquals(950, BPETokenizer.countImageTokens(copy))
        assertEquals(1, decodeCalls.get())

        assertEquals(1000, BPETokenizer.countImageTokens("fail".encodeToByteArray()))
        assertEquals(1000, BPETokenizer.countImageTokens("fail".encodeToByteArray()))
        assertEquals(2, decodeCalls.get())
    }

    @Test
    fun `cache is bounded LRU and evicts oldest entry`() {
        for (i in 0 until 64) {
            BPETokenizer.countImageTokens("${100 + i}x100".encodeToByteArray())
        }
        assertEquals(64, BPETokenizer.imageCacheSizeForTest())
        assertEquals(64, decodeCalls.get())

        // Touch the oldest entry so the second becomes the eviction victim.
        BPETokenizer.countImageTokens("100x100".encodeToByteArray())
        assertEquals(64, decodeCalls.get())

        BPETokenizer.countImageTokens("200x100".encodeToByteArray())
        assertEquals(64, BPETokenizer.imageCacheSizeForTest())
        assertEquals(65, decodeCalls.get())

        BPETokenizer.countImageTokens("200x100".encodeToByteArray())
        assertEquals(65, decodeCalls.get())
        BPETokenizer.countImageTokens("100x100".encodeToByteArray())
        assertEquals(65, decodeCalls.get())
    }

    @Test
    fun `real BitmapFactory bounds path is used when no test decoder is installed`() {
        BPETokenizer.imageBoundsDecoderForTest = null
        assertEquals(0, BPETokenizer.countImageTokens(ByteArray(0)))
        // Bytes go through Android's real BitmapFactory (Robolectric shadow may
        // synthesize bounds); the cache path must still return a valid count.
        assertTrue(BPETokenizer.countImageTokens(byteArrayOf(1, 2, 3, 4)) >= 85)
    }
}
