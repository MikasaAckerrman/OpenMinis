package com.openminis.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P3-image-count-diet] The gate is deny-by-default and stamped with the
 * versionCode it was armed on, exactly like context_live_diet.
 */
class ImageCountDietFlagTest {

    @Test
    fun `parseMode accepts only on and shadow`() {
        assertEquals(LiveDietMode.ON, ImageCountDietFlag.parseMode("on"))
        assertEquals(LiveDietMode.ON, ImageCountDietFlag.parseMode(" ON\n"))
        assertEquals(LiveDietMode.SHADOW, ImageCountDietFlag.parseMode(" Shadow\n"))
        assertEquals(LiveDietMode.OFF, ImageCountDietFlag.parseMode("off"))
        assertEquals(LiveDietMode.OFF, ImageCountDietFlag.parseMode("o"))
        assertEquals(LiveDietMode.OFF, ImageCountDietFlag.parseMode(""))
        assertEquals(LiveDietMode.OFF, ImageCountDietFlag.parseMode(null))
    }

    @Test
    fun `flag resets unless stamped with the same versionCode`() {
        assertFalse(ImageCountDietFlag.mustResetOnUpgrade(152, 152))
        assertTrue(ImageCountDietFlag.mustResetOnUpgrade(151, 152))
        assertTrue(ImageCountDietFlag.mustResetOnUpgrade(Int.MIN_VALUE, 152))
    }

    @Test
    fun `a stamp is the bare versionCode and any junk means not armed`() {
        assertEquals(152, ImageCountDietFlag.parseStamp("152"))
        assertEquals(152, ImageCountDietFlag.parseStamp(" 152\n"))

        // The exact malformed value an awk dumpsys parse used to write.
        assertEquals(
            Int.MIN_VALUE,
            ImageCountDietFlag.parseStamp("152 minSdk=26 targetSdk=35"),
        )
        assertEquals(Int.MIN_VALUE, ImageCountDietFlag.parseStamp(""))
        assertEquals(Int.MIN_VALUE, ImageCountDietFlag.parseStamp(null))
        assertTrue(
            ImageCountDietFlag.mustResetOnUpgrade(
                ImageCountDietFlag.parseStamp("152 minSdk=26"), 152,
            ),
        )
    }

    @Test
    fun `flag and stamp files are the documented names`() {
        assertEquals("context_image_diet", ImageCountDietFlag.FLAG_FILE)
        assertEquals("context_image_diet.vc", ImageCountDietFlag.STAMP_FILE)
    }
}
