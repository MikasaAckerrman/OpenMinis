package com.openminis.app.offload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-32 / ZC-RT-021] Custom agent frontmatter: memory opt-in + mode request. */
class AgentFileMemoryParseTest {

    @Test
    fun `memory and permissionMode parse from frontmatter`() {
        val a = AgentFileParser.parse(
            "auditor.md",
            "---\nname: auditor\nmemory: true\npermissionMode: edit\n---\nAudit.",
        )!!
        assertTrue(a.memory)
        assertEquals("EDIT", a.permissionMode)
    }

    @Test
    fun `memory defaults off and unknown permissionMode is ignored`() {
        val a = AgentFileParser.parse(
            "x.md",
            "---\nname: x\nmemory: false\npermissionMode: ROOT\n---\nBody.",
        )!!
        assertFalse(a.memory)
        assertNull(a.permissionMode)
    }

    @Test
    fun `memory accepts common truthy spellings`() {
        assertTrue(AgentFileParser.parse("x.md", "---\nmemory: yes\n---\nBody.")!!.memory)
        assertTrue(AgentFileParser.parse("x.md", "---\nmemory: 1\n---\nBody.")!!.memory)
        assertFalse(AgentFileParser.parse("x.md", "Body.")!!.memory)
        assertNull(AgentFileParser.parse("x.md", "Body.")!!.permissionMode)
    }
}
