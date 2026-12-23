package com.openminis.app.data.repository

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.auth.OAuthManager
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.ModelEntry
import com.openminis.app.data.model.ProviderConfig
import com.openminis.app.data.model.ProviderCredential
import com.openminis.app.data.model.ProviderInstance
import com.openminis.app.data.model.ProviderType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * [P-43c] Repository-level contract for provider summaries and persistence:
 * decrypt counter with N=200 instances, O(N+M) entry scan, per-instance
 * credential generation, off-main reads, coalesced saveConfig persistence and
 * concurrent summary/save safety.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProviderP43ContractTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    private class CountingPrefs(
        private val delegate: SharedPreferences,
    ) : SharedPreferences by delegate {
        val getStringCalls = AtomicInteger(0)
        val containsCalls = AtomicInteger(0)
        val readThreads: MutableSet<Thread> =
            Collections.synchronizedSet(mutableSetOf())

        override fun getString(key: String?, defValue: String?): String? {
            getStringCalls.incrementAndGet()
            readThreads += Thread.currentThread()
            return delegate.getString(key, defValue)
        }

        override fun contains(key: String?): Boolean {
            containsCalls.incrementAndGet()
            return delegate.contains(key)
        }
    }

    private class CountingList<T>(
        private val delegate: MutableList<T>,
    ) : MutableList<T> by delegate {
        val iteratorCalls = AtomicInteger(0)
        val visited = AtomicInteger(0)

        override fun iterator(): MutableIterator<T> {
            iteratorCalls.incrementAndGet()
            val inner = delegate.iterator()
            return object : MutableIterator<T> {
                override fun hasNext(): Boolean = inner.hasNext()
                override fun next(): T {
                    visited.incrementAndGet()
                    return inner.next()
                }

                override fun remove() = inner.remove()
            }
        }
    }

    private class TestOAuthManager(context: Context, id: String) : OAuthManager(context, id) {
        override val authURL: String = "https://example.test/auth"
        override val tokenURL: String = "https://example.test/token"
        override val clientId: String = "test-client"
        override val clientSecret: String? = null
        override val callbackPort: Int = 0
        override val redirectPath: String = ""
        override val scopes: String = ""

        fun saveBaseTokens(json: JSONObject) = saveTokens(json)
        fun saveSubclassTokens(json: JSONObject) = saveOAuthString("tokens", json.toString())
    }

    private fun buildConfig(n: Int, entriesPerInstance: Int): Pair<ProviderConfig, List<ModelEntry>> {
        val instances = (0 until n).map { i ->
            ProviderInstance(
                id = "inst-$i",
                label = "Inst $i",
                providerType = ProviderType.openRouter,
                credentialType = ProviderCredential.apiKey,
                createdAt = 1_000L + i,
            )
        }.toMutableList()
        val entries = mutableListOf<ModelEntry>()
        for (i in 0 until n) {
            for (j in 0 until entriesPerInstance) {
                entries += ModelEntry(
                    providerInstanceId = "inst-$i",
                    baseModel = LLMModel(id = "m-$i-$j", displayName = "M$i-$j", provider = "test"),
                    uuid = "inst-$i/m-$i-$j",
                    isHidden = i == 3 && j == 0,
                )
            }
        }
        return ProviderConfig(instances = instances, modelEntries = entries) to entries
    }

    private fun newRepo(ctx: Context, cfg: ProviderConfig): ProviderRepository {
        val configPrefs = ctx.getSharedPreferences("provider_config", Context.MODE_PRIVATE)
        configPrefs.edit()
            .putString("config", json.encodeToString(ProviderConfig.serializer(), cfg))
            .commit()
        return ProviderRepository(ctx)
    }

    private fun injectCountingPrefs(repo: ProviderRepository, delegate: SharedPreferences): CountingPrefs {
        val counting = CountingPrefs(delegate)
        val field = ProviderRepository::class.java.getDeclaredField("encryptedPrefs\$delegate")
        field.isAccessible = true
        field.set(repo, lazyOf(counting))
        return counting
    }

    @Test
    fun `summary pass is O(N plus M) off-main and decrypts each key once`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val (cfg, entries) = buildConfig(n = 200, entriesPerInstance = 5)
        val repo = newRepo(ctx, cfg)
        withTimeout(10_000) { repo.awaitConfigLoaded() }
        assertEquals(200, repo.config.value.instances.size)

        val secretPrefs = ctx.getSharedPreferences("p43_secret_summary", Context.MODE_PRIVATE)
        secretPrefs.edit().apply {
            clear()
            for (i in 0 until 200) putString("apikey_inst-$i", "sk-key-$i-12345678")
            commit()
        }
        val counting = injectCountingPrefs(repo, secretPrefs)

        val flowField = ProviderRepository::class.java.getDeclaredField("_config")
        flowField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val configFlow = flowField.get(repo) as MutableStateFlow<ProviderConfig>
        val current = configFlow.value
        val countingEntries = CountingList(current.modelEntries)
        configFlow.value = current.copy(
            modelEntries = countingEntries,
            revision = current.revision + 1,
        )
        // StateFlow's equality check iterates the new list once; count only
        // the summary pass itself.
        countingEntries.iteratorCalls.set(0)
        countingEntries.visited.set(0)

        val summaries = repo.computeDisplaySummariesForTest()
        assertEquals(200, summaries.size)
        assertEquals(5, summaries.getValue("inst-0").modelCount)
        assertEquals(4, summaries.getValue("inst-3").modelCount)
        assertEquals("sk-k…5678", summaries.getValue("inst-0").maskedKey)
        assertTrue(summaries.values.all { it.isConfigured })
        assertEquals("each key decrypted once", 200, counting.getStringCalls.get())
        assertTrue(
            "key reads must not run on the main thread",
            counting.readThreads.none { it === Looper.getMainLooper().thread },
        )
        assertEquals("one entry scan per pass", 1, countingEntries.iteratorCalls.get())
        assertEquals("all entries visited once", entries.size, countingEntries.visited.get())

        counting.getStringCalls.set(0)
        repeat(25) { i ->
            val inst = repo.config.value.instances[0]
            repo.updateInstance(inst.copy(label = "Renamed-$i"))
        }
        val afterRenames = repo.computeDisplaySummariesForTest()
        assertEquals("config-only revisions decrypt no keys", 0, counting.getStringCalls.get())
        assertEquals(200, afterRenames.size)
        assertEquals(5, afterRenames.getValue("inst-0").modelCount)
        withTimeout(10_000) { repo.awaitPersistenceIdle() }
    }

    @Test
    fun `key change and delete refresh only that row without decrypting`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val (cfg, _) = buildConfig(n = 200, entriesPerInstance = 5)
        val repo = newRepo(ctx, cfg)
        withTimeout(10_000) { repo.awaitConfigLoaded() }

        val secretPrefs = ctx.getSharedPreferences("p43_secret_keys", Context.MODE_PRIVATE)
        secretPrefs.edit().apply {
            clear()
            for (i in 0 until 200) putString("apikey_inst-$i", "sk-key-$i-12345678")
            commit()
        }
        val counting = injectCountingPrefs(repo, secretPrefs)
        assertEquals(200, repo.computeDisplaySummariesForTest().size)
        assertEquals(200, counting.getStringCalls.get())
        counting.getStringCalls.set(0)
        counting.containsCalls.set(0)

        val gen0 = repo.credentialGeneration.value
        repo.saveApiKey("inst-7", "sk-key-7-new-9999")
        assertEquals(gen0 + 1, repo.credentialGeneration.value)
        assertEquals("warm save must not decrypt", 0, counting.getStringCalls.get())

        val changed = repo.computeDisplaySummariesForTest()
        assertEquals("sk-k…9999", changed.getValue("inst-7").maskedKey)
        assertTrue(changed.getValue("inst-7").isConfigured)
        assertEquals("sk-k…5678", changed.getValue("inst-8").maskedKey)
        assertEquals(0, counting.getStringCalls.get())

        repo.saveApiKey("inst-7", "sk-key-7-new-9999")
        assertEquals("no-op rewrite must not bump", gen0 + 1, repo.credentialGeneration.value)

        repo.deleteApiKey("inst-7")
        assertEquals(gen0 + 2, repo.credentialGeneration.value)
        assertEquals("warm delete must not touch the store", 0, counting.getStringCalls.get())
        assertEquals(0, counting.containsCalls.get())
        val deleted = repo.computeDisplaySummariesForTest()
        assertNull(deleted.getValue("inst-7").maskedKey)
        assertFalse(deleted.getValue("inst-7").isConfigured)
        assertEquals(5, deleted.getValue("inst-7").modelCount)
        assertEquals(0, counting.getStringCalls.get())

        repo.deleteApiKey("inst-7")
        assertEquals("deleting an absent key must not bump", gen0 + 2, repo.credentialGeneration.value)
        withTimeout(10_000) { repo.awaitPersistenceIdle() }
    }

    @Test
    fun `saveConfig burst coalesces and persists the final snapshot`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val (cfg, _) = buildConfig(n = 2, entriesPerInstance = 1)
        val repo = newRepo(ctx, cfg)
        withTimeout(10_000) { repo.awaitConfigLoaded() }

        for (i in 0 until 100) {
            repo.addEntry(
                ModelEntry(
                    providerInstanceId = "inst-0",
                    baseModel = LLMModel(id = "custom-$i", displayName = "C$i", provider = "test"),
                    isCustom = true,
                    uuid = "inst-0/custom-$i",
                ),
            )
        }
        withTimeout(15_000) { repo.awaitPersistenceIdle() }

        val configPrefs = ctx.getSharedPreferences("provider_config", Context.MODE_PRIVATE)
        val mirror = configPrefs.getString("config", null)
        val persisted = json.decodeFromString(ProviderConfig.serializer(), mirror!!)
        assertEquals(
            repo.config.value.modelEntries.map { it.uuid }.toSet(),
            persisted.modelEntries.map { it.uuid }.toSet(),
        )
        assertTrue(persisted.modelEntries.any { it.uuid == "inst-0/custom-99" })
        assertEquals(102, persisted.modelEntries.size)
    }

    @Test
    fun `concurrent summary passes and entry saves do not throw`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val (cfg, _) = buildConfig(n = 50, entriesPerInstance = 3)
        val repo = newRepo(ctx, cfg)
        withTimeout(10_000) { repo.awaitConfigLoaded() }
        val secretPrefs = ctx.getSharedPreferences("p43_secret_conc", Context.MODE_PRIVATE)
        secretPrefs.edit().apply {
            clear()
            for (i in 0 until 50) putString("apikey_inst-$i", "sk-conc-$i-12345678")
            commit()
        }
        injectCountingPrefs(repo, secretPrefs)

        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val writers = (0 until 2).map { t ->
            Thread {
                try {
                    repeat(10) {
                        repo.replaceEntries(
                            "inst-$t",
                            (0 until 10).map { i ->
                                LLMModel(
                                    id = "r$t-$i",
                                    displayName = "R$t-$i",
                                    provider = "test",
                                )
                            },
                        )
                    }
                } catch (e: Throwable) {
                    errors += e
                }
            }
        }
        writers.forEach { it.start() }
        try {
            repeat(20) {
                repo.computeDisplaySummariesForTest()
            }
        } catch (e: Throwable) {
            errors += e
        }
        writers.forEach { it.join(10_000) }
        withTimeout(15_000) { repo.awaitPersistenceIdle() }
        assertTrue("unexpected: $errors", errors.isEmpty())
        assertEquals(10, repo.config.value.modelEntries.count { it.providerInstanceId == "inst-0" })
        assertEquals(10, repo.config.value.modelEntries.count { it.providerInstanceId == "inst-1" })
    }

    @Test
    fun `oauth storage changes outside saveApiKey invalidate summary without recordSave`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cfg = ProviderConfig(
            instances = mutableListOf(
                ProviderInstance(
                    id = "oauth-0",
                    label = "OAuth 0",
                    providerType = ProviderType.openAI,
                    credentialType = ProviderCredential.oauth,
                    createdAt = 1_000L,
                ),
            ),
        )
        val repo = newRepo(ctx, cfg)
        withTimeout(10_000) { repo.awaitConfigLoaded() }
        val secretPrefs = ctx.getSharedPreferences("p43_oauth_secret", Context.MODE_PRIVATE)
        secretPrefs.edit().clear().commit()
        injectCountingPrefs(repo, secretPrefs)

        val oauthPrefs = ctx.getSharedPreferences("p43_oauth_prefs", Context.MODE_PRIVATE)
        oauthPrefs.edit().clear().commit()
        val previousFactory = OAuthManager.prefsFactoryForTest
        OAuthManager.prefsFactoryForTest = { _, _ -> oauthPrefs }
        try {
            val inst = repo.config.value.instances.first { it.id == "oauth-0" }
            val manager = OAuthManager.forInstance(ctx, inst)!!
            assertFalse(repo.computeDisplaySummariesForTest().getValue("oauth-0").isConfigured)

            // Manual bearer write (UI / import path) — no saveApiKey / recordSave.
            manager.saveManualBearerToken("manual-token-1234")
            assertTrue(repo.computeDisplaySummariesForTest().getValue("oauth-0").isConfigured)

            manager.deleteManualBearerToken()
            assertFalse(repo.computeDisplaySummariesForTest().getValue("oauth-0").isConfigured)

            // Structured token import (export/import path).
            manager.importStoredTokensJson(
                """{"access_token":"imported-access","refresh_token":"rt","expire_at":9999999999999}""",
            )
            assertTrue(repo.computeDisplaySummariesForTest().getValue("oauth-0").isConfigured)

            // Logout clears the OAuth store.
            manager.logout()
            assertFalse(repo.computeDisplaySummariesForTest().getValue("oauth-0").isConfigured)

            // Base saveTokens (exchange / refresh path) and subclass saveOAuthString.
            val baseManager = TestOAuthManager(ctx, inst.id)
            baseManager.saveBaseTokens(JSONObject().put("access_token", "base-at"))
            assertTrue(repo.computeDisplaySummariesForTest().getValue("oauth-0").isConfigured)

            val subclassManager = TestOAuthManager(ctx, inst.id)
            subclassManager.saveSubclassTokens(JSONObject().put("access_token", "subclass-at"))
            assertTrue(repo.computeDisplaySummariesForTest().getValue("oauth-0").isConfigured)

            manager.logout()
            assertFalse(repo.computeDisplaySummariesForTest().getValue("oauth-0").isConfigured)
        } finally {
            OAuthManager.prefsFactoryForTest = previousFactory
        }
    }
}
