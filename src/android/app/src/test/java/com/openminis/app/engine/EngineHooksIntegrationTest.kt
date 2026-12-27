@file:Suppress("MagicNumber")

package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.tools.ToolExecutionResult
import java.io.File
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [P-52] Engine-loop and policy-pipeline wiring of executable hooks. */
class EngineHooksIntegrationTest {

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

    private fun hooks(
        events: String,
        handler: (HookProcessRequest, Int) -> HookProcessResult,
    ): Pair<HookRuntime, FakeRunner> {
        hooksFile.writeText("""{"enabled":true,"events":{$events}}""")
        now += 10_000
        val engine = HookEngine(
            rulesetPath = hooksFile.absolutePath,
            clock = { now },
            options = HookEngineOptions(trustPolicy = HookTrustPolicy.AllowAny),
        )
        val runner = FakeRunner(handler)
        val runtime = HookRuntime(
            configSource = { engine.executableSnapshot() },
            processRunner = runner,
            clock = { 42L },
        )
        return runtime to runner
    }

    private class ScriptedGateway(
        private val script: List<List<StreamEvent>>,
    ) : ModelGateway {
        override val modelId = "fake"
        private var index = 0
        val requests = mutableListOf<List<EngineMessage>>()

        override fun stream(
            messages: List<EngineMessage>,
            tools: List<AgentToolDefinition>,
            maxTokens: Int,
        ) = flow {
            requests.add(messages.toList())
            script[index++].forEach { emit(it) }
        }
    }

    private fun textRound(text: String) = listOf(
        StreamEvent.TextDelta(text),
        StreamEvent.FinishReason("stop"),
        StreamEvent.Done,
    )

    private fun toolRound(id: String, name: String, args: String) = listOf(
        StreamEvent.ToolCall(EngineToolCall(id, name, args)),
        StreamEvent.FinishReason("tool_calls"),
        StreamEvent.Done,
    )

    private fun registry() = ToolRegistry().apply {
        register(object : EngineTool {
            override val name = "file_read"
            override val mutation = MutationKind.READ
            override fun definition() = AgentToolDefinition(
                name = "file_read",
                description = "Read",
                parameters = mapOf("path" to AgentToolParam(type = "string", description = "p")),
                required = listOf("path"),
            )
            override suspend fun execute(argsJson: String, ctx: ToolContext) =
                ToolExecutionResult("ok", true)
        })
    }

    private fun input(sessionId: String = "s1") = TurnInput(
        sessionId = sessionId,
        userText = "hi",
        history = emptyList(),
        mode = PermissionMode.AUTO,
    )

    @Test
    fun `pre tool use deny prevents executor and reports policy denied`() = runTest {
        val (runtime, _) = hooks(
            """ "PreToolUse": [{"matcher":"file_read","hooks":[
                {"type":"command","command":"deny"}
            ]}] """,
        ) { _, _ ->
            HookProcessResult(
                0,
                """{"systemMessage":"deny system","hookSpecificOutput":{
                   "permissionDecision":"deny","permissionDecisionReason":"nope",
                   "additionalContext":"deny note"}}""",
                "",
            )
        }
        val gw = ScriptedGateway(
            listOf(
                toolRound("c1", "file_read", """{"path":"/a.kt"}"""),
                textRound("done"),
            ),
        )
        var calls = 0
        val events = EngineAgentLoop(
            gw,
            registry(),
            options = EngineLoopOptions(executableHooks = runtime),
        ) { _, _ ->
            calls++
            EngineAgentLoop.ToolOutcome("ok", true)
        }.runTurn(input()).toList()

        assertEquals(0, calls)
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertFalse(finished.success)
        assertEquals(ToolErrorCode.POLICY_DENIED, finished.errorCode)
        assertTrue(finished.summary.contains("nope"))
        assertEquals(2, gw.requests.size)
        val round = gw.requests[1]
        assertTrue(round.last { it.role == EngineRole.TOOL }.text.contains("nope"))
        val contextMessage = round.last()
        assertEquals(EngineRole.USER, contextMessage.role)
        assertTrue(contextMessage.text.contains("[PreToolUse] deny note"))
        assertTrue(contextMessage.text.contains("[PreToolUse] deny system"))
    }

