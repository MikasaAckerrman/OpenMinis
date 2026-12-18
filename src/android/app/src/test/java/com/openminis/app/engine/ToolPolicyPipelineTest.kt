package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.tools.ToolExecutionResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-25] Pipeline order: Normalize → Deny → Mode/Approval → Hook → Execute.
 * One normalized call object flows into every step and the executor.
 */
class ToolPolicyPipelineTest {

    private val okResult = ToolExecutionResult("executed", true)

    private fun gate(
        mode: PermissionMode,
        allowlist: (String, String) -> Boolean = { _, _ -> false },
        denyPolicy: ToolDenyPolicy = ToolDenyPolicy.NONE,
    ) = DefaultPermissionGate(
        mode = mode,
        writePolicy = ReadOnlyShellPolicy,
        allowlist = allowlist,
        denyPolicy = denyPolicy,
    )

    @Test
    fun `normalization runs before deny so aliases and rules see canonical fields`() = runBlocking {
        val policy = ToolDenyPolicy(
            rules = listOf(
                ToolDenyRule(
                    tool = "shell_execute",
                    field = "command",
                    contains = "rm -rf",
                    reason = "destructive shell is forbidden",
                ),
            ),
        )
        var executed = 0
        val outcome = ToolPolicyPipeline(gate(PermissionMode.AUTO, denyPolicy = policy)).run(
            toolName = "shell",
            rawArgsJson = """{"cmd": "rm -rf /x"}""",
        ) {
            executed++
            okResult
        }
        assertTrue(outcome is ToolPolicyOutcome.Denied)
        val denied = outcome as ToolPolicyOutcome.Denied
        assertEquals("shell_execute", denied.call.toolName)
        assertEquals("""{"command":"rm -rf /x"}""", denied.call.argsJson)
        assertEquals("destructive shell is forbidden", denied.reason)
        assertEquals(0, executed)
    }

    @Test
    fun `deny-first wins over mode and allowlist`() = runBlocking {
        val deny = ToolDenyPolicy(deniedTools = setOf("shell"))
        var allowlistCalls = 0
        var executed = 0
        val pipeline = ToolPolicyPipeline(
            gate(
                mode = PermissionMode.AUTO,
                allowlist = { _, _ ->
                    allowlistCalls++
                    true
                },
                denyPolicy = deny,
            ),
        )
        val outcome = pipeline.run("shell_execute", """{"command":"echo ok"}""") {
            executed++
            okResult
        }
        assertTrue(outcome is ToolPolicyOutcome.Denied)
        assertEquals(0, allowlistCalls)
        assertEquals(0, executed)

        // Deny-first also blocks in EDIT and PLAN even with an always-allow.
        for (mode in listOf(PermissionMode.EDIT, PermissionMode.PLAN)) {
            val denied = ToolPolicyPipeline(
                gate(mode, allowlist = { _, _ -> true }, denyPolicy = deny),
            ).run("shell_execute", """{"command":"ls"}""") {
                executed++
                okResult
            }
            assertTrue("mode=$mode", denied is ToolPolicyOutcome.Denied)
        }
        assertEquals(0, executed)
    }

    @Test
    fun `plan blocks every browser_use action and todo_write before hook and execute`() = runBlocking {
        val pipeline = ToolPolicyPipeline(gate(PermissionMode.PLAN))
        val actions = listOf(
            "navigate", "screenshot", "click", "type", "get_text", "execute_js",
            "get_cookies", "set_cookies", "fetch", "new_tab", "list_tabs",
        )
        for (action in actions) {
            var hookCalled = 0
            var executed = 0
            val outcome = ToolPolicyPipeline(
                gate(PermissionMode.PLAN),
                hooks = ToolHookEvaluator {
                    hookCalled++
                    null
                },
            ).run("browser_use", """{"action":"$action","url":"https://x.test"}""") {
                executed++
                okResult
            }
            assertTrue("action=$action", outcome is ToolPolicyOutcome.Denied)
            assertEquals("hook skipped on denied action=$action", 0, hookCalled)
            assertEquals(0, executed)
        }

        var todoExecuted = 0
        val todo = pipeline.run("todo_write", """{"todos":["a"]}""") {
            todoExecuted++
            okResult
        }
        assertTrue(todo is ToolPolicyOutcome.Denied)
        assertEquals(0, todoExecuted)
    }

