package com.openminis.app.sandbox

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.tools.FileReadTool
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

/**
 * [P-44] registerGlobalBindMounts only fills the path map; the deferred
 * mounts stage materializes the directories. file_read must resolve and read
 * those paths after the dirs exist.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PRootBindMountsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        PRootKernel.clearBindMounts()
        File(context.filesDir, "minis-global").deleteRecursively()
    }

    @After
    fun tearDown() {
        PRootKernel.clearBindMounts()
        File(context.filesDir, "minis-global").deleteRecursively()
    }

    @Test
    fun `register maps paths without mkdirs and deferred ensure creates them`() {
        PRootKernel.registerGlobalBindMounts(context)
        assertEquals(
            setOf("memory", "skills", "shared", "mcp-servers"),
            PRootKernel.bindMounts.keys.map { it.removePrefix("/var/minis/") }.toSet(),
        )
        for (subdir in listOf("memory", "skills", "shared", "mcp-servers")) {
            val host = File(File(context.filesDir, "minis-global"), subdir)
            assertFalse("$subdir must not be created on the critical path", host.exists())
        }

        PRootKernel.ensureGlobalBindMountDirs(context)
        for (subdir in listOf("memory", "skills", "shared", "mcp-servers")) {
            assertTrue(File(File(context.filesDir, "minis-global"), subdir).isDirectory)
        }
    }

    @Test
    fun `file_read resolves a skill file through the global bind mount`() {
        PRootKernel.registerGlobalBindMounts(context)
        PRootKernel.ensureGlobalBindMountDirs(context)
        val hostFile = File(context.filesDir, "minis-global/skills/demo/SKILL.md")
        hostFile.parentFile?.mkdirs()
        hostFile.writeText("---\nname: Demo\ndescription: demo skill\n---\nHello skill\n")

        val resolved = PRootKernel.resolveHostPath("/var/minis/skills/demo/SKILL.md")
        assertEquals(hostFile.absolutePath, resolved?.absolutePath)
        val result = FileReadTool.execute(
            "{\"path\":\"/var/minis/skills/demo/SKILL.md\",\"force_read\":true}",
            "session-p44",
            context,
        )
        assertTrue(result.success)
        assertTrue(result.output.contains("Hello skill"))
    }
}