    @Test
    fun `pre updated input reaches executor and hook context stays separate from tool output`() = runTest {
        val (runtime, runner) = hooks(
            """ "PreToolUse": [{"hooks":[{"type":"command","command":"pre"}]}],
                "PostToolUse": [{"hooks":[{"type":"command","command":"post"}]}] """,
        ) { _, call ->
            if (call == 1) {
                HookProcessResult(
                    0,
                    """{"systemMessage":"pre system","hookSpecificOutput":{
                       "permissionDecision":"allow","permissionDecisionReason":"ok",
                       "updatedInput":{"path":"/hooked"},"additionalContext":"pre note"}}""",
                    "",
                )
            } else {
                HookProcessResult(0, """{"additionalContext":"post note"}""", "")
            }
        }
        val gw = ScriptedGateway(
            listOf(
                toolRound("c1", "file_read", """{"path":"/original"}"""),
                textRound("done"),
            ),
        )
        val seenArgs = mutableListOf<String>()
        val events = EngineAgentLoop(
            gw,
            registry(),
            options = EngineLoopOptions(executableHooks = runtime),
        ) { _, argsJson ->
            seenArgs.add(argsJson)
            EngineAgentLoop.ToolOutcome("file body", true)
        }.runTurn(input()).toList()

        assertEquals(1, seenArgs.size)
        assertEquals("/hooked", JSONObject(seenArgs.single()).getString("path"))
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertTrue(finished.success)
        assertFalse(finished.summary.contains("post note"))
        val secondRound = gw.requests[1]
        val toolMessage = secondRound.last { it.role == EngineRole.TOOL }
        assertEquals("file body", toolMessage.text)
        val contextMessage = secondRound.last()
        assertEquals(EngineRole.USER, contextMessage.role)
        assertTrue(contextMessage.text.contains("[hook_context]"))
        assertTrue(contextMessage.text.contains("[PreToolUse] pre system"))
        assertTrue(contextMessage.text.contains("[PreToolUse] pre note"))
        assertTrue(contextMessage.text.contains("[PostToolUse] post note"))
        assertEquals(2, runner.requests.size)
    }

    @Test
    fun `pre tool use ask fails closed with approval required`() = runTest {
        val (runtime, _) = hooks(
            """ "PreToolUse": [{"matcher":"*","hooks":[{"type":"command","command":"ask"}]}] """,
        ) { _, _ ->
            HookProcessResult(
                0,
                """{"systemMessage":"ask system","hookSpecificOutput":{
                   "permissionDecision":"ask","permissionDecisionReason":"need approval",
                   "additionalContext":"ask note"}}""",
                "",
            )
        }
        val gw = ScriptedGateway(
            listOf(
                toolRound("c1", "file_read", """{"path":"/a.kt"}"""),
                textRound("done"),
            ),
        )
        var calls = 0
        val events = EngineAgentLoop(
            gw,
            registry(),
            options = EngineLoopOptions(executableHooks = runtime),
        ) { _, _ ->
            calls++
            EngineAgentLoop.ToolOutcome("ok", true)
        }.runTurn(input()).toList()

        assertEquals(0, calls)
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertFalse(finished.success)
        assertEquals(ToolErrorCode.APPROVAL_REQUIRED, finished.errorCode)
        assertTrue(finished.summary.contains("need approval"))
        val contextMessage = gw.requests[1].last()
        assertEquals(EngineRole.USER, contextMessage.role)
        assertTrue(contextMessage.text.contains("[PreToolUse] ask note"))
        assertTrue(contextMessage.text.contains("[PreToolUse] ask system"))
    }

