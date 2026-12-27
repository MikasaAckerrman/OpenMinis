@file:Suppress("MagicNumber")

package com.openminis.app.tools

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.data.repository.SkillRepository
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [P-54] Live catalog compatibility with the real SkillRepository/UI model. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SkillCatalogBridgeRepositoryTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        context.deleteDatabase("skills.db")
        File(context.filesDir, "minis-global/skills").deleteRecursively()
    }

    @After
    fun tearDown() = setUp()

    @Test
    fun `repository snapshot uses minis paths and session enabled overrides`() {
        val repo = SkillRepository(context, autoLoad = false)
        repo.ensureLoaded()
        val tag = "p54repo${System.nanoTime()}"
        val skill = repo.add(name = "$tag-skill", description = "desc", body = "body")
            ?: error("skill add failed")
        val hostDir = SkillCatalogBridge.minisSkillsDirectory(context.filesDir)
        val session = "$tag-session"
        val enabled = SkillCatalogBridge.snapshotFromRepository(repo, session, hostDir)
        val metadata = enabled.skills.firstOrNull { it.id == skill.id }
            ?: error("repository skill missing from snapshot")
        assertEquals(skill.id, metadata.id)
        assertEquals("$tag-skill", metadata.name)
        assertEquals(repo.skillMdPath(skill.id), metadata.path)
        assertEquals("/var/minis/skills/${skill.id}", metadata.directory)
        assertEquals(hostDir.absolutePath, File(metadata.hostDirectory).parentFile?.absolutePath)

        repo.setSessionOverride(session, skill.id, false)
        val filtered = SkillCatalogBridge.snapshotFromRepository(repo, session, hostDir)
        assertFalse(filtered.skills.any { it.id == skill.id })
        assertTrue(
            SkillCatalogBridge.snapshotFromRepository(repo, "$tag-other", hostDir)
                .skills.any { it.id == skill.id },
        )
        repo.delete(skill.id)
    }

    @Test
    fun `bridge recordSkillUse increments repository usage counter`() {
        val repo = SkillRepository(context, autoLoad = false)
        repo.ensureLoaded()
        val tag = "p54use${System.nanoTime()}"
        val skill = repo.add(name = "$tag-use", description = "desc", body = "body")
            ?: error("skill add failed")
        val hostDir = SkillCatalogBridge.minisSkillsDirectory(context.filesDir)
        val metadata = SkillCatalogBridge.snapshotFromRepository(
            repo,
            "$tag-session",
            hostDir,
        ).skills.first { it.id == skill.id }
        SkillCatalogBridge.recordSkillUse(repo, metadata)
        assertEquals(1.0, repo.skills.value.first { it.id == skill.id }.useCount, 0.0)
        SkillCatalogBridge.recordSkillUse(null, metadata)
        repo.delete(skill.id)
    }
}
