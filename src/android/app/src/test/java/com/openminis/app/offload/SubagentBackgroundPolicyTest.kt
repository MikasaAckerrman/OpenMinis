package com.openminis.app.offload

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** [P-32 / ZC-RT-020] Background subagent restore + parent context binding. */
class SubagentBackgroundPolicyTest {

    private class FakePersistence : SubagentBackgroundStore.Persistence {
        var json: String? = null
        override fun load(): String? = json
        override fun save(json: String) {
            this.json = json
        }
    }

    private lateinit var fake: FakePersistence

    @Before
    fun setUp() {
        SubagentBackgroundStore.resetForTests()
        SubagentRunContext.resetForTests()
        fake = FakePersistence()
        SubagentBackgroundStore.attach(fake)
    }

    @After
    fun tearDown() {
        SubagentBackgroundStore.resetForTests()
        SubagentRunContext.resetForTests()
    }

    @Test
    fun `active background run survives process death and is returned as interrupted`() {
        val record = BackgroundRunRecord("spawn-1", "team-1", "SENIOR_IMPLEMENTER", "fix bug", 1000L)
        SubagentBackgroundStore.start(record)
        assertEquals(1, SubagentBackgroundStore.active().size)
        val persisted = fake.json
        // Simulated process death: in-memory registry gone, disk remains.
        SubagentBackgroundStore.resetForTests()
        fake.json = persisted
        SubagentBackgroundStore.attach(fake)
        val restored = SubagentBackgroundStore.restore()
        assertEquals(listOf(record), restored)
        assertTrue(SubagentBackgroundStore.active().isEmpty())
        // The disk registry was cleared: the run cannot resurrect a second time.
        assertTrue(fake.json!!.contains("\"runs\":[]"))
    }

    @Test
    fun `finished run is removed from durable active list`() {
        SubagentBackgroundStore.start(BackgroundRunRecord("spawn-a", "t", "EXPLORE", "read", 1L))
        SubagentBackgroundStore.start(BackgroundRunRecord("spawn-b", "t", "EXPLORE", "read2", 2L))
        SubagentBackgroundStore.finish("spawn-a")
        val persisted = fake.json
        SubagentBackgroundStore.resetForTests()
        fake.json = persisted
        SubagentBackgroundStore.attach(fake)
        val restored = SubagentBackgroundStore.restore()
        assertEquals(listOf("spawn-b"), restored.map { it.taskId })
    }

    @Test
    fun `parent run context binds by task id and clears on finish`() {
        SubagentRunContext.bind("task-1", "parent-session")
        assertEquals("parent-session", SubagentRunContext.parentFor("task-1"))
        assertNull(SubagentRunContext.parentFor("missing"))
        SubagentRunContext.bindOptions("task-1", "AUTO", true)
        assertEquals("AUTO", SubagentRunContext.optionsFor("task-1")?.requestedMode)
        assertEquals(true, SubagentRunContext.optionsFor("task-1")?.plugin)
        SubagentRunContext.unbind("task-1")
        assertNull(SubagentRunContext.parentFor("task-1"))
        assertNull(SubagentRunContext.optionsFor("task-1"))
    }

    @Test
    fun `malformed persisted runs are ignored`() {
        fake.json = "not-json"
        assertTrue(SubagentBackgroundStore.restore().isEmpty())
    }
}
