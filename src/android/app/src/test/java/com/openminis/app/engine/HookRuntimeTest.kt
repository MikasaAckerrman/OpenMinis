@file:Suppress("MagicNumber")

package com.openminis.app.engine

import java.io.File
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [P-52] Contract tests for the seven executable hook events. */
class HookRuntimeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var hooksFile: File
    private var now = 0L

    @Before
    fun setUp() {
        hooksFile = tmp.newFile("hooks.json")
        now = 0L
    }

    private class FakeRunner(
        private val handler: (HookProcessRequest, Int) -> HookProcessResult,
    ) : HookProcessRunner {
        val requests = mutableListOf<HookProcessRequest>()

        override suspend fun run(request: HookProcessRequest): HookProcessResult {
            requests.add(request)
            return handler(request, requests.size)
        }
    }

    private fun eventsJson(
        events: String,
        enabled: Boolean = true,
        timeoutMs: Int = 60_000,
        maxOutputBytes: Int = 32_768,
    ): String = """{
        "enabled": $enabled, "timeoutMs": $timeoutMs, "maxOutputBytes": $maxOutputBytes,
        "events": {$events}
    }"""

    @Suppress("LongParameterList")
    private fun setup(
        events: String,
        enabled: Boolean = true,
        timeoutMs: Int = 60_000,
        maxOutputBytes: Int = 32_768,
        policy: HookTrustPolicy = HookTrustPolicy.AllowAny,
        handler: (HookProcessRequest, Int) -> HookProcessResult,
    ): Pair<HookRuntime, FakeRunner> {
        hooksFile.writeText(eventsJson(events, enabled, timeoutMs, maxOutputBytes))
        now += 10_000
        val engine = HookEngine(
            rulesetPath = hooksFile.absolutePath,
            clock = { now },
            options = HookEngineOptions(trustPolicy = policy),
        )
        val runner = FakeRunner(handler)
        val runtime = HookRuntime(
            configSource = { engine.executableSnapshot() },
            processRunner = runner,
            clock = { 1_234_567L },
        )
        return runtime to runner
    }

    private fun ctx(sessionId: String = "s1") = HookContext(
        sessionId = sessionId,
        mode = PermissionMode.AUTO,
        turnId = "turn-1",
        model = "test-model",
    )

    @Test
    fun `session start receives protocol fields and adds context once per runtime`() = runTest {
        val (runtime, runner) = setup(
            """ "SessionStart": [{"matcher":"startup","hooks":[
                {"type":"process","command":"/bin/start","args":["--x"]}
            ]}] """,
        ) { _, _ ->
            HookProcessResult(
                0,
                """{"hookSpecificOutput":{"additionalContext":"hello from start"}}""",
                "",
            )
        }
        val first = runtime.sessionStart(ctx(), source = "startup")
        assertTrue(first.additionalContext.contains("hello from start"))
        assertEquals(1, runner.requests.size)
        val request = runner.requests.single()
        assertEquals(HookType.PROCESS, request.type)
        assertEquals("/bin/start", request.command)
        assertEquals(listOf("--x"), request.args)
        assertEquals("s1", request.env["ZCODE_SESSION_ID"])
        assertEquals("SessionStart", request.env["MINIS_HOOK_EVENT"])
        val input = JSONObject(request.stdin)
        assertEquals("SessionStart", input.getString("hookEventName"))
        assertEquals("SessionStart", input.getString("hook_event_name"))
        assertEquals("s1", input.getString("sessionId"))
        assertEquals("/var/minis/workspace", input.getString("cwd"))
        assertEquals("auto", input.getString("mode"))
        assertEquals(1_234_567L, input.getLong("timestamp"))
        assertEquals("startup", input.getString("source"))
        assertEquals("test-model", input.getString("model"))

        val second = runtime.sessionStart(ctx(), source = "startup")
        assertTrue(second.additionalContext.isEmpty())
        assertEquals(1, runner.requests.size)
        runtime.forgetSession("s1")
        runtime.sessionStart(ctx(), source = "startup")
        assertEquals(2, runner.requests.size)
    }

    @Test
    fun `user prompt submit sends prompt and blocks with exit 2`() = runTest {
        val (runtime, runner) = setup(
            """ "UserPromptSubmit": [{"hooks":[{"type":"command","command":"guard"}]}] """,
        ) { _, _ -> HookProcessResult(2, "", "prompt refused") }
        val outcome = runtime.userPromptSubmit(ctx(), "do the thing")
        assertTrue(outcome.blocked)
        assertTrue(outcome.reason.orEmpty().contains("UserPromptSubmit hook blocked: prompt refused"))
        val input = JSONObject(runner.requests.single().stdin)
        assertEquals("do the thing", input.getString("prompt"))
        assertFalse(input.has("suppressOutput"))
    }

    @Test
    fun `user prompt submit continue false blocks and additional context passes`() = runTest {
        val (runtime, _) = setup(
            """ "UserPromptSubmit": [{"hooks":[
                {"type":"command","command":"a"},{"type":"command","command":"b"}
            ]}] """,
        ) { _, call ->
            if (call == 1) {
                HookProcessResult(0, """{"additionalContext":"extra context"}""", "")
            } else {
                HookProcessResult(0, """{"continue":false,"reason":"stop"}""", "")
            }
        }
        val outcome = runtime.userPromptSubmit(ctx(), "x")
        assertTrue(outcome.blocked)
        assertEquals("stop", outcome.reason)
        assertEquals(listOf("extra context"), outcome.additionalContext)
    }

    @Test
    fun `pre tool use merges ask allow deny and updated input`() = runTest {
        val (runtime, runner) = setup(
            """ "PreToolUse": [{"matcher":"file_read|file_write","hooks":[
                {"type":"command","command":"first"},
                {"type":"command","command":"second"}
            ]}] """,
        ) { _, call ->
            if (call == 1) {
                HookProcessResult(
                    0,
                    """{"hookSpecificOutput":{"permissionDecision":"ask",
                       "permissionDecisionReason":"need approval",
                       "additionalContext":"ctx1"}}""",
                    "",
                )
            } else {
                HookProcessResult(
                    0,
                    """{"hookSpecificOutput":{"permissionDecision":"allow",
                       "updatedInput":{"path":"/safe"},
                       "additionalContext":"ctx2"}}""",
                    "",
                )
            }
        }
        val outcome = runtime.preToolUse(
            ctx(),
            "file_read",
            "call-1",
            """{"path":"/original"}""",
        )
        assertEquals(HookPermissionDecision.ASK, outcome.permissionDecision)
        assertEquals("need approval", outcome.reason)
        assertEquals("""{"path":"/safe"}""", outcome.updatedInput)
        assertEquals(listOf("ctx1", "ctx2"), outcome.additionalContext)
        assertFalse(outcome.blocked)
        assertEquals(2, runner.requests.size)
        val input = JSONObject(runner.requests.first().stdin)
        assertEquals("file_read", input.getString("toolName"))
        assertEquals("call-1", input.getString("toolCallId"))
        assertEquals("/original", input.getJSONObject("toolInput").getString("path"))
        assertEquals("low", input.getString("riskLevel"))
        assertEquals("read", input.getString("sideEffectScope"))
    }

    @Test
    fun `pre tool use deny beats allow and exit 2 denies`() = runTest {
        val (runtime, _) = setup(
            """ "PreToolUse": [{"hooks":[
                {"type":"command","command":"allow"},{"type":"command","command":"deny"}
            ]}] """,
        ) { _, call ->
            if (call == 1) {
                HookProcessResult(
                    0,
                    """{"hookSpecificOutput":{"permissionDecision":"allow"}}""",
                    "",
                )
            } else {
                HookProcessResult(
                    0,
                    """{"hookSpecificOutput":{"permissionDecision":"deny",
                       "permissionDecisionReason":"blocked by rule"}}""",
                    "",
                )
            }
        }
        val outcome = runtime.preToolUse(ctx(), "file_write", "c1", """{"path":"x"}""")
        assertEquals(HookPermissionDecision.DENY, outcome.permissionDecision)
        assertTrue(outcome.blocked)
        assertEquals("blocked by rule", outcome.reason)

        val (exit2, _) = setup(
            """ "PreToolUse": [{"hooks":[{"type":"command","command":"block"}]}] """,
        ) { _, _ -> HookProcessResult(2, "", "exit two reason") }
        val denied = exit2.preToolUse(ctx(), "file_write", "c2", """{"path":"x"}""")
        assertTrue(denied.blocked)
        assertTrue(denied.reason.orEmpty().contains("exit two reason"))
    }

    @Test
    fun `pre tool use failure respects explicit deny and defaults to allow`() = runTest {
        val (denyRuntime, _) = setup(
            """ "PreToolUse": [{"hooks":[
                {"type":"command","command":"slow","onError":"deny"}
            ]}] """,
        ) { _, _ -> HookProcessResult(-1, "", "", timedOut = true) }
        val denied = denyRuntime.preToolUse(ctx(), "file_write", "c1", """{"path":"x"}""")
        assertTrue(denied.blocked)
        assertTrue(denied.reason.orEmpty().contains("onError is \"deny\""))
        assertTrue(denied.reason.orEmpty().contains("timed out"))

        val (allowRuntime, _) = setup(
            """ "PreToolUse": [{"hooks":[
                {"type":"command","command":"slow"}
            ]}] """,
        ) { _, _ -> HookProcessResult(-1, "", "", timedOut = true) }
        val allowed = allowRuntime.preToolUse(ctx(), "file_write", "c1", """{"path":"x"}""")
        assertFalse(allowed.blocked)
        assertTrue(allowed.diagnostics.any { it.contains("timed out") })
    }

    @Test
    fun `nonzero exit other than 2 applies onError`() = runTest {
        val (runtime, _) = setup(
            """ "PreToolUse": [{"hooks":[
                {"type":"command","command":"fail","onError":"deny"}
            ]}] """,
        ) { _, _ -> HookProcessResult(3, "", "boom stderr") }
        val outcome = runtime.preToolUse(ctx(), "file_write", "c1", "{}")
        assertTrue(outcome.blocked)
        assertTrue(outcome.reason.orEmpty().contains("code 3"))
        assertTrue(outcome.reason.orEmpty().contains("boom stderr"))
    }

    @Test
    fun `pre tool use invalid output applies onError and plain stdout is diagnostic`() = runTest {
        val (badJson, _) = setup(
            """ "PreToolUse": [{"hooks":[
                {"type":"command","command":"bad","onError":"deny"}
            ]}] """,
        ) { _, _ -> HookProcessResult(0, "{not json", "") }
        val denied = badJson.preToolUse(ctx(), "file_write", "c1", """{"path":"x"}""")
        assertTrue(denied.blocked)
        assertTrue(denied.reason.orEmpty().contains("invalid hook JSON output"))

        val (plain, _) = setup(
            """ "PreToolUse": [{"hooks":[
                {"type":"command","command":"note","onError":"allow"}
            ]}] """,
        ) { _, _ -> HookProcessResult(0, "diagnostic only", "") }
        val outcome = plain.preToolUse(ctx(), "file_write", "c1", """{"path":"x"}""")
        assertFalse(outcome.blocked)
        assertTrue(outcome.diagnostics.any { it.contains("not JSON") })
    }

    @Test
    fun `pre tool use matcher exact alternatives and regex`() = runTest {
        val (runtime, runner) = setup(
            """ "PreToolUse": [
                {"matcher":"shell_execute|file_write","hooks":[{"type":"command","command":"alt"}]},
                {"matcher":"file_.*","hooks":[{"type":"command","command":"regex"}]}
            ] """,
        ) { _, _ -> HookProcessResult(0, """{"continue":true}""", "") }
        runtime.preToolUse(ctx(), "file_read", "c1", """{"path":"x"}""")
        assertEquals(1, runner.requests.size)
        assertEquals("regex", runner.requests.single().command)
        runtime.preToolUse(ctx(), "file_write", "c2", """{"path":"x"}""")
        assertEquals(3, runner.requests.size)
        assertEquals(setOf("alt", "regex"), runner.requests.drop(1).map { it.command }.toSet())
    }

    @Test
    fun `permission request supports allow deny and updated input`() = runTest {
        val (runtime, runner) = setup(
            """ "PermissionRequest": [{"hooks":[
                {"type":"command","command":"broker"},{"type":"command","command":"second"}
            ]}] """,
        ) { _, call ->
            if (call == 1) {
                HookProcessResult(
                    0,
                    """{"hookSpecificOutput":{"decision":{"behavior":"allow",
                       "message":"allowed","updatedInput":{"path":"/approved"}}}}""",
                    "",
                )
            } else {
                HookProcessResult(0, """{"continue":false}""", "")
            }
        }
        val outcome = runtime.permissionRequest(
            ctx(),
            "approval required",
            "req-1",
            "root_shell",
            """{"command":"ls"}""",
        )
        assertEquals(HookPermissionDecision.DENY, outcome.permissionDecision)
        assertTrue(outcome.blocked)
        assertEquals("""{"path":"/approved"}""", outcome.updatedInput)
        assertEquals(2, runner.requests.size)
        val input = JSONObject(runner.requests.first().stdin)
        assertEquals("root_shell", input.getString("toolName"))
        assertEquals("approval required", input.getString("reason"))
        assertEquals("req-1", input.getString("requestId"))
        assertTrue(input.has("permissionSuggestions"))
    }

    @Test
    fun `permission request deny behavior blocks`() = runTest {
        val (runtime, _) = setup(
            """ "PermissionRequest": [{"hooks":[{"type":"command","command":"broker"}]}] """,
        ) { _, _ ->
            HookProcessResult(
                0,
                """{"hookSpecificOutput":{"decision":{"behavior":"deny","message":"no"}}}""",
                "",
            )
        }
        val outcome = runtime.permissionRequest(
            ctx(),
            "approval required",
            "req-2",
            "root_shell",
            "{}",
        )
        assertTrue(outcome.blocked)
        assertEquals(HookPermissionDecision.DENY, outcome.permissionDecision)
        assertEquals("no", outcome.reason)
    }

    @Test
    fun `post tool use and failure send event fields and context`() = runTest {
        val (postRuntime, postRunner) = setup(
            """ "PostToolUse": [{"matcher":"file_write","hooks":[
                {"type":"command","command":"post"}
            ]}] """,
        ) { _, _ -> HookProcessResult(0, """{"additionalContext":"checked"}""", "") }
        val ok = postRuntime.postToolUse(
            ctx(),
            "file_write",
            "c1",
            """{"path":"a.kt"}""",
            "written ok",
            listOf("/artifact"),
        )
        assertEquals(listOf("checked"), ok.additionalContext)
        val postInput = JSONObject(postRunner.requests.single().stdin)
        assertEquals("written ok", postInput.getString("toolResponse"))
        assertEquals("written ok", postInput.getString("toolResultPreview"))
        assertEquals("a.kt", postInput.getJSONObject("toolInput").getString("path"))
        assertEquals("/artifact", postInput.getJSONArray("artifactRefs").getString(0))

        val (failRuntime, failRunner) = setup(
            """ "PostToolUseFailure": [{"matcher":"file_write","hooks":[
                {"type":"command","command":"fail"}
            ]}] """,
        ) { _, _ -> HookProcessResult(0, """{"additionalContext":"recover"}""", "") }
        val fail = failRuntime.postToolUseFailure(
            ctx(),
            "file_write",
            "c2",
            """{"path":"b.kt"}""",
            "boom",
            "EXECUTION_FAILED",
            isInterrupt = true,
        )
        assertEquals(listOf("recover"), fail.additionalContext)
        val failInput = JSONObject(failRunner.requests.single().stdin)
        assertEquals("boom", failInput.getJSONObject("error").getString("message"))
        assertEquals("EXECUTION_FAILED", failInput.getJSONObject("error").getString("type"))
        assertTrue(failInput.getBoolean("isInterrupt"))
    }

    @Test
    fun `stop hook continues with feedback and ignores empty feedback`() = runTest {
        val (runtime, runner) = setup(
            """ "Stop": [{"hooks":[{"type":"command","command":"stop"}]}] """,
        ) { _, _ ->
            HookProcessResult(0, """{"continue":true,"additionalContext":"run tests"}""", "")
        }
        val outcome = runtime.stop(ctx(), "partial answer", stopHookActive = true, toolCallCount = 2)
        assertTrue(outcome.stopContinue)
        assertEquals("run tests", outcome.reason)
        assertEquals(listOf("run tests"), outcome.additionalContext)
        val input = JSONObject(runner.requests.single().stdin)
        assertTrue(input.getBoolean("stopHookActive"))
        assertEquals(2, input.getInt("toolCallCount"))
        assertEquals("partial answer", input.getString("responseText"))
        assertEquals("partial answer", input.getString("responsePreview"))

        val (emptyRuntime, _) = setup(
            """ "Stop": [{"hooks":[{"type":"command","command":"stop"}]}] """,
        ) { _, _ -> HookProcessResult(0, """{"continue":true}""", "") }
        val empty = emptyRuntime.stop(ctx(), "done", stopHookActive = false, toolCallCount = 0)
        assertFalse(empty.stopContinue)
        assertTrue(empty.diagnostics.any { it.contains("without feedback") })
    }

    @Test
    fun `stop hook decision block and exit 2 continue`() = runTest {
        val (blockRuntime, _) = setup(
            """ "Stop": [{"hooks":[{"type":"command","command":"stop"}]}] """,
        ) { _, _ -> HookProcessResult(0, """{"decision":"block","reason":"finish first"}""", "") }
        val blocked = blockRuntime.stop(ctx(), "x", stopHookActive = false, toolCallCount = 0)
        assertTrue(blocked.stopContinue)
        assertEquals("finish first", blocked.reason)

        val (exitRuntime, _) = setup(
            """ "Stop": [{"hooks":[{"type":"command","command":"stop"}]}] """,
        ) { _, _ -> HookProcessResult(2, "", "still running") }
        val exit = exitRuntime.stop(ctx(), "x", stopHookActive = false, toolCallCount = 0)
        assertTrue(exit.stopContinue)
        assertTrue(exit.reason.orEmpty().contains("still running"))
    }

    @Test
    fun `disabled untrusted pending and broken configs fail closed on controlling events`() = runTest {
        val (disabled, disabledRunner) = setup(
            """ "PreToolUse": [{"hooks":[{"type":"command","command":"never"}]}] """,
            enabled = false,
        ) { _, _ -> HookProcessResult(0, """{"continue":false}""", "") }
        val off = disabled.preToolUse(ctx(), "file_write", "c1", "{}")
        assertFalse(off.blocked)
        assertEquals(0, disabledRunner.requests.size)

        val (pending, pendingRunner) = setup(
            """ "PreToolUse": [{"hooks":[{"type":"command","command":"never"}]}] """,
            policy = HookTrustPolicy.TrustOnFirstLoad,
        ) { _, _ -> HookProcessResult(0, "{}", "") }
        val pendingOutcome = pending.preToolUse(ctx(), "file_write", "c1", "{}")
        assertTrue(pendingOutcome.blocked)
        assertTrue(pendingOutcome.reason.orEmpty().contains("not trusted yet"))
        assertEquals(0, pendingRunner.requests.size)
        val pendingPost = pending.postToolUse(ctx(), "file_write", "c1", "{}", "ok")
        assertFalse(pendingPost.blocked)

        hooksFile.writeText(eventsJson(""" "PostToolUse": [] """))
        now += 10_000
        val brokenEngine = HookEngine(
            rulesetPath = hooksFile.absolutePath,
            clock = { now },
            options = HookEngineOptions(trustPolicy = HookTrustPolicy.TrustOnFirstLoad),
        )
        hooksFile.writeText("not json")
        now += 10_000
        val runner = FakeRunner { _, _ -> HookProcessResult(0, "{}", "") }
        val broken = HookRuntime(
            configSource = { brokenEngine.executableSnapshot() },
            processRunner = runner,
        )
        val brokenOutcome = broken.preToolUse(ctx(), "file_write", "c1", "{}")
        assertTrue(brokenOutcome.blocked)
        assertTrue(brokenOutcome.reason.orEmpty().contains("fail-closed"))
        assertEquals(0, runner.requests.size)
    }

    @Test
    fun `hook text diagnostics and stderr are redacted`() = runTest {
        val secret = "sk-" + "proj-0123456789abcdefghijklmnopqrstuv"
        val (runtime, _) = setup(
            """ "PreToolUse": [{"hooks":
                [{"type":"command","command":"leak","onError":"allow"}]
            }] """,
        ) { _, call ->
            if (call == 1) {
                HookProcessResult(
                    2,
                    "",
                    "denied with Bearer abcdefghijklmnop12345 and $secret",
                )
            } else {
                HookProcessResult(
                    0,
                    """{"hookSpecificOutput":{"permissionDecision":"deny",
                       "permissionDecisionReason":"leaked $secret",
                       "additionalContext":"ctx Bearer abcdefghijklmnop12345"}}""",
                    "",
                )
            }
        }
        val blocked = runtime.preToolUse(ctx(), "file_write", "c1", "{}")
        assertTrue(blocked.blocked)
        assertFalse(blocked.reason.orEmpty().contains(secret))
        assertFalse(blocked.reason.orEmpty().contains("abcdefghijklmnop12345"))
        assertTrue(blocked.reason.orEmpty().contains("***"))

        val sanitized = runtime.preToolUse(ctx(), "file_write", "c2", "{}")
        assertFalse(sanitized.reason.orEmpty().contains(secret))
        assertFalse(sanitized.additionalContext.joinToString().contains("abcdefghijklmnop12345"))
        assertFalse(sanitized.diagnostics.joinToString().contains(secret))
    }

    @Test
    fun `hook stdin redacts credentials before dispatch`() = runTest {
        val secret = "sk-" + "proj-0123456789abcdefghijklmnopqrstuv"
        val bearer = "Bearer abcdefghijklmnop12345"
        val (runtime, runner) = setup(
            """ "PreToolUse": [{"hooks":[{"type":"command","command":"guard"}]}] """,
        ) { _, _ -> HookProcessResult(0, "{}", "") }
        val outcome = runtime.preToolUse(
            ctx(),
            "file_write",
            "c1",
            """{"path":"/x","content":"key $secret and $bearer"}""",
        )
        assertFalse(outcome.blocked)
        val request = runner.requests.single()
        assertFalse(request.stdin.contains(secret))
        assertFalse(request.stdin.contains("abcdefghijklmnop12345"))
        assertTrue(request.stdin.contains("***"))
        val parsed = JSONObject(request.stdin)
        assertEquals("file_write", parsed.getString("toolName"))
        assertTrue(parsed.getJSONObject("toolInput").getString("content").contains("***"))

        val (promptRuntime, promptRunner) = setup(
            """ "UserPromptSubmit": [{"hooks":[{"type":"command","command":"guard"}]}] """,
        ) { _, _ -> HookProcessResult(0, "{}", "") }
        promptRuntime.userPromptSubmit(ctx(), "use key $secret")
        val promptStdin = promptRunner.requests.single().stdin
        assertFalse(promptStdin.contains(secret))
        assertTrue(JSONObject(promptStdin).getString("prompt").contains("***"))
    }

    @Test
    fun `request carries timeout max output env cwd and shell`() = runTest {
        val (runtime, runner) = setup(
            """ "PreToolUse": [{"hooks":[
                {"type":"process","command":"/bin/guard","args":["a b","c'd"],
                 "timeoutMs":2500,"statusMessage":"guarding"}
            ]}] """,
            timeoutMs = 30_000,
            maxOutputBytes = 512,
        ) { _, _ -> HookProcessResult(0, "{}", "") }
        runtime.preToolUse(ctx(), "file_write", "c1", """{"path":"x"}""")
        val request = runner.requests.single()
        assertEquals(2500L, request.timeoutMs)
        assertEquals(512, request.maxOutputBytes)
        assertEquals("/var/minis/workspace", request.cwd)
        assertEquals(listOf("a b", "c'd"), request.args)
        assertEquals("s1", request.env["CLAUDE_CODE_SESSION_ID"])
        assertEquals("s1", request.env["CLAUDE_SESSION_ID"])
        assertEquals("/var/minis/workspace", request.env["ZCODE_PROJECT_DIR"])
        assertTrue(request.stdin.endsWith("\n"))
        assertEquals("PreToolUse", JSONObject(request.stdin).getString("hookEventName"))
        assertNotNull(request.env["MINIS_HOOK_EVENT"])
        assertNull(request.shell)

        val (shellRuntime, shellRunner) = setup(
            """ "PreToolUse": [{"hooks":[
                {"type":"command","command":"sh check.sh","shell":"/bin/sh"}
            ]}] """,
        ) { _, _ -> HookProcessResult(0, "{}", "") }
        shellRuntime.preToolUse(ctx(), "file_write", "c2", "{}")
        val shellRequest = shellRunner.requests.single()
        assertEquals(HookType.COMMAND, shellRequest.type)
        assertEquals("/bin/sh", shellRequest.shell)
        assertEquals("sh check.sh", shellRequest.command)
    }

    @Test
    fun `system message is parsed for pre tool use and permission request`() = runTest {
        val (runtime, _) = setup(
            """ "PreToolUse": [{"hooks":[{"type":"command","command":"pre"}]}],
                "PermissionRequest": [{"hooks":[{"type":"command","command":"broker"}]}] """,
        ) { _, call ->
            if (call == 1) {
                HookProcessResult(
                    0,
                    """{"systemMessage":"pre system","hookSpecificOutput":{
                       "permissionDecision":"allow"}}""",
                    "",
                )
            } else {
                HookProcessResult(
                    0,
                    """{"systemMessage":"broker system","hookSpecificOutput":{
                       "decision":{"behavior":"allow"}}}""",
                    "",
                )
            }
        }
        val pre = runtime.preToolUse(ctx(), "file_read", "c1", """{"path":"/a"}""")
        assertEquals("pre system", pre.systemMessage)
        val permission = runtime.permissionRequest(
            ctx(),
            "approval required",
            "req-1",
            "root_shell",
            """{"command":"ls"}""",
        )
        assertEquals("broker system", permission.systemMessage)
    }
}