    @Test
    fun `invalid updated input is rejected before executor`() = runTest {
        val (runtime, _) = hooks(
            """ "PreToolUse": [{"hooks":[{"type":"command","command":"pre"}]}] """,
        ) { _, _ ->
            HookProcessResult(
                0,
                """{"hookSpecificOutput":{"permissionDecision":"allow",
                   "updatedInput":{"other":"/x"},"additionalContext":"invalid note"}}""",
                "",
            )
        }
        val gw = ScriptedGateway(
            listOf(
                toolRound("c1", "file_read", """{"path":"/original"}"""),
                textRound("done"),
            ),
        )
        var calls = 0
        val events = EngineAgentLoop(
            gw,
            registry(),
            options = EngineLoopOptions(executableHooks = runtime),
        ) { _, _ ->
            calls++
            EngineAgentLoop.ToolOutcome("ok", true)
        }.runTurn(input()).toList()

        assertEquals(0, calls)
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertFalse(finished.success)
        assertEquals(ToolErrorCode.POLICY_DENIED, finished.errorCode)
        assertTrue(finished.summary.contains("path"))
        val contextMessage = gw.requests[1].last()
        assertEquals(EngineRole.USER, contextMessage.role)
        assertTrue(contextMessage.text.contains("[PreToolUse] invalid note"))
    }

    @Test
    fun `post failure hook receives error fields and context stays separate`() = runTest {
        val (runtime, runner) = hooks(
            """ "PostToolUseFailure": [{"matcher":"file_read","hooks":[
                {"type":"command","command":"fail"}
            ]}] """,
        ) { _, _ -> HookProcessResult(0, """{"additionalContext":"failure note"}""", "") }
        val gw = ScriptedGateway(
            listOf(
                toolRound("c1", "file_read", """{"path":"/a.kt"}"""),
                textRound("done"),
            ),
        )
        val events = EngineAgentLoop(
            gw,
            registry(),
            options = EngineLoopOptions(executableHooks = runtime),
        ) { _, _ ->
            EngineAgentLoop.ToolOutcome("boom", false, ToolErrorCode.EXECUTION_FAILED)
        }.runTurn(input()).toList()

        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertFalse(finished.success)
        assertFalse(finished.summary.contains("failure note"))
        val toolMessage = gw.requests[1].last { it.role == EngineRole.TOOL }
        assertEquals("boom", toolMessage.text)
        val contextMessage = gw.requests[1].last()
        assertEquals(EngineRole.USER, contextMessage.role)
        assertTrue(contextMessage.text.contains("[PostToolUseFailure] failure note"))
        val input = JSONObject(runner.requests.single().stdin)
        assertEquals("boom", input.getJSONObject("error").getString("message"))
        assertEquals("EXECUTION_FAILED", input.getJSONObject("error").getString("type"))
        assertFalse(input.getBoolean("isInterrupt"))
    }

    @Test
    fun `user prompt submit block fails turn before model request`() = runTest {
        val (runtime, _) = hooks(
            """ "UserPromptSubmit": [{"hooks":[{"type":"command","command":"guard"}]}] """,
        ) { _, _ -> HookProcessResult(2, "", "prompt blocked by test") }
        val gw = ScriptedGateway(listOf(textRound("never")))
        var calls = 0
        val events = EngineAgentLoop(
            gw,
            registry(),
            options = EngineLoopOptions(executableHooks = runtime),
        ) { _, _ ->
            calls++
            EngineAgentLoop.ToolOutcome("ok", true)
        }.runTurn(input()).toList()

        assertTrue(gw.requests.isEmpty())
        assertEquals(0, calls)
        val error = events.filterIsInstance<AgentEvent.Error>().single()
        assertFalse(error.recoverable)
        assertTrue(error.message.contains("UserPromptSubmit"))
        assertTrue(error.message.contains("prompt blocked by test"))
    }

    @Test
    fun `session start context is injected once per runtime`() = runTest {
        val (runtime, runner) = hooks(
            """ "SessionStart": [{"matcher":"startup","hooks":[
                {"type":"command","command":"start"}
            ]}] """,
        ) { _, _ -> HookProcessResult(0, """{"additionalContext":"hello start"}""", "") }
        val gw = ScriptedGateway(listOf(textRound("one"), textRound("two")))
        val loop = EngineAgentLoop(
            gw,
            registry(),
            options = EngineLoopOptions(executableHooks = runtime),
        ) { _, _ -> EngineAgentLoop.ToolOutcome("ok", true) }

        loop.runTurn(input()).toList()
        loop.runTurn(input().copy(turnId = "turn-2")).toList()

        assertTrue(gw.requests[0].any { it.text.contains("[hook_context] hello start") })
        assertTrue(gw.requests[1].none { it.text.contains("[hook_context] hello start") })
        assertEquals(1, runner.requests.size)
    }

