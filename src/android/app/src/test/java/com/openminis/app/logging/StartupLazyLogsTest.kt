package com.openminis.app.logging

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.data.MutationJournal
import com.openminis.app.data.NetworkJournal
import com.openminis.app.util.SafeDir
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
 * [P-44] AppLogger/MutationJournal/NetworkJournal init no longer mkdirs on
 * the main thread; the first actual write creates the directory and never
 * loses its line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StartupLazyLogsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val logsDir: File get() = File(context.filesDir, "logs")

    @Before
    fun setUp() {
        AppLogger.resetForTest()
        MutationJournal.resetForTest()
        NetworkJournal.resetForTest()
        logsDir.deleteRecursively()
    }

    @After
    fun tearDown() {
        AppLogger.resetForTest()
        MutationJournal.resetForTest()
        NetworkJournal.resetForTest()
        context.getSharedPreferences("logging_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        logsDir.deleteRecursively()
    }

    @Test
    fun `mutation and network journals create logs dir only at first write`() {
        MutationJournal.init(context)
        NetworkJournal.init(context)
        assertFalse("init must not mkdir logs/", logsDir.exists())

        MutationJournal.recordWipe("sess-1", "clearChat", 7)
        val mutation = File(logsDir, "mutation-journal.log")
        assertTrue("journal write must create logs/ and its file", mutation.isFile)
        assertTrue(mutation.readText().contains("sess=sess-1"))

        NetworkJournal.recordAutoResume("sess-2", "offline", 1, 3)
        val network = File(logsDir, "network-journal.log")
        assertTrue("network journal write must create its file", network.isFile)
        assertTrue(network.readText().contains("AUTO_RESUME"))
    }

    @Test
    fun `app logger init does not mkdir and first write creates the daily log`() {
        AppLogger.init(context)
        assertFalse("AppLogger.init must not mkdir logs/", logsDir.exists())
        AppLogger.setEnabledForTest(true)
        AppLogger.info("P44", "lazy-log-line")
        AppLogger.resetForTest()
        val files = SafeDir.listFiles(logsDir).orEmpty()
        val logFile = files.firstOrNull { it.name.startsWith("minis-") }
        assertTrue("first log write must create logs/ and the daily file", logFile?.isFile == true)
        assertTrue(logFile!!.readText().contains("lazy-log-line"))
        assertEquals(1, files.count { it.name == logFile.name })
    }
}
