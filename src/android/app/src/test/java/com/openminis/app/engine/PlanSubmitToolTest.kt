package com.openminis.app.engine

import com.openminis.app.tools.PlanSubmitTool
import com.openminis.app.tools.ToolExecutionResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanSubmitToolTest {

    private var approved = false

    private fun tool(answer: String) = PlanSubmitTool.Confirm { _, _ -> answer }

    private val args = """{"plan":"## Step 1\nread files\n## Step 2\nwrite fix","summary":"the fix"}"""

    private fun run(answer: String, json: String = args): ToolExecutionResult {
        approved = false
        return runBlocking {
            PlanSubmitTool.execute(json, "s1", tool(answer)) { approved = true }
        }
    }

    @Test
    fun `approval flips the session out of plan mode and echoes the plan`() {
        val r = run(PlanSubmitTool.APPROVE)
        assertTrue(r.success)
        assertTrue(approved)
        assertTrue(r.output.startsWith("PLAN APPROVED"))
        assertTrue(r.output.contains("read files"))
    }

    @Test
    fun `cancel keeps plan mode and refuses to unlock`() {
        val r = run(PlanSubmitTool.CANCEL)
        assertTrue(r.success)
        assertTrue(!approved)
        assertTrue(r.output.startsWith("PLAN REJECTED"))
    }

    @Test
    fun `free text is edit feedback - plan mode stays on`() {
        val r = run("skip step 2, do it in rust")
        assertTrue(r.success)
        assertTrue(!approved)
        assertTrue(r.output.startsWith("PLAN NOT APPROVED"))
        assertTrue(r.output.contains("do it in rust"))
    }

    @Test
    fun `blank answer keeps plan mode`() {
        val r = run("")
        assertTrue(r.success)
        assertTrue(!approved)
    }

    @Test
    fun `missing plan is a tool error`() {
        val r = run(PlanSubmitTool.APPROVE, """{"summary":"x"}""")
        assertTrue(!r.success)
        assertTrue(!approved)
    }

    @Test
    fun `malformed json is a tool error`() {
        val r = run(PlanSubmitTool.APPROVE, "not json")
        assertTrue(!r.success)
        assertTrue(!approved)
    }

    @Test
    fun `answer matching is case-insensitive`() {
        val r = run("approve")
        assertTrue(approved)
        assertTrue(r.output.startsWith("PLAN APPROVED"))
    }

    @Test
    fun `real AskUserGate chip verdicts normalize before matching`() {
        // [T-plan-mode-gate-prefix] The dialog returns "USER ANSWER: Approve" —
        // the raw-prefix form must take the APPROVE branch, not the feedback one.
        val r = run("USER ANSWER: Approve")
        assertTrue(approved)
        assertTrue(r.output.startsWith("PLAN APPROVED"))
    }

    @Test
    fun `real AskUserGate cancel verdict normalizes`() {
        val r = run("USER ANSWER: Cancel")
        assertTrue(!approved)
        assertTrue(r.output.startsWith("PLAN REJECTED"))
    }

    @Test
    fun `dismissed dialog is the no-answer branch, not feedback`() {
        val r = run("SKIPPED: the user closed the question — continue with your best judgment.")
        assertTrue(!approved)
        assertTrue(r.output.startsWith("PLAN NOT APPROVED — no answer"))
    }

    @Test
    fun `real AskUserGate free text becomes edit feedback`() {
        val r = run("USER TEXT: add a migration step")
        assertTrue(!approved)
        assertTrue(r.output.startsWith("PLAN NOT APPROVED"))
        assertTrue(r.output.contains("add a migration step"))
    }

    // ── [W3-plan-state] The approval is session state ────────────────────

    private fun runWith(store: TodoStore, answer: String, json: String = args): ToolExecutionResult =
        runBlocking {
            PlanSubmitTool.execute(json, "s1", tool(answer), store = store) {}
        }

    @Test
    fun `approval saves the plan and its summary as session state`() {
        val store = TodoStore()
        runWith(store, PlanSubmitTool.APPROVE)
        assertEquals("## Step 1\nread files\n## Step 2\nwrite fix", store.approvedPlan("s1"))
        assertEquals("the fix", store.approvedSummary("s1"))
    }

    @Test
    fun `cancel and edit feedback store nothing`() {
        val store = TodoStore()
        runWith(store, PlanSubmitTool.CANCEL)
        runWith(store, "change step 2")
        runWith(store, "")
        assertEquals("", store.approvedPlan("s1"))
    }

    @Test
    fun `a second approval replaces the first plan`() {
        val store = TodoStore()
        runWith(store, PlanSubmitTool.APPROVE)
        runWith(
            store,
            PlanSubmitTool.APPROVE,
            """{"plan":"## Revised\nnew steps","summary":"revised"}""",
        )
        assertEquals("## Revised\nnew steps", store.approvedPlan("s1"))
        assertEquals("revised", store.approvedSummary("s1"))
    }
}