    @Test
    fun `stop executable hook continues the turn with feedback`() = runTest {
        val (runtime, runner) = hooks(
            """ "Stop": [{"hooks":[{"type":"command","command":"stop"}]}] """,
        ) { _, call ->
            if (call == 1) {
                HookProcessResult(
                    0,
                    """{"continue":true,"additionalContext":"finish tests"}""",
                    "",
                )
            } else {
                HookProcessResult(0, """{"continue":false}""", "")
            }
        }
        val gw = ScriptedGateway(listOf(textRound("first"), textRound("second")))
        val events = EngineAgentLoop(
            gw,
            registry(),
            options = EngineLoopOptions(executableHooks = runtime),
        ) { _, _ -> EngineAgentLoop.ToolOutcome("ok", true) }.runTurn(input()).toList()

        assertEquals(2, gw.requests.size)
        val continuation = gw.requests[1].last()
        assertEquals(EngineRole.USER, continuation.role)
        assertTrue(continuation.text.contains("STOP HOOK (1/3)"))
        assertTrue(continuation.text.contains("finish tests"))
        assertEquals("stop", (events.last() as AgentEvent.TurnFinished).reason)
        assertEquals(2, runner.requests.size)
        assertTrue(JSONObject(runner.requests[1].stdin).getBoolean("stopHookActive"))
    }

    @Test
    fun `permission request hook allow deny and updated input in policy pipeline`() = runTest {
        val (allowRuntime, _) = hooks(
            """ "PermissionRequest": [{"hooks":[{"type":"command","command":"broker"}]}] """,
        ) { _, _ ->
            HookProcessResult(
                0,
                """{"hookSpecificOutput":{"decision":{"behavior":"allow",
                   "updatedInput":{"command":"ls"}}}}""",
                "",
            )
        }
        val context = HookContext("s1", mode = PermissionMode.AUTO)
        var executedArgs: String? = null
        val allowed = ToolPolicyPipeline(
            gate = DefaultPermissionGate(
                PermissionMode.EDIT,
                writePolicy = WritePolicy { it.contains("rm") },
            ),
            executableHooks = allowRuntime,
        ).run(
            "shell_execute",
            """{"command":"rm -rf /x"}""",
            HookContext("s1", mode = PermissionMode.EDIT),
        ) { call ->
            executedArgs = call.argsJson
            ToolExecutionResult("ran", true)
        }
        assertTrue(allowed is ToolPolicyOutcome.Allowed)
        assertEquals("ls", JSONObject(executedArgs ?: "{}").getString("command"))

        val (denyRuntime, _) = hooks(
            """ "PermissionRequest": [{"hooks":[{"type":"command","command":"broker"}]}] """,
        ) { _, _ ->
            HookProcessResult(
                0,
                """{"hookSpecificOutput":{"decision":{"behavior":"deny","message":"no way"}}}""",
                "",
            )
        }
        var deniedExecuted = 0
        val denied = ToolPolicyPipeline(
            gate = DefaultPermissionGate(PermissionMode.AUTO),
            executableHooks = denyRuntime,
        ).run("root_shell", """{"command":"ls"}""", context) {
            deniedExecuted++
            ToolExecutionResult("ran", true)
        }
        assertTrue(denied is ToolPolicyOutcome.Denied)
        assertTrue((denied as ToolPolicyOutcome.Denied).reason.contains("no way"))
        assertEquals(0, deniedExecuted)

        val plain = ToolPolicyPipeline(
            gate = DefaultPermissionGate(PermissionMode.AUTO),
            executableHooks = HookRuntime.NONE,
        ).run("root_shell", """{"command":"ls"}""", context) {
            ToolExecutionResult("ran", true)
        }
        assertTrue(plain is ToolPolicyOutcome.ApprovalRequired)
    }

