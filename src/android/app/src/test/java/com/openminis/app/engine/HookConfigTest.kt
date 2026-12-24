@file:Suppress("MagicNumber")

package com.openminis.app.engine

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [P-52] hooks.json executable schema, trust/digest policy and compatibility. */
class HookConfigTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var hooksFile: File
    private var now = 0L

    @Before
    fun setUp() {
        hooksFile = tmp.newFile("hooks.json")
        now = 0L
    }

    private fun write(json: String) {
        hooksFile.writeText(json)
        now += 10_000
    }

    private fun engine(
        policy: HookTrustPolicy = HookTrustPolicy.TrustOnFirstLoad,
        store: File? = null,
    ): HookEngine = HookEngine(
        rulesetPath = hooksFile.absolutePath,
        clock = { now },
        options = HookEngineOptions(
            trustPolicy = policy,
            trustStorePath = store?.absolutePath,
        ),
    )

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun allEventsConfig(enabled: Boolean = true): String = """
        {
          "rules": [{"tool":"file_write","match":"secret","action":"block","message":"no"}],
          "enabled": $enabled,
          "timeoutMs": 15000,
          "maxOutputBytes": 4096,
          "events": {
            "SessionStart": [{"matcher":"startup|resume","hooks":[
              {"type":"process","command":"/usr/bin/env","args":["sh"],"onError":"allow","statusMessage":"start"}
            ]}],
            "UserPromptSubmit": [{"matcher":"*","hooks":[
              {"type":"command","command":"echo ok","timeout":5}
            ]}],
            "PreToolUse": [{"matcher":"shell_.*","hooks":[
              {"type":"process","command":"guard"}
            ]}],
            "PermissionRequest": [{"hooks":[
              {"type":"command","command":"sh check.sh","shell":"/bin/sh"}
            ]}],
            "PostToolUse": [{"matcher":"file_read","hooks":[
              {"type":"command","command":"true"}
            ]}],
            "PostToolUseFailure": [{"matcher":"file_read","hooks":[
              {"type":"command","command":"true"}
            ]}],
            "Stop": [{"matcher":"*","hooks":[
              {"type":"command","command":"true"}
            ]}]
          }
        }
    """.trimIndent()

    @Test
    fun `executable config accepts all seven events with process and command`() {
        val parsed = HookConfigParser.parse(allEventsConfig())
        assertNull(parsed.error)
        assertEquals(1, parsed.rules.size)
        assertTrue(parsed.executable.enabled)
        assertEquals(15_000L, parsed.executable.timeoutMs)
        assertEquals(4096, parsed.executable.maxOutputBytes)
        assertEquals(7, parsed.executable.events.size)
        assertEquals(7, parsed.executable.hookCount)
        val start = parsed.executable.matchersFor(HookEvent.SESSION_START).single()
        val startHook = start.hooks.single()
        assertEquals(HookType.PROCESS, startHook.type)
        assertEquals("/usr/bin/env", startHook.command)
        assertEquals(listOf("sh"), startHook.args)
        assertEquals(HookOnError.ALLOW, startHook.onError)
        assertEquals("start", startHook.statusMessage)
        assertEquals("startup|resume", start.matcher)
        val promptHook = parsed.executable.matchersFor(HookEvent.USER_PROMPT_SUBMIT)
            .single().hooks.single()
        assertEquals(5_000L, promptHook.timeoutMs)
        val permissionHook = parsed.executable.matchersFor(HookEvent.PERMISSION_REQUEST)
            .single().hooks.single()
        assertEquals("/bin/sh", permissionHook.shell)
    }

    @Test
    fun `matcher supports wildcard exact alternatives and regex`() {
        val config = ExecutableHooksConfig(
            enabled = true,
            timeoutMs = 1000L,
            maxOutputBytes = 1024,
            events = mapOf(
                HookEvent.PRE_TOOL_USE to listOf(
                    HookMatcher("*", null, null, emptyList()),
                    HookMatcher("file_read|file_write", setOf("file_read", "file_write"), null, emptyList()),
                    HookMatcher("shell_.*", null, Regex("shell_.*"), emptyList()),
                ),
            ),
            hookCount = 0,
        )
        val matchers = config.matchersFor(HookEvent.PRE_TOOL_USE)
        assertTrue(matchers[0].matches(listOf("anything")))
        assertTrue(matchers[1].matches(listOf("file_read")))
        assertFalse(matchers[1].matches(listOf("file_read_extra")))
        assertTrue(matchers[2].matches(listOf("shell_execute")))
        assertFalse(matchers[2].matches(listOf("file_read")))
    }

    @Test
    fun `legacy rules only stays valid and events only is valid`() {
        val legacy = HookConfigParser.parse(
            """{"rules":[{"tool":"shell_execute","match":"rm","action":"block","message":"no"}]}""",
        )
        assertNull(legacy.error)
        assertEquals(1, legacy.rules.size)
        assertEquals(0, legacy.executable.hookCount)
        assertFalse(legacy.executable.enabled)
        val eventsOnly = HookConfigParser.parse(
            """{"enabled":true,"events":{"Stop":[{"hooks":[{"type":"command","command":"true"}]}]}}""",
        )
        assertNull(eventsOnly.error)
        assertEquals(0, eventsOnly.rules.size)
        assertEquals(1, eventsOnly.executable.hookCount)
    }

    @Test
    fun `unsupported hook types prompt agent http fail closed`() {
        for (type in listOf("prompt", "agent", "http")) {
            val json = """{"enabled":true,"events":{"PreToolUse":[{"hooks":[
                {"type":"$type","command":"x"}
            ]}]}}"""
            val parsed = HookConfigParser.parse(json)
            assertNotNull("type $type must be rejected", parsed.error)
            assertTrue(parsed.error.orEmpty().contains("not supported"))
            write(json)
            val snapshot = engine().executableSnapshot()
            assertTrue(snapshot.status is HookRulesetStatus.Broken)
            assertNotNull(snapshot.boundaryMessage)
        }
    }

    @Test
    fun `unknown event invalid regex and bad fields fail closed`() {
        val unknown = HookConfigParser.parse(
            """{"enabled":true,"events":{"CronTick":[{"hooks":[{"type":"command","command":"x"}]}]}}""",
        )
        assertTrue(unknown.error.orEmpty().contains("unknown hook event"))
        val badRegex = HookConfigParser.parse(
            """{"enabled":true,"events":{"PreToolUse":[{"matcher":"[","hooks":[{"type":"command","command":"x"}]}]}}""",
        )
        assertTrue(badRegex.error.orEmpty().contains("invalid regex"))
        val badAsync = HookConfigParser.parse(
            """{"enabled":true,"events":{"Stop":[{"hooks":[{"type":"command","command":"x","async":true}]}]}}""",
        )
        assertTrue(badAsync.error.orEmpty().contains("async"))
        val badShell = HookConfigParser.parse(
            """{"enabled":true,"events":{"Stop":[{"hooks":[{"type":"command","command":"x","shell":"/bin/bash"}]}]}}""",
        )
        assertTrue(badShell.error.orEmpty().contains("whitelist"))
        val badArgs = HookConfigParser.parse(
            """{"enabled":true,"events":{"Stop":[{"hooks":[{"type":"command","command":"x","args":["a"]}]}]}}""",
        )
        assertTrue(badArgs.error.orEmpty().contains("process"))
        val zeroTimeout = HookConfigParser.parse(
            """{"enabled":true,"timeoutMs":0,"events":{"Stop":[{"hooks":[{"type":"command","command":"x"}]}]}}""",
        )
        assertTrue(zeroTimeout.error.orEmpty().contains("out of range"))
    }

    @Test
    fun `onError defaults to deny and accepts allow`() {
        val defaulted = HookConfigParser.parse(
            """{"enabled":true,"events":{"PreToolUse":[{"hooks":[{"type":"command","command":"x"}]}]}}""",
        )
        val defaultHook = defaulted.executable.matchersFor(HookEvent.PRE_TOOL_USE).single().hooks.single()
        assertEquals(HookOnError.DENY, defaultHook.onError)
        val allowed = HookConfigParser.parse(
            """{"enabled":true,"events":{"PreToolUse":[{"hooks":[
                {"type":"command","command":"x","onError":"allow"}
            ]}]}}""",
        )
        val allowedHook = allowed.executable.matchersFor(HookEvent.PRE_TOOL_USE).single().hooks.single()
        assertEquals(HookOnError.ALLOW, allowedHook.onError)
    }

    @Test
    fun `disabled executable hooks need no explicit trust`() {
        write(allEventsConfig(enabled = false))
        val snapshot = engine().executableSnapshot()
        assertFalse(snapshot.pendingTrust)
        assertNull(snapshot.boundaryMessage)
        assertNotNull(snapshot.config)
        assertFalse(snapshot.config?.enabled ?: true)
    }

    @Test
    fun `executable hooks require explicit trust and fail closed until admitted`() {
        write(allEventsConfig(enabled = true))
        val e = engine()
        val pending = e.executableSnapshot()
        assertTrue(pending.pendingTrust)
        assertNull(pending.config)
        assertTrue(pending.boundaryMessage.orEmpty().contains("not trusted yet"))
        val legacy = e.evaluatePre("file_write", """{"path":"secret.txt"}""")
        assertEquals(HookEngine.Action.BLOCK, legacy?.action)

        assertTrue(e.trustCurrentRuleset())
        val trusted = e.executableSnapshot()
        assertFalse(trusted.pendingTrust)
        assertNull(trusted.boundaryMessage)
        assertNotNull(trusted.config)
        val status = trusted.status as HookRulesetStatus.Active
        assertEquals(8, status.ruleCount)

        write(allEventsConfig().replace("\"start\"", "\"changed\""))
        val changed = e.executableSnapshot()
        assertTrue(changed.status is HookRulesetStatus.Untrusted)
        assertNotNull(changed.boundaryMessage)
        assertTrue(changed.boundaryMessage.orEmpty().contains("not trusted"))
    }

    @Test
    fun `trust store persists explicit admission across engine instances`() {
        val store = File(tmp.root, "trust.txt")
        write(allEventsConfig())
        val first = engine(store = store)
        assertTrue(first.executableSnapshot().pendingTrust)
        assertTrue(first.trustCurrentRuleset())
        assertTrue(store.readText().contains(first.rulesetDigest.orEmpty()))

        val second = engine(store = store)
        val snapshot = second.executableSnapshot()
        assertFalse(snapshot.pendingTrust)
        assertNotNull(snapshot.config)

        write(allEventsConfig().replace("\"start\"", "\"changed\""))
        val changed = second.executableSnapshot()
        assertTrue(changed.status is HookRulesetStatus.Untrusted)
        assertNull(changed.config)
        assertNotNull(changed.boundaryMessage)
    }

    @Test
    fun `pinned digest policy admits only declared content`() {
        val json = """{"enabled":true,"events":{"Stop":[{"hooks":[
            {"type":"command","command":"true"}
        ]}]}}"""
        write(json)
        val pinned = engine(policy = HookTrustPolicy.Pinned(setOf(sha256(json))))
        val ok = pinned.executableSnapshot()
        assertNotNull(ok.config)
        assertNull(ok.boundaryMessage)

        write("""{"enabled":true,"events":{"Stop":[{"hooks":[
            {"type":"command","command":"false"}
        ]}]}}""")
        val rejected = pinned.executableSnapshot()
        assertTrue(rejected.status is HookRulesetStatus.Untrusted)
        assertNotNull(rejected.boundaryMessage)
    }

    @Test
    fun `allow any policy admits executable hooks without explicit admission`() {
        write(allEventsConfig())
        val snapshot = engine(policy = HookTrustPolicy.AllowAny).executableSnapshot()
        assertFalse(snapshot.pendingTrust)
        assertNull(snapshot.boundaryMessage)
        assertNotNull(snapshot.config)
    }
}
