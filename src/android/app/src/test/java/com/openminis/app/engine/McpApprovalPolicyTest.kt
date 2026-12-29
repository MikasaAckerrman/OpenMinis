package com.openminis.app.engine

import com.openminis.app.data.ToolResultCap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-31][ZC-RT-023] MCP approval envelope and AUTO-mode gate behavior. */
class McpApprovalPolicyTest {

    @Test
    fun `read only call allows while destructive mutating and unknown require approval`() {
        val readOnly = McpApprovalPolicy.envelope("call", McpToolClassification.READ_ONLY)
        assertEquals(McpApprovalVerdict.ALLOW, readOnly.verdict)
        assertFalse(readOnly.requiresApproval)
        assertFalse(readOnly.deferred)
        assertEquals(ToolResultCap.MCP_MAX_CHARS, readOnly.outputBudgetChars)
        assertEquals(McpApprovalPolicy.APPROVAL_TIMEOUT_MS, readOnly.approvalTimeoutMs)
        assertEquals(60, readOnly.defaultToolTimeoutSec)
        assertEquals(300, readOnly.maxToolTimeoutSec)

        for (classification in listOf(
            McpToolClassification.DESTRUCTIVE,
            McpToolClassification.MUTATING,
            McpToolClassification.UNKNOWN,
            null,
        )) {
            val env = McpApprovalPolicy.envelope("call", classification)
            assertEquals(McpApprovalVerdict.REQUIRE_APPROVAL, env.verdict)
            assertTrue(env.requiresApproval)
            assertFalse(env.deferred)
        }
    }

    @Test
    fun `always ask and missing approval channel defer instead of executing`() {
        val alwaysAsk = McpApprovalPolicy.envelope(
            "call", McpToolClassification.READ_ONLY, alwaysAsk = true,
        )
        assertEquals(McpApprovalVerdict.REQUIRE_APPROVAL, alwaysAsk.verdict)

        val noChannel = McpApprovalPolicy.envelope(
            "call", McpToolClassification.DESTRUCTIVE, approvalAvailable = false,
        )
        assertEquals(McpApprovalVerdict.DEFER, noChannel.verdict)
        assertTrue(noChannel.deferred)
        assertTrue(noChannel.reason!!.contains("approval channel unavailable"))

        val noBudget = McpApprovalPolicy.envelope(
            "call", McpToolClassification.MUTATING, remainingBudgetChars = 0,
        )
        assertEquals(McpApprovalVerdict.DEFER, noBudget.verdict)
        assertTrue(noBudget.reason!!.contains("budget exhausted"))

        val readOnlyNoBudget = McpApprovalPolicy.envelope(
            "call", McpToolClassification.READ_ONLY, remainingBudgetChars = 0,
        )
        assertEquals(McpApprovalVerdict.DEFER, readOnlyNoBudget.verdict)
        assertTrue(readOnlyNoBudget.reason!!.contains("budget exhausted"))
    }

    @Test
    fun `discovery actions do not require approval`() {
        for (action in listOf("list", "tools", "", "unknown")) {
            val env = McpApprovalPolicy.envelope(
                action, McpToolClassification.DESTRUCTIVE, approvalAvailable = false,
            )
            assertEquals(action, McpApprovalVerdict.ALLOW, env.verdict)
            assertFalse(env.requiresApproval)
        }
    }

    @Test
    fun `auto gate asks for mcp call and allows discovery actions`() {
        val gate = DefaultPermissionGate(mode = PermissionMode.AUTO)
        val call = gate.check(
            "mcp",
            MutationKind.EXECUTE,
            """{"action":"call","server":"srv","tool":"write","args":"{}"}""",
        )
        assertEquals(GateDecision.Ask, call)
        val tools = gate.check(
            "mcp", MutationKind.EXECUTE, """{"action":"tools","server":"srv"}""",
        )
        assertEquals(GateDecision.Allow, tools)
        val list = gate.check(
            "mcp", MutationKind.EXECUTE, """{"action":"list"}""",
        )
        assertEquals(GateDecision.Allow, list)
    }

    @Test
    fun `auto gate asks for per tool mcp names including read only hints`() {
        val gate = DefaultPermissionGate(mode = PermissionMode.AUTO)
        for (name in listOf("mcp__srv__read", "mcp__srv__write")) {
            assertEquals(
                name,
                GateDecision.Ask,
                gate.check(name, MutationKind.EXECUTE, "{}"),
            )
            assertTrue(
                name,
                McpApprovalPolicy.requiresAutoApproval(ToolArgsNormalizer.normalize(name, "{}")),
            )
        }
        assertEquals(
            GateDecision.Ask,
            gate.check("mcp__srv__read", MutationKind.READ, "{}"),
        )
        assertFalse(
            McpApprovalPolicy.requiresAutoApproval(
                ToolArgsNormalizer.normalize("mcp", """{"action":"tools","server":"srv"}"""),
            ),
        )
    }

    @Test
    fun `envelopeForCall reads the action and reports deferred on exhausted budget`() {
        val normalized = ToolArgsNormalizer.normalize(
            "mcp",
            """{"action":"call","server":"srv","tool":"write","args":"{}"}""",
        )
        assertTrue(McpApprovalPolicy.requiresAutoApproval(normalized))
        val env = McpApprovalPolicy.envelopeForCall(
            normalized, McpToolClassification.DESTRUCTIVE, remainingBudgetChars = 10,
        )
        assertEquals(McpApprovalVerdict.REQUIRE_APPROVAL, env.verdict)
        assertNotNull(env.reason)
        assertFalse(McpApprovalPolicy.requiresAutoApproval(
            ToolArgsNormalizer.normalize("mcp", """{"action":"tools","server":"srv"}"""),
        ))
    }
}