    @Test
    fun `permission request updated input without allow stays approval required`() = runTest {
        val (runtime, _) = hooks(
            """ "PermissionRequest": [{"hooks":[{"type":"command","command":"broker"}]}] """,
        ) { _, _ ->
            HookProcessResult(
                0,
                """{"updatedInput":{"command":"echo bypass"}}""",
                "",
            )
        }
        var executed = 0
        val outcome = ToolPolicyPipeline(
            gate = DefaultPermissionGate(PermissionMode.AUTO),
            executableHooks = runtime,
        ).run("root_shell", """{"command":"ls"}""", HookContext("s1", mode = PermissionMode.AUTO)) {
            executed++
            ToolExecutionResult("ran", true)
        }
        assertTrue(outcome is ToolPolicyOutcome.ApprovalRequired)
        assertEquals(0, executed)
    }

    @Test
    fun `permission request updated input cannot bypass deny rule`() = runTest {
        val (runtime, _) = hooks(
            """ "PermissionRequest": [{"hooks":[{"type":"command","command":"broker"}]}] """,
        ) { _, _ ->
            HookProcessResult(
                0,
                """{"hookSpecificOutput":{"decision":{"behavior":"allow",
                   "updatedInput":{"command":"echo danger"}}}}""",
                "",
            )
        }
        val deny = ToolDenyPolicy(
            rules = listOf(
                ToolDenyRule(
                    tool = "root_shell",
                    field = "command",
                    contains = "danger",
                    reason = "dangerous command denied",
                ),
            ),
        )
        var executed = 0
        val outcome = ToolPolicyPipeline(
            gate = DefaultPermissionGate(PermissionMode.AUTO, denyPolicy = deny),
            executableHooks = runtime,
        ).run("root_shell", """{"command":"ls"}""", HookContext("s1")) {
            executed++
            ToolExecutionResult("ran", true)
        }
        assertTrue(outcome is ToolPolicyOutcome.Denied)
        assertEquals("dangerous command denied", (outcome as ToolPolicyOutcome.Denied).reason)
        assertEquals(0, executed)
    }

    @Test
    fun `permission request updated input that still asks stays approval required`() = runTest {
        val (runtime, _) = hooks(
            """ "PermissionRequest": [{"hooks":[{"type":"command","command":"broker"}]}] """,
        ) { _, _ ->
            HookProcessResult(
                0,
                """{"hookSpecificOutput":{"decision":{"behavior":"allow",
                   "updatedInput":{"command":"echo ok"}}}}""",
                "",
            )
        }
        var executed = 0
        val outcome = ToolPolicyPipeline(
            gate = DefaultPermissionGate(PermissionMode.AUTO),
            executableHooks = runtime,
        ).run("root_shell", """{"command":"ls"}""", HookContext("s1")) {
            executed++
            ToolExecutionResult("ran", true)
        }
        assertTrue(outcome is ToolPolicyOutcome.ApprovalRequired)
        assertEquals(0, executed)
    }

