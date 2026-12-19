package com.openminis.app.tools

import com.openminis.app.engine.PermissionMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** [P-32 / ZC-RT-018] Snapshot persistence and restore after process death. */
class SubagentPermissionStoreTest {

    private class FakePersistence : SubagentPermissionStore.Persistence {
        var json: String? = null
        val modes = mutableMapOf<String, PermissionMode>()
        val cleared = mutableListOf<String>()

        override fun loadSnapshots(): String? = json

        override fun saveSnapshots(json: String) {
            this.json = json
        }

        override fun writeMode(sessionId: String, mode: PermissionMode) {
            modes[sessionId] = mode
        }

        override fun clearMode(sessionId: String) {
            cleared.add(sessionId)
            modes.remove(sessionId)
        }
    }

    private lateinit var fake: FakePersistence

    @Before
    fun setUp() {
        SubagentPermissionStore.resetForTests()
        fake = FakePersistence()
        SubagentPermissionStore.attach(fake)
    }

    @After
    fun tearDown() {
        SubagentPermissionStore.resetForTests()
    }

    private fun snapshot(sessionId: String = "child-1") =
        SubagentPermissionPolicy.ChildPermissionSnapshot(
            sessionId = sessionId,
            parentSessionId = "parent-1",
            mode = PermissionMode.EDIT,
            allowedTools = listOf("file_read", "shell_execute"),
            plugin = true,
        )

    @Test
    fun `registered snapshot is persisted with its mode mirror`() {
        SubagentPermissionStore.register(snapshot())
        assertTrue(SubagentPermissionStore.isChildSession("child-1"))
        assertEquals(PermissionMode.EDIT, fake.modes["child-1"])
        assertTrue(fake.json!!.contains("child-1"))
    }

    @Test
    fun `restore after process death returns the same snapshot and resyncs mode`() {
        SubagentPermissionStore.register(snapshot())
        val persisted = fake.json
        SubagentPermissionStore.resetForTests()
        fake.modes.clear()
        SubagentPermissionStore.attach(fake)
        fake.json = persisted
        assertEquals(1, SubagentPermissionStore.restore())
        val restored = SubagentPermissionStore.snapshotFor("child-1")!!
        assertEquals(PermissionMode.EDIT, restored.mode)
        assertEquals(listOf("file_read", "shell_execute"), restored.allowedTools)
        assertEquals("parent-1", restored.parentSessionId)
        assertTrue(restored.plugin)
        assertEquals(PermissionMode.EDIT, fake.modes["child-1"])
    }

    @Test
    fun `clear removes the snapshot and its mode mirror`() {
        SubagentPermissionStore.register(snapshot())
        SubagentPermissionStore.clear("child-1")
        assertFalse(SubagentPermissionStore.isChildSession("child-1"))
        assertNull(SubagentPermissionStore.snapshotFor("child-1"))
        assertTrue("child-1" in fake.cleared)
        assertFalse(fake.modes.containsKey("child-1"))
    }

    @Test
    fun `malformed persisted json is ignored without crash`() {
        fake.json = "{not json"
        assertEquals(0, SubagentPermissionStore.restore())
        fake.json = """{"version":1,"snapshots":[{"sessionId":"x","mode":"NOPE"}]}"""
        assertEquals(0, SubagentPermissionStore.restore())
    }

    @Test
    fun `cleared snapshot does not resurrect after restore`() {
        SubagentPermissionStore.register(snapshot("a"))
        SubagentPermissionStore.register(snapshot("b"))
        SubagentPermissionStore.clear("a")
        // Simulated process death: memory gone, only the persisted JSON stays.
        SubagentPermissionStore.resetForTests()
        SubagentPermissionStore.attach(fake)
        assertEquals(1, SubagentPermissionStore.restore())
        assertNull(SubagentPermissionStore.snapshotFor("a"))
        assertEquals("b", SubagentPermissionStore.snapshotFor("b")?.sessionId)
    }
}