    @Test
    fun `plan allows only read-only tools and provably read-only shell`() = runBlocking {
        val pipeline = ToolPolicyPipeline(gate(PermissionMode.PLAN))
        val allowed = listOf(
            "file_read" to """{"path":"/a"}""",
            "grep" to """{"pattern":"x"}""",
            "glob" to """{"pattern":"*.kt"}""",
            "web_search" to """{"query":"q"}""",
            "webfetch" to """{"url":"https://example.com"}""",
            "memory_get" to """{"keywords":"x"}""",
            "todo_read" to "{}",
            "list_agents" to "{}",
            "task_board" to "{}",
            "ask_user" to """{"question":"q","options":["a"]}""",
            "plan_submit" to """{"plan":"p"}""",
            "shell_execute" to """{"command":"ls -la"}""",
        )
        for ((name, args) in allowed) {
            val outcome = pipeline.run(name, args) { okResult }
            assertTrue("$name should be allowed in PLAN: $outcome", outcome is ToolPolicyOutcome.Allowed)
        }
        val denied = listOf(
            "shell_execute" to """{"command":"rm -rf /x"}""",
            "file_write" to """{"path":"/x","content":"y"}""",
            "file_edit" to """{"path":"/x","old_string":"a","new_string":"b"}""",
            "memory_write" to """{"content":"x"}""",
            "mcp" to """{"action":"call","server":"s","tool":"t"}""",
            "spawn_subagent" to """{"role":"R","task":"t"}""",
        )
        for ((name, args) in denied) {
            val outcome = pipeline.run(name, args) { okResult }
            assertTrue("$name should be denied in PLAN: $outcome", outcome is ToolPolicyOutcome.Denied)
        }
    }

    @Test
    fun `mode and approval run before hook and execute`() = runBlocking {
        var hookCalled = 0
        var executed = 0
        val outcome = ToolPolicyPipeline(
            gate(PermissionMode.EDIT),
            hooks = ToolHookEvaluator {
                hookCalled++
                ToolHookResult(blocked = true, message = "blocked")
            },
        ).run("shell_execute", """{"cmd":"rm -rf /x"}""") {
            executed++
            okResult
        }
        assertTrue(outcome is ToolPolicyOutcome.ApprovalRequired)
        assertEquals(0, hookCalled)
        assertEquals(0, executed)

        // Allowlisting the canonical call removes Ask; the hook then runs,
        // sees the normalized object, and can block execution.
        val hookSeen = mutableListOf<NormalizedToolCall>()
        val blocked = ToolPolicyPipeline(
            gate(
                PermissionMode.EDIT,
                allowlist = { tool, args -> tool == "shell_execute" && args == """{"command":"rm -rf /x"}""" },
            ),
            hooks = ToolHookEvaluator { call ->
                hookSeen += call
                ToolHookResult(blocked = true, message = "no destructive commands")
            },
        ).run("shell_execute", """{"cmd":"rm -rf /x"}""") {
            executed++
            okResult
        }
        assertTrue(blocked is ToolPolicyOutcome.Denied)
        assertEquals("Blocked by user hook: no destructive commands", (blocked as ToolPolicyOutcome.Denied).reason)
        assertEquals(1, hookSeen.size)
        assertEquals("shell_execute", hookSeen[0].toolName)
        assertEquals("""{"command":"rm -rf /x"}""", hookSeen[0].argsJson)
        assertEquals(0, executed)
    }

