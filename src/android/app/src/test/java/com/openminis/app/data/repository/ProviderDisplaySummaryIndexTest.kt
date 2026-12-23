package com.openminis.app.data.repository

import com.openminis.app.data.model.ProviderCredential
import com.openminis.app.data.model.ProviderInstance
import com.openminis.app.data.model.ProviderType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [P-43c] Contract for the non-secret credential metadata index:
 * decrypt counters, per-instance generation, OAuth dirty refresh and
 * concurrent access. Pure JVM (no Android dependencies).
 */
class ProviderDisplaySummaryIndexTest {

    private fun instance(i: Int, oauth: Boolean = false) = ProviderInstance(
        id = "inst-$i",
        label = "Inst $i",
        providerType = ProviderType.openRouter,
        credentialType = if (oauth) ProviderCredential.oauth else ProviderCredential.apiKey,
        createdAt = i.toLong(),
    )

    @Test
    fun `warm index serves config refreshes with zero key decrypts`() {
        val keys = (0 until 200).associate { "inst-$it" to "sk-test-$it-abcdefgh" }
        val reads = AtomicInteger(0)
        val index = ProviderDisplaySummaryIndex(
            readKey = { id -> reads.incrementAndGet(); keys[id] },
            containsKey = { id -> keys.containsKey(id) },
            oauthConfigured = { false },
        )
        val instances = (0 until 200).map { instance(it) }
        val first = instances.map { index.metadataFor(it) }
        assertEquals(200, reads.get())
        assertTrue(first.all { it.hasKey && it.isConfigured })
        assertEquals("sk-t…efgh", first[0].maskedKey)

        repeat(25) { instances.forEach { index.metadataFor(it) } }
        assertEquals(200, reads.get())
    }

    @Test
    fun `saving or deleting one key bumps only that instance generation without decrypting`() {
        val keys = ConcurrentHashMap<String, String>().apply {
            for (i in 0 until 200) put("inst-$i", "sk-old-$i-0000")
        }
        val reads = AtomicInteger(0)
        val index = ProviderDisplaySummaryIndex(
            readKey = { id -> reads.incrementAndGet(); keys[id] },
            containsKey = { id -> keys.containsKey(id) },
            oauthConfigured = { false },
        )
        val instances = (0 until 200).map { instance(it) }
        instances.forEach { index.metadataFor(it) }
        assertEquals(200, reads.get())

        val inst7 = instances[7]
        assertTrue(index.recordSave(inst7, inst7.id, "sk-new-7-9999"))
        keys[inst7.id] = "sk-new-7-9999"
        assertEquals(1L, index.generation(inst7.id))
        assertEquals(0L, index.generation("inst-8"))
        assertEquals(200, reads.get())
        val saved = index.metadataFor(inst7)
        assertEquals("sk-n…9999", saved.maskedKey)
        assertTrue(saved.isConfigured)
        assertEquals(200, reads.get())

        assertFalse(index.recordSave(inst7, inst7.id, "sk-new-7-9999"))
        assertEquals(1L, index.generation(inst7.id))
        assertEquals(200, reads.get())

        assertTrue(index.recordDelete(inst7, inst7.id))
        keys.remove(inst7.id)
        assertEquals(2L, index.generation(inst7.id))
        assertEquals(200, reads.get())
        val deleted = index.metadataFor(inst7)
        assertNull(deleted.maskedKey)
        assertFalse(deleted.hasKey)
        assertFalse(deleted.isConfigured)
        assertEquals(200, reads.get())

        assertFalse(index.recordDelete(inst7, inst7.id))
        assertEquals(2L, index.generation(inst7.id))
        assertEquals(200, reads.get())
    }

    @Test
    fun `cold save compares against stored value once and identical rewrite does not bump`() {
        val keys = mutableMapOf("inst-0" to "same-key-123456")
        val reads = AtomicInteger(0)
        val index = ProviderDisplaySummaryIndex(
            readKey = { id -> reads.incrementAndGet(); keys[id] },
            containsKey = { id -> reads.incrementAndGet(); keys.containsKey(id) },
            oauthConfigured = { false },
        )
        val inst = instance(0)
        assertFalse(index.recordSave(inst, inst.id, "same-key-123456"))
        assertEquals(0L, index.generation(inst.id))
        assertEquals(1, reads.get())

        assertTrue(index.recordSave(inst, inst.id, "other-key-123456"))
        assertEquals(1L, index.generation(inst.id))
        assertEquals(1, reads.get())
        assertFalse(index.recordSave(inst, inst.id, "other-key-123456"))
        assertEquals(1, reads.get())

        val coldDelete = ProviderDisplaySummaryIndex(
            readKey = { id -> reads.incrementAndGet(); keys[id] },
            containsKey = { id -> reads.incrementAndGet(); keys.containsKey(id) },
            oauthConfigured = { false },
        )
        assertTrue(coldDelete.recordDelete(inst, inst.id))
        assertEquals(1L, coldDelete.generation(inst.id))
        assertEquals(2, reads.get())
    }

