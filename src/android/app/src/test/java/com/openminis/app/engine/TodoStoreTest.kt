package com.openminis.app.engine

import com.openminis.app.data.SessionPlanStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TodoStoreTest {

    private fun store(max: Int = 50) = TodoStore(maxItems = max)

    /** [W3-plan-state] Stands in for the SharedPreferences file across "processes". */
    private class FakePersistence : SessionPlanStore.Persistence {
        val map = HashMap<String, SessionPlanStore.Snapshot>()
        override fun load(sessionId: String): SessionPlanStore.Snapshot =
            map[sessionId] ?: SessionPlanStore.Snapshot()
        override fun save(sessionId: String, snapshot: SessionPlanStore.Snapshot) {
            if (snapshot.isEmpty()) map.remove(sessionId) else map[sessionId] = snapshot
        }
        override fun clear(sessionId: String) { map.remove(sessionId) }
    }

    @Test
    fun `write replaces the whole list`() {
        val s = store()
        s.write("s1", listOf(TodoItem("a", TodoStatus.PENDING)))
        s.write("s1", listOf(TodoItem("b", TodoStatus.DONE)))
        assertEquals(listOf(TodoItem("b", TodoStatus.DONE)), s.read("s1"))
    }

    @Test
    fun `sessions are isolated`() {
        val s = store()
        s.write("s1", listOf(TodoItem("a", TodoStatus.PENDING)))
        assertTrue(s.read("s2").isEmpty())
    }

    @Test
    fun `empty write clears the session`() {
        val s = store()
        s.write("s1", listOf(TodoItem("a", TodoStatus.PENDING)))
        s.write("s1", emptyList())
        assertTrue(s.read("s1").isEmpty())
    }

    @Test
    fun `write truncates to maxItems`() {
        val s = store(max = 2)
        val stored = s.write("s1", listOf(
            TodoItem("a", TodoStatus.PENDING),
            TodoItem("b", TodoStatus.PENDING),
            TodoItem("c", TodoStatus.PENDING),
        ))
        assertEquals(2, stored.size)
        assertEquals(2, s.read("s1").size)
    }

    @Test
    fun `render format matches the tool-surface contract`() {
        val rendered = TodoStore.render(listOf(
            TodoItem("done thing", TodoStatus.DONE),
            TodoItem("active thing", TodoStatus.IN_PROGRESS),
            TodoItem("pending thing", TodoStatus.PENDING),
        ))
        assertEquals(
            "TODO [1/3]\n✓ done thing\n▸ active thing\n○ pending thing",
            rendered,
        )
    }

    @Test
    fun `status strings normalize leniently`() {
        assertEquals(TodoStatus.IN_PROGRESS, TodoStatus.fromString("in_progress"))
        assertEquals(TodoStatus.IN_PROGRESS, TodoStatus.fromString("Active"))
        assertEquals(TodoStatus.IN_PROGRESS, TodoStatus.fromString("DOING"))
        assertEquals(TodoStatus.DONE, TodoStatus.fromString("done"))
        assertEquals(TodoStatus.DONE, TodoStatus.fromString("Completed"))
        assertEquals(TodoStatus.PENDING, TodoStatus.fromString("whatever"))
        assertEquals(TodoStatus.PENDING, TodoStatus.fromString(""))
    }

    // ── [B46-plan-sheet] Reactive view for the UI ───────────────────────

    @Test
    fun `observe delivers writes to a late subscriber`() {
        val store = TodoStore()
        val flow = store.observe("s1") // BEFORE any write: emptyList
        assertEquals(0, flow.value.size)

        store.write("s1", listOf(TodoItem("step 1", TodoStatus.IN_PROGRESS)))
        assertEquals(1, flow.value.size)
        assertEquals(TodoStatus.IN_PROGRESS, flow.value.first().status)
    }

    @Test
    fun `the same observer instance sees every write`() {
        // The sheet collects ONE flow for the session's lifetime: a second
        // write must land in the SAME StateFlow, not a fresh one.
        val store = TodoStore()
        val flow = store.observe("s1")
        store.write("s1", listOf(TodoItem("a", TodoStatus.PENDING)))
        store.write("s1", listOf(TodoItem("a", TodoStatus.DONE), TodoItem("b", TodoStatus.PENDING)))
        assertEquals(2, flow.value.size)
        assertEquals(TodoStatus.DONE, flow.value.first().status)
    }

    @Test
    fun `clear empties the observer instead of freezing it`() {
        val store = TodoStore()
        val flow = store.observe("s1")
        store.write("s1", listOf(TodoItem("a", TodoStatus.PENDING)))
        store.clear("s1")
        assertEquals(0, flow.value.size)
    }

    @Test
    fun `sessions observe independently`() {
        val store = TodoStore()
        val f1 = store.observe("s1")
        val f2 = store.observe("s2")
        store.write("s1", listOf(TodoItem("only s1", TodoStatus.PENDING)))
        assertEquals(1, f1.value.size)
        assertEquals(0, f2.value.size)
    }

    // ── [W3-plan-state] Persistence: the list survives the process ────────

    @Test
    fun `a restarted process finds the checklist`() {
        val disk = FakePersistence()
        TodoStore().apply { attach(disk) }.write(
            "s1",
            listOf(TodoItem("step 1", TodoStatus.DONE), TodoItem("step 2", TodoStatus.IN_PROGRESS)),
        )
        // Process death: every in-memory map is gone; only the prefs entry stays.
        val restarted = TodoStore().apply { attach(disk) }
        assertEquals(
            listOf(TodoItem("step 1", TodoStatus.DONE), TodoItem("step 2", TodoStatus.IN_PROGRESS)),
            restarted.read("s1"),
        )
    }

    @Test
    fun `the reactive view starts from the persisted list after a restart`() {
        val disk = FakePersistence()
        TodoStore().apply { attach(disk) }
            .write("s1", listOf(TodoItem("survivor", TodoStatus.PENDING)))
        val restarted = TodoStore().apply { attach(disk) }
        assertEquals("survivor", restarted.observe("s1").value.first().content)
    }

    @Test
    fun `the approved plan survives a restart`() {
        val disk = FakePersistence()
        TodoStore().apply { attach(disk) }
            .saveApprovedPlan("s1", "## Step 1\nread", "the fix")
        val restarted = TodoStore().apply { attach(disk) }
        assertEquals("## Step 1\nread", restarted.approvedPlan("s1"))
        assertEquals("the fix", restarted.approvedSummary("s1"))
    }

    @Test
    fun `a checklist write keeps the approved plan in the same snapshot`() {
        val disk = FakePersistence()
        val first = TodoStore().apply { attach(disk) }
        first.saveApprovedPlan("s1", "the plan")
        // A new process writes only the checklist — the plan must not be
        // dropped from the persisted snapshot it never touched.
        val second = TodoStore().apply { attach(disk) }
        second.write("s1", listOf(TodoItem("step", TodoStatus.PENDING)))
        assertEquals("the plan", second.approvedPlan("s1"))
        assertEquals("the plan", TodoStore().apply { attach(disk) }.approvedPlan("s1"))
    }

    @Test
    fun `clear drops the memory copy and the persisted entry`() {
        val disk = FakePersistence()
        val s = TodoStore().apply { attach(disk) }
        s.write("s1", listOf(TodoItem("step", TodoStatus.PENDING)))
        s.saveApprovedPlan("s1", "the plan")
        s.clear("s1")
        assertTrue(s.read("s1").isEmpty())
        assertEquals("", s.approvedPlan("s1"))
        assertTrue(disk.map.isEmpty())
        assertTrue(TodoStore().apply { attach(disk) }.read("s1").isEmpty())
    }

    @Test
    fun `a blank approved plan clears it`() {
        val disk = FakePersistence()
        val s = TodoStore().apply { attach(disk) }
        s.saveApprovedPlan("s1", "the plan")
        s.saveApprovedPlan("s1", "  ")
        assertEquals("", s.approvedPlan("s1"))
        assertTrue(disk.map.isEmpty())
    }

    // ── [W3-plan-state] The ready block for the host ─────────────────────

    @Test
    fun `planBlock is null when the session has no plan state`() {
        assertNull(TodoStore().planBlock("s1"))
        assertNull(TodoStore().planBlock(""))
    }

    @Test
    fun `planBlock renders the checklist and the approved plan`() {
        val s = TodoStore()
        s.write(
            "s1",
            listOf(TodoItem("read", TodoStatus.DONE), TodoItem("write", TodoStatus.IN_PROGRESS)),
        )
        s.saveApprovedPlan("s1", "## Step 1\nread\n## Step 2\nwrite")
        assertEquals(
            "CURRENT PLAN (session state — survives /compact and restarts)\n" +
                "TODO [1/2]\n" +
                "✓ read\n" +
                "▸ write\n" +
                "APPROVED PLAN:\n" +
                "## Step 1\nread\n## Step 2\nwrite",
            s.planBlock("s1"),
        )
    }

    @Test
    fun `planBlock truncates a long plan and points at todo_read`() {
        val s = TodoStore()
        val plan = "x".repeat(100)
        s.saveApprovedPlan("s1", plan)
        val block = s.planBlock("s1", inlinePlanChars = 40)!!
        assertTrue(block.contains("APPROVED PLAN (100 chars):"))
        assertTrue(block.contains("x".repeat(40)))
        assertTrue(!block.contains("x".repeat(41)))
        assertTrue(block.contains("…(60 more chars — todo_read returns the full plan)"))
    }

    @Test
    fun `planBlock never splits a surrogate pair when truncating`() {
        val s = TodoStore()
        // 1 BMP char + 1 astral char (2 UTF-16 units); cap lands between them.
        s.saveApprovedPlan("s1", "a\uD83D\uDE00b")
        val block = s.planBlock("s1", inlinePlanChars = 2)!!
        assertTrue(block.contains("a\n…("))
        assertTrue(!block.contains("\uD83D"))
    }

    @Test
    fun `planBlock keeps the active item when the list is capped`() {
        val s = TodoStore()
        s.write(
            "s1",
            listOf(
                TodoItem("first", TodoStatus.PENDING),
                TodoItem("second", TodoStatus.PENDING),
                TodoItem("active", TodoStatus.IN_PROGRESS),
            ),
        )
        val block = s.planBlock("s1", maxItems = 2)!!
        assertTrue(block.contains("TODO [0/3]"))
        assertTrue(block.contains("▸ active"))
        assertTrue(block.contains("○ first"))
        assertTrue(!block.contains("second"))
        assertTrue(block.contains("…(+1 more — todo_read shows all)"))
    }

    @Test
    fun `planBlock comes back after a restart with the same text`() {
        val disk = FakePersistence()
        val first = TodoStore().apply { attach(disk) }
        first.write("s1", listOf(TodoItem("step", TodoStatus.IN_PROGRESS)))
        first.saveApprovedPlan("s1", "the plan")
        val block = first.planBlock("s1")
        assertEquals(block, TodoStore().apply { attach(disk) }.planBlock("s1"))
    }
}
