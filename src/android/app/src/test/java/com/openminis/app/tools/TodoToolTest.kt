package com.openminis.app.tools

import com.openminis.app.engine.TodoItem
import com.openminis.app.engine.TodoStatus
import com.openminis.app.engine.TodoStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [W3-plan-state] The tool surface over the session-state store. Each test
 * injects its own [TodoStore] — no shared singleton state between cases.
 */
class TodoToolTest {

    private fun args(todos: String) = """{"todos":$todos}"""

    @Test
    fun `write replaces the whole list and echoes the markers`() {
        val store = TodoStore()
        TodoTool.write(args("""[{"content":"a","status":"done"},{"content":"b","status":"in_progress"}]"""), "s1", store)
        val out = TodoTool.write(args("""[{"content":"c","status":"pending"}]"""), "s1", store)
        assertTrue(out.success)
        assertEquals(
            listOf(TodoItem("c", TodoStatus.PENDING)),
            store.read("s1"),
        )
        assertTrue(out.output.startsWith("TODO [0/1]\n○ c"))
        assertTrue(out.output.contains("survives /compact and restarts"))
    }

    @Test
    fun `plain strings and semicolon text are accepted`() {
        val store = TodoStore()
        TodoTool.write(args("""["first","second"]"""), "s1", store)
        assertEquals(2, store.read("s1").size)
        TodoTool.write(args("\"one; two; three\""), "s1", store)
        assertEquals(
            listOf("one", "two", "three"),
            store.read("s1").map { it.content },
        )
    }

    @Test
    fun `overflow is a hard error instead of silent truncation`() {
        val store = TodoStore(maxItems = 2)
        val out = TodoTool.write(args("""["a","b","c"]"""), "s1", store)
        assertTrue(!out.success)
        assertTrue(out.output.contains("max 2"))
        assertTrue(store.read("s1").isEmpty())
    }

    @Test
    fun `read returns the checklist and the approved plan together`() {
        val store = TodoStore()
        store.write("s1", listOf(TodoItem("step", TodoStatus.IN_PROGRESS)))
        store.saveApprovedPlan("s1", "## Plan\n do it")
        val out = TodoTool.read("s1", store)
        assertEquals(
            "TODO [0/1]\n▸ step\n\nAPPROVED PLAN:\n## Plan\n do it",
            out.output,
        )
    }

    @Test
    fun `read returns the plan alone when no checklist exists`() {
        val store = TodoStore()
        store.saveApprovedPlan("s1", "## Plan")
        val out = TodoTool.read("s1", store)
        assertTrue(out.output.startsWith("no todo items for this session"))
        assertTrue(out.output.contains("APPROVED PLAN:\n## Plan"))
    }

    @Test
    fun `read is empty for an untouched session`() {
        val out = TodoTool.read("s1", TodoStore())
        assertTrue(out.success)
        assertEquals("no todos for this session", out.output)
    }

    @Test
    fun `writing a checklist never erases the approved plan`() {
        val store = TodoStore()
        store.saveApprovedPlan("s1", "## Plan")
        TodoTool.write(args("""["next"]"""), "s1", store)
        assertTrue(TodoTool.read("s1", store).output.contains("APPROVED PLAN:\n## Plan"))
    }
}
