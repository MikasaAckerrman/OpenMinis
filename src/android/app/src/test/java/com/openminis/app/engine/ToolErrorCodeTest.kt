package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.tools.McpCallTool
import com.openminis.app.tools.ToolExecutionResult
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-27] Stable structured tool error codes across engine, policy and MCP. */
class ToolErrorCodeTest {

    private class ScriptedGateway(private val script: List<List<StreamEvent>>) : ModelGateway {
        override val modelId = "fake"
        private var index = 0
        override fun stream(
            messages: List<EngineMessage>,
            tools: List<AgentToolDefinition>,
            maxTokens: Int,
        ) = flow {
            script[index++].forEach { emit(it) }
        }
    }

    private fun registry(): ToolRegistry = ToolRegistry().apply {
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
                ToolExecutionResult("read", true)
        })
    }

    private suspend fun outcomeFor(
        call: EngineToolCall,
        execute: suspend (String, String) -> EngineAgentLoop.ToolOutcome =
            { _, _ -> EngineAgentLoop.ToolOutcome("ok", true) },
    ): AgentEvent.ToolCallFinished {
        val gateway = ScriptedGateway(
            listOf(
                listOf(StreamEvent.ToolCall(call), StreamEvent.Done),
                listOf(StreamEvent.Done),
            ),
        )
        val events = EngineAgentLoop(gateway, registry()) { name, argsJson ->
            execute(name, argsJson)
        }.runTurn(
            TurnInput("s1", "hi", emptyList(), PermissionMode.AUTO),
        ).toList()
        return events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
    }

    @Test
    fun `malformed arguments and unknown tools carry stable codes`() = runTest {
        val malformed = outcomeFor(
            EngineToolCall("c1", "file_read", "{bad json"),
        )
        assertFalse(malformed.success)
        assertEquals(ToolErrorCode.INVALID_ARGUMENTS, malformed.errorCode)
        assertTrue(malformed.summary.contains("arguments are invalid"))

        val unknown = outcomeFor(
            EngineToolCall("c2", "root_shell", "{}"),
        )
        assertFalse(unknown.success)
        assertEquals(ToolErrorCode.UNKNOWN_TOOL, unknown.errorCode)
        assertTrue(unknown.summary.contains("Tool not available in this session"))
    }

    @Test
    fun `schema mismatch executor failure and timeout carry stable codes`() = runTest {
        val schema = outcomeFor(
            EngineToolCall("c1", "file_read", """{"other":1}"""),
        )
        assertFalse(schema.success)
        assertEquals(ToolErrorCode.SCHEMA_MISMATCH, schema.errorCode)
        assertTrue(schema.summary.contains("missing required parameter"))

        val exception = outcomeFor(
            EngineToolCall("c2", "file_read", """{"path":"/a"}"""),
        ) { _, _ -> throw IllegalStateException("boom") }
        assertFalse(exception.success)
        assertEquals(ToolErrorCode.EXECUTION_FAILED, exception.errorCode)
        assertTrue(exception.summary.contains("Error: tool execution failed: boom"))

        val timeout = outcomeFor(
            EngineToolCall("c3", "file_read", """{"path":"/a"}"""),
        ) { _, _ ->
            EngineAgentLoop.ToolOutcome(
                output = "slow",
                success = false,
                errorCode = ToolErrorCode.TIMEOUT,
            )
        }
        assertEquals(ToolErrorCode.TIMEOUT, timeout.errorCode)
    }

    @Test
    fun `policy pipeline exposes approval denied and malformed codes`() = runTest {
        val gate = DefaultPermissionGate(
            mode = PermissionMode.EDIT,
            writePolicy = ReadOnlyShellPolicy,
        )
        val approval = ToolPolicyPipeline(gate).run(
            "shell_execute",
            """{"command":"rm -rf /x"}""",
        ) { ToolExecutionResult("ok", true) }
        val approvalCode = (approval as ToolPolicyOutcome.ApprovalRequired).errorCode
        assertEquals(ToolErrorCode.APPROVAL_REQUIRED, approvalCode)

        val denied = ToolPolicyPipeline(
            DefaultPermissionGate(
                mode = PermissionMode.AUTO,
                writePolicy = ReadOnlyShellPolicy,
                denyPolicy = ToolDenyPolicy(deniedTools = setOf("shell")),
            ),
        ).run("shell_execute", """{"command":"ls"}""") {
            ToolExecutionResult("ok", true)
        }
        assertEquals(
            ToolErrorCode.POLICY_DENIED,
            (denied as ToolPolicyOutcome.Denied).errorCode,
        )

        val malformed = ToolPolicyPipeline(gate).run("shell_execute", "{bad") {
            ToolExecutionResult("ok", true)
        }
        assertEquals(
            ToolErrorCode.INVALID_ARGUMENTS,
            (malformed as ToolPolicyOutcome.Denied).errorCode,
        )
    }

    @Test
    fun `mcp failures carry MCP_ERROR and malformed args INVALID_ARGUMENTS`() = runTest {
        val malformed = McpCallTool.executeCore(
            "{bad",
            "s1",
            null,
            runner = { _, _ -> ToolExecutionResult("never", true) },
        )
        assertFalse(malformed.success)
        assertEquals(ToolErrorCode.INVALID_ARGUMENTS, malformed.errorCode)

        val failed = McpCallTool.executeCore(
            """{"action":"call","server":"srv","tool":"search","args":"{\"q\":\"hi\"}"}""",
            "s1",
            null,
            runner = { _, _ -> ToolExecutionResult("MCP error: boom", false) },
        )
        assertFalse(failed.success)
        assertEquals(ToolErrorCode.MCP_ERROR, failed.errorCode)
    }
}