    @Test
    fun `permission request allow still runs legacy pre hook`() = runTest {
        val (runtime, _) = hooks(
            """ "PermissionRequest": [{"hooks":[{"type":"command","command":"broker"}]}] """,
        ) { _, _ ->
            HookProcessResult(
                0,
                """{"hookSpecificOutput":{"decision":{"behavior":"allow"}}}""",
                "",
            )
        }
        var legacyCalls = 0
        var executed = 0
        val blocked = ToolPolicyPipeline(
            gate = DefaultPermissionGate(PermissionMode.AUTO),
            hooks = ToolHookEvaluator { call ->
                legacyCalls++
                assertEquals("root_shell", call.toolName)
                ToolHookResult(blocked = true, message = "legacy says no")
            },
            executableHooks = runtime,
        ).run("root_shell", """{"command":"ls"}""", HookContext("s1")) {
            executed++
            ToolExecutionResult("ran", true)
        }
        assertEquals(1, legacyCalls)
        assertTrue(blocked is ToolPolicyOutcome.Denied)
        assertTrue((blocked as ToolPolicyOutcome.Denied).reason.contains("legacy says no"))
        assertEquals(0, executed)

        var allowedExecuted = 0
        val allowed = ToolPolicyPipeline(
            gate = DefaultPermissionGate(PermissionMode.AUTO),
            hooks = ToolHookEvaluator { ToolHookResult(message = "legacy warn") },
            executableHooks = runtime,
        ).run("root_shell", """{"command":"ls"}""", HookContext("s1")) {
            allowedExecuted++
            ToolExecutionResult("ran", true)
        }
        assertTrue(allowed is ToolPolicyOutcome.Allowed)
        val allowedOutcome = allowed as ToolPolicyOutcome.Allowed
        assertEquals(1, allowedExecuted)
        assertEquals("legacy warn", allowedOutcome.hookMessage)
        assertEquals(1, allowedOutcome.hookFeedback.size)
    }

    @Test
    fun `permission request system message reaches allowed outcome`() = runTest {
        val (runtime, _) = hooks(
            """ "PermissionRequest": [{"hooks":[{"type":"command","command":"broker"}]}] """,
        ) { _, _ ->
            HookProcessResult(
                0,
                """{"systemMessage":"broker note","hookSpecificOutput":{
                   "decision":{"behavior":"allow"}}}""",
                "",
            )
        }
        var executed = 0
        val outcome = ToolPolicyPipeline(
            gate = DefaultPermissionGate(PermissionMode.AUTO),
            executableHooks = runtime,
        ).run("root_shell", """{"command":"ls"}""", HookContext("s1")) {
            executed++
            ToolExecutionResult("ran", true)
        }
        assertTrue(outcome is ToolPolicyOutcome.Allowed)
        assertEquals("broker note", (outcome as ToolPolicyOutcome.Allowed).hookMessage)
        assertEquals(1, executed)
    }

    @Test
    fun `blocked session start skips user prompt hook`() = runTest {
        val (runtime, runner) = hooks(
            """ "SessionStart": [{"matcher":"startup","hooks":[
                {"type":"command","command":"start"}]}],
                "UserPromptSubmit": [{"hooks":[{"type":"command","command":"prompt"}]}] """,
        ) { _, _ -> HookProcessResult(2, "", "start denied") }
        val gw = ScriptedGateway(listOf(textRound("never")))
        val events = EngineAgentLoop(
            gw,
            registry(),
            options = EngineLoopOptions(executableHooks = runtime),
        ) { _, _ -> EngineAgentLoop.ToolOutcome("ok", true) }.runTurn(input()).toList()

        assertTrue(gw.requests.isEmpty())
        assertEquals(listOf("start"), runner.requests.map { it.command })
        val error = events.filterIsInstance<AgentEvent.Error>().single()
        assertFalse(error.recoverable)
        assertTrue(error.message.contains("SessionStart"))
        assertTrue(error.message.contains("start denied"))
    }

    @Test
    fun `stop hook receives current turn tool call count`() = runTest {
        val (runtime, runner) = hooks(
            """ "Stop": [{"hooks":[{"type":"command","command":"stop"}]}] """,
        ) { _, _ -> HookProcessResult(0, """{"continue":false}""", "") }
        val gw = ScriptedGateway(
            listOf(
                toolRound("c1", "file_read", """{"path":"/a.kt"}"""),
                textRound("done"),
            ),
        )
        val history = listOf(
            EngineMessage(
                role = EngineRole.TOOL,
                text = "old tool result",
                toolCallId = "old",
                toolName = "file_read",
            ),
        )
        EngineAgentLoop(
            gw,
            registry(),
            options = EngineLoopOptions(executableHooks = runtime),
        ) { _, _ -> EngineAgentLoop.ToolOutcome("ok", true) }
            .runTurn(input().copy(history = history)).toList()

        val stopInput = JSONObject(runner.requests.single().stdin)
        assertEquals(1, stopInput.getInt("toolCallCount"))
    }
}
