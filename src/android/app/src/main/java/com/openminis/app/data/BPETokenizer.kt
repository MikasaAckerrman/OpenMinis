package com.openminis.app.data

import android.graphics.BitmapFactory
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.util.Base64
import java.util.LinkedHashMap
import kotlin.math.ceil
import kotlin.math.max

/**
 * Approximate BPE token counter. Mirrors iOS `BPETokenizer` (cl100k_base)
 * but without the full vocabulary — we ship a lightweight heuristic so the
 * app size doesn't balloon by ~2 MB for a consumer that never loaded a real
 * `cl100k_base.tiktoken` asset.
 *
 * The heuristic: `max(1, codepointCount / 3)` for text. That's the same
 * floor iOS falls back to when vocab fails to load, and it's within ±15%
 * of real cl100k_base counts for English / mixed CJK text.
 *
 * Image tokens: iOS uses `ceil(w/32) * ceil(h/32)` with a 2048px long-edge
 * cap and a floor of 85 tokens. We match that exactly so the context bar
 * stays visually identical across platforms.
 *
 * [W0-dead-bpe-loader] This object is stateless and thread-safe: the
 * opt-in `loadVocabularyFromAssets` loader (its only writer) had zero
 * callers, so the vocabulary/BPE branch was unreachable and is gone. A
 * future fidelity pass that actually ships the asset reintroduces both
 * together.
 *
 * [P-14] Explicitly outside the wire/budget contract: context/budget and
 * pressure accounting uses [TokenEstimator] (3.5 chars/token); this object
 * stays the per-part offload/tail-ranking counter (codepoints / 3) and the
 * shared image-grid counter. TokenEstimatorContractTest pins the documented
 * gap so the two cannot drift silently.
 */
object BPETokenizer {
    const val TOKENS_PER_MESSAGE = 3
    const val TOKENS_PER_REPLY = 3
    private const val IMAGE_GRID = 32
    private const val IMAGE_MAX_EDGE = 2048
    private const val IMAGE_MIN_TOKENS = 85
    private const val IMAGE_FAILURE_FALLBACK = 1000
    private const val IMAGE_CACHE_MAX_ENTRIES = 64
    private const val IMAGE_CACHE_INITIAL_CAPACITY = 16
    private const val IMAGE_CACHE_LOAD_FACTOR = 0.75f

    /** Decoded dimensions + token count; bounded LRU keeps repeated history counts cheap. */
    internal data class ImageMetrics(val width: Int, val height: Int, val tokens: Int)

    private data class ImageCacheKey(val byteLength: Int, val sha256: String)

    private val imageCache = object : LinkedHashMap<ImageCacheKey, ImageMetrics>(
        IMAGE_CACHE_INITIAL_CAPACITY,
        IMAGE_CACHE_LOAD_FACTOR,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<ImageCacheKey, ImageMetrics>?,
        ): Boolean = size > IMAGE_CACHE_MAX_ENTRIES
    }

    /** Test seam: replace BitmapFactory bounds decoding without Android graphics. */
    @Volatile
    internal var imageBoundsDecoderForTest: ((ByteArray) -> Pair<Int, Int>)? = null

    internal fun resetImageCacheForTest() {
        synchronized(imageCache) { imageCache.clear() }
    }

    internal fun imageCacheSizeForTest(): Int = synchronized(imageCache) { imageCache.size }

    /**
     * Count tokens in [text] using the codepoint heuristic. Returns 0 for
     * empty input.
     */
    fun countTokens(text: String): Int {
        if (text.isEmpty()) return 0
        return heuristicTokenCount(text)
    }

    /**
     * Approximate token count for an image payload. Matches iOS heuristic:
     * scale long-edge to 2048px, grid at 32×32, min 85 tokens, return 1000
     * if decoding fails (i.e. treat as a costly opaque blob).
     *
     * [P-45c] Results (dimensions + tokens) are cached in a bounded LRU keyed
     * by byte length + SHA-256 of the bytes, so recounting history does not
     * re-run BitmapFactory bounds decoding for every unchanged image. The
     * formula and failure fallback are unchanged.
     */
    fun countImageTokens(data: ByteArray): Int {
        if (data.isEmpty()) return 0
        val key = imageCacheKey(data)
        val cached = key?.let { k -> synchronized(imageCache) { imageCache[k] } }
        val metrics = cached ?: measureImage(data).also { m ->
            if (key != null) synchronized(imageCache) { imageCache[key] = m }
        }
        return metrics.tokens
    }

    private fun imageCacheKey(data: ByteArray): ImageCacheKey? = try {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        ImageCacheKey(data.size, Base64.getEncoder().encodeToString(digest))
    } catch (_: NoSuchAlgorithmException) {
        null
    }

    private fun measureImage(data: ByteArray): ImageMetrics {
        val (width, height) = decodeBounds(data)
        val tokens = if (width <= 0 || height <= 0) {
            IMAGE_FAILURE_FALLBACK
        } else {
            imageTokensForBounds(width, height)
        }
        return ImageMetrics(width.coerceAtLeast(0), height.coerceAtLeast(0), tokens)
    }

    private fun decodeBounds(data: ByteArray): Pair<Int, Int> {
        imageBoundsDecoderForTest?.let { return it(data) }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, opts)
        return opts.outWidth to opts.outHeight
    }

    private fun imageTokensForBounds(width: Int, height: Int): Int {
        val w = width.toFloat()
        val h = height.toFloat()
        val longEdge = max(w, h)
        val scale = if (longEdge > IMAGE_MAX_EDGE) IMAGE_MAX_EDGE / longEdge else 1f
        val scaledW = w * scale
        val scaledH = h * scale
        val tokens = (ceil(scaledW / IMAGE_GRID) * ceil(scaledH / IMAGE_GRID)).toInt()
        return max(IMAGE_MIN_TOKENS, tokens)
    }

    private fun heuristicTokenCount(text: String): Int {
        var cp = 0
        var i = 0
        while (i < text.length) {
            cp++
            i += if (text[i].isHighSurrogate() && i + 1 < text.length) 2 else 1
        }
        return max(1, cp / 3)
    }
}
