package com.openminis.app.engine

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [P-32 / ZC-RT-029] Stop-hook policy + STOP phase parsing/matching. */
class StopHookPolicyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var rulesFile: File
    private var now = 0L

    @Before
    fun setUp() {
        rulesFile = tmp.newFile("hooks.json")
        now = 0L
    }

    private fun engine(): HookEngine = HookEngine(
        rulesetPath = rulesFile.absolutePath,
        clock = { now },
        options = HookEngineOptions(trustPolicy = HookTrustPolicy.AllowAny),
    )

    private fun writeRules(json: String) {
        rulesFile.writeText(json)
        now += 10_000
    }

    @Test
    fun `null verdict never continues`() {
        val d = StopHookPolicy.decide(null, 0)
        assertFalse(d.continueTurn)
        assertNull(d.feedback)
    }

    @Test
    fun `warn feedback does not block the stop`() {
        val d = StopHookPolicy.decide(HookEngine.Verdict(HookEngine.Action.WARN, "fyi"), 0)
        assertFalse(d.continueTurn)
        assertTrue(d.note!!.contains("fyi"))
    }

    @Test
    fun `block forces continuation up to three times then allows stop`() {
        val verdict = HookEngine.Verdict(HookEngine.Action.BLOCK, "tests not run")
        for (used in 0 until StopHookPolicy.MAX_STOP_CONTINUATIONS) {
            val d = StopHookPolicy.decide(verdict, used)
            assertTrue("used=$used must continue", d.continueTurn)
            assertEquals("tests not run", d.feedback)
        }
        val exhausted = StopHookPolicy.decide(verdict, StopHookPolicy.MAX_STOP_CONTINUATIONS)
        assertFalse(exhausted.continueTurn)
        assertNull(exhausted.feedback)
        assertTrue(exhausted.note!!.contains("allowing stop"))
    }

    @Test
    fun `continuation prompt names the counter and message`() {
        val p = StopHookPolicy.continuationPrompt("run the tests", 2)
        assertTrue(p.contains("2/3"))
        assertTrue(p.contains("run the tests"))
    }

    @Test
    fun `context carries session reason and last text`() {
        val c = StopHookPolicy.context("sess-1", "x".repeat(5000), "stop")
        assertTrue(c.contains("session=sess-1"))
        assertTrue(c.contains("reason=stop"))
        assertTrue(c.length < 4200)
    }

    @Test
    fun `stop phase block rule matches context text`() {
        writeRules("""{"rules":[{"phase":"stop","match":"tests not run","action":"block","message":"run tests"}]}""")
        val v = engine().evaluateStop(StopHookPolicy.context("s", "tests not run yet"))
        assertEquals(HookEngine.Action.BLOCK, v!!.action)
        assertEquals("run tests", v.message)
    }

    @Test
    fun `stop warn rule stays warn and does not match unrelated context`() {
        writeRules("""{"rules":[{"phase":"stop","match":"TODO","action":"block","message":"finish TODOs"}]}""")
        val e = engine()
        assertNull(e.evaluateStop("all done"))
        val v = e.evaluateStop("remaining TODO in file")
        assertEquals(HookEngine.Action.BLOCK, v!!.action)
    }

    @Test
    fun `post rules do not fire in stop phase and post block still degrades`() {
        writeRules(
            """{"rules":[{"phase":"post","match":"x","action":"block","message":"post"}]}""",
        )
        val e = engine()
        assertNull(e.evaluateStop("x"))
        assertEquals(HookEngine.Action.WARN, e.evaluatePost("t", "x")!!.action)
    }

    @Test
    fun `broken ruleset fails closed in stop phase`() {
        writeRules("not json")
        val v = engine().evaluateStop("anything")
        assertEquals(HookEngine.Action.BLOCK, v!!.action)
        assertTrue(v.message.contains("fail-closed"))
    }
}
