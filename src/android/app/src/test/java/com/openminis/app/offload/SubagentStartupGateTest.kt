package com.openminis.app.offload

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * [P-32 / B-1] The startup restore (permission snapshots, BG task registry,
 * background subagent active runs + board close) must never run in the :acra
 * reporter process: `SubagentStartup` clears the persisted background-run
 * store and may open ProviderDatabase. The reporter process returns early
 * from `MinisApp.onCreate`, so the call has to sit after that gate and
 * before the orphan sweep/agent startup.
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
    fun `subagent startup runs after the ACRA early return and before the orphan sweep`() {
        val source = minisAppSource()
        assumeTrue("MinisApp.kt is not on disk, nothing to inspect", source != null)
        val text = source!!

        val gate = text.indexOf("if (ACRA.isACRASenderServiceProcess())")
        assertTrue("ACRA reporter early-return gate must exist", gate >= 0)
        val gateReturn = text.indexOf("return", gate)
        assertTrue("ACRA reporter gate must return early", gateReturn > gate)

        val call = "com.openminis.app.offload.SubagentStartup.onAppCreate(this@MinisApp)"
        val startup = text.indexOf(call)
        assertTrue("SubagentStartup.onAppCreate call must exist", startup >= 0)
        assertTrue(
            "SubagentStartup.onAppCreate must run after the :acra early return",
            startup > gateReturn,
        )
        val orphanSweep = text.indexOf("val orphanSweepJob")
        assertTrue(
            "SubagentStartup.onAppCreate must run before the orphan sweep/agent startup",
            orphanSweep > startup,
        )
        assertEquals(
            "only one SubagentStartup.onAppCreate call is allowed",
            1,
            Regex(Regex.escape(call)).findAll(text).count(),
        )
    }
}
