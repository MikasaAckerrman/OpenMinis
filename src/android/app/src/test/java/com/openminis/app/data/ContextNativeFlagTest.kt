package com.openminis.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P5-context-native] The gate is deny-by-default and stamped with the
 * versionCode it was armed on, exactly like context_live_diet /
 * context_image_diet / body_native.
 */
class ContextNativeFlagTest {

    @Test
    fun `parseMode accepts only on and shadow`() {
        assertEquals(ContextNativeMode.ON, ContextNativeFlag.parseMode("on"))
        assertEquals(ContextNativeMode.ON, ContextNativeFlag.parseMode(" ON\n"))
        assertEquals(ContextNativeMode.SHADOW, ContextNativeFlag.parseMode(" Shadow\n"))
        assertEquals(ContextNativeMode.OFF, ContextNativeFlag.parseMode("off"))
        assertEquals(ContextNativeMode.OFF, ContextNativeFlag.parseMode("o"))
        assertEquals(ContextNativeMode.OFF, ContextNativeFlag.parseMode(""))
        assertEquals(ContextNativeMode.OFF, ContextNativeFlag.parseMode(null))
    }

    @Test
    fun `flag resets unless stamped with the same versionCode`() {
        assertFalse(ContextNativeFlag.mustResetOnUpgrade(152, 152))
        assertTrue(ContextNativeFlag.mustResetOnUpgrade(151, 152))
        assertTrue(ContextNativeFlag.mustResetOnUpgrade(Int.MIN_VALUE, 152))
    }

    @Test
    fun `a stamp is the bare versionCode and any junk means not armed`() {
        assertEquals(152, ContextNativeFlag.parseStamp("152"))
        assertEquals(152, ContextNativeFlag.parseStamp(" 152\n"))
        assertEquals(
            Int.MIN_VALUE,
            ContextNativeFlag.parseStamp("152 minSdk=26 targetSdk=35"),
        )
        assertEquals(Int.MIN_VALUE, ContextNativeFlag.parseStamp(""))
        assertEquals(Int.MIN_VALUE, ContextNativeFlag.parseStamp(null))
    }

    @Test
    fun `flag and stamp files are the documented names`() {
        assertEquals("context_native", ContextNativeFlag.FLAG_FILE)
        assertEquals("context_native.vc", ContextNativeFlag.STAMP_FILE)
    }
}
