package com.openminis.app.data

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.data.db.AppDatabase
import com.openminis.app.data.model.ProviderCredential
import com.openminis.app.data.model.ProviderType
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-42] Contract tests for the synthetic performance fixtures:
 *  - providers-200 has 200 instances, all provider types, fake non-secret keys
 *    and a JSON round-trip;
 *  - session-100/400/1000 insert into a real Room DB, stay >= 1,000,000 bytes
 *    of parts_json each, and carry text/markdown/tool/image parts;
 *  - mediaRef fixtures materialize as tiny valid PNG files.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PerfFixtureContractTest {
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun providersFixtureHas200InstancesMixedShapeAndNonSecretFakeKeys() {
        val config = PerfFixtureFactory.providerConfig()
        val keys = PerfFixtureFactory.providerApiKeys()
        assertEquals(PerfFixtureFactory.PROVIDER_COUNT, config.instances.size)
        assertEquals(
            PerfFixtureFactory.PROVIDER_COUNT,
            config.instances.map { it.id }.toSet().size,
        )
        assertEquals(config.instances.map { it.id }.toSet(), keys.keys)
        val keyShape = Regex("^sk-test-perf-\\d{4}$")
        val secretPattern = Regex("sk-[A-Za-z0-9_-]{20,}")
        for ((id, key) in keys) {
            assertTrue("fake key shape for $id: $key", keyShape.matches(key))
            assertFalse(
                "fake key must stay below the secret-scanner threshold: $id",
                secretPattern.containsMatchIn(key),
            )
        }
        assertEquals(ProviderType.entries.toSet(), config.instances.map { it.providerType }.toSet())
        assertTrue(config.instances.any { it.credentialType == ProviderCredential.apiKey })
        assertTrue(config.instances.any { it.credentialType == ProviderCredential.oauth })
        assertTrue(config.instances.any { it.folder == null })
        assertTrue(config.instances.mapNotNull { it.folder }.toSet().size >= 4)
        val instanceIds = config.instances.map { it.id }.toSet()
        assertEquals(instanceIds, config.modelEntries.map { it.providerInstanceId }.toSet())
        assertTrue(config.modelEntries.size >= PerfFixtureFactory.PROVIDER_COUNT * 2)
        assertTrue(config.instances.any { it.customBaseURL != null })
    }

    @Test
    fun providersFixtureRoundTripsThroughConfigJsonWithoutRawKeys() {
        val config = PerfFixtureFactory.providerConfig()
        val encoded = PerfFixtureFactory.encodeProviderConfig(config)
        assertFalse(encoded.contains(PerfFixtureFactory.FAKE_KEY_PREFIX))
        val decoded = PerfFixtureFactory.decodeProviderConfig(encoded)
        assertEquals(config.instances.size, decoded.instances.size)
        assertEquals(config.modelEntries.size, decoded.modelEntries.size)
        assertEquals(config.instances.map { it.id }, decoded.instances.map { it.id })
        assertEquals(
            config.modelEntries.map { it.uuid },
            decoded.modelEntries.map { it.uuid },
        )
    }

    @Test
    fun sessionFixturesInsertIntoRoomAndMeetPartsContract() = runBlocking {
        for (size in PerfFixtureFactory.SESSION_SIZES) {
            val fixture = PerfFixtureFactory.session(size)
            assertEquals(size, fixture.messages.size)
            assertTrue(
                "size=$size bytes=${fixture.totalPartsBytes}",
                fixture.totalPartsBytes >= PerfFixtureFactory.MIN_SESSION_PARTS_BYTES,
            )
            PerfFixtureFactory.insertSession(db, fixture)
            val rows = db.chatDao().loadMessages(fixture.sessionId)
            assertEquals(size, rows.size)

            var hasMarkdownTable = false
            var hasFence = false
            var toolUses = 0
            var toolResults = 0
            var mediaRefs = 0
            val toolUseIds = mutableSetOf<String>()
            val toolResultIds = mutableSetOf<String>()
            for (row in rows) {
                val array = JSONArray(row.partsJson)
                for (i in 0 until array.length()) {
                    val part = array.getJSONObject(i)
                    when (part.optString("type")) {
                        "text" -> {
                            val value = part.optString("value")
                            if (value.contains("| key | value |")) hasMarkdownTable = true
                            if (value.contains("```kotlin")) hasFence = true
                        }
                        "toolUse" -> {
                            toolUses++
                            toolUseIds += part.getJSONObject("value").getString("toolUseId")
                        }
                        "toolResult" -> {
                            toolResults++
                            toolResultIds += part.getJSONObject("value").getString("toolUseId")
                        }
                        "mediaRef" -> mediaRefs++
                    }
                }
            }
            assertTrue("size=$size markdown table", hasMarkdownTable)
            assertTrue("size=$size fenced code", hasFence)
            assertTrue("size=$size toolUse", toolUses > 0)
            assertTrue("size=$size toolResult", toolResults > 0)
            assertEquals("size=$size tool pairs", toolUses, toolResults)
            assertEquals("size=$size tool ids", toolUseIds, toolResultIds)
            assertTrue("size=$size mediaRef", mediaRefs > 0)
            assertEquals(fixture.mediaRelativePaths.size.toLong(), mediaRefs.toLong())
        }
    }

    @Test
    fun sessionFixturesAreDeterministic() {
        val first = PerfFixtureFactory.session(100)
        val second = PerfFixtureFactory.session(100)
        assertEquals(first.messages.map { it.id }, second.messages.map { it.id })
        assertEquals(first.messages.map { it.partsJson }, second.messages.map { it.partsJson })
        assertEquals(first.totalPartsBytes, second.totalPartsBytes)
        assertEquals(first.mediaRelativePaths, second.mediaRelativePaths)
    }

    @Test
    fun mediaRefsMaterializeAsTinyValidPngFiles() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val fixture = PerfFixtureFactory.session(100)
        val files = PerfFixtureFactory.writeMediaFiles(ctx, fixture)
        assertEquals(fixture.mediaRelativePaths.size, files.size)
        assertTrue(files.isNotEmpty())
        val pngSignature = byteArrayOf(
            0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
        )
        for (file in files) {
            assertTrue(file.isFile)
            assertEquals(PerfFixtureFactory.TINY_PNG_BYTES.toLong(), file.length())
            assertArrayEquals(pngSignature, file.readBytes().copyOfRange(0, 8))
        }
    }
}
