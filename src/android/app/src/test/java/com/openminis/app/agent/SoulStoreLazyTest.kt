package com.openminis.app.agent

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-44] SOUL.md seeding moved off the critical path: the first real read
 * must still create the default file, and refreshCache/save must keep the
 * metadata StateFlow in sync.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SoulStoreLazyTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        SoulStore.fileLocation(context).delete()
    }

    @After
    fun tearDown() {
        SoulStore.fileLocation(context).delete()
    }

    @Test
    fun `first load seeds SOUL md and refreshCache publishes metadata`() {
        val file = SoulStore.fileLocation(context)
        val loaded = SoulStore.load(context)
        assertNotNull(loaded)
        assertTrue("load must create the default SOUL.md on first read", file.exists())
        assertTrue(file.readText().contains("**Act first, ask second.**"))
        SoulStore.refreshCache(context)
        assertEquals(SoulMetadata.DEFAULT.name, SoulStore.cachedMetadata.value.name)
    }

    @Test
    fun `save updates cached metadata and an external edit is visible after refreshCache`() {
        SoulStore.ensureExists(context)
        SoulStore.save(
            context,
            SoulFile(
                metadata = SoulMetadata(name = "Ada", emoji = "", style = "concise", lang = "en"),
                body = "Be precise.",
            ),
        )
        assertEquals("Ada", SoulStore.cachedMetadata.value.name)
        assertEquals("concise", SoulStore.cachedMetadata.value.style)

        val file = SoulStore.fileLocation(context)
        // Length must differ from the saved file: the stat-gate keys on
        // (mtime, length), and two quick writes can share the same mtime tick.
        file.writeText(
            "---\nname: \"Grace\"\nstyle: \"warm\"\nlang: \"en\"\n---\n\n" +
                "Body changed to a longer external edit\n",
        )
        SoulStore.refreshCache(context)
        assertEquals("Grace", SoulStore.cachedMetadata.value.name)
        assertEquals("warm", SoulStore.cachedMetadata.value.style)
    }
}
