package com.openminis.app.tools

import com.openminis.app.engine.PermissionMode
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-32 / ZC-RT-018] Headless children cannot reach interactive approval. */
class SubagentChildGuardTest {

    @After
    fun tearDown() {
        SubagentPermissionStore.resetForTests()
    }

    private fun registerChild(sessionId: String) {
        SubagentPermissionStore.register(
            SubagentPermissionPolicy.ChildPermissionSnapshot(
                sessionId = sessionId,
                parentSessionId = "parent",
                mode = PermissionMode.EDIT,
                allowedTools = listOf("file_read"),
            ),
        )
    }

    @Test
    fun `plan_submit refuses a child session without calling confirm`() = runTest {
        registerChild("child-guard")
        var asked = false
        val res = PlanSubmitTool.execute(
            argsJson = """{"plan":"do the thing"}""",
            sessionId = "child-guard",
            confirm = PlanSubmitTool.Confirm { _, _ ->
                asked = true
                "USER ANSWER: Approve"
            },
            onApproved = {},
        )
        assertFalse(asked)
        assertFalse(res.success)
        assertTrue(res.output.contains("disabled for subagent sessions"))
    }

    @Test
    fun `plan_submit still asks for a normal session`() = runTest {
        var asked = false
        val res = PlanSubmitTool.execute(
            argsJson = """{"plan":"do the thing"}""",
            sessionId = "normal-session",
            confirm = PlanSubmitTool.Confirm { _, _ ->
                asked = true
                "USER ANSWER: Cancel"
            },
            onApproved = {},
        )
        assertTrue(asked)
        assertTrue(res.success)
        assertTrue(res.output.contains("PLAN REJECTED"))
    }
}
