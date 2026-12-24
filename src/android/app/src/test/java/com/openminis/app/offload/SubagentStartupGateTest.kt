package com.openminis.app.offload

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * [P-32 / B-1] The cheap process-start stamp must stay after the :acra early
 * return and before the orphan sweep. [P-44] The blocking prefs restore
 * (permission snapshots, BG task registry, background run metadata) moved
 * off-main and after the safe-mode gate, so safe-mode never touches those
 * stores and the main thread never pays the commits.
 *
 * The test reads the app source; when sources are not on disk (packaged
 * test run) it is skipped rather than failed.
 */
class SubagentStartupGateTest {

    private fun minisAppSource(): String? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var hops = 0
        while (dir != null && hops < 6) {
            val source = File(dir, "src/main/java/com/openminis/app/MinisApp.kt")
            if (source.isFile) return source.readText()
            dir = dir.parentFile
            hops++
        }
        return null
    }

    @Test
    fun `process start stamp runs after the ACRA early return and before the orphan sweep`() {
        val source = minisAppSource()
        assumeTrue("MinisApp.kt is not on disk, nothing to inspect", source != null)
        val text = source!!

        val gate = text.indexOf("if (ACRA.isACRASenderServiceProcess())")
        assertTrue("ACRA reporter early-return gate must exist", gate >= 0)
        val gateReturn = text.indexOf("return", gate)
        assertTrue("ACRA reporter gate must return early", gateReturn > gate)

        val call = "com.openminis.app.offload.SubagentStartup.markProcessStart()"
        val startup = text.indexOf(call)
        assertTrue("SubagentStartup.markProcessStart call must exist", startup >= 0)
        assertTrue(
            "markProcessStart must run after the :acra early return",
            startup > gateReturn,
        )
        val orphanSweep = text.indexOf("com.openminis.app.offload.AgentBoardOrphanWatch.start")
        assertTrue(
            "markProcessStart must run before the orphan sweep/agent startup",
            orphanSweep > startup,
        )
        assertFalse(
            "the process-lifetime orphan poll must be gone",
            "val orphanSweepJob" in text,
        )
        assertEquals(
            "only one markProcessStart call is allowed",
            1,
            Regex(Regex.escape(call)).findAll(text).count(),
        )
    }

    @Test
    fun `blocking restore runs off-main after the safe-mode gate`() {
        val source = minisAppSource()
        assumeTrue("MinisApp.kt is not on disk, nothing to inspect", source != null)
        val text = source!!

        val safeGate = text.indexOf("if (com.openminis.app.crash.CrashFrequencyDetector.isSafeMode())")
        assertTrue("safe-mode gate must exist", safeGate >= 0)
        val safeReturn = text.indexOf("return", safeGate)
        assertTrue("safe-mode gate must return early", safeReturn > safeGate)

        val restoreCall = "com.openminis.app.offload.SubagentStartup.restore(this@MinisApp)"
        val restore = text.indexOf(restoreCall)
        assertTrue("SubagentStartup.restore call must exist", restore >= 0)
        assertTrue(
            "restore must run only after the safe-mode early return",
            restore > safeReturn,
        )
        val offMain = text.lastIndexOf("Dispatchers.IO).launch", restore)
        assertTrue(
            "restore must be launched on Dispatchers.IO",
            offMain in (safeReturn + 1) until restore,
        )
        assertEquals(
            "only one SubagentStartup.restore call is allowed",
            1,
            Regex(Regex.escape(restoreCall)).findAll(text).count(),
        )
        assertFalse(
            "the old blocking onAppCreate startup hook must not remain",
            "SubagentStartup.onAppCreate" in text,
        )
    }
}
