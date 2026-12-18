package com.openminis.app.engine

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HookEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var rulesFile: File
    private var now = 0L

    @Before
    fun setUp() {
        rulesFile = tmp.newFile("hooks.json")
        now = 0L
    }

    private fun engine(
        ignoreBrokenRules: Boolean = false,
        trustPolicy: HookTrustPolicy = HookTrustPolicy.TrustOnFirstLoad,
        logger: EngineLogger = EngineLogger.NONE,
    ): HookEngine = HookEngine(
        rulesetPath = rulesFile.absolutePath,
        logger = logger,
        clock = { now },
        options = HookEngineOptions(
            ignoreBrokenRules = ignoreBrokenRules,
            trustPolicy = trustPolicy,
        ),
    )

    private fun writeRules(json: String) {
        rulesFile.writeText(json)
        // Advance both the file mtime and the engine clock past the reload
        // interval; content digest is the authoritative change detector.
        rulesFile.setLastModified(rulesFile.lastModified() + 2000)
        now += 10_000
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    @Test
    fun `pre block rule blocks`() {
        writeRules("""{"rules":[{"tool":"shell_execute","match":"rm -rf","action":"block","message":"no"}]}""")
        val v = engine().evaluatePre("shell_execute", """{"command":"rm -rf /"}""")
        assertEquals(HookEngine.Action.BLOCK, v!!.action)
        assertEquals("no", v.message)
    }

    @Test
    fun `pre warn rule warns with message`() {
        writeRules("""{"rules":[{"tool":"bg_run","match":"curl","action":"warn","message":"net access"}]}""")
        val v = engine().evaluatePre("bg_run", """{"command":"curl x"}""")
        assertEquals(HookEngine.Action.WARN, v!!.action)
        assertEquals("net access", v.message)
    }

    @Test
    fun `no matching rule returns null`() {
        writeRules("""{"rules":[{"tool":"shell_execute","match":"rm -rf","action":"block","message":"no"}]}""")
        assertNull(engine().evaluatePre("shell_execute", """{"command":"ls -la"}"""))
        assertNull(engine().evaluatePre("file_read", """{"command":"rm -rf /"}"""))
    }

    @Test
    fun `matching is case-insensitive`() {
        writeRules("""{"rules":[{"match":"rm -rf","action":"block","message":"no"}]}""")
        val v = engine().evaluatePre("shell_execute", """{"command":"RM -RF /"}""")
        assertEquals(HookEngine.Action.BLOCK, v!!.action)
    }

    @Test
    fun `post rules fire only in post phase`() {
        writeRules("""{"rules":[{"tool":"file_write","match":"\\.kt","action":"warn","phase":"post","message":"format it"}]}""")
        val e = engine()
        assertNull(e.evaluatePre("file_write", """{"path":"/x.kt"}"""))
        assertEquals("format it", e.evaluatePost("file_write", """{"path":"/x.kt"}""")!!.message)
    }

    @Test
    fun `post block degrades to warn`() {
        writeRules("""{"rules":[{"match":"x","action":"block","phase":"post","message":"too late"}]}""")
        val v = engine().evaluatePost("file_write", """{"path":"x"}""")
        assertEquals(HookEngine.Action.WARN, v!!.action)
        assertEquals("too late", v.message)
    }

    @Test
    fun `malformed ruleset fails closed by default`() {
        writeRules("this is not json")
        val e = engine()
        val v = e.evaluatePre("shell_execute", """{"command":"rm -rf /"}""")
        assertEquals(HookEngine.Action.BLOCK, v!!.action)
        assertTrue(v.message.contains("fail-closed"))
        assertTrue(e.status is HookRulesetStatus.Broken)
        assertEquals(HookEngine.Action.WARN, e.evaluatePost("t", "x")!!.action)
    }

    @Test
    fun `missing ruleset is absent not broken`() {
        rulesFile.delete()
        val e = engine()
        assertNull(e.evaluatePre("shell_execute", """{"command":"rm -rf /"}"""))
        assertEquals(HookRulesetStatus.Absent, e.status)
    }

    @Test
    fun `ignoreBrokenRules degrades failure to an explicit warning`() {
        writeRules("this is not json")
        val logs = mutableListOf<String>()
        val e = engine(
            ignoreBrokenRules = true,
            logger = EngineLogger { level, _, message -> logs += "$level:$message" },
        )
        val v = e.evaluatePre("t", "x")!!
        assertEquals(HookEngine.Action.WARN, v.action)
        assertTrue(v.message.contains("ignored"))
        assertTrue(logs.any { it.contains("WARNING") && it.contains("ignored") })
        val status = e.status as HookRulesetStatus.Broken
        assertTrue(status.ignoredByFlag)
    }

    @Test
    fun `invalid regex or unknown action is broken fail-closed`() {
        writeRules("""{"rules":[{"match":"[","action":"block","message":"bad"}]}""")
        val e = engine()
        assertEquals(HookEngine.Action.BLOCK, e.evaluatePre("t", "x")!!.action)
        assertTrue(e.status is HookRulesetStatus.Broken)

        writeRules("""{"rules":[{"match":"x","action":"explode","message":"bad"}]}""")
        val e2 = engine()
        assertEquals(HookEngine.Action.BLOCK, e2.evaluatePre("t", "x")!!.action)
    }

    @Test
    fun `blank message gets a default`() {
        writeRules("""{"rules":[{"match":"x","action":"warn"}]}""")
        assertEquals("hook engaged", engine().evaluatePre("t", "x")!!.message)
    }

    @Test
    fun `match input is capped - rule beyond the cap does not engage`() {
        writeRules("""{"rules":[{"match":"rm -rf","action":"block","message":"no"}]}""")
        val padded = """{"command":"${"a".repeat(2100)} rm -rf /"}"""
        assertNull(engine().evaluatePre("shell_execute", padded))
    }

    @Test
    fun `ruleset reloads after explicit trust of new content`() {
        writeRules("""{"rules":[{"match":"alpha","action":"block","message":"v1"}]}""")
        val e = engine()
        assertEquals(HookEngine.Action.BLOCK, e.evaluatePre("t", "alpha")!!.action)
        assertNull(e.evaluatePre("t", "beta"))
        writeRules("""{"rules":[{"match":"beta","action":"block","message":"v2"}]}""")
        assertTrue(e.trustCurrentRuleset())
        assertNull(e.evaluatePre("t", "alpha"))
        assertEquals(HookEngine.Action.BLOCK, e.evaluatePre("t", "beta")!!.action)
    }

    @Test
    fun `same mtime and length substitution is detected by digest and blocked`() {
        val v1 = """{"rules":[{"match":"alpha","action":"warn","message":"v1"}]}"""
        val v2 = """{"rules":[{"match":"bravo","action":"warn","message":"v2"}]}"""
        assertEquals(v1.length, v2.length)
        writeRules(v1)
        val e = engine()
        assertEquals(HookEngine.Action.WARN, e.evaluatePre("t", "alpha")!!.action)
        val originalMtime = rulesFile.lastModified()
        rulesFile.writeText(v2)
        rulesFile.setLastModified(originalMtime)
        now += 10_000

        val blocked = e.evaluatePre("t", "bravo")!!
        assertEquals(HookEngine.Action.BLOCK, blocked.action)
        assertTrue(blocked.message.contains("not trusted"))
        val status = e.status as HookRulesetStatus.Untrusted
        assertFalse(status.digest == status.trustedDigest)

        assertTrue(e.trustCurrentRuleset())
        assertEquals(HookEngine.Action.WARN, e.evaluatePre("t", "bravo")!!.action)
        assertTrue(e.status is HookRulesetStatus.Active)
    }

    @Test
    fun `pinned digest policy rejects a different ruleset digest`() {
        val trustedJson = """{"rules":[{"match":"alpha","action":"warn","message":"ok"}]}"""
        writeRules(trustedJson)
        val e = engine(trustPolicy = HookTrustPolicy.Pinned(setOf(sha256(trustedJson))))
        assertEquals(HookEngine.Action.WARN, e.evaluatePre("t", "alpha")!!.action)
        writeRules("""{"rules":[{"match":"bravo","action":"warn","message":"no"}]}""")
        assertEquals(HookEngine.Action.BLOCK, e.evaluatePre("t", "bravo")!!.action)
    }
}
