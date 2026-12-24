package com.openminis.app.diagnostics

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.data.NetworkJournal
import java.io.File
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-48] Production NetworkDiagnosticsRecorder writes all five journal
 * records through NetworkJournal (the JS-free, always-on diagnostics file).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NetworkDiagnosticsRecorderTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val logsDir: File get() = File(context.filesDir, "logs")

    @Before
    fun setUp() {
        NetworkJournal.resetForTest()
        NetworkDiagnosticsRecorder.resetForTest()
        logsDir.deleteRecursively()
        NetworkJournal.init(context)
        NetworkDiagnosticsRecorder.init(context)
    }

    @After
    fun tearDown() {
        NetworkJournal.resetForTest()
        NetworkDiagnosticsRecorder.resetForTest()
        logsDir.deleteRecursively()
    }

    @Test
    fun `all five records reach the network journal`() {
        NetworkDiagnosticsRecorder.recordFailure("s1", "api.test", "CONNECTION", 1, 3, "connection closed")
        NetworkDiagnosticsRecorder.recordRetry("s1", "api.test", "CONNECTION", 1, 1_500L, true)
        NetworkDiagnosticsRecorder.recordRecovery("s1", "api.test", "CONNECTION", 1)
        NetworkDiagnosticsRecorder.recordGiveUp("s1", "api.test", "NO_RESPONSE", 3, "no response")
        NetworkDiagnosticsRecorder.recordFallback(
            sessionId = "s1",
            fromHost = "api.one",
            toHost = "api.two",
            modelId = "model-x",
            sameModel = true,
            reason = "rate limited",
        )

        val text = File(logsDir, "network-journal.log").readText()
        assertTrue(text.contains("\tFAIL\tCONNECTION\t"))
        assertTrue(text.contains("\tRETRY\tCONNECTION\t"))
        assertTrue(text.contains("\tOK\tCONNECTION\t"))
        assertTrue(text.contains("\tGIVEUP\tNO_RESPONSE\t"))
        assertTrue(text.contains("\tFALLBACK\tSAME_MODEL\t"))
        assertTrue(text.contains("host=api.test"))
        assertTrue(text.contains("streams="))
        assertTrue(text.contains("screen="))
        assertTrue(text.contains("net="))
        assertTrue(text.contains("from=api.one"))
        assertTrue(text.contains("to=api.two"))
    }
}
