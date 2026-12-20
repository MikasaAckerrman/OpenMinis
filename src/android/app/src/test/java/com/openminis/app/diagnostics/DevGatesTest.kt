package com.openminis.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-38 / ZC-UP-030] Release gate decisions for dev-only tooling. */
class DevGatesTest {

    @Test
    fun `release build disables all dev-only tools`() {
        assertFalse(DevGates.debugToolsEnabled(debugBuild = false))
        assertFalse(DevGates.rpcAllowed(debugBuild = false))
        assertFalse(DevGates.allocProbeEnabled(debugBuild = false))
        assertNull(DevGates.rpcPort("com.openminis.app", debugBuild = false))
        assertNull(DevGates.rpcPort("com.openminis.app.clone", debugBuild = false))
    }

    @Test
    fun `debug build enables tools and keeps clone port separate`() {
        assertTrue(DevGates.debugToolsEnabled(debugBuild = true))
        assertTrue(DevGates.rpcAllowed(debugBuild = true))
        assertTrue(DevGates.allocProbeEnabled(debugBuild = true))
        assertEquals(5321, DevGates.rpcPort("com.openminis.app", debugBuild = true))
        assertEquals(5322, DevGates.rpcPort("com.openminis.app.clone", debugBuild = true))
    }
}
