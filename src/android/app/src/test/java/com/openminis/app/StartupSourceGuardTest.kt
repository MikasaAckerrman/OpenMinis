package com.openminis.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * [P-38] Source guards for the staged-init contract and dev-only gates.
 * Skips when sources are not on disk (packaged test run).
 */
class StartupSourceGuardTest {

    private fun source(relative: String): String? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var hops = 0
        while (dir != null && hops < 6) {
            val file = File(dir, relative)
            if (file.isFile) return file.readText()
            dir = dir.parentFile
            hops++
        }
        return null
    }

    @Test
    fun `safe mode returns before deferred startup is scheduled`() {
        val text = source("src/main/java/com/openminis/app/MinisApp.kt")
        assumeTrue("MinisApp.kt is not on disk", text != null)
        val source = text!!
        val safeGate = source.indexOf("if (com.openminis.app.crash.CrashFrequencyDetector.isSafeMode())")
        assertTrue("safe-mode gate must exist", safeGate >= 0)
        val safeReturn = source.indexOf("return", safeGate)
        assertTrue("safe-mode gate must return early", safeReturn > safeGate)
        val schedule = source.indexOf("StartupStages.scheduleDeferred(this)")
        assertTrue("deferred startup must be scheduled", schedule >= 0)
        assertTrue(
            "safe-mode early return must precede deferred scheduling",
            schedule > safeReturn,
        )
    }

    @Test
    fun `heavy sandbox and offload work is deferred and not in MinisApp`() {
        val appText = source("src/main/java/com/openminis/app/MinisApp.kt")
        val deferredText = source("src/main/java/com/openminis/app/AppDeferredStartup.kt")
        assumeTrue("startup sources are not on disk", appText != null && deferredText != null)
        val app = appText!!
        val deferred = deferredText!!
        for (call in listOf(
            "RootfsManager.getInstance",
            "PRootKernel.applyMountedFoldersSnapshot",
            "NativeOffloadServer.start",
            "TelegramVaultManager.ensureStarted",
            "networkMonitor.start",
        )) {
            assertFalse("$call must not run on the critical path", call in app)
            assertTrue("$call must be a deferred stage", call in deferred)
        }
        assertTrue("ghost alarm migration must be deferred", "runGhostAlarmMigration" in deferred)
        val stages = listOf(
            "telemetry", "sandbox", "mounts", "network", "offloadServer",
            "telegramVault", "builtinGraphs", "ghostAlarms",
        )
        for (stage in stages) {
            assertTrue("stage $stage must be named", deferred.contains("StartupStage(\"$stage\")"))
        }
    }

    @Test
    fun `debug rpc and alloc probe are gated for release`() {
        val rpc = source("src/main/java/com/openminis/app/debug/DebugRPCHandler.kt")
        val server = source("src/main/java/com/openminis/app/debug/DebugServer.kt")
        val alloc = source("src/main/java/com/openminis/app/diagnostics/AllocProbe.kt")
        assumeTrue("debug sources are not on disk", rpc != null && server != null && alloc != null)
        assertTrue(rpc!!.contains("DevGates.rpcAllowed()"))
        assertTrue(server!!.contains("DevGates.debugToolsEnabled()"))
        assertTrue(alloc!!.contains("DevGates.allocProbeEnabled()"))
    }
}
