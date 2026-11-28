package com.openminis.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [W1-shizuku-exec] Schema pins for the fast Android-side tool. The tool
 * itself is registry-gated on ShizukuManager.isReady() (never READY on the
 * JVM, so ToolSurfaceAdapterTest's oracle matrix is unaffected); these pins
 * cover the definition surface directly.
 */
class ShizukuExecDefinitionTest {

    @Test
    fun `definition carries the fast-path name and the three params`() {
        val def = AgentTools.shizukuExecDefinition()
        assertEquals("shizuku_exec", def.name)
        assertTrue(def.description.contains("Shizuku"))
        assertTrue(def.description.contains("NOT root"))
        assertTrue(def.description.contains("NO sandbox paths"))
        assertEquals(
            setOf("tool_title", "command", "timeout_s"),
            def.parameters.keys,
        )
        assertEquals(listOf("tool_title", "command"), def.required)
        assertEquals(listOf("tool_title", "command", "timeout_s"), def.propertyOrdering.orEmpty())
    }

    @Test
    fun `timeout is documented as a device-wedge signal`() {
        val def = AgentTools.shizukuExecDefinition()
        // The executor clamps 10..120 — the schema text must tell the model
        // that a timeout here means the device is wedged, not slow code.
        assertTrue(def.parameters.getValue("timeout_s").description.contains("10..120"))
    }

    @Test
    fun `registry omits the tool when shizuku is not ready (JVM default)`() {
        // ShizukuManager's JVM-default snapshot is NOT_INSTALLED, so the
        // registry build must NOT include the tool — that keeps the schema
        // free of dead tokens and the equivalence oracle untouched.
        val names = AgentTools.makeAgentTools().map { it.name }
        assertFalse("shizuku_exec" in names)
    }
}
