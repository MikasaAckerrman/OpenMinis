package com.openminis.app

import com.openminis.app.memory.MemorySearchPrefs
import com.openminis.app.memory.SupermemoryAutostart
import com.openminis.app.offload.ShizukuManager
import com.openminis.app.sandbox.ExecutionCoordinator
import com.openminis.app.sandbox.NativeOffloadServer
import com.openminis.app.sandbox.PRootKernel
import com.openminis.app.sandbox.RootfsManager
import com.openminis.app.sandbox.TelegramVaultManager

/**
 * [P-38 / ZC-UP-025] Deferred startup subsystems that need no work before
 * the first frame. Everything here used to run synchronously inside
 * MinisApp.onCreate (rootfs probe, mount snapshot, network DNS write,
 * Telegram vault probe, offload socket bind with up-to-1.5 s retry, Shizuku
 * binder wiring, legacy alarm replay). Each is a named stage so
 * ColdStartTrace/StartupTelemetry can attribute its duration.
 */
object AppDeferredStartup {

    fun stages(app: MinisApp): List<StartupStage> = listOf(
        StartupStage("telemetry") {
            // Start the 60 s heap/RSS sampler after the first frame so the
            // critical path pays no telemetry I/O or extra thread setup.
            com.openminis.app.diagnostics.StartupTelemetry.start()
        },
        StartupStage("installHistory") {
            // [P-48] Append the install/update record off-main, after the
            // first frame. The debug.installHistory RPC now reads real data.
            com.openminis.app.data.InstallHistory.recordIfChanged(app)
        },
        StartupStage("fts") {
            // [P-44] FTS5 open/schema/probe used to run synchronously on the
            // main thread; warm the lazy engine off-main (first use binds it
            // even if a turn starts before this stage).
            com.openminis.app.memory.FtsMemoryIndex.warmUp()
        },
        StartupStage("skillRepo") {
            // [P-44] The constructor only starts this IO load; wait here so
            // the first prompt/settings screen sees the loaded catalog.
            app.skillRepository.ensureLoaded()
        },
        StartupStage("soul") {
            // [P-44] SOUL.md seeding + cachedMetadata refresh moved off the
            // critical path; load() still ensures the file on first read.
            com.openminis.app.agent.SoulStore.ensureExists(app)
            com.openminis.app.agent.SoulStore.refreshCache(app)
        },
        StartupStage("sandbox") {
            // RootfsManager constructor stats the rootfs on disk; the
            // sandbox itself is lazy, so probing it can wait.
            RootfsManager.getInstance(app)
            // The detached supermemory backend is only needed once a turn
            // starts; its own coroutine already runs off-main.
            if (!MemorySearchPrefs.useFts()) {
                SupermemoryAutostart.bootIfNeeded()
            }
        },
        StartupStage("hookConfig") {
            // [P-52] Resolve the PRoot guest hooks.json path and the
            // app-private executable-hooks trust store off the main path.
            com.openminis.app.tools.ToolHooks.configure(app)
        },
        StartupStage("mounts") {
            // [P-44] registerGlobalBindMounts only fills the path map; the
            // mkdirs for the global bind dirs happens here, before any shell
            // or file tool can run, not on the critical path.
            PRootKernel.ensureGlobalBindMountDirs(app)
            // [T219-5] Wire the live mount store and seed PRoot's bind
            // snapshot once the UI is up. PRootKernel.boot repeats the seed
            // at the end of boot, so an early shell still sees the mounts.
            val store = app.mountedFoldersStore
            PRootKernel.mountedFoldersStore = store
            store.onChange = {
                PRootKernel.applyMountedFoldersSnapshot(app)
                ExecutionCoordinator.stopCurrentCommand()
            }
            PRootKernel.applyMountedFoldersSnapshot(app)
        },
        StartupStage("network") {
            app.networkMonitor.start(app)
        },
        StartupStage("offloadServer") {
            NativeOffloadServer.start(RootfsManager.getInstance(app).rootfsDir, app.packageName)
            ShizukuManager.init(app)
        },
        StartupStage("telegramVault") {
            TelegramVaultManager.ensureStarted(app)
        },
        StartupStage("builtinGraphs") {
            // [T-builtin-graphs] Preset agent graphs (Parallel Research,
            // Implement+Review, Deep Dive). Idempotent; the agents screen is
            // not on the first frame, so seeding belongs off the critical path.
            // Any failure is isolated by StagedStartup and logged there.
            com.openminis.app.data.model.BuiltinGraphs.installIfMissing(
                listExisting = { app.providerRepository.listAgentGraphsSync().map { it.id } },
                save = { app.providerRepository.saveAgentGraphSync(it) },
            )
        },
        StartupStage("ghostAlarms") {
            app.runGhostAlarmMigration()
        },
    )
}
