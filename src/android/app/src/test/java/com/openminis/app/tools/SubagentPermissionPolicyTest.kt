package com.openminis.app.tools

import com.openminis.app.engine.PermissionMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-32 / ZC-RT-018] Restrict-only child permission snapshot rules. */
class SubagentPermissionPolicyTest {

    @After
    fun tearDown() {
        SubagentPermissionStore.resetForTests()
    }

    @Test
    fun `child mode is clamped to the parent mode in both directions`() {
        assertEquals(
            PermissionMode.EDIT,
            SubagentPermissionPolicy.resolveMode(PermissionMode.EDIT, PermissionMode.AUTO),
        )
        assertEquals(
            PermissionMode.PLAN,
            SubagentPermissionPolicy.resolveMode(PermissionMode.EDIT, PermissionMode.PLAN),
        )
        assertEquals(
            PermissionMode.AUTO,
            SubagentPermissionPolicy.resolveMode(PermissionMode.AUTO, PermissionMode.AUTO),
        )
        assertEquals(
            PermissionMode.PLAN,
            SubagentPermissionPolicy.resolveMode(PermissionMode.PLAN, PermissionMode.AUTO),
        )
        assertEquals(
            PermissionMode.EDIT,
            SubagentPermissionPolicy.resolveMode(PermissionMode.EDIT, null),
        )
    }

    @Test
    fun `plugin can only restrict never elevate`() {
        val snap = SubagentPermissionPolicy.computeSnapshot(
            sessionId = "child-1",
            parentSessionId = "parent-1",
            parentMode = PermissionMode.EDIT,
            parentTools = null,
            childTools = listOf("file_read", "file_write"),
            requestedMode = PermissionMode.AUTO,
            isPlugin = true,
        )
        assertEquals(PermissionMode.EDIT, snap.mode)
        assertTrue(snap.restrictOnly)
        assertTrue(snap.plugin)
    }

    @Test
    fun `allowlist is inherited and plan tools are stripped`() {
        val parent = listOf("file_read", "shell_execute", "plan_submit", "ask_user")
        val child = listOf("shell", "file_read", "file_write", "plan_submit", "ask_user")
        assertEquals(
            listOf("shell_execute", "file_read"),
            SubagentPermissionPolicy.effectiveTools(parent, child),
        )
    }

    @Test
    fun `empty parent allowlist keeps the child tools minus plan tools`() {
        assertEquals(
            listOf("file_read", "file_write"),
            SubagentPermissionPolicy.effectiveTools(null, listOf("file_read", "plan_submit", "file_write", "ask_user")),
        )
    }

    @Test
    fun `empty intersection denies all tools instead of becoming unrestricted`() {
        val tools = SubagentPermissionPolicy.effectiveTools(
            listOf("file_read"),
            listOf("shell_execute", "file_write"),
        )
        assertEquals(listOf(SubagentPermissionPolicy.DENY_ALL_SENTINEL), tools)
        assertFalse(SubagentPermissionPolicy.allows(tools, "file_read"))
        assertFalse(SubagentPermissionPolicy.allows(tools, "shell_execute"))
    }

    @Test
    fun `unspecified child tools inherit the parent restriction`() {
        assertEquals(
            listOf("file_read", "shell_execute", "file_write"),
            SubagentPermissionPolicy.effectiveTools(
                listOf("file_read", "shell_execute", "file_write", "plan_submit"),
                emptyList(),
            ),
        )
        assertEquals(emptyList<String>(), SubagentPermissionPolicy.effectiveTools(null, emptyList()))
    }

    @Test
    fun `plan tools are never permitted for a child`() {
        assertTrue(SubagentPermissionPolicy.isPlanTool("plan_submit"))
        assertTrue(SubagentPermissionPolicy.isPlanTool("ask_user"))
        assertFalse(SubagentPermissionPolicy.allows(emptyList(), "plan_submit"))
        assertFalse(SubagentPermissionPolicy.allows(emptyList(), "ask_user"))
        assertTrue(SubagentPermissionPolicy.allows(emptyList(), "file_read"))
    }

    @Test
    fun `parent mode mirrors the UI prefs vocabulary and legacy plan flag`() {
        assertEquals(PermissionMode.EDIT, SubagentPermissionPolicy.parentMode("EDIT", false))
        assertEquals(PermissionMode.PLAN, SubagentPermissionPolicy.parentMode("plan", true))
        assertEquals(PermissionMode.PLAN, SubagentPermissionPolicy.parentMode(null, true))
        assertEquals(PermissionMode.AUTO, SubagentPermissionPolicy.parentMode(null, false))
        assertEquals(PermissionMode.AUTO, SubagentPermissionPolicy.parentMode("garbage", false))
        assertNull(SubagentPermissionPolicy.parseMode("nope"))
        assertEquals(PermissionMode.AUTO, SubagentPermissionPolicy.parseMode(" auto "))
    }

    @Test
    fun `capabilities are derived from mode and allowlist and plan is read-only`() {
        assertEquals(
            setOf(SubagentPermissionPolicy.ChildCapability.READ),
            SubagentPermissionPolicy.capabilitiesFor(
                PermissionMode.PLAN,
                listOf("file_read", "file_write", "shell_execute"),
            ),
        )
        assertEquals(
            setOf(
                SubagentPermissionPolicy.ChildCapability.READ,
                SubagentPermissionPolicy.ChildCapability.WRITE,
                SubagentPermissionPolicy.ChildCapability.EXECUTE,
            ),
            SubagentPermissionPolicy.capabilitiesFor(
                PermissionMode.EDIT,
                listOf("file_write", "shell_execute"),
            ),
        )
        assertTrue(
            SubagentPermissionPolicy.ChildCapability.NETWORK in
                SubagentPermissionPolicy.capabilitiesFor(PermissionMode.AUTO, emptyList()),
        )
        assertTrue(
            SubagentPermissionPolicy.capabilitiesFor(
                PermissionMode.AUTO,
                listOf(SubagentPermissionPolicy.DENY_ALL_SENTINEL),
            ).isEmpty(),
        )
    }

    @Test
    fun `snapshot survives json roundtrip`() {
        val snap = SubagentPermissionPolicy.computeSnapshot(
            sessionId = "s-child",
            parentSessionId = "s-parent",
            parentMode = PermissionMode.PLAN,
            parentTools = listOf("file_read", "grep"),
            childTools = listOf("file_read", "shell_execute"),
            requestedMode = PermissionMode.AUTO,
            isPlugin = false,
        )
        val restored = SubagentPermissionPolicy.fromJson(SubagentPermissionPolicy.toJson(snap))
        assertEquals(snap, restored)
    }
}
