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
        StartupStage("mounts") {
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
