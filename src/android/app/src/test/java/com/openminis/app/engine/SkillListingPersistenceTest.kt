@file:Suppress("MagicNumber")

package com.openminis.app.engine

import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [P-54] Persisted skills_listing delta: codec, cold resume, prefix stability. */
class SkillListingPersistenceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun skill(name: String): SkillMetadata = SkillMetadata(
        name = name,
        id = name,
        description = "$name skill",
        path = "/skills/$name/SKILL.md",
        directory = "/skills/$name",
        rootPath = "/skills",
        hostPath = "/host/skills/$name/SKILL.md",
        hostDirectory = "/host/skills/$name",
        scope = SkillScope.USER,
        source = SkillSource.ZCODE,
    )

    private fun outcome(vararg names: String): SkillLoadOutcome {
        val skills = names.map(::skill).sortedBy { it.name }
        return SkillLoadOutcome(skills, emptyList(), skills.size)
    }

    @Test
    fun `codec round-trips entry metadata and ignores malformed delta`() {
        val entry = SkillListing.collect(outcome("alpha", "beta"), emptyList())!!
        val encoded = SkillListingCodec.encodeEntry(entry)
        val decoded = SkillListingCodec.decodeEntry(encoded)!!
        assertEquals(entry.content, decoded.content)
        assertEquals(entry.metadata, decoded.metadata)
        assertEquals(entry.kind, decoded.kind)

        val malformed = """{"kind":"attachment","content":"legacy","metadata":""" +
            """{"source":"skills_listing","skillsListingDelta":""" +
            """{"names":["a"],"fingerprints":[]}}}"""
        val decodedMalformed = SkillListingCodec.decodeEntry(malformed)
        assertNotNull(decodedMalformed)
        assertEquals("legacy", decodedMalformed!!.content)
        assertNull(decodedMalformed.metadata.delta)
        assertNull(SkillListingCodec.decodeEntry("not json"))
        assertNull(SkillListingCodec.decodeEntry("""{"content":"x"}"""))
    }

    @Test
    fun `file store isolates sessions rejects unsafe ids and reloads lines`() {
        val dir = File(tmp.root, "listings")
        val store = FileSkillListingStore(dir)
        val first = SkillListingEntry(
            content = "one",
            metadata = SkillListingMetadata(
                delta = SkillListingDelta(listOf("a"), listOf("f".repeat(16))),
            ),
        )
        val second = SkillListingEntry(content = "two")
        assertTrue(store.append("session-1", first))
        assertTrue(store.append("session-2", second))
        assertEquals(listOf(first), store.load("session-1"))
        assertEquals(listOf(second), store.load("session-2"))
        assertTrue(store.load("missing").orEmpty().isEmpty())
        assertTrue(!store.append("../escape", first))
        assertTrue(!store.append("a/b", first))
        assertTrue(!store.append("", first))
        assertTrue(store.load("../escape").orEmpty().isEmpty())
    }

    @Test
    fun `collector persists first then cold resume appends only new lines leaving prefix intact`() {
        val dir = File(tmp.root, "listings")
        val collector = SkillListingCollector(FileSkillListingStore(dir))
        val first = collector.collect("s1", outcome("alpha", "beta"))!!
        assertTrue(first.content.endsWith("- beta: beta skill (file: /skills/beta/SKILL.md)"))
        assertNull(collector.collect("s1", outcome("alpha", "beta")))
        val gamma = collector.collect("s1", outcome("alpha", "beta", "gamma"))!!
        assertEquals(listOf("gamma"), gamma.metadata.delta?.names)
        assertNull(collector.collect("s1", outcome("alpha", "beta", "gamma")))
        val cold = SkillListingCollector(FileSkillListingStore(dir))
        assertNull(cold.collect("s1", outcome("alpha", "beta")))
        val storedAfterCold = FileSkillListingStore(dir).load("s1")
        assertEquals(2, storedAfterCold?.size)
        assertEquals(first.content, storedAfterCold?.get(0)?.content)
        assertEquals(gamma.content, storedAfterCold?.get(1)?.content)
        assertEquals(listOf("gamma"), storedAfterCold?.get(1)?.metadata?.delta?.names)
        assertNull(cold.collect("s1", outcome("alpha", "beta", "gamma")))
        assertEquals(3, cold.announcedFingerprints("s1").size)
    }

    @Test
    fun `collector uses effective entries and compact resets persisted history`() {
        val dir = File(tmp.root, "listings")
        val store = FileSkillListingStore(dir)
        val collector = SkillListingCollector(store)
        val initial = collector.collect("s1", outcome("alpha", "beta"))!!
        val gamma = collector.collect("s1", outcome("alpha", "beta", "gamma"))!!
        assertNull(collector.collect("s1", outcome("alpha", "beta", "gamma")))
        assertTrue(collector.compact("s1", listOf(gamma)))
        assertEquals(listOf(gamma), FileSkillListingStore(dir).load("s1"))
        val refilled = collector.collect("s1", outcome("alpha", "beta", "gamma"))!!
        assertEquals(listOf("alpha", "beta"), refilled.metadata.delta?.names)
        assertNull(collector.collect("s1", outcome("alpha", "beta", "gamma")))
        assertTrue(collector.compact("s1", emptyList()))
        assertTrue(store.load("s1").orEmpty().isEmpty())
        val effective = collector.collect(
            "s1",
            outcome("alpha", "beta", "gamma"),
            effectiveEntries = listOf(initial),
        )!!
        assertEquals(listOf("gamma"), effective.metadata.delta?.names)
        assertEquals(listOf(effective), store.load("s1"))
    }

    @Test
    fun `unreadable file history fails closed and collector does not announce`() {
        val dir = File(tmp.root, "listings").also { it.mkdirs() }
        val blocker = File(dir, "s1.jsonl").also { it.mkdirs() }
        val store = FileSkillListingStore(dir)
        assertNull(store.load("s1"))
        val collector = SkillListingCollector(store)
        assertNull(collector.collect("s1", outcome("alpha")))
        assertNull(FileSkillListingStore(dir).load("s1"))
        blocker.delete()
    }

    @Test
    fun `concurrent collectors on separate stores append a single delta`() {
        val dir = File(tmp.root, "listings")
        val start = CountDownLatch(1)
        val results = arrayOfNulls<SkillListingEntry>(2)
        val threads = (0..1).map { index ->
            thread {
                start.await()
                val collector = SkillListingCollector(FileSkillListingStore(dir))
                results[index] = collector.collect("s1", outcome("alpha"))
            }
        }
        start.countDown()
        threads.forEach { it.join(5_000) }
        val emitted = results.filterNotNull()
        assertEquals(1, emitted.size)
        val stored = FileSkillListingStore(dir).load("s1").orEmpty()
        assertEquals(1, stored.size)
        assertEquals(emitted.single().content, stored.single().content)
    }

    @Test
    fun `failed append is not returned and does not mark lines announced`() {
        val entries = ArrayList<SkillListingEntry>()
        val store = object : SkillListingStore {
            override fun load(sessionId: String): List<SkillListingEntry> = entries.toList()
            override fun append(sessionId: String, entry: SkillListingEntry): Boolean = false
        }
        val collector = SkillListingCollector(store)
        assertNull(collector.collect("s1", outcome("alpha")))
        assertTrue(entries.isEmpty())
        assertTrue(collector.announcedFingerprints("s1").isEmpty())
    }
}
