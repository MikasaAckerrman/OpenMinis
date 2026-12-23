package com.openminis.app.provider

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.auth.ClaudeOAuthManager
import com.openminis.app.auth.OAuthManager
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.ModelEntry
import com.openminis.app.data.model.ModelGroup
import com.openminis.app.data.model.ProviderConfig
import com.openminis.app.data.model.ProviderCredential
import com.openminis.app.data.model.ProviderInstance
import com.openminis.app.data.model.ProviderType
import com.openminis.app.data.repository.ProviderRepository
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/**
 * [P-45c] Non-UI suspend/IO provider-resolution contract for session open:
 * keys read and providers built off Main, OAuth/key/generation/config
 * staleness detection, group preferred-member fallback, disabled/credential
 * skipping, ordered fallback routes, deterministic new-chat defaults and
 * typed failures.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProviderSessionResolverTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    private lateinit var ctx: Context
    private lateinit var secretPrefs: SharedPreferences
    private lateinit var oauthPrefs: SharedPreferences
    private lateinit var savedOAuthFactory: (Context, String) -> SharedPreferences

    private class RecordingPrefs(
        private val delegate: SharedPreferences,
    ) : SharedPreferences by delegate {
        val readThreads: MutableList<Thread> =
            Collections.synchronizedList(mutableListOf())
        val reads: MutableList<String?> =
            Collections.synchronizedList(mutableListOf())

        override fun getString(key: String?, defValue: String?): String? {
            readThreads += Thread.currentThread()
            reads += key
            return delegate.getString(key, defValue)
        }
    }

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        secretPrefs = ctx.getSharedPreferences("p45c_secrets", Context.MODE_PRIVATE)
        secretPrefs.edit().clear().commit()
        oauthPrefs = ctx.getSharedPreferences("p45c_oauth", Context.MODE_PRIVATE)
        oauthPrefs.edit().clear().commit()
        savedOAuthFactory = OAuthManager.prefsFactoryForTest
        OAuthManager.prefsFactoryForTest = { _, _ -> oauthPrefs }
    }

    @After
    fun tearDown() {
        OAuthManager.prefsFactoryForTest = savedOAuthFactory
    }

    private fun injectPrefs(repo: ProviderRepository, prefs: SharedPreferences) {
        val field = ProviderRepository::class.java.getDeclaredField("encryptedPrefs\$delegate")
        field.isAccessible = true
        field.set(repo, lazyOf(prefs))
    }

    private fun newRepo(
        instances: List<ProviderInstance>,
        entries: List<ModelEntry>,
        groups: List<ModelGroup> = emptyList(),
        defaultGroupId: String? = null,
        prefs: SharedPreferences = secretPrefs,
    ): ProviderRepository {
        val cfg = ProviderConfig(
            instances = instances.toMutableList(),
            modelEntries = entries.toMutableList(),
            modelGroups = groups.toMutableList(),
            defaultPrimaryGroupId = defaultGroupId,
        )
        ctx.getSharedPreferences("provider_config", Context.MODE_PRIVATE).edit()
            .clear()
            .putString("config", json.encodeToString(ProviderConfig.serializer(), cfg))
            .commit()
        val repo = ProviderRepository(ctx)
        injectPrefs(repo, prefs)
        return repo
    }

    private fun instance(
        id: String,
        enabled: Boolean = true,
        base: String? = null,
        createdAt: Long = 1_000L,
    ): ProviderInstance = ProviderInstance(
        id = id,
        label = id,
        providerType = ProviderType.openAI,
        credentialType = ProviderCredential.apiKey,
        isEnabled = enabled,
        customBaseURL = base,
        createdAt = createdAt,
    )

    private fun oauthInstance(id: String): ProviderInstance = ProviderInstance(
        id = id,
        label = id,
        providerType = ProviderType.anthropic,
        credentialType = ProviderCredential.oauth,
        createdAt = 1_000L,
    )

    private fun entry(id: String, instanceId: String, modelId: String = id): ModelEntry =
        ModelEntry(
            providerInstanceId = instanceId,
            baseModel = LLMModel(id = modelId, displayName = modelId, provider = "test"),
            uuid = "$instanceId/$modelId",
        )

    private fun group(id: String, vararg memberIds: String): ModelGroup =
        ModelGroup(id = id, name = id, memberEntryIds = memberIds.toMutableList())

    private fun putKey(instanceId: String, key: String) {
        secretPrefs.edit().putString("apikey_$instanceId", key).commit()
    }

    @Test
    fun `entry resolution reads key and builds provider off main`() = runBlocking {
        val eIo = entry("e-io", "inst-io", "m-io")
        val repo = newRepo(
            instances = listOf(instance("inst-io")),
            entries = listOf(eIo),
        )
        withTimeout(10_000) { repo.awaitConfigLoaded() }
        putKey("inst-io", "sk-io")
        val recording = RecordingPrefs(secretPrefs)
        injectPrefs(repo, recording)
        val builderThreads = Collections.synchronizedList(mutableListOf<Thread>())
        val resolver = ProviderSessionResolver(repo, ctx)
        resolver.providerBuilderForTest = { inst, key, model ->
            builderThreads += Thread.currentThread()
            ProviderFactory.create(inst, key, model, ctx)
        }

        val mainThread = Looper.getMainLooper().thread
        val result = resolver.resolveEntry(eIo.id)

        assertTrue("expected Ready, got $result", result is ProviderResolution.Ready)
        result as ProviderResolution.Ready
        assertEquals(eIo.id, result.entry.id)
        assertEquals("inst-io", result.instance.id)
        assertEquals("m-io", result.provider.model.id)
        assertEquals(null, result.group)
        assertEquals(1, builderThreads.size)
        assertFalse(builderThreads[0] === mainThread)
        assertTrue(recording.reads.contains("apikey_inst-io"))
        assertTrue(recording.readThreads.isNotEmpty())
        assertTrue(recording.readThreads.none { it === mainThread })
    }

    @Test
    fun `missing credential and credential generation changes are explicit`() = runBlocking {
        val eKey = entry("e-key", "inst-key")
        val repo = newRepo(
            instances = listOf(instance("inst-key")),
            entries = listOf(eKey),
        )
        val resolver = ProviderSessionResolver(repo, ctx)

        val missing = resolver.resolveEntry(eKey.id)
        assertTrue(missing is ProviderResolution.Unavailable)
        missing as ProviderResolution.Unavailable
        assertEquals(ProviderResolutionReason.MissingCredential, missing.reason)
        assertEquals(eKey.id, missing.entryId)
        assertEquals(0, repo.credentialGeneration.value)

        repo.saveApiKey("inst-key", "sk-one")
        assertEquals(1, repo.credentialGeneration.value)
        val ready = resolver.resolveEntry(eKey.id)
        assertTrue("expected Ready, got $ready", ready is ProviderResolution.Ready)
        ready as ProviderResolution.Ready
        assertEquals(1, ready.credentialGeneration)
        assertEquals(OAuthManager.authVersion(), ready.oauthVersion)
        assertEquals(repo.credentialGeneration.value, ready.credentialGeneration)

        repo.deleteApiKey("inst-key")
        assertEquals(2, repo.credentialGeneration.value)
        val afterDelete = resolver.resolveEntry(eKey.id)
        assertTrue(afterDelete is ProviderResolution.Unavailable)
        assertEquals(
            ProviderResolutionReason.MissingCredential,
            (afterDelete as ProviderResolution.Unavailable).reason,
        )
    }

    @Test
    fun `group resolution honors preferred enabled member and falls back to first enabled`() = runBlocking {
        val eOff = entry("e-off", "inst-off")
        val eOne = entry("e-one", "inst-on")
        val eTwo = entry("e-two", "inst-on")
        val repo = newRepo(
            instances = listOf(
                instance("inst-off", enabled = false),
                instance("inst-on"),
            ),
            entries = listOf(eOff, eOne, eTwo),
            groups = listOf(group("grp", eOff.id, eOne.id, eTwo.id)),
        )
        putKey("inst-off", "sk-off")
        putKey("inst-on", "sk-on")
        val resolver = ProviderSessionResolver(repo, ctx)

        val preferred = resolver.resolveGroup("grp", preferredEntryId = eTwo.id)
        assertTrue("expected Ready, got $preferred", preferred is ProviderResolution.Ready)
        preferred as ProviderResolution.Ready
        assertEquals(eTwo.id, preferred.entry.id)
        assertEquals("grp", preferred.group?.id)

        val disabledPreferred = resolver.resolveGroup("grp", preferredEntryId = eOff.id)
        assertTrue(disabledPreferred is ProviderResolution.Ready)
        assertEquals(eOne.id, (disabledPreferred as ProviderResolution.Ready).entry.id)

        val noPref = resolver.resolveGroup("grp")
        assertTrue(noPref is ProviderResolution.Ready)
        assertEquals(eOne.id, (noPref as ProviderResolution.Ready).entry.id)

        val missingGroup = resolver.resolveGroup("nope")
        assertTrue(missingGroup is ProviderResolution.Unavailable)
        assertEquals(
            ProviderResolutionReason.MissingGroup,
            (missingGroup as ProviderResolution.Unavailable).reason,
        )
    }

    @Test
    fun `group with only disabled members is unavailable`() = runBlocking {
        val eOff = entry("e-off", "inst-off")
        val repo = newRepo(
            instances = listOf(instance("inst-off", enabled = false)),
            entries = listOf(eOff),
            groups = listOf(group("grp", eOff.id)),
        )
        val result = ProviderSessionResolver(repo, ctx).resolveGroup("grp")
        assertTrue(result is ProviderResolution.Unavailable)
        assertEquals(
            ProviderResolutionReason.NoEnabledMember,
            (result as ProviderResolution.Unavailable).reason,
        )
    }

    @Test
    fun `binding restore handles group entry and invalid payloads`() = runBlocking {
        val e1 = entry("e1", "inst-bind")
        val e2 = entry("e2", "inst-bind")
        val repo = newRepo(
            instances = listOf(instance("inst-bind")),
            entries = listOf(e1, e2),
            groups = listOf(group("grp", e1.id, e2.id)),
        )
        putKey("inst-bind", "sk-bind")
        val resolver = ProviderSessionResolver(repo, ctx)

        val fromGroup = resolver.restoreBinding(
            """{"type":"group","groupId":"grp","lastEntryId":"${e2.id}"}""",
        )
        assertTrue(fromGroup is ProviderResolution.Ready)
        fromGroup as ProviderResolution.Ready
        assertEquals(e2.id, fromGroup.entry.id)
        assertEquals("grp", fromGroup.group?.id)

        val fromEntry = resolver.restoreBinding("""{"type":"entry","entryId":"${e1.id}"}""")
        assertTrue(fromEntry is ProviderResolution.Ready)
        assertEquals(e1.id, (fromEntry as ProviderResolution.Ready).entry.id)
        assertEquals(null, fromEntry.group)

        for (bad in listOf(null, "", "{bad json", "{}", """{"type":"entry"}""", """{"type":"group"}""")) {
            val result = resolver.restoreBinding(bad)
            assertTrue("expected InvalidBinding for $bad, got $result", result is ProviderResolution.Unavailable)
            assertEquals(
                ProviderResolutionReason.InvalidBinding,
                (result as ProviderResolution.Unavailable).reason,
            )
        }

        val missingEntry = resolver.restoreBinding("""{"type":"entry","entryId":"gone"}""")
        assertEquals(
            ProviderResolutionReason.MissingEntry,
            (missingEntry as ProviderResolution.Unavailable).reason,
        )
        val missingGroup = resolver.restoreBinding("""{"type":"group","groupId":"gone"}""")
        assertEquals(
            ProviderResolutionReason.MissingGroup,
            (missingGroup as ProviderResolution.Unavailable).reason,
        )
    }

    @Test
    fun `new chat prefers usable default group`() = runBlocking {
        val eGroup = entry("e-group", "inst-new")
        val repo = newRepo(
            instances = listOf(instance("inst-new", createdAt = 2_000L)),
            entries = listOf(eGroup, entry("e-last", "inst-new")),
            groups = listOf(group("grp", eGroup.id)),
            defaultGroupId = "grp",
        )
        putKey("inst-new", "sk-new")

        val result = ProviderSessionResolver(repo, ctx).resolveNewChat()
        assertTrue("expected Ready, got $result", result is ProviderResolution.Ready)
        result as ProviderResolution.Ready
        assertEquals(eGroup.id, result.entry.id)
        assertEquals("grp", result.group?.id)
    }

    @Test
    fun `new chat falls back to last used when group is unusable`() = runBlocking {
        val eGroup = entry("e-group", "inst-off")
        val eLast = entry("e-last", "inst-new")
        val repo = newRepo(
            instances = listOf(
                instance("inst-off", enabled = false, createdAt = 3_000L),
                instance("inst-new", createdAt = 2_000L),
            ),
            entries = listOf(eGroup, eLast, entry("e-newest", "inst-new")),
            groups = listOf(group("grp", eGroup.id)),
            defaultGroupId = "grp",
        )
        putKey("inst-new", "sk-new")
        repo.lastUsedEntryId = eLast.id

        val result = ProviderSessionResolver(repo, ctx).resolveNewChat()
        assertTrue("expected Ready, got $result", result is ProviderResolution.Ready)
        result as ProviderResolution.Ready
        assertEquals(eLast.id, result.entry.id)
        assertEquals(null, result.group)
    }

    @Test
    fun `new chat falls back to newest text entry without group or last used`() = runBlocking {
        val eNewB = entry("e-new-b", "inst-new")
        val repo = newRepo(
            instances = listOf(
                instance("inst-old", createdAt = 1_000L),
                instance("inst-new", createdAt = 2_000L),
            ),
            entries = listOf(
                entry("e-old", "inst-old"),
                entry("e-new-a", "inst-new"),
                eNewB,
            ),
        )
        putKey("inst-old", "sk-old")
        putKey("inst-new", "sk-new")

        val result = ProviderSessionResolver(repo, ctx).resolveNewChat()
        assertTrue("expected Ready, got $result", result is ProviderResolution.Ready)
        assertEquals(eNewB.id, (result as ProviderResolution.Ready).entry.id)
    }

    @Test
    fun `new chat with no entries is unavailable`() = runBlocking {
        val repo = newRepo(instances = emptyList(), entries = emptyList())
        val result = ProviderSessionResolver(repo, ctx).resolveNewChat()
        assertTrue(result is ProviderResolution.Unavailable)
        assertEquals(
            ProviderResolutionReason.MissingEntry,
            (result as ProviderResolution.Unavailable).reason,
        )
    }

    @Test
    fun `credential change during build retries and never returns stale provider`() = runBlocking {
        val eSwap = entry("e-swap", "inst-swap")
        val repo = newRepo(
            instances = listOf(instance("inst-swap")),
            entries = listOf(eSwap),
        )
        putKey("inst-swap", "sk-old")
        val resolver = ProviderSessionResolver(repo, ctx)
        val keysSeen = mutableListOf<String>()
        var calls = 0
        resolver.providerBuilderForTest = { inst, key, model ->
            keysSeen += key
            if (calls++ == 0) repo.saveApiKey(inst.id, "sk-new")
            ProviderFactory.create(inst, key, model, ctx)
        }

        val result = resolver.resolveEntry(eSwap.id)
        assertTrue("expected Ready, got $result", result is ProviderResolution.Ready)
        result as ProviderResolution.Ready
        assertEquals(listOf("sk-old", "sk-new"), keysSeen)
        assertEquals(1, result.credentialGeneration)
        assertEquals(1, repo.credentialGeneration.value)

        // Changing the credential on every attempt must fail closed.
        resolver.providerBuilderForTest = { inst, key, model ->
            repo.saveApiKey(inst.id, "$key-next")
            ProviderFactory.create(inst, key, model, ctx)
        }
        val stale = resolver.resolveEntry(eSwap.id)
        assertTrue("expected Stale, got $stale", stale is ProviderResolution.Stale)
        stale as ProviderResolution.Stale
        assertEquals(2, stale.attempts)
        assertEquals(eSwap.id, stale.entryId)
    }

    @Test
    fun `oauth version change during build retries with fresh snapshot`() = runBlocking {
        val eOauth = entry("e-oauth", "inst-oauth", "claude-sonnet-4-6")
        val repo = newRepo(
            instances = listOf(oauthInstance("inst-oauth")),
            entries = listOf(eOauth),
        )
        putKey("inst-oauth", "legacy-token")
        val manager = ClaudeOAuthManager(ctx, "inst-oauth")
        val resolver = ProviderSessionResolver(repo, ctx)
        var calls = 0
        resolver.providerBuilderForTest = { inst, key, model ->
            if (calls++ == 0) manager.saveManualBearerToken("manual-bearer-1")
            ProviderFactory.create(inst, key, model, ctx)
        }

        val before = OAuthManager.authVersion()
        val result = resolver.resolveEntry(eOauth.id)
        assertTrue("expected Ready, got $result", result is ProviderResolution.Ready)
        result as ProviderResolution.Ready
        assertEquals(2, calls)
        assertTrue(result.oauthVersion > before)
        assertEquals(OAuthManager.authVersion(), result.oauthVersion)
        assertEquals(ProviderCredential.oauth, result.instance.credentialType)
        assertEquals("Anthropic", result.provider.name)
    }

    @Test
    fun `factory failure is typed and does not leak key material`() = runBlocking {
        val eFail = entry("e-fail", "inst-fail")
        val repo = newRepo(
            instances = listOf(instance("inst-fail")),
            entries = listOf(eFail),
        )
        putKey("inst-fail", "sk-secret-value")
        val resolver = ProviderSessionResolver(repo, ctx)
        resolver.providerBuilderForTest = { _, _, _ -> throw IllegalArgumentException("sk-secret-value") }

        val result = resolver.resolveEntry(eFail.id)
        assertTrue("expected Failed, got $result", result is ProviderResolution.Failed)
        result as ProviderResolution.Failed
        assertEquals("IllegalArgumentException", result.errorType)
        assertEquals(eFail.id, result.entryId)
        assertFalse(result.toString().contains("sk-secret-value"))
    }

    @Test
    fun `next fallback skips disabled and missing keys and cycles through members`() = runBlocking {
        val e1 = entry("e1", "inst-1")
        val e2 = entry("e2", "inst-2")
        val e3 = entry("e3", "inst-3")
        val e4 = entry("e4", "inst-4")
        val repo = newRepo(
            instances = listOf(
                instance("inst-1"),
                instance("inst-2", enabled = false),
                instance("inst-3"),
                instance("inst-4"),
            ),
            entries = listOf(e1, e2, e3, e4),
            groups = listOf(group("grp", e1.id, e2.id, e3.id, e4.id)),
        )
        putKey("inst-1", "sk-1")
        putKey("inst-2", "sk-2")
        putKey("inst-4", "sk-4")
        val resolver = ProviderSessionResolver(repo, ctx)

        val next = resolver.resolveNextFallback("grp", e1.id)
        assertTrue("expected Ready, got $next", next is ProviderResolution.Ready)
        assertEquals(e4.id, (next as ProviderResolution.Ready).entry.id)

        val afterTwo = resolver.resolveNextFallback("grp", e2.id)
        assertTrue(afterTwo is ProviderResolution.Ready)
        assertEquals(e4.id, (afterTwo as ProviderResolution.Ready).entry.id)

        val wrapped = resolver.resolveNextFallback("grp", e4.id)
        assertTrue(wrapped is ProviderResolution.Ready)
        assertEquals(e1.id, (wrapped as ProviderResolution.Ready).entry.id)

        val missingGroup = resolver.resolveNextFallback("nope", e1.id)
        assertEquals(
            ProviderResolutionReason.MissingGroup,
            (missingGroup as ProviderResolution.Unavailable).reason,
        )
        val missingCurrent = resolver.resolveNextFallback("grp", "e-missing")
        assertEquals(
            ProviderResolutionReason.MissingEntry,
            (missingCurrent as ProviderResolution.Unavailable).reason,
        )
    }

    @Test
    fun `fallback chain orders after current route dedups same route and keeps other endpoint`() = runBlocking {
        val eA = entry("eA", "inst-a", "m1")
        val eB = entry("eB", "inst-b", "m1")
        val eC = entry("eC", "inst-d", "m1")
        val eD = entry("eD", "inst-a", "m2")
        val eE = entry("eE", "inst-e", "m3")
        val eF = entry("eF", "inst-f", "m4")
        val repo = newRepo(
            instances = listOf(
                instance("inst-a", base = "https://a.test/v1"),
                instance("inst-b", base = "https://b.test/v1"),
                instance("inst-d", base = "https://a.test/v1"),
                instance("inst-e", enabled = false, base = "https://e.test/v1"),
                instance("inst-f", base = "https://f.test/v1"),
            ),
            entries = listOf(eA, eB, eC, eD, eE, eF),
            groups = listOf(group("grp", eA.id, eB.id, eC.id, eD.id, eE.id, eF.id)),
        )
        putKey("inst-a", "sk-a")
        putKey("inst-b", "sk-b")
        putKey("inst-d", "sk-d")
        putKey("inst-e", "sk-e")
        // inst-f intentionally has no credential.
        val resolver = ProviderSessionResolver(repo, ctx)

        val chain = resolver.resolveFallbackChain("grp", eA.id)
        assertEquals(listOf(eB.id, eD.id), chain.map { it.entry.id })
        assertEquals(listOf("m1", "m2"), chain.map { it.provider.model.id })
        assertTrue(chain.all { it.group?.id == "grp" })
        assertTrue(chain.all { it.credentialGeneration == repo.credentialGeneration.value })

        assertTrue(resolver.resolveFallbackChain("nope", eA.id).isEmpty())

        // If the snapshot changes on every build attempt the chain fails closed.
        var calls = 0
        resolver.providerBuilderForTest = { inst, key, model ->
            calls++
            repo.saveApiKey(inst.id, "$key-$calls")
            ProviderFactory.create(inst, key, model, ctx)
        }
        assertTrue(resolver.resolveFallbackChain("grp", eA.id).isEmpty())
    }

    @Test
    fun `fallback chain from null current starts at member order`() = runBlocking {
        val eA = entry("eA", "inst-a", "m1")
        val eB = entry("eB", "inst-b", "m2")
        val repo = newRepo(
            instances = listOf(
                instance("inst-a", base = "https://a.test/v1"),
                instance("inst-b", base = "https://b.test/v1"),
            ),
            entries = listOf(eA, eB),
            groups = listOf(group("grp", eA.id, eB.id)),
        )
        putKey("inst-a", "sk-a")
        putKey("inst-b", "sk-b")
        val chain = ProviderSessionResolver(repo, ctx).resolveFallbackChain("grp", null)
        assertEquals(listOf(eA.id, eB.id), chain.map { it.entry.id })
    }
}
