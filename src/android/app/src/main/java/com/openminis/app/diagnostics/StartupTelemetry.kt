package com.openminis.app.diagnostics

import android.os.Debug
import android.os.SystemClock
import com.openminis.app.logging.AppLogger
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [P-38 / ZC-UP-029] Lightweight, always-on release telemetry: cold-start
 * stages, calibrated TTFT aggregates and throttled heap/RSS samples.
 *
 * Deliberately small:
 *  - no Context is retained (the sampler is process-scoped and daemon);
 *  - one daemon sampler thread ticks every 60 s, plus one immediate sample
 *    at [start] and one after deferred startup;
 *  - only bounded aggregates are kept (count/total/max/last, never a list of
 *    samples), so the telemetry cannot grow with session length or leak;
 *  - TTFT uses monotonic `System.nanoTime()` and is recorded only on the
 *    FIRST content event of a stream — the hot per-token path pays one
 *    boolean check, nothing per token.
 *
 * The snapshot is exposed as [snapshotJson] and logged through [AppLogger]
 * (which is silent in release unless the user enables logging; debug builds
 * still see it in logcat).
 */
object StartupTelemetry {

    private const val TAG = "StartupTelemetry"
    internal const val SAMPLE_INTERVAL_MS = 60_000L
    private const val DEFAULT_PAGE_SIZE = 4096L
    private const val MAX_PROVIDER_STATS = 8
    private const val TTFT_LOG_EVERY = 10L

    internal data class MemorySample(
        val javaUsedBytes: Long,
        val javaTotalBytes: Long,
        val javaMaxBytes: Long,
        val nativeHeapBytes: Long,
        val rssBytes: Long,
    )

    /** Fixed-size aggregate; never retains a sample list. */
    internal class MemoryAggregator {
        private var count = 0L
        private var usedSum = 0L
        private var usedMin = Long.MAX_VALUE
        private var usedMax = 0L
        private var usedLast = 0L
        private var totalLast = 0L
        private var maxLast = 0L
        private var nativeSum = 0L
        private var nativeMin = Long.MAX_VALUE
        private var nativeMax = 0L
        private var nativeLast = 0L
        private var rssSum = 0L
        private var rssMin = Long.MAX_VALUE
        private var rssMax = 0L
        private var rssLast = 0L

        @Synchronized
        fun add(sample: MemorySample) {
            count++
            usedSum += sample.javaUsedBytes
            usedMin = minOf(usedMin, sample.javaUsedBytes)
            usedMax = maxOf(usedMax, sample.javaUsedBytes)
            usedLast = sample.javaUsedBytes
            totalLast = sample.javaTotalBytes
            maxLast = sample.javaMaxBytes
            nativeSum += sample.nativeHeapBytes
            nativeMin = minOf(nativeMin, sample.nativeHeapBytes)
            nativeMax = maxOf(nativeMax, sample.nativeHeapBytes)
            nativeLast = sample.nativeHeapBytes
            rssSum += sample.rssBytes
            rssMin = minOf(rssMin, sample.rssBytes)
            rssMax = maxOf(rssMax, sample.rssBytes)
            rssLast = sample.rssBytes
        }

        @Synchronized
        fun count(): Long = count

        @Synchronized
        fun clear() {
            count = 0L
            usedSum = 0L
            usedMin = Long.MAX_VALUE
            usedMax = 0L
            usedLast = 0L
            totalLast = 0L
            maxLast = 0L
            nativeSum = 0L
            nativeMin = Long.MAX_VALUE
            nativeMax = 0L
            nativeLast = 0L
            rssSum = 0L
            rssMin = Long.MAX_VALUE
            rssMax = 0L
            rssLast = 0L
        }

        @Synchronized
        fun snapshotJson(): JSONObject = JSONObject().apply {
            put("samples", count)
            if (count > 0) {
                put("javaHeapUsedBytes", aggregate(usedMin, usedSum, usedMax, usedLast))
                put("javaHeapTotalBytes", totalLast)
                put("javaHeapMaxBytes", maxLast)
                put("nativeHeapBytes", aggregate(nativeMin, nativeSum, nativeMax, nativeLast))
                put("rssBytes", aggregate(rssMin, rssSum, rssMax, rssLast))
            }
        }

        private fun aggregate(min: Long, sum: Long, max: Long, last: Long): JSONObject {
            val n = count.coerceAtLeast(1L)
            return JSONObject().apply {
                put("minBytes", min)
                put("avgBytes", sum / n)
                put("maxBytes", max)
                put("lastBytes", last)
            }
        }
    }