    @Test
    fun `oauth instance refreshes only its auth flag without decrypting key again`() {
        val keys = mutableMapOf("inst-0" to "oauth-old-token-1111")
        var authenticated = false
        val keyReads = AtomicInteger(0)
        val authReads = AtomicInteger(0)
        val index = ProviderDisplaySummaryIndex(
            readKey = { id -> keyReads.incrementAndGet(); keys[id] },
            containsKey = { id -> keys.containsKey(id) },
            oauthConfigured = { authReads.incrementAndGet(); authenticated },
        )
        val inst = instance(0, oauth = true)
        val initial = index.metadataFor(inst)
        assertEquals(1, keyReads.get())
        assertEquals(1, authReads.get())
        assertFalse(initial.isConfigured)
        assertEquals("oaut…1111", initial.maskedKey)

        authenticated = true
        assertTrue(index.recordSave(inst, inst.id, "oauth-new-token-2222"))
        keys[inst.id] = "oauth-new-token-2222"
        assertEquals(1, keyReads.get())
        val refreshed = index.metadataFor(inst)
        assertEquals(1, keyReads.get())
        assertEquals(2, authReads.get())
        assertTrue(refreshed.isConfigured)
        assertEquals("oaut…2222", refreshed.maskedKey)

        index.metadataFor(inst)
        assertEquals(1, keyReads.get())
        assertEquals(2, authReads.get())
    }

    @Test
    fun `oauth version change invalidates cached auth without re-reading key`() {
        val keys = mutableMapOf("inst-0" to "oauth-token-1111")
        var authenticated = false
        var version = 0L
        val keyReads = AtomicInteger(0)
        val authReads = AtomicInteger(0)
        val index = ProviderDisplaySummaryIndex(
            readKey = { id -> keyReads.incrementAndGet(); keys[id] },
            containsKey = { id -> keys.containsKey(id) },
            oauthConfigured = { authReads.incrementAndGet(); authenticated },
            oauthVersion = { version },
        )
        val inst = instance(0, oauth = true)
        assertFalse(index.metadataFor(inst).isConfigured)
        assertEquals(1, keyReads.get())
        assertEquals(1, authReads.get())

        authenticated = true
        version = 1L
        assertTrue(index.metadataFor(inst).isConfigured)
        assertEquals("key not re-read after oauth storage version bump", 1, keyReads.get())
        assertEquals(2, authReads.get())

        index.metadataFor(inst)
        assertEquals(2, authReads.get())

        authenticated = false
        version = 2L
        assertFalse(index.metadataFor(inst).isConfigured)
        assertEquals("key not re-read after logout version bump", 1, keyReads.get())
        assertEquals(3, authReads.get())
    }

    @Test
    fun `forget clears state so a reused instance id starts cold`() {
        val keys = mutableMapOf("inst-0" to "sk-forget-123456")
        val reads = AtomicInteger(0)
        val index = ProviderDisplaySummaryIndex(
            readKey = { id -> reads.incrementAndGet(); keys[id] },
            containsKey = { id -> keys.containsKey(id) },
            oauthConfigured = { false },
        )
        val inst = instance(0)
        index.metadataFor(inst)
        assertEquals(1, reads.get())
        assertTrue(index.recordSave(inst, inst.id, "sk-forget-654321"))
        keys[inst.id] = "sk-forget-654321"
        index.forget(inst.id)
        assertEquals(0L, index.generation(inst.id))
        index.metadataFor(inst)
        assertEquals(2, reads.get())
    }

    @Test
    fun `concurrent metadata reads and credential writes never throw`() {
        val keys = ConcurrentHashMap<String, String>().apply {
            for (i in 0 until 200) put("inst-$i", "sk-conc-$i-0000")
        }
        val index = ProviderDisplaySummaryIndex(
            readKey = { id -> keys[id] },
            containsKey = { id -> keys.containsKey(id) },
            oauthConfigured = { false },
        )
        val instances = (0 until 200).map { instance(it) }
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val done = CountDownLatch(8)
        repeat(6) { t ->
            pool.execute {
                try {
                    start.await()
                    val rnd = Random(t.toLong())
                    repeat(400) { step ->
                        val inst = instances[rnd.nextInt(instances.size)]
                        when (rnd.nextInt(4)) {
                            0 -> {
                                val key = "sk-conc-${inst.id}-$step"
                                index.recordSave(inst, inst.id, key)
                                keys[inst.id] = key
                            }
                            1 -> {
                                index.recordDelete(inst, inst.id)
                                keys.remove(inst.id)
                            }
                            else -> index.metadataFor(inst)
                        }
                    }
                } catch (e: Throwable) {
                    errors += e
                } finally {
                    done.countDown()
                }
            }
        }
        repeat(2) {
            pool.execute {
                try {
                    start.await()
                    repeat(200) { instances.forEach { index.metadataFor(it) } }
                } catch (e: Throwable) {
                    errors += e
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue(done.await(20, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertTrue("unexpected: $errors", errors.isEmpty())
    }
}
