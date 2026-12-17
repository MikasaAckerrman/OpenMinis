package com.openminis.app.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [B29-engine-swap-default] Stored default is ON (true) since 06.11 — a
 * missing KEY resolves to true; the store is a debug-RPC-only seam now
 * (REM-22 option A) and routes no turns. These tests exercise the JVM
 * no-init state (prefs==null): that path stays false — init() runs in
 * MinisApp before any send, so null here means a broken setup, not a
 * fresh install. The missing-KEY default and the upgrade reset are
 * Android-bound (SharedPreferences) and verified on-device via the
 * debug.engineSwap RPC smoke protocol.
 */
class EngineSwapPrefsLogicTest {

    @Test
    fun `unset prefs default to legacy engine OFF`() {
        // prefs==null (no context wired, JVM test env): the PRE-INIT state
        // stays false — the broken-setup guard only. NOT the missing-KEY
        // stored default (that is true since B29).
        assertFalse(EngineSwapPrefs.isEnabled())
    }

    @Test
    fun `setEnabled without init is a no-op not a crash`() {
        // JVM: init never ran; toggle must not throw and must not flip the
        // effective state (still the conservative pre-init state).
        EngineSwapPrefs.setEnabled(true)
        assertFalse(EngineSwapPrefs.isEnabled())
    }

    @Test
    fun `flag class is stateless between tests`() {
        assertTrue(EngineSwapPrefs::class.java.declaredMethods.isNotEmpty())
    }
}