    internal class Aggregate {
        var count = 0L
            private set
        var totalMs = 0L
            private set
        var maxMs = 0L
            private set
        var lastMs = 0L
            private set

        @Synchronized
        fun add(durationMs: Long) {
            count++
            totalMs += durationMs
            if (durationMs > maxMs) maxMs = durationMs
            lastMs = durationMs
        }

        @Synchronized
        fun snapshotJson(): JSONObject = JSONObject().apply {
            put("count", count)
            put("avgMs", if (count > 0) totalMs / count else 0L)
            put("maxMs", maxMs)
            put("lastMs", lastMs)
        }
    }

    private val started = AtomicBoolean(false)
    private val lock = Any()
    private val memory = MemoryAggregator()
    private var ttft = Aggregate()
    private val ttftByProvider = LinkedHashMap<String, Aggregate>()

    @Volatile
    private var executor: ScheduledExecutorService? = null

    /** Idempotent process-wide start; safe to call from MinisApp. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        sampleNow()
        val service = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "minis-telemetry").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
        executor = service
        service.scheduleWithFixedDelay(
            { sampleNow() },
            SAMPLE_INTERVAL_MS,
            SAMPLE_INTERVAL_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    /**
     * Record one TTFT sample (time from request start to the first content
     * token). Called once per stream by [com.openminis.app.engine.ProviderModelGateway].
     */
    fun recordTtft(provider: String, durationMs: Long) {
        if (durationMs < 0L) return
        val name = provider.ifBlank { "unknown" }
        synchronized(lock) {
            ttft.add(durationMs)
            val stats = ttftByProvider[name] ?: if (ttftByProvider.size < MAX_PROVIDER_STATS) {
                Aggregate().also { ttftByProvider[name] = it }
            } else {
                null
            }
            stats?.add(durationMs)
            if (ttft.count == 1L || ttft.count % TTFT_LOG_EVERY == 0L) {
                AppLogger.info(
                    TAG,
                    "ttft count=${ttft.count} avgMs=${ttft.totalMs / ttft.count} " +
                        "maxMs=${ttft.maxMs} lastProvider=$name lastMs=$durationMs",
                )
            }
        }
    }

    /** Take and aggregate one heap/RSS sample; cheap and exception-safe. */
    @Suppress("TooGenericExceptionCaught")
    internal fun sampleNow() {
        val runtime = Runtime.getRuntime()
        val nativeHeap = try {
            Debug.getNativeHeapAllocatedSize()
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "native heap unavailable: ${t.message}")
            -1L
        }
        val rss = try {
            val pageSize = android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE)
                .toLong().takeIf { it > 0L } ?: DEFAULT_PAGE_SIZE
            parseStatmRssBytes(File("/proc/self/statm").readText(), pageSize)
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "rss unavailable: ${t.message}")
            -1L
        }
        val sample = MemorySample(
            javaUsedBytes = runtime.totalMemory() - runtime.freeMemory(),
            javaTotalBytes = runtime.totalMemory(),
            javaMaxBytes = runtime.maxMemory(),
            nativeHeapBytes = nativeHeap,
            rssBytes = rss,
        )
        memory.add(sample)
        AppLogger.info("StartupTelemetry", "memory ${memory.snapshotJson()}")
    }

    /** Parse `/proc/self/statm` resident pages into bytes. Pure test seam. */
    internal fun parseStatmRssBytes(content: String, pageSize: Long): Long {
        val residentPages = content.trim().split(Regex("\\s+"))
            .getOrNull(1)?.toLongOrNull() ?: 0L
        return if (residentPages > 0L && pageSize > 0L) residentPages * pageSize else 0L
    }

    internal fun snapshotJson(): JSONObject = synchronized(lock) {
        val stages = JSONObject()
        for ((name, elapsed) in ColdStartTrace.stageSnapshot()) {
            stages.put(name, elapsed)
        }
        val providers = JSONObject()
        for ((name, stats) in ttftByProvider) {
            providers.put(name, stats.snapshotJson())
        }
        JSONObject().apply {
            put("coldStartStages", stages)
            put("ttft", ttft.snapshotJson().put("byProvider", providers))
            put("memory", memory.snapshotJson())
            put("samplingIntervalMs", SAMPLE_INTERVAL_MS)
            put("uptimeMs", SystemClock.elapsedRealtime())
        }
    }

    /** Test-only reset; production keeps one process-lifetime sampler. */
    internal fun resetForTest() {
        executor?.shutdownNow()
        executor = null
        started.set(false)
        synchronized(lock) {
            ttft = Aggregate()
            ttftByProvider.clear()
        }
        memory.clear()
    }
}
