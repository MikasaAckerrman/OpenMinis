package com.openminis.app.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [W3-plan-state] SessionPlanStore.Logic against an in-memory store — no
 * Robolectric (this module's unit tests do not give a real Context).
 */
class SessionPlanStoreTest {

    private class FakeStore : SessionPlanStore.Store {
        val map = HashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
        override fun keys(): Set<String> = map.keys.toSet()
    }

    private val snapshot = SessionPlanStore.Snapshot(
        todos = listOf(
            SessionPlanStore.Todo("read files", "done"),
            SessionPlanStore.Todo("write fix", "in_progress"),
        ),
        plan = "## Step 1\nread files\n## Step 2\nwrite fix",
        summary = "the fix",
    )

    @Test
    fun `snapshot round-trips through the json shape`() {
        val s = FakeStore()
        SessionPlanStore.Logic.save(s, "s1", snapshot)
        assertEquals(snapshot, SessionPlanStore.Logic.load(s, "s1"))
    }

    @Test
    fun `the persisted json is versioned and uses the short keys`() {
        val json = JSONObject(SessionPlanStore.Logic.encode(snapshot))
        assertEquals(SessionPlanStore.VERSION, json.getInt("v"))
        assertEquals(2, json.getJSONArray("todos").length())
        val first = json.getJSONArray("todos").getJSONObject(0)
        assertEquals("read files", first.getString("c"))
        assertEquals("done", first.getString("s"))
        assertEquals("the fix", json.getString("summary"))
    }

    @Test
    fun `an empty snapshot removes the key instead of storing an empty object`() {
        val s = FakeStore()
        SessionPlanStore.Logic.save(s, "s1", snapshot)
        SessionPlanStore.Logic.save(s, "s1", SessionPlanStore.Snapshot())
        assertTrue(s.map.isEmpty())
    }

    @Test
    fun `a corrupt entry decodes to the empty snapshot`() {
        val s = FakeStore()
        s.map[SessionPlanStore.Logic.key("s1")] = "{not json"
        assertEquals(SessionPlanStore.Snapshot(), SessionPlanStore.Logic.load(s, "s1"))
    }

    @Test
    fun `rows without content are dropped, long keys are accepted`() {
        val json = """{"v":1,"todos":[{"c":"","s":"done"},{"content":"long form","status":"active"}]}"""
        val decoded = SessionPlanStore.Logic.decode(json)
        assertEquals(listOf(SessionPlanStore.Todo("long form", "active")), decoded.todos)
    }

    @Test
    fun `blank session id is a no-op`() {
        val s = FakeStore()
        SessionPlanStore.Logic.save(s, "", snapshot)
        assertTrue(s.map.isEmpty())
        assertEquals(SessionPlanStore.Snapshot(), SessionPlanStore.Logic.load(s, ""))
        SessionPlanStore.Logic.clearSession(s, "")
    }

    @Test
    fun `clearSession removes only that session`() {
        val s = FakeStore()
        SessionPlanStore.Logic.save(s, "s1", snapshot)
        SessionPlanStore.Logic.save(s, "s2", snapshot)
        SessionPlanStore.Logic.clearSession(s, "s1")
        assertEquals(SessionPlanStore.Snapshot(), SessionPlanStore.Logic.load(s, "s1"))
        assertEquals(snapshot, SessionPlanStore.Logic.load(s, "s2"))
    }

    @Test
    fun `orphan sweep keeps live sessions and leaves foreign keys alone`() {
        val s = FakeStore()
        SessionPlanStore.Logic.save(s, "live", snapshot)
        SessionPlanStore.Logic.save(s, "gone", snapshot)
        s.map["unrelated.key"] = "keep me"
        SessionPlanStore.Logic.removeOrphans(s, setOf("live"))
        assertEquals(setOf(SessionPlanStore.Logic.key("live"), "unrelated.key"), s.map.keys)
    }

    @Test
    fun `sessionIdOf understands only this store's prefix`() {
        assertEquals("abc", SessionPlanStore.Logic.sessionIdOf("plan.abc"))
        assertEquals("", SessionPlanStore.Logic.sessionIdOf("plan."))
        assertEquals(null, SessionPlanStore.Logic.sessionIdOf("draft.abc"))
        assertEquals(null, SessionPlanStore.Logic.sessionIdOf("plan"))
    }
}
