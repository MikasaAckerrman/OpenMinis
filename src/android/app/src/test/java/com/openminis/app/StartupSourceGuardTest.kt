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
        assertTrue(
            "install history must be recorded in a deferred stage",
            "InstallHistory.recordIfChanged(app)" in deferred,
        )
        assertFalse(
            "install history must not be recorded on the critical path",
            "InstallHistory.recordIfChanged" in app,
        )
        assertTrue(
            "hook config resolution must be a deferred stage",
            "ToolHooks.configure(app)" in deferred,
        )
        assertFalse(
            "hook config resolution must not run on the critical path",
            "ToolHooks.configure" in app,
        )
        val stages = listOf(
            "telemetry", "installHistory", "fts", "skillRepo", "soul", "sandbox",
            "hookConfig", "mounts", "network", "offloadServer", "telegramVault",
            "builtinGraphs", "ghostAlarms",
        )
        for (stage in stages) {
            assertTrue("stage $stage must be named", deferred.contains("StartupStage(\"$stage\")"))
        }
        assertTrue(
            "global bind dirs must be materialized in the deferred mounts stage",
            deferred.contains("PRootKernel.ensureGlobalBindMountDirs(app)"),
        )
        assertFalse(
            "global bind map registration must stay cheap (no mkdirs)",
            "registerGlobalBindMounts(app)" in deferred,
        )
    }

    @Test
    fun `safe-mode order preserving pre-safe-mode guards and p44 marks`() {
        val text = source("src/main/java/com/openminis/app/MinisApp.kt")
        assumeTrue("MinisApp.kt is not on disk", text != null)
        val source = text!!
        val crashCheck = source.indexOf("CrashFrequencyDetector.checkAtLaunch(this)")
        val loggerInit = source.indexOf("AppLogger.init(this)")
        val safeGate = source.indexOf("if (com.openminis.app.crash.CrashFrequencyDetector.isSafeMode())")
        val safeReturn = source.indexOf("return", safeGate)
        val restore = source.indexOf("SubagentStartup.restore(this@MinisApp)")
        val schedule = source.indexOf("StartupStages.scheduleDeferred(this)")
        assertTrue("crash check must exist", crashCheck >= 0)
        assertTrue("AppLogger init must exist", loggerInit >= 0)
        assertTrue("safe-mode gate must exist", safeGate >= 0)
        assertTrue("crash check must precede AppLogger init", crashCheck < loggerInit)
        assertTrue("AppLogger init must precede safe-mode gate", loggerInit < safeGate)
        assertTrue("safe-mode return must precede subagent restore", safeReturn < restore)
        assertTrue("subagent restore must precede deferred scheduling", restore < schedule)
        for (mark in listOf(
            "preSafeMode", "logsInit", "ftsInit", "skillRepo", "soul", "bindMounts", "deviceGuard",
        )) {
            assertTrue("ColdStartTrace mark '$mark' must exist", "ColdStartTrace.mark(\"$mark" in source)
        }
    }

    @Test
    fun `skill repository constructor does not read disk synchronously`() {
        val text = source("src/main/java/com/openminis/app/data/repository/SkillRepository.kt")
        assumeTrue("SkillRepository.kt is not on disk", text != null)
        val source = text!!
        val initBlock = source.substringAfter("    init {", "")
            .substringBefore("    }", "")
        assertTrue("init must schedule a background load", "backgroundScope.launch" in initBlock)
        assertFalse("init must not call loadAll synchronously", "loadAll()" in initBlock)
        assertFalse(
            "init must not call installBundledSkills synchronously",
            "installBundledSkills()" in initBlock,
        )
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
