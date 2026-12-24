package com.openminis.app.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.BuildConfig
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONArray
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-48] Install history is recorded off the critical path (deferred stage)
 * and append-only per versionCode: a repeat on the same build is a no-op.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class InstallHistoryTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val historyFile: File get() = File(context.filesDir, "install_history.json")

    @Before
    fun setUp() {
        historyFile.delete()
    }

    @After
    fun tearDown() {
        historyFile.delete()
    }

    @Test
    fun `recordIfChanged appends once per build and read returns it`() {
        InstallHistory.recordIfChanged(context)
        val first = InstallHistory.read(context)
        assertEquals(1, first.length())
        val last = InstallHistory.lastRecord(context)
        assertNotNull(last)
        assertEquals(BuildConfig.VERSION_CODE, last!!.getInt("versionCode"))
        assertTrue(historyFile.isFile)

        InstallHistory.recordIfChanged(context)
        assertEquals("same version must not append twice", 1, InstallHistory.read(context).length())
    }

    @Test
    fun `recordIfChanged appends a new entry when versionCode differs`() {
        val previous = JSONArray().put(
            JSONObject()
                .put("versionCode", BuildConfig.VERSION_CODE - 1)
                .put("versionName", "previous"),
        )
        historyFile.writeText(previous.toString())

        InstallHistory.recordIfChanged(context)

        val entries = InstallHistory.read(context)
        assertEquals(2, entries.length())
        assertEquals("previous", entries.getJSONObject(0).getString("versionName"))
        assertEquals(BuildConfig.VERSION_CODE, entries.getJSONObject(1).getInt("versionCode"))
    }
}
