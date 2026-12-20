package com.openminis.app.diagnostics

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [P-38 / ZC-UP-029] Lightweight release telemetry aggregation contract. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class StartupTelemetryTest {

    @Before
    fun setUp() {
        ColdStartTrace.resetForTest()
        StartupTelemetry.resetForTest()
    }

    @After
    fun tearDown() {
        StartupTelemetry.resetForTest()
        ColdStartTrace.resetForTest()
    }

    @Test
    fun `ttft keeps count avg max last and per-provider aggregates`() {
        StartupTelemetry.recordTtft("openai", 100)
        StartupTelemetry.recordTtft("openai", 300)
        StartupTelemetry.recordTtft("anthropic", 200)
        val snapshot = StartupTelemetry.snapshotJson()
        val ttft = snapshot.getJSONObject("ttft")
        assertEquals(3L, ttft.getLong("count"))
        assertEquals(200L, ttft.getLong("avgMs"))
        assertEquals(300L, ttft.getLong("maxMs"))
        assertEquals(200L, ttft.getLong("lastMs"))
        val byProvider = ttft.getJSONObject("byProvider")
        assertEquals(2L, byProvider.getJSONObject("openai").getLong("count"))
        assertEquals(200L, byProvider.getJSONObject("openai").getLong("avgMs"))
        assertEquals(1L, byProvider.getJSONObject("anthropic").getLong("count"))
    }

    @Test
    fun `memory aggregator stays bounded and keeps min avg max last`() {
        val agg = StartupTelemetry.MemoryAggregator()
        agg.add(StartupTelemetry.MemorySample(100, 200, 300, 10, 1000))
        agg.add(StartupTelemetry.MemorySample(300, 400, 500, 30, 3000))
        val json = agg.snapshotJson()
        assertEquals(2L, json.getLong("samples"))
        val used = json.getJSONObject("javaHeapUsedBytes")
        assertEquals(100L, used.getLong("minBytes"))
        assertEquals(200L, used.getLong("avgBytes"))
        assertEquals(300L, used.getLong("maxBytes"))
        assertEquals(300L, used.getLong("lastBytes"))
        assertEquals(30L, json.getJSONObject("nativeHeapBytes").getLong("maxBytes"))
        assertEquals(3000L, json.getJSONObject("rssBytes").getLong("maxBytes"))
    }

    @Test
    fun `statm parser converts resident pages to bytes`() {
        assertEquals(25L * 4096L, StartupTelemetry.parseStatmRssBytes("100 25 0 0 0 0 0", 4096))
        assertEquals(0L, StartupTelemetry.parseStatmRssBytes("", 4096))
        assertEquals(0L, StartupTelemetry.parseStatmRssBytes("100 0 0", 4096))
    }

    @Test
    fun `snapshot includes cold start stages and sampling interval`() {
        ColdStartTrace.appCreateStart()
        ColdStartTrace.mark("coreRepos")
        StartupTelemetry.start()
        StartupTelemetry.start() // idempotent
        val snapshot = StartupTelemetry.snapshotJson()
        assertNotNull(snapshot.getJSONObject("coldStartStages"))
        assertTrue(snapshot.getJSONObject("coldStartStages").has("coreRepos"))
        assertEquals(StartupTelemetry.SAMPLE_INTERVAL_MS, snapshot.getLong("samplingIntervalMs"))
        val memory = snapshot.getJSONObject("memory")
        assertTrue("start must take an initial memory sample", memory.getLong("samples") >= 1)
    }
}
