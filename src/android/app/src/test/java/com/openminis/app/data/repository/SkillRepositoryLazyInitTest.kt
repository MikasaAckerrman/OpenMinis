package com.openminis.app.data.repository

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-44] SkillRepository construction is I/O-free; the catalog loads through
 * the readiness contract on IO and reloadFromDisk keeps the stat-gate path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SkillRepositoryLazyInitTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun clean() {
        context.deleteDatabase("skills.db")
        File(context.filesDir, "minis-global/skills").deleteRecursively()
    }

    @Before
    fun setUp() = clean()

    @After
    fun tearDown() = clean()

    @Test
    fun `constructor does not open disk and ensureLoaded is the readiness barrier`() {
        val dbFile = context.getDatabasePath("skills.db")
        val repo = SkillRepository(context, autoLoad = false)
        assertFalse(repo.isLoaded())
        assertTrue(repo.skills.value.isEmpty())
        assertFalse("constructor must not open skills.db", dbFile.exists())
        assertFalse(
            "constructor must not create the skills dir",
            File(context.filesDir, "minis-global/skills").exists(),
        )

        repo.ensureLoaded()
        assertTrue(repo.isLoaded())
        assertTrue(repo.skills.value.any { it.id == "skill-creator" })
        assertTrue("ensureLoaded must open the DB", dbFile.exists())

        // A dropped SKILL.md directory is discovered by reloadFromDisk.
        val skillDir = File(context.filesDir, "minis-global/skills/disk-skill").apply { mkdirs() }
        File(skillDir, "SKILL.md").writeText(
            "---\nname: Disk Skill\ndescription: dropped on disk\nversion: 1.0.0\n---\nBody\n",
        )
        repo.reloadFromDisk()
        assertTrue(repo.skills.value.any { it.id == "disk-skill" })
    }

    @Test
    fun `default constructor loads on background IO eventually`() {
        val repo = SkillRepository(context)
        val deadline = System.currentTimeMillis() + 5_000L
        while (!repo.isLoaded() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
        }
        assertTrue("background load must complete", repo.isLoaded())
        assertTrue(repo.skills.value.isNotEmpty())
    }
}
