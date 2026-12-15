package com.openminis.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P1-context-live-diet] File gate parsing, same convention as body_native. */
class ContextLiveDietFlagTest {

    @Test
    fun `parseMode maps the three spellings and defaults to off`() {
        assertEquals(LiveDietMode.ON, ContextLiveDietFlag.parseMode("on"))
        assertEquals(LiveDietMode.SHADOW, ContextLiveDietFlag.parseMode(" Shadow\n"))
        assertEquals(LiveDietMode.OFF, ContextLiveDietFlag.parseMode("off"))
        assertEquals(LiveDietMode.OFF, ContextLiveDietFlag.parseMode("o"))
        assertEquals(LiveDietMode.OFF, ContextLiveDietFlag.parseMode(""))
        assertEquals(LiveDietMode.OFF, ContextLiveDietFlag.parseMode(null))
    }

    @Test
    fun `an experiment does not outlive its build`() {
        // same version -> keep the armed flag
        assertFalse(ContextLiveDietFlag.mustResetOnUpgrade(120, 120))
        // upgrade -> reset to off
        assertTrue(ContextLiveDietFlag.mustResetOnUpgrade(119, 120))
        // no stamp -> reset
        assertTrue(ContextLiveDietFlag.mustResetOnUpgrade(Int.MIN_VALUE, 120))
    }

    @Test
    fun `a stamp is the bare versionCode and any junk means not armed`() {
        assertEquals(152, ContextLiveDietFlag.parseStamp("152"))
        assertEquals(152, ContextLiveDietFlag.parseStamp(" 152\n"))
        // [F5-recipe] the naive `dumpsys package | awk -F=` parse: must NOT arm
        assertEquals(Int.MIN_VALUE, ContextLiveDietFlag.parseStamp("152 minSdk=26 targetSdk=35"))
        assertEquals(Int.MIN_VALUE, ContextLiveDietFlag.parseStamp(""))
        assertEquals(Int.MIN_VALUE, ContextLiveDietFlag.parseStamp(null))
        assertTrue(
            ContextLiveDietFlag.mustResetOnUpgrade(
                ContextLiveDietFlag.parseStamp("152 minSdk=26"), 152
            )
        )
    }
}