    @Test
    fun `allowed call passes the identical normalized call to hook and executor`() = runBlocking {
        val hookSeen = mutableListOf<NormalizedToolCall>()
        val execSeen = mutableListOf<NormalizedToolCall>()
        val outcome = ToolPolicyPipeline(
            gate(PermissionMode.EDIT, allowlist = { _, _ -> true }),
            hooks = ToolHookEvaluator { call ->
                hookSeen += call
                ToolHookResult(message = "warn only")
            },
        ).run("shell", """{"cmd":"echo hi", "timeout": 5}""") { call ->
            execSeen += call
            okResult
        }
        assertTrue(outcome is ToolPolicyOutcome.Allowed)
        val allowed = outcome as ToolPolicyOutcome.Allowed
        assertEquals("""{"command":"echo hi","timeout":5}""", allowed.call.argsJson)
        assertEquals("warn only", allowed.hookMessage)
        assertEquals(1, hookSeen.size)
        assertEquals(1, execSeen.size)
        assertEquals(hookSeen[0].toolName, execSeen[0].toolName)
        assertEquals(hookSeen[0].argsJson, execSeen[0].argsJson)
        assertEquals(okResult, allowed.result)
    }

    @Test
    fun `malformed json is denied before deny rules and never executed`() = runBlocking {
        var executed = 0
        val outcome = ToolPolicyPipeline(
            gate(PermissionMode.AUTO, denyPolicy = ToolDenyPolicy(custom = { "denied" })),
        ).run("shell_execute", "{bad json") {
            executed++
            okResult
        }
        assertTrue(outcome is ToolPolicyOutcome.Denied)
        assertFalse(outcome is ToolPolicyOutcome.Allowed)
        assertTrue((outcome as ToolPolicyOutcome.Denied).reason.contains("Malformed"))
        assertEquals(0, executed)
    }

    @Test
    fun `allowlist callback receives canonical args and canonical tool name`() = runBlocking {
        val seen = mutableListOf<Pair<String, String>>()
        val outcome = ToolPolicyPipeline(
            gate(
                PermissionMode.EDIT,
                allowlist = { tool, args ->
                    seen += tool to args
                    true
                },
            ),
        ).run("shell", """{"cmd":"rm -rf /x"}""") { okResult }
        assertTrue(outcome is ToolPolicyOutcome.Allowed)
        assertEquals(
            listOf("shell_execute" to """{"command":"rm -rf /x"}"""),
            seen,
        )
    }

    @Test
    fun `hook warning rides a separate feedback channel not tool output`() = runBlocking {
        val outcome = ToolPolicyPipeline(
            gate(PermissionMode.EDIT, allowlist = { _, _ -> true }),
            hooks = ToolHookEvaluator {
                ToolHookResult(message = "warn only")
            },
        ).run("shell_execute", """{"command":"echo hi"}""") { okResult }
        assertTrue(outcome is ToolPolicyOutcome.Allowed)
        val allowed = outcome as ToolPolicyOutcome.Allowed
        assertEquals("executed", allowed.result.output)
        assertFalse(allowed.result.output.contains("warn only"))
        assertEquals("warn only", allowed.hookMessage)
        assertEquals(1, allowed.hookFeedback.size)
        val feedback = allowed.hookFeedback.single()
        assertEquals(HookFeedbackPhase.PRE, feedback.phase)
        assertEquals(HookEngine.Action.WARN, feedback.action)
        assertEquals("warn only", feedback.text)
    }

    @Test
    fun `hook feedback is capped on its own channel`() = runBlocking {
        val longWarning = "w".repeat(HookFeedbackCap.MAX_SINGLE_CHARS + 2_000)
        val outcome = ToolPolicyPipeline(
            gate(PermissionMode.EDIT, allowlist = { _, _ -> true }),
            hooks = ToolHookEvaluator { ToolHookResult(message = longWarning) },
            hookArtifactStore = { "/var/minis/offloads/tools/hook_full.txt" },
        ).run("shell_execute", """{"command":"echo hi"}""") { okResult }
        val allowed = outcome as ToolPolicyOutcome.Allowed
        assertEquals("executed", allowed.result.output)
        val feedback = allowed.hookFeedback.single()
        assertTrue(feedback.truncated)
        assertEquals(longWarning.length, feedback.originalChars)
        assertEquals("/var/minis/offloads/tools/hook_full.txt", feedback.artifactPath)
        assertTrue(feedback.text.length <= HookFeedbackCap.MAX_SINGLE_CHARS)
    }
}
