package com.openminis.app

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.util.Log
import org.acra.ACRA
import org.acra.ReportField
import org.acra.config.CoreConfigurationBuilder
import org.acra.data.StringFormat
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.openminis.app.browser.BrowserTabPool
import com.openminis.app.data.db.AppDatabase
import com.openminis.app.data.repository.BackgroundSettingsRepository
import com.openminis.app.data.repository.ChatRepository
import com.openminis.app.data.repository.EnvVarRepository
import com.openminis.app.data.MountedFoldersStore
import com.openminis.app.data.repository.MemoryRepository
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.data.repository.WebAppShortcutRepository
import com.openminis.app.data.repository.MCPRepository
import com.openminis.app.data.repository.TelegramWhitelistRepository
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.notification.BackgroundTaskNotifier
import com.openminis.app.logging.AppLogger
import com.openminis.app.network.NetworkMonitor
import com.openminis.app.offload.OffloadPermissionManager
import com.openminis.app.provider.ModelsDevApi
import com.openminis.app.sandbox.ExecutionCoordinator
import com.openminis.app.sandbox.MountedFolderCoordinator
import com.openminis.app.sandbox.NativeOffloadServer
import com.openminis.app.sandbox.PRootKernel
import com.openminis.app.sandbox.RootfsManager
import com.openminis.app.sandbox.offload.AccessibilityOffloadHandler
import com.openminis.app.sandbox.offload.AlarmOffloadHandler
import com.openminis.app.sandbox.offload.BrowserUseOffloadHandler
import com.openminis.app.sandbox.offload.CalendarOffloadHandler
import com.openminis.app.sandbox.offload.ClipboardOffloadHandler
import com.openminis.app.sandbox.offload.ContactsOffloadHandler
import com.openminis.app.sandbox.offload.DeviceOffloadHandler
import com.openminis.app.sandbox.offload.LocationOffloadHandler
import com.openminis.app.sandbox.offload.ModelUseOffloadHandler
import com.openminis.app.sandbox.offload.SessionsOffloadHandler
import com.openminis.app.sandbox.offload.ShizukuOffloadHandler
import com.openminis.app.sandbox.offload.NotificationOffloadHandler
import com.openminis.app.sandbox.offload.OpenOffloadHandler
import com.openminis.app.sandbox.offload.PhotosOffloadHandler
import com.openminis.app.sandbox.offload.PlayerOffloadHandler
import com.openminis.app.sandbox.offload.SpeakOffloadHandler
import com.openminis.app.sandbox.offload.SpeechOffloadHandler
import com.openminis.app.sandbox.offload.WeatherOffloadHandler
import com.openminis.app.sandbox.TelegramVaultManager
import com.openminis.app.service.SessionActivityTracker
import com.openminis.app.ui.MinisImageFetcher
import kotlinx.coroutines.launch

class MinisApp : Application(), ImageLoaderFactory {
    lateinit var database: AppDatabase
        private set
    lateinit var chatRepository: ChatRepository
        private set
    lateinit var providerRepository: ProviderRepository
        private set
    lateinit var envVarRepository: EnvVarRepository
        private set
    lateinit var skillRepository: SkillRepository
        private set
    lateinit var mcpRepository: MCPRepository
    lateinit var telegramWhitelistRepository: TelegramWhitelistRepository
        private set
    lateinit var memoryRepository: MemoryRepository
        private set
    lateinit var webAppShortcutRepository: WebAppShortcutRepository

    /** [T-build-tracking] True once onCreate finished setting up every repo.
     *  MainActivity checks this before rendering: a warm restart after a
     *  crash-loop can resurrect the process with half-initialised state —
     *  kill for a clean cold start instead of letting the UI touch dead refs. */
    val appReady: Boolean
        get() = this::chatRepository.isInitialized &&
            this::providerRepository.isInitialized &&
            this::memoryRepository.isInitialized
    lateinit var backgroundSettingsRepository: BackgroundSettingsRepository
        private set
    lateinit var backgroundTaskNotifier: BackgroundTaskNotifier
        private set
    // [T-completion-haptics] Double-buzz on turn end. Held on the Application
    // so the Settings row can fire a preview through the same instance the
    // tracker uses (one Vibrator lookup, one place that can fail).
    lateinit var completionHaptics: com.openminis.app.feedback.CompletionHaptics
    var completionSound: com.openminis.app.feedback.CompletionSound? = null
        private set
    lateinit var mountedFoldersStore: MountedFoldersStore
        private set

    /**
     * T180-bg-notif: foreground-Activity counter, mutated by the
     * ActivityLifecycleCallbacks registered in [onCreate]. Read by
     * [BackgroundTaskNotifier] to decide whether to suppress completion
     * notifications (no notification while the user is already looking
     * at the app).
     */
    @Volatile
    private var foregroundActivityCount: Int = 0

    fun isAppForeground(): Boolean = foregroundActivityCount > 0

    /**
     * [T-bg-freeze-guidance] Wall clock of the LATEST background→foreground
     * resume (0 = none yet). Lets a stream-failure handler answer "was the
     * app backgrounded at some point during THIS request?" with a cheap
     * timestamp comparison — the live reproduction (24.09) proved the OEM
     * power layer freezes the process within seconds of backgrounding, and
     * the failure surfaces only on the unfreeze; this timestamp is the
     * marker of that unfreeze.
     */
    @Volatile
    private var lastFgResumeAtMs: Long = 0L

    fun lastForegroundResumeAtMs(): Long = lastFgResumeAtMs

    /**
     * T-bg-overlay phase 2: live "is the app foreground?" stream so the
     * AgentForegroundService can react to background ↔ foreground
     * transitions and toggle the floating tool-status overlay. Same
     * source as [isAppForeground] (started/stopped balanced count) —
     * just exposed as a StateFlow for collectors.
     */
    // Initial true: prevents overlay flash before first Activity onStart emits foreground=true
    // (T-overlay-startup-flash). ActivityLifecycleCallbacks below will flip to the real value
    // on the next lifecycle tick.
    private val _isAppForegroundFlow = kotlinx.coroutines.flow.MutableStateFlow(true)
    val isAppForegroundFlow: kotlinx.coroutines.flow.StateFlow<Boolean>
        get() = _isAppForegroundFlow

    /**
     * App-wide network monitor. Mirrors iOS NetworkMonitor.shared — observes
     * connectivity transitions, evicts shared OkHttp connection pools, and
     * refreshes the sandbox's /etc/resolv.conf when DNS servers change.
     */
    val networkMonitor: NetworkMonitor = NetworkMonitor()

    /**
     * Application-scoped BrowserTabPool for shell-invoked `minis-browser-use`.
     * Separate from the per-ChatViewModel pool so browser state driven from
     * within an ish shell doesn't collide with the agent's own tabs.
     */
    val sharedBrowserTabPool: BrowserTabPool by lazy {
        BrowserTabPool(this).also { it.setSession("minis-browser-use") }
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // T283: install ACRA before any app-level singleton runs so a crash
        // anywhere from onCreate forward is captured. CrashFileSender
        // (registered via META-INF/services/org.acra.sender.ReportSenderFactory)
        // writes filesDir/logs/crash-<stamp>.log — same dir + .log extension
        // that AppLogger.listLogFiles already filters for, so reports surface
        // in LogManagementScreen with no extra UI.
        // [B27-acra-logcat] ReportField.LOGCAT is deliberately absent. ACRA's
        // logcat collector runs synchronously inside the crash path and blocks
        // the already-crashed thread on a FutureTask.get() (~2.9 s measured in
        // the B27 static findings) before the process is allowed to die - pure
        // added latency, and on firmware that ships logd disabled (XOS sets
        // ro.logd.size=0) the tail it would capture is empty anyway. AppLogger
        // already mirrors the live logcat stream into the daily
        // minis-YYYY-MM-DD.log file ([LOGCAT] lines), so the lines around a
        // crash still land in the log bundle the user can export; the
        // crash-<stamp>.log keeps the full stack trace. CrashFileSender reads
        // the field through a null-guard, so its absence just skips the
        // "--- Logcat ---" section of the report.
        ACRA.init(
            this,
            CoreConfigurationBuilder()
                .withBuildConfigClass(BuildConfig::class.java)
                .withReportFormat(StringFormat.JSON)
                .withReportContent(
                    ReportField.APP_VERSION_NAME,
                    ReportField.APP_VERSION_CODE,
                    ReportField.ANDROID_VERSION,
                    ReportField.BUILD,
                    ReportField.PHONE_MODEL,
                    ReportField.BRAND,
                    ReportField.STACK_TRACE,
                ),
        )
    }

    /**
     * [B30-idle-ram] The UI just became invisible (HOME, screen-off, task
     * switch): every IDLE cached ChatViewModel is pure heap weight now —
     * each carries the session's parsed agentHistory + _messages with all
     * tool blocks, and none of it can be seen. Drop them all except pinned
     * (live work) and the foregrounded session (the one the user is most
     * likely to return to; rebuilding it would reload its whole history
     * right on return). Levels < UI_HIDDEN mean the app is still VISIBLE
     * (running-low warnings) — not a background event.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            com.openminis.app.ui.chat.ChatViewModelStore.trimIdleOnBackground()
            // [B30-stage2] The static parsed-history cache holds up to 2 FULL
            // sessions (thousands of LLMMessage instances) in the Java heap
            // even with nothing on screen — clear() had no caller anywhere
            // before this line.
            com.openminis.app.data.SessionHistoryCache.clear()
            // Hand SQLite's pagecache back to the OS (native PSS, not heap).
            runCatching {
                database.openHelper.writableDatabase.execSQL("PRAGMA shrink_memory")
            }.onFailure {
                Log.w("MinisApp", "shrink_memory failed: ${it.message}")
            }
            // Bounded-archive sweep: orphans / 30-day retention / newest-100
            // per session (deleted_messages had no delete anywhere — the
            // 408 MB minis.db). Idempotent; IO thread; failures logged, never
            // fatal.
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                runCatching { chatRepository.runDeletedArchiveMaintenance() }
                    .onFailure {
                        Log.w("MinisApp", "deleted-archive maintenance failed: ${it.message}")
                    }
                // [B48-db-vacuum] At most ONE VACUUM per 24h: the sweeps above
                // free rows, but SQLite never returns the pages to the OS —
                // minis.db sat at ~390 MB on the vc162 device, inflating the
                // page cache and starving the UI thread through GC pauses
                // (75-frame jank bursts, then the NavHost IndexOutOfBounds
                // crash). VACUUM rewrites the file; it is IO-bound and safe
                // to run while the app serves reads, but far too expensive to
                // do per launch — the prefs gate makes it a daily chore.
                runCatching {
                    val prefs = getSharedPreferences("minis_maintenance", MODE_PRIVATE)
                    val last = prefs.getLong("last_vacuum_at", 0L)
                    val now = System.currentTimeMillis()
                    if (now - last > 24 * 60 * 60 * 1000L) {
                        prefs.edit().putLong("last_vacuum_at", now).apply()
                        database.openHelper.writableDatabase.execSQL("VACUUM")
                        Log.i("MinisApp", "daily VACUUM complete")
                    }
                }.onFailure {
                    Log.w("MinisApp", "vacuum failed: ${it.message}")
                }
                // [B49-orphan-sweep] Leftover minis-sessions dirs: [B48-worker-
                // cleanup] stopped the leak at the source, but the 1550 pre-B48
                // orphans remain on flash. Only dirs whose sid has NO sessions
                // row AND whose mtime is past the creation-window guard go;
                // live work is untouchable by construction. Daily gate, same
                // chore cadence as the VACUUM above.
                runCatching {
                    val prefs = getSharedPreferences("minis_maintenance", MODE_PRIVATE)
                    val last = prefs.getLong("last_orphan_sweep_at", 0L)
                    val now = System.currentTimeMillis()
                    if (now - last > 24 * 60 * 60 * 1000L) {
                        prefs.edit().putLong("last_orphan_sweep_at", now).apply()
                        // [SafeDir] platform File.listFiles aborts the process
                        // on non-BMP file names — the listing goes through the
                        // SafeDir wrapper (SafeDirSourceGuardTest enforces it;
                        // its lookbehind is line-local, so no line wrap here).
                        val dirs =
                            com.openminis.app.util.SafeDir.listFiles(java.io.File(filesDir, "minis-sessions"))
                                ?.toList().orEmpty()
                        if (dirs.isNotEmpty()) {
                            val live = chatRepository.dao.allSessionIds().toSet()
                            val orphans = com.openminis.app.offload.AgentSessionManager
                                .orphanedSessionDirs(dirs, live, now)
                            orphans.forEach { runCatching { it.deleteRecursively() } }
                            Log.i(
                                "MinisApp",
                                "orphan sweep: ${orphans.size}/${dirs.size} removed, " +
                                    "${dirs.size - orphans.size} kept",
                            )
                        }
                    }
                }.onFailure {
                    Log.w("MinisApp", "orphan sweep failed: ${it.message}")
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        // [T-board-stale-exact] A RUNNING task row written before this
        // moment belongs to a process that is gone, so the run died with it.
        // Recording the process start is what makes that an exact fact
        // instead of a guess based on how long the row has been untouched.
        //
        // It has to happen before any agent can start, and onCreate is
        // before everything the app does.
        com.openminis.app.offload.AgentBoardLogic.markProcessStart(System.currentTimeMillis())
        // [T-board-orphan-sweep] The rows the previous process left behind
        // are not runs: nothing is running them, and nothing ever will.
        // Closing them here - once, at the start, where "the old process
        // is gone" is an exact fact rather than a guess - keeps the board
        // honest from the first frame instead of letting the dead rows
        // pile up for good. The prune does not do this: it only removes
        // rows that are already closed.
        // [T-board-orphan-sweep] The startup sweep below can only see the
        // rows the previous process left behind. A row whose executor died inside
        // THIS process stays active for as long as the app is open, and
        // the board would keep showing it as running. The predicate is
        // pure and lives in AgentBoardLogic; the live runs are the ones
        // this process can still see.
        // isActive is an extension property of CoroutineScope and this file
        // names everything in full, so the scope property is not reachable
        // here. The job is asked instead: isActive is a plain member of Job.
        // [T-cold-start-trace] Stamp #1 — everything above this line is
        // ART/classload we cannot influence.
        com.openminis.app.diagnostics.ColdStartTrace.appCreateStart()

        // T287-followup: ACRA spawns a separate reporter process named
        // "<package>:acra" (declared by the library's manifest) to send
        // the crash report after the main process dies. Application
        // subclasses run in EVERY process of the package, so without
        // this early-return the :acra process would also try to bind
        // the abstract socket / boot the database / register offload
        // handlers — racing the next main-process spawn for resources
        // it doesn't need. Symptom: main process gets EADDRINUSE on
        // LocalServerSocket and stays in a permanent restart loop on
        // the splash screen. Skip everything except ACRA.init (already
        // done in attachBaseContext, which is what makes the :acra
        // process do its job).
        if (ACRA.isACRASenderServiceProcess()) {
            Log.i("MinisApp", "skipping app init in :acra reporter process")
            return
        }
        // [W1-acra-gate] The orphan sweep launched BEFORE the :acra gate: the
        // reporter process booted ProviderDatabase and polled it for process
        // lifetime — in TWO processes. Gate placement now matches the
        // T287-followup contract ("skip everything except ACRA.init in :acra").
        // (Event-driven start/finish hooks instead of the 60s poll: deferred —
        // needs the board start/finish seam; the poll is main-process-only now.)
        val orphanSweepJob = kotlinx.coroutines.Job()
        val orphanSweepScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.Dispatchers.IO + orphanSweepJob,
        )
        orphanSweepScope.launch {
            while (orphanSweepJob.isActive) {
                kotlinx.coroutines.delay(
                    com.openminis.app.offload.AgentBoardLogic.ORPHAN_SWEEP_INTERVAL_MS,
                )
                runCatching {
                    val dao = com.openminis.app.data.db.ProviderDatabase
                        .getInstance(this@MinisApp).agentBoardDao()
                    // The registry is locked for the whole check and the
                    // whole close. A task that becomes live while the
                    // sweep runs must not be closed on a reading that is
                    // already old, so a registration has to wait until the
                    // close is done.
                    com.openminis.app.offload.AgentBoardLiveness.withExclusive {
                    val live = com.openminis.app.offload.AgentBoardLiveness.liveTaskIds()
                    val now = System.currentTimeMillis()
                    val orphans = dao.activeTasks().filter { row ->
                        com.openminis.app.offload.AgentBoardLogic.isOrphan(
                            status = row.status,
                            updatedAt = row.updatedAt,
                            taskId = row.id,
                            liveTaskIds = live,
                            nowMs = now,
                        )
                    }
                    if (orphans.isNotEmpty()) {
                        val closedNow = dao.cancelOrphans(
                            rows = orphans,
                            now = now,
                            reason = "the executor of this run is gone",
                            isStillOrphan = { row ->
                                // The live set above is a reading from
                                // before. Ask again with a fresh one, right
                                // before the write: a task that became live
                                // again in between must not be closed.
                                com.openminis.app.offload.AgentBoardLogic.isOrphan(
                                    status = row.status,
                                    updatedAt = row.updatedAt,
                                    taskId = row.id,
                                    liveTaskIds = com.openminis.app.offload.AgentBoardLiveness.liveTaskIds(),
                                    nowMs = System.currentTimeMillis(),
                                )
                            },
                        )
                        if (closedNow > 0) {
                            com.openminis.app.logging.AppLogger.info(
                                "AgentBoard",
                                "orphan sweep closed $closedNow row(s) without an executor",
                            )
                        }
                    }
                    }
                }.onFailure {
                    // runCatching catches Throwable, and a cancelled
                    // coroutine throws CancellationException. Swallowing it
                    // here would keep the sweep running after the caller
                    // asked it to stop, so it is passed on. Every other
                    // failure is a warning and the next iteration runs.
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    com.openminis.app.logging.AppLogger.warning(
                        "AgentBoard",
                        "orphan sweep failed: ${it.message}",
                    )
                }
            }
        }
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching {
                val dao = com.openminis.app.data.db.ProviderDatabase
                    .getInstance(this@MinisApp).agentBoardDao()
                val closed = dao.cancelOrphansBefore(
                    cutoff = com.openminis.app.offload.AgentBoardLogic.processStartMs,
                    now = System.currentTimeMillis(),
                )
                if (closed > 0) {
                    com.openminis.app.logging.AppLogger.info(
                        "AgentBoard",
                        "closed $closed task row(s) left behind by a dead process",
                    )
                }
            }.onFailure {
                // The same as the periodic sweep: a cancellation is not a
                // failure of the sweep, it is the end of its work.
                if (it is kotlinx.coroutines.CancellationException) throw it
                com.openminis.app.logging.AppLogger.warning(
                    "AgentBoard", "orphan sweep failed (non-fatal): ${it.message}",
                )
            }
        }

        // [T-codex-fast-mode] Capture the app context + warm the Fast Mode
        // flag cache so the provider layer (no Context) can read it at
        // request-build time — including offload / title-gen calls that
        // never pass through a ViewModel.
        com.openminis.app.data.FastModePrefs.prime(this)
        com.openminis.app.data.AutoModePrefs.prime(this)
        // [T-subagent-gate] Subagents are opt-in (default OFF) — primed
        // here so makeAgentTools can gate the tool schema context-free.
        com.openminis.app.data.SubagentPrefs.prime(this)
        // [B53-parallel-pool] The user-curated worker pool — primed before
        // any spawn path can read it; owner-only, no tool or config path.
        com.openminis.app.data.ParallelPoolStore.prime(this)
        // [T-letta-core-memory] Core-memory blocks (4th history layer + the
        // memory_blocks_* tools): gate primed for context-free schema checks;
        // store primed so the request path and the tools share one cached
        // file location (filesDir/memory/core_blocks.json).
        com.openminis.app.data.CoreMemoryPrefs.prime(this)
        com.openminis.app.data.CoreMemoryStore.prime(this)
        // [W3-plan-state] Todo checklist + approved plan are SESSION STATE:
        // persisted per session so they survive /compact and process death;
        // the host re-injects the ready block on every request.
        com.openminis.app.engine.TodoStore.shared.attach(
            com.openminis.app.data.SessionPlanStore.persistence(this),
        )
        // [T-root-shell] Master gate for the kernel-root tool (default OFF —
        // the tool leaves the schema until the user arms it in Settings).
        com.openminis.app.data.RootShellPrefs.prime(this)

        // T283: install NDK signal handler for native crashes (SIGSEGV/
        // SIGABRT/SIGBUS/SIGFPE/SIGILL/SIGSYS). Writes a one-shot text
        // report to filesDir/logs/native-crash-<stamp>.log before re-raising
        // the signal so the system tombstone is also generated. Runs
        // before any other native lib (proot, pty_bridge, …) is dlopen'd
        // by the rest of onCreate so the handler is in place when those
        // libs first execute.
        // [T-native-diag-gate] (2026-11-04, external review task) DEBUG
        // builds DO NOT register the handler: its re-raise path on arm64
        // masked the whole SIGABRT series on vc149 (7 native-crash-*.log
        // with a broken unwind, ZERO system tombstones, no "Fatal signal"
        // in the crash buffer — the real causes are invisible). With the
        // handler unregistered, debuggerd owns the signal: system
        // tombstone + full backtrace land in logcat and /data/tombstones.
        // Release behavior is UNCHANGED.
        if (BuildConfig.DEBUG) {
            Log.i(
                "MinisApp",
                "[T-native-diag-gate] DEBUG build — native crash handler NOT registered; debuggerd owns fatal signals (system tombstones expected)",
            )
        } else try {
            com.openminis.app.crash.NativeCrashHandler.install(
                java.io.File(filesDir, "logs"),
            )
        } catch (t: Throwable) {
            Log.w("MinisApp", "NativeCrashHandler install failed: ${t.message}")
        }

        // T-android-fgs-timeout-crash: chain an UncaughtExceptionHandler
        // ahead of ACRA's so we can intercept
        // android.app.RemoteServiceException$ForegroundServiceDidNotStopInTimeException
        // specifically. The mediaPlayback FGS type change removes the
        // dataSync 6h cap that was tripping this, but this handler keeps
        // the user from seeing a raw process-death if a future Android
        // version adds a new cap to mediaPlayback too. We can't actually
        // survive this exception (it's thrown on the main looper after
        // SystemServer has already decided to kill us) but we CAN:
        //  - stop the foreground service explicitly so the notification
        //    drops cleanly instead of lingering as a zombie row
        //  - delegate to ACRA so the crash log still hits disk
        try {
            val priorHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    val isFgsTimeout = throwable.javaClass.name.endsWith(
                        "RemoteServiceException\$ForegroundServiceDidNotStopInTimeException",
                    ) || (throwable.message?.contains("foreground service of type") == true &&
                        throwable.message?.contains("did not stop within its timeout") == true)
                    if (isFgsTimeout) {
                        Log.w(
                            "MinisApp",
                            "FGS timeout caught; stopping service before deferring to ACRA: ${throwable.message}",
                        )
                        // Stop the service so the system tears the
                        // sticky binding down cleanly instead of
                        // re-spawning into the same trap.
                        runCatching {
                            val intent = Intent(this, com.openminis.app.service.AgentForegroundService::class.java)
                            stopService(intent)
                        }
                    }
                } catch (t: Throwable) {
                    Log.w("MinisApp", "FGS-timeout handler internal failure: ${t.message}")
                }
                // Always defer to the prior handler so ACRA's
                // dump-and-relaunch flow runs intact.
                priorHandler?.uncaughtException(thread, throwable)
            }
        } catch (t: Throwable) {
            Log.w("MinisApp", "install FGS-timeout handler failed: ${t.message}")
        }

        // T-android-crash-freq-share: local fallback for Crashlytics (#458).
        // Scan filesDir/logs/ for crash-*.log + native-crash-*.log files
        // touched in the last hour; if THRESHOLD+ are present, stash the
        // list so MainActivity.onCreate can prompt to share them.
        com.openminis.app.crash.CrashFrequencyDetector.checkAtLaunch(this)
        // [T-minsisapp-safemode-logger] Logging is initialised BEFORE the
        // safe-mode short-circuit below. It used to run after it, so
        // safe-mode left logDir null: every AppLogger call hit
        // `logDir ?: throw IllegalStateException`, log() swallowed it, and
        // each attempt logged its own failure. Safe-mode is precisely the
        // state where the log is the only evidence left, so it is the worst
        // possible place to have it switched off by a missing init.
        AppLogger.init(this)


        // Hard short-circuit: when checkAtLaunch flips safe-mode ON, skip
        // every heavy subsystem (DB, repositories, offload server, PRoot
        // bind mounts, network monitor, …). The only thing MainActivity
        // will do is pop the share-or-dismiss dialog and finish. Without
        // this guard, anything from `chatRepository = ChatRepository(...)`
        // onward is a potential re-crash trigger on a loop — the whole
        // point of safe-mode is to stop the bleeding before another
        // segfault rewrites the log files.
        if (com.openminis.app.crash.CrashFrequencyDetector.isSafeMode()) {
            Log.w("MinisApp", "safe-mode ON — skipping app subsystem init")
            return
        }


        // [T-mutation-journal] Deliberately independent of AppLogger's on/off
        // preference: AppLogger defaults to DISABLED, which is why the 2c7ae861
        // history loss had zero app-side evidence. The journal is always on and
        // records only destructive DB events, so it is both cheap and the one
        // file that can answer "where did my messages go".
        com.openminis.app.data.MutationJournal.init(this)

        // [T-network-journal] Same reasoning, for the other class of event the
        // user has to ask about after the fact: "the session stopped with a
        // network error and I do not know why". Records the failure WITH its
        // context (concurrent streams, screen state, connectivity) and the
        // retry outcome, so a diagnosis does not have to be a guess.
        com.openminis.app.data.NetworkJournal.init(this)

        // Bug 2 (MIUI silent kill) diagnostic: write a launch-cycle beacon
        // so a subsequent launch can observe whether the previous run
        // exited cleanly (onTerminate hit) or was force-killed by LMK /
        // MIUI's aggressive background cleaner. Read on next launch by
        // [com.openminis.app.diagnostics.LaunchCycleBeacon].
        try {
            com.openminis.app.diagnostics.LaunchCycleBeacon.recordLaunch(this)
        } catch (t: Throwable) {
            Log.w("MinisApp", "LaunchCycleBeacon.recordLaunch failed: ${t.message}")
        }

        // Start the main-thread hang watchdog before the heavier subsystems
        // (DB / repositories / iSH bring-up) get going so it can observe any
        // stall in onCreate itself. Posts heartbeats at 1s cadence; if the
        // main thread fails to land one for 3s, the detector dumps the main
        // stack to filesDir/logs/stall-<date>.log and bumps a persisted
        // counter. AppNavigation reads that counter on cold start to
        // override the launch destination to home after 3 hangs in a row,
        // so a user trapped opening a session that hangs the UI gets
        // unstuck on the next launch.
        com.openminis.app.diagnostics.HangDetector.start(this)

        // [lag-visibility] Frame-level jank monitor — the complement to
        // HangDetector above: it sees the 50-500ms stutters a 3s hang
        // watchdog never trips on, and attributes each one to the last
        // UI operations via JankMonitor.mark() call sites. Logcat tag
        // "Minis.Jank" + daily AppLogger file. Must start before the DB /
        // repository bring-up below so cold-start jank is measured too.
        com.openminis.app.diagnostics.JankMonitor.start(this)
        // [T-thread-watch] OS-thread exhaustion guard: daemon that ticks in
        // the BACKGROUND too (frame loop dies when backgrounded; the 07.10
        // pthread_create deaths happened invisibly in the background).
        com.openminis.app.diagnostics.ThreadWatch.start()
        // [T-m12-engine-swap] Debug-RPC seam store init: shared-prefs backed,
        // stored default ON (no runtime routing) — see EngineSwapPrefs.
        com.openminis.app.tools.EngineSwapPrefs.init(this)
        // [W3-D1] Native SSE fast-path gate (files/sse_native: off | shadow |
        // on, default off) — see SseNative.
        com.openminis.app.provider.openai.SseNative.init(this)
        // [W3-D1-body] Native request-body renderer gate (files/body_native:
        // off | shadow | on, default off) — see BodyNative.
        com.openminis.app.provider.openai.BodyNative.init(this)
        // [P1-context-live-diet] In-turn microcompact gate (files/context_live_diet:
        // off | shadow | on, default off) — the view is built once per round
        // by EngineAgentLoop; the flag is read once per start here.
        com.openminis.app.engine.ContextLiveDiet.mode =
            com.openminis.app.data.ContextLiveDietFlag.init(this)
        // [P3-image-count-diet] Request-boundary image-count gate
        // (files/context_image_diet: off | shadow | on, default off) — keeps
        // the newest images inline and replaces older ones with path stubs.
        com.openminis.app.data.ImageCountDiet.mode =
            com.openminis.app.data.ImageCountDietFlag.init(this)
        // [P5-context-native] Native context kernel gate (files/context_native:
        // off | shadow | on, default off) — shadow compares Kotlin vs Rust
        // canonical bytes; on uses the Rust result (Kotlin fallback on null).
        com.openminis.app.data.ContextNative.mode =
            com.openminis.app.data.ContextNativeFlag.init(this)
        // [T-m13-fts-memory] In-process FTS5 associative store: init the
        // engine + prefs (default ON — the Node server's boot/RAM/timeouts
        // are measured; see FtsMemoryIndex).
        com.openminis.app.memory.MemorySearchPrefs.init(this)
        com.openminis.app.memory.FtsMemoryIndex.init(this)

        database = AppDatabase.getInstance(this)
        chatRepository = ChatRepository(database.chatDao())
        providerRepository = ProviderRepository(this)
        envVarRepository = EnvVarRepository(this)
        // Wire EnvVarRepository into ProviderRepository for agent.keys resolution
        providerRepository.setEnvVarRepository(envVarRepository)
        skillRepository = SkillRepository(this)
        mcpRepository = MCPRepository(this)
        telegramWhitelistRepository = TelegramWhitelistRepository(this)
        memoryRepository = MemoryRepository(java.io.File(filesDir, "minis-global/memory"))
        webAppShortcutRepository = WebAppShortcutRepository(database.webAppShortcutDao())

        // [T-soul-md] Seed SOUL.md with the default content on first launch
        // so the Soul settings page and chat bubble identity have a real
        // file to read. Safe no-op on subsequent launches — never
        // overwrites existing user edits. Cache refresh primes the
        // synchronous metadata read-path (chat header / system prompt).
        com.openminis.app.agent.SoulStore.ensureExists(this)
        com.openminis.app.agent.SoulStore.refreshCache(this)

        // T-config: minis-config CLI surface — registry / audit log /
        // master-switch store. Initialized eagerly here so
        // ConfigRegistry.get() is safe from any thread for the rest of
        // the process. Mirrors iOS ConfigRegistry.shared.registerBuiltinsIfNeeded().
        com.openminis.app.config.MinisConfigPermissionStore.init(this)
        com.openminis.app.config.audit.ConfigAuditLog.init(this)
        com.openminis.app.config.ConfigRegistry.init(
            this, providerRepository, envVarRepository, chatRepository,
        )

        // Initialize models.dev registry (loads from bundled asset, refreshes in background)
        ModelsDevApi.init(this)

        // Initialize sandbox singletons (does not trigger extraction)
        RootfsManager.getInstance(this)
        ExecutionCoordinator.init(this); com.openminis.app.data.ToolResultCap.initSharedArtifacts(filesDir)
        ExecutionCoordinator.envVarRepository = envVarRepository
        // [T-supermemory-autostart] The server's lifecycle = the app's
        // (user 25.09: boot WITH Minis, not with the phone). Probes the
        // port, kicks run.sh through the persistent shell when dead, waits
        // bounded for the boot. Down-server consumers degrade honestly
        // (compact → pending, bridge → circuit breaker).
        if (!com.openminis.app.memory.MemorySearchPrefs.useFts()) {
            com.openminis.app.memory.SupermemoryAutostart.bootIfNeeded()
        }

        // Privacy Mode store + redactor wiring. Mirrors iOS
        // EnvVarPrivacyStore.init / EnvVarRedactor static handoff.
        com.openminis.app.data.EnvVarPrivacyStore.init(this)
        com.openminis.app.data.EnvVarRedactor.envVarRepository = envVarRepository

        // Start network monitoring — mirrors iOS NetworkMonitor.shared.start().
        // The monitor writes /etc/resolv.conf immediately and on every
        // ConnectivityManager callback so shells inside the sandbox see fresh
        // DNS servers after Wi-Fi ↔ cellular swaps or VPN toggles.
        networkMonitor.start(this)

        // Register global /var/minis/{memory,skills,shared} bind mounts up-front
        // so direct file I/O tools (file_read) resolve these paths even before
        // PRoot has booted or any shell has started.
        PRootKernel.registerGlobalBindMounts(this)

        // [T-tg-vault] Stage-1 mechanical write protection: move the
        // pyrogram session out of every agent-visible bind into a host-only
        // vault and serve the read-only Telegram MCP from a private proot
        // instance on loopback. Idempotent; skips silently if not set up yet.
        TelegramVaultManager.ensureStarted(this)

        // [B20 Thermal & RAM Guard] Mechanical parallelism clamp on overheat
        // / low memory — long agent runs must never freeze the sandbox.
        com.openminis.app.engine.DeviceGuard.start(this)

        // T219-1: load user-mounted external folders and seed PRoot's
        // bindMounts before the first proot invocation, so the very first
        // `shell_execute` already has `/var/minis/mounts/<name>/` visible.
        // Entries whose SAF tree URI didn't resolve to a real POSIX path
        // (cloud providers, unmounted SD card) are silently skipped by
        // bindMountSpecs.
        mountedFoldersStore = MountedFoldersStore(this)
        // T219-5: hand the singleton to PRootKernel so applyMountedFoldersSnapshot
        // can read the live state, and wire an onChange callback so any UI CRUD
        // (add/remove/rename/toggle) re-applies the snapshot.
        // T277: PersistentShell reuses one PRoot process per chat session for the
        // session's lifetime, so an applyMountedFoldersSnapshot call alone never
        // reaches the live shell — proot's `-b` argv is frozen at spawn time.
        // Kill any live shells so the next execute() rebuilds them with the
        // updated bind set. Mount CRUD is a Settings-screen action; the user
        // is not in chat mid-command, so this restart is safe and user-invisible.
        PRootKernel.mountedFoldersStore = mountedFoldersStore
        mountedFoldersStore.onChange = {
            PRootKernel.applyMountedFoldersSnapshot(this)
            ExecutionCoordinator.stopCurrentCommand()
        }
        // T219-6: route launch-time seeding through applyMountedFoldersSnapshot
        // so it (a) reads the live store consistently and (b) materializes the
        // /var/minis/mounts/<name> placeholder dirs that PRoot's `-b` needs.
        // Note: this runs before PRootKernel.boot, so rootfs may not yet exist —
        // applyMountedFoldersSnapshot tolerates that case (mkdirs fails silently
        // and PRootKernel.boot calls applyMountedFoldersSnapshot again at the
        // end of boot to materialize the targets once rootfs is on disk).
        PRootKernel.applyMountedFoldersSnapshot(this)

        // Register native_offload handlers and start the server eagerly —
        // the server only needs the rootfs tmp directory, which can be
        // materialized lazily. Starting here means the abstract socket is
        // reachable even before any shell session is launched.
        NativeOffloadServer.register("android-alarm", AlarmOffloadHandler(this))
        NativeOffloadServer.register("android-calendar", CalendarOffloadHandler(this))
        NativeOffloadServer.register("android-clipboard", ClipboardOffloadHandler(this))
        NativeOffloadServer.register("android-contacts", ContactsOffloadHandler(this))
        NativeOffloadServer.register("android-device", DeviceOffloadHandler(this))
        NativeOffloadServer.register("android-location", LocationOffloadHandler(this))
        NativeOffloadServer.register("android-notification", NotificationOffloadHandler(this))
        NativeOffloadServer.register("android-open", OpenOffloadHandler(this))
        NativeOffloadServer.register("android-photos", PhotosOffloadHandler(this))
        NativeOffloadServer.register("android-player", PlayerOffloadHandler())
        NativeOffloadServer.register("android-speak", SpeakOffloadHandler(this))
        NativeOffloadServer.register("android-speech", SpeechOffloadHandler(this))
        NativeOffloadServer.register("android-weather", WeatherOffloadHandler(this))
        // T323: UI-layer automation backed by MinisAccessibilityService.
        NativeOffloadServer.register("android-a11y-cli", AccessibilityOffloadHandler(this))
        NativeOffloadServer.register("minis-model-use", ModelUseOffloadHandler(this, providerRepository))
        // T-config: minis-config — agent-facing settings management
        // (read/write registered ConfigFields with audit + revert).
        // Mirrors iOS `config_offload_register()` in ISHKernel.m.
        NativeOffloadServer.register(
            "minis-config",
            com.openminis.app.sandbox.offload.ConfigOffloadHandler(),
        )
        NativeOffloadServer.register("minis-browser-use", BrowserUseOffloadHandler(this))
        // T188: minis-sessions-cli — agent-side query of chat history.
        // Registers next to the other minis-* tools so PRootKernel.
        // installHandlerStubs() picks it up on the next rootfs boot
        // (writes a 17-byte exit-0 stub at /usr/local/bin/minis-sessions-cli
        // so PATH lookup succeeds; PRoot intercepts the execve before
        // the stub runs and routes to this handler).
        NativeOffloadServer.register("minis-sessions-cli", SessionsOffloadHandler(chatRepository))
        // [T-android-scheduled-tasks-full] minis-scheduled — create/list/run
        // timed AI tasks (new chat / follow-up / re-run), mirroring the in-app
        // Scheduled Tasks editor and the iOS Shortcuts intent set.
        NativeOffloadServer.register(
            "minis-scheduled",
            com.openminis.app.sandbox.offload.ScheduledTaskOffloadHandler(this),
        )
        // T322: android-shizuku-cli — privileged Android control via Shizuku.
        // The handler short-circuits with a typed error envelope when the
        // user hasn't installed / started / authorized Shizuku, so we
        // can register unconditionally; ShizukuManager.init below wires
        // up the binder lifecycle listeners + StateFlow.
        NativeOffloadServer.register("android-shizuku-cli", ShizukuOffloadHandler(this))
        com.openminis.app.offload.ShizukuManager.init(this)

        // T-android-minis-debug-cli: shell-side CLI wrapper around the in-app
        // DebugServer (127.0.0.1:5321) JSON-RPC. DEBUG-only — Release builds
        // ship neither the DebugServer nor this handler, so the
        // `/usr/local/bin/minis-debug` stub is also absent (PRootKernel.
        // installHandlerStubs enumerates currently-registered handlers).
        if (BuildConfig.DEBUG) {
            NativeOffloadServer.register(
                "minis-debug",
                com.openminis.app.sandbox.offload.DebugOffloadHandler(this),
            )
        }

        // [T-clone-variant] Pass applicationId so the abstract socket name is
        // per-install: the namespace is device-global, and the clone variant
        // would otherwise fail to bind and lose its whole sandbox.
        NativeOffloadServer.start(RootfsManager.getInstance(this).rootfsDir, packageName)

        // Initialize session activity tracker for foreground service management
        SessionActivityTracker.init(this)

        // [T-android-session-paused-badge] Per-session badge-state queue
        // displayed in the session-list cell corner. Init early so the
        // session list can read persisted PAUSED badges on first compose.
        com.openminis.app.service.SessionBadgeStore.init(this)
        // [T-android-compact-progress-persistent] Survives compact progress
        // across session navigation / process death. Restore before any UI
        // composes so a stale "SUMMARIZING" card can reappear in its chat.
        com.openminis.app.service.CompactProgressStore.init(this)
        com.openminis.app.service.MessageEditStore.init(this)

        // [T-android-session-paused-badge-hardkill] Reconcile PAUSED badges
        // against the DB's interrupted-session set. The lifecycle-callback push
        // (onActivityStarted, below) only fires on a graceful background→
        // foreground round-trip; a hard kill (force-quit / process death) never
        // runs it, so the badge would be missing after restart. The persisted
        // message tail is the durable source of truth — scan it off-main and
        // reconcile. Runs after init() so it merges with the restored queues.
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            val interrupted = runCatching { chatRepository.interruptedSessionIds() }.getOrElse { emptySet() }
            // Exclude any session that is already actively streaming (defensive;
            // at cold start this is empty, but keeps the rule "active ⇒ never
            // paused" uniform with the foreground reconcile path).
            val active = SessionActivityTracker.activeSessions.value
            com.openminis.app.service.SessionBadgeStore.reconcileInterruptedSessions(interrupted - active)
        }

        // T180-bg-notif: background-settings + task-completion notifier.
        // The notifier is wired into SessionActivityTracker's completion
        // hook so any session whose stream finishes (success or error)
        // posts a tap-to-open notification when the app is backgrounded.
        // Mirrors iOS BackgroundKeepAliveManager.postBackgroundTaskNotification.
        backgroundSettingsRepository = BackgroundSettingsRepository(this)
        // [T-background-survival] Apply the system-level background
        // exemptions (phantom-killer off, doze whitelist, active bucket)
        // whenever Shizuku becomes READY. Gated by the Settings toggle
        // (default ON). Idempotent + self-healing across OEM resets.
        com.openminis.app.service.BackgroundExemptionPolicy.init(this) {
            backgroundSettingsRepository.backgroundExemptionEnabled.value
        }
        backgroundTaskNotifier = BackgroundTaskNotifier(
            context = this,
            chatRepository = chatRepository,
            backgroundSettings = backgroundSettingsRepository,
            isAppForeground = ::isAppForeground,
        )
        SessionActivityTracker.setCompletionListener { sessionId, isError ->
            backgroundTaskNotifier.notifyTaskCompleted(sessionId, isError)
            // [T-supermemory-bg-stop] Gap closed (event-matrix B1): a session
            // that STARTED in foreground and kept running after the app
            // backgrounded held the supermemory stack up FOREVER — the
            // background-transition stop had been correctly skipped (active
            // session needs the server for turn-end distillation), but
            // nothing re-evaluated when that session finally finished. The
            // completion hook is the deterministic funnel (all four
            // stream-teardown paths run through it), so: turn done + app
            // backgrounded + no remaining active sessions → release the
            // ~245MB/4.5% CPU back to the user's game. The foreground
            // return re-boots via the fg-heal in ~9s.
            if (!isAppForeground() &&
                SessionActivityTracker.activeSessions.value.isEmpty()
            ) {
                com.openminis.app.memory.SupermemoryAutostart.stopIfNeeded(
                    isForeground = { isAppForeground() },
                )
            }
        }

        // [T-completion-haptics] Double-buzz when a turn ends. Wired to the
        // tracker's turn-end hook rather than to ChatViewModel: all four
        // stream-teardown paths (send / retry / resume / rerun) already funnel
        // through setInactive, and the notifier proved that hook is the
        // deterministic one. Unlike the notification, this fires whether the
        // app is foreground or background — a buzz while you're staring at the
        // screen is the confirmation you asked for, not an interruption; and it
        // is the foreground case that matters most when the phone is on a desk
        // beside you.
        completionHaptics = com.openminis.app.feedback.CompletionHaptics(this)
        completionSound = com.openminis.app.feedback.CompletionSound(this)
        // [T-builtin-graphs] Install the preset agent graphs (Parallel
        // Research, Implement+Review, Deep Dive) on first launch — a user
        // who enables auto-routing shouldn't have to hand-write JSON to
        // try the multi-agent pipeline. Idempotent: existing graphs
        // (including user-modified presets) are never overwritten.
        try {
            com.openminis.app.data.model.BuiltinGraphs.installIfMissing(
                listExisting = { providerRepository.listAgentGraphsSync().map { it.id } },
                save = { providerRepository.saveAgentGraphSync(it) },
            )
        } catch (e: Exception) {
            AppLogger.warning("MinisApp", "builtin graphs install failed: ${e.message}")
        }
        SessionActivityTracker.setTurnEndListener { _, outcome ->
            completionHaptics.onTurnEnded(
                outcome = outcome,
                enabled = backgroundSettingsRepository.isCompletionVibrationEnabled(),
                // [T-haptics-customization] Read the profile at FIRE time, not at
                // wiring time: the user may change the pattern between turns and
                // a captured value would keep buzzing the old shape.
                profile = backgroundSettingsRepository.readVibrationProfile(),
            )
            // [T-completion-sound] Audio sibling of the buzz — read at fire
            // time for the same reason. Default OFF; the user opts in from
            // Settings → Background & notifications.
            completionSound?.onTurnEnded(
                outcome = outcome,
                profile = backgroundSettingsRepository.readCompletionSoundProfile(),
            )
        }

        // [T-android-config-confirm-timeout] Wire the config-confirm background
        // notifier into the (Context-free) gate, so a minis-config approval that
        // is waiting while the app is backgrounded nudges the user before the
        // 120s timeout. Mirrors iOS ConfigConfirmationGate.notifyIfBackgrounded.
        val configConfirmNotifier = com.openminis.app.notification.ConfigConfirmNotifier(
            context = this,
            backgroundSettings = backgroundSettingsRepository,
            isAppForeground = ::isAppForeground,
        )
        com.openminis.app.config.confirm.ConfigConfirmationGate.backgroundNotifier = {
            configConfirmNotifier.notifyIfBackgrounded(it)
        }
        com.openminis.app.config.confirm.ConfigConfirmationGate.cancelNotification = {
            configConfirmNotifier.cancel(it)
        }

        // Track foreground state via ActivityLifecycleCallbacks. Counting
        // started/stopped balances out around configuration changes (the
        // Activity is briefly destroyed-then-created, so the count would
        // momentarily drop to zero if we used onResume/onPause). Started/
        // stopped is more conservative — counts non-zero while the
        // Activity is even partially visible.
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {
                val wasBackgrounded = foregroundActivityCount == 0
                foregroundActivityCount++
                // [lag-visibility] Frame monitor runs only while some
                // Activity is visible — see JankMonitor.setActive for why
                // an always-on Choreographer loop is a battery bug.
                if (wasBackgrounded) {
                    com.openminis.app.diagnostics.JankMonitor.setActive(true)
                }
                if (wasBackgrounded) {
                    _isAppForegroundFlow.value = true
                    // [T-bg-freeze-guidance] Mark the unfreeze moment — the
                    // stream-failure detector compares this against the
                    // request's start time.
                    lastFgResumeAtMs = System.currentTimeMillis()
                    // [T-android-stale-conn-fg-evict] Evict the shared LLM
                    // connection pool the instant we return to the foreground,
                    // BEFORE the user can fire the first request. A background
                    // stint can silently kill the h2 tunnel (VPN/proxy socket to
                    // localhost survives the flap, so no NetworkCallback fires
                    // and the pool is never evicted). The first post-resume
                    // request then writes into the dead tunnel and hangs the
                    // full TTFB watchdog window ("no response from server (30s)"
                    // — the exact symptom users hit re-entering a chat). Evicting
                    // only closes IDLE connections and marks in-flight ones for
                    // eviction once idle, so a still-streaming request is never
                    // interrupted — worst case a fresh connection is opened.
                    runCatching {
                        com.openminis.app.network.NetworkMonitor.sharedLLMConnectionPool.evictAll()
                    }
                    // [T-supermemory-fg-heal] The user's observation
                    // (28.09): «когда телефон выключен, песочница не
                    // работает». The sandbox self-heals per command (a dead
                    // shell is recreated in getOrCreateShell), but the
                    // DETACHED supermemory server had no foreground path:
                    // the autostart runs only in onCreate, so a backgrounded
                    // app whose server was killed (LMK reclaims cached
                    // apps' children) stayed server-less until the next
                    // full process start — while the bridge paid breaker
                    // failures for it. bootIfNeeded is idempotent: port
                    // open → no-op (one cheap TCP probe); port down → kick
                    // run.sh → probe loop → onServerUp resets the breaker.
                    // Same self-heal pattern the command path already has.
                    // [T-fg-boot-lag] The heal stays, but DELAYED: the
                    // resume window (relayout + recomposition + stream
                    // reconnect) owns the first seconds of CPU; the server
                    // only matters when the user sends (fast-fail bridge
                    // until then). Measured: un-delayed kicks booted at
                    // the exact return moment, 10-26s of CPU jank.
                    com.openminis.app.memory.SupermemoryAutostart.bootIfNeeded(
                        delayMs =
                            com.openminis.app.memory.SupermemoryAutostart.FG_BOOT_DELAY_MS,
                        onlyIf = {
                            // [T-m13-fts-memory] FTS backend on = the Node
                            // server is not part of the memory path: no
                            // boot, no RAM, no boot-storm jank at all.
                            !com.openminis.app.memory.MemorySearchPrefs.useFts() &&
                                isAppForeground()
                        },
                    )
                    com.openminis.app.logging.AppLogger.info(
                        "BgDiag",
                        "app -> FOREGROUND, active sessions=" +
                            com.openminis.app.service.SessionActivityTracker
                                .activeSessions.value.size,
                    )
                }
                // T298: as soon as the app transitions background → foreground,
                // clear any task-completed notifications still in the tray.
                // The user is back in front of the app — there's no point
                // making them swipe away a "task completed" entry for the
                // result they're about to look at directly.
                if (wasBackgrounded && ::backgroundTaskNotifier.isInitialized) {
                    backgroundTaskNotifier.cancelAllCompletedNotifications()
                }
                // [T-android-session-paused-badge-hardkill] On foreground,
                // reconcile PAUSED badges from the DB tail (authoritative
                // interrupted-state) instead of the old heuristic that marked
                // every STILL-ACTIVE session paused. That heuristic was wrong:
                // a session still in activeSessions after backgrounding kept
                // RUNNING (keep-alive) — it is executing, not paused — which
                // surfaced a ⏸ badge on a live, spinning session. The DB tail
                // only looks "interrupted" for a session whose loop is actually
                // stranded; we additionally exclude currently-active sessions so
                // a mid-loop running session is never flagged.
                if (wasBackgrounded) {
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        val interrupted = runCatching { chatRepository.interruptedSessionIds() }.getOrElse { emptySet() }
                        val active = SessionActivityTracker.activeSessions.value
                        com.openminis.app.service.SessionBadgeStore.reconcileInterruptedSessions(interrupted - active)
                    }
                }
            }
            override fun onActivityResumed(activity: Activity) {
                // T-android-crash-freq-share: if checkAtLaunch flagged a
                // recent burst, show the share-logs dialog on the first
                // Activity that resumes. One-shot — clears the pending
                // list internally so config-change re-resumes don't
                // re-prompt. Safe no-op when nothing is pending.
                com.openminis.app.crash.CrashFrequencyDetector.maybeShowOnActivity(activity)
                // T219-1: re-probe mounted-folder writability on every
                // foreground resume so OS permission revocations (user
                // toggled "Allow access" off in system Files, removable
                // storage unmounted, etc.) propagate into the UI badge
                // and the read-only enforcement gate. Mirrors iOS
                // MountedFoldersManager.refreshAllWritability().
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    runCatching { mountedFoldersStore.refreshWritability() }
                }
            }
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {
                foregroundActivityCount = (foregroundActivityCount - 1).coerceAtLeast(0)
                if (foregroundActivityCount == 0) {
                    _isAppForegroundFlow.value = false
                    // [lag-visibility] Stop the frame loop while nothing is
                    // visible (battery: an always-posted Choreographer
                    // callback keeps vsync wakeups alive 24/7).
                    com.openminis.app.diagnostics.JankMonitor.setActive(false)
                    // [T-background-diag] Timestamp the moment we go background.
                    // Correlating it with a later onCleared / FGS onDestroy shows
                    // HOW LONG the OS tolerated us — seconds points at an OEM
                    // power manager, minutes at ordinary memory pressure.
                    com.openminis.app.logging.AppLogger.info(
                        "BgDiag",
                        "app -> BACKGROUND, active sessions=" +
                            com.openminis.app.service.SessionActivityTracker
                                .activeSessions.value.size,
                    )
                    // [T-supermemory-bg-stop] FPS guard: with no agent
                    // session running, the detached supermemory stack is
                    // pure contention (~245MB RSS + %CPU) while the user is
                    // in another app — typically a game. Tear it down; the
                    // foreground return re-boots via the fg-heal above in
                    // ~9s. An ACTIVE session keeps the server (its turn-end
                    // distillation still needs it); pending/ covers the
                    // compact path across the down window.
                    if (com.openminis.app.service.SessionActivityTracker
                            .activeSessions.value.isEmpty()
                    ) {
                        com.openminis.app.memory.SupermemoryAutostart.stopIfNeeded(
                    isForeground = { isAppForeground() },
                )
                    }
                    // [T-android-config-confirm-timeout] The user switched away
                    // while a config-confirm dialog may still be showing — nudge
                    // them so they can come back before the 120s timeout.
                    com.openminis.app.config.confirm.ConfigConfirmationGate.notifyPending()
                }
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })

        // Initialize offload permission manager
        OffloadPermissionManager.init(this)

        // Initialize speech-recognition adapter layer (system + provider engines).
        com.openminis.app.speech.SpeechRecognitionManager.init(this)

        // Refresh model lists once per calendar day (mirrors iOS MinisApp.swift).
        // Runs per-instance in parallel; `autoRefreshModels` skips instances with custom models.
        providerRepository.refreshAllModelsIfNeeded(
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        )

        // Propagate system timezone and HTTP-proxy changes into the sandbox.
        // iOS recomputes TZ for every command (ISHShellExecutor.m:335-353);
        // here we update PRootKernel.customEnvironment and push `export …`
        // into every live shell so interactive sessions pick up the change
        // without a restart.
        val sandboxSystemReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
                when (intent.action) {
                    Intent.ACTION_TIMEZONE_CHANGED -> scope.launch {
                        try {
                            ExecutionCoordinator.broadcastTimezoneChange()
                        } catch (t: Throwable) {
                            Log.w("MinisApp", "broadcastTimezoneChange failed: ${t.message}")
                        }
                    }
                    android.net.Proxy.PROXY_CHANGE_ACTION -> scope.launch {
                        try {
                            ExecutionCoordinator.broadcastProxyChange()
                        } catch (t: Throwable) {
                            Log.w("MinisApp", "broadcastProxyChange failed: ${t.message}")
                        }
                    }
                }
            }
        }
        registerReceiver(
            sandboxSystemReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(android.net.Proxy.PROXY_CHANGE_ACTION)
            },
        )

        // Debug server: only start in debug builds (NEVER in release).
        //
        // [T-clone-variant] The port is derived from applicationId so the clone
        // can run at the same time as the primary install. Two servers on one
        // port means the second bind fails and that install becomes untestable —
        // and the failure is easy to misread as "the clone is broken".
        //   primary: 5321   clone: 5322
        if (BuildConfig.DEBUG) {
            val rpcPort = if (packageName.endsWith(".clone")) 5322 else 5321
            try {
                com.openminis.app.debug.DebugServer(this, rpcPort).start()
                Log.i("MinisApp", "debug RPC server on 127.0.0.1:$rpcPort ($packageName)")
            } catch (e: Exception) {
                Log.w("MinisApp", "Failed to start debug server on $rpcPort: ${e.message}")
            }
        }

        // T268: one-shot migration of pre-T266 internal alarms into the
        // system Clock app. Pre-T266 builds wrote alarms into Minis's own
        // SharedPreferences + AlarmManager; T266 retired that path but old
        // installs still have ghost entries that fire only inside Minis.
        // Replay each future-dated entry through the same SET_ALARM /
        // SET_TIMER intents the new path uses, then clear prefs so the
        // migration runs at most once. Wrapped in runCatching so an
        // unexpected prefs shape never blocks app launch.
        runCatching { migrateGhostAlarms() }
            .onFailure { Log.w("MinisApp", "ghost alarm migration failed: ${it.message}") }

        // [T-cold-start-trace] Stamp #2 — all subsystems (DB, repositories,
        // offload server, bind mounts, receivers, debug RPC) are up.
        com.openminis.app.diagnostics.ColdStartTrace.appCreateDone()
    }

    /**
     * T268: replay any pre-T266 internal alarm/timer entries from
     * minis_alarms_prefs through SET_ALARM / SET_TIMER, then clear the
     * prefs blob so subsequent launches no-op. Past-dated entries are
     * dropped (the OS never re-fires them anyway). Idempotent: if the
     * blob is missing or empty the function returns immediately.
     *
     * Silent migration rather than an in-app dialog — Application has no
     * Activity context to host one, and the user-visible outcome (alarms
     * reappear in their Clock app) is what they want regardless of any
     * prompt. AlarmOffloadManager's PendingIntents are left in place; the
     * OS will fire them once more if scheduled, but T268 also clears the
     * prefs blob that AlarmOffloadHandler previously read, so list/cancel
     * commands will no longer surface them.
     */
    private fun migrateGhostAlarms() {
        val prefs = getSharedPreferences("minis_alarms_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString("alarms_json", null) ?: return
        if (raw.isBlank() || raw == "[]") return
        val arr = org.json.JSONArray(raw)
        if (arr.length() == 0) {
            prefs.edit().remove("alarms_json").apply()
            return
        }
        val now = System.currentTimeMillis()
        var migrated = 0
        var skipped = 0
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            val triggerAt = entry.optLong("triggerAtMs", 0L)
            if (triggerAt in 1L..now && entry.optString("type") == "timer") {
                skipped++; continue  // Past timer — nothing to recover.
            }
            if (triggerAt in 1L..now && entry.optString("repeatMode", "ONCE") == "ONCE") {
                skipped++; continue  // Past one-shot alarm.
            }
            val migrationOk = runCatching {
                if (entry.optString("type") == "timer") {
                    val secs = entry.optInt("durationSec", -1)
                    val remaining = ((triggerAt - now) / 1000L).toInt()
                    if (remaining <= 0 && secs <= 0) return@runCatching false
                    val intent = android.content.Intent(android.provider.AlarmClock.ACTION_SET_TIMER).apply {
                        putExtra(android.provider.AlarmClock.EXTRA_LENGTH, if (remaining > 0) remaining else secs)
                        putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, entry.optString("label", "Timer"))
                        putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    true
                } else {
                    val intent = android.content.Intent(android.provider.AlarmClock.ACTION_SET_ALARM).apply {
                        putExtra(android.provider.AlarmClock.EXTRA_HOUR, entry.optInt("hour", 0))
                        putExtra(android.provider.AlarmClock.EXTRA_MINUTES, entry.optInt("minute", 0))
                        putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, entry.optString("label", "Alarm"))
                        putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    true
                }
            }.getOrDefault(false)
            if (migrationOk) migrated++ else skipped++
        }
        // Clear the blob unconditionally — entries we couldn't replay are
        // still useless ghosts, and leaving the blob would re-trigger
        // migration on every launch.
        prefs.edit().remove("alarms_json").apply()
        Log.i("MinisApp", "T268 ghost alarm migration: migrated=$migrated skipped=$skipped (prefs cleared)")
    }

    /**
     * Coil global ImageLoader — registers [MinisImageFetcher] so `minis://`
     * URIs in Markdown images (e.g. `![alt](minis://attachments/x.png)`)
     * resolve to local files under /var/minis/.
     */
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .components {
                add(MinisImageFetcher.Factory())
                add(MinisImageFetcher.UriFactory())
                // T-image-cache-mtime-35133: include File.lastModified() in
                // memory + disk cache key so Grok-style in-place rewrites of
                // minis://attachments/foo.jpg invalidate Coil's cached bitmap.
                add(MinisImageFetcher.MtimeKeyer())
                add(MinisImageFetcher.StringMtimeKeyer())
            }
            .build()

    override fun onTerminate() {
        // [T-completion-sound] Release the SoundPool's native buffers. The
        // pool holds ~84KB of decoded PCM across four effects; onTerminate
        // rarely fires on real devices, but when it does this is the right
        // place to let go.
        try {
            completionSound?.release()
        } catch (_: Throwable) {
        }
        // onTerminate is called only on emulators or when the system
        // explicitly tears down — real devices usually skip it. Still
        // worth marking the beacon: a present clean_exit on a real
        // device proves we shut down voluntarily; its absence is the
        // signal we care about for [LaunchCycleBeacon].
        try {
            com.openminis.app.diagnostics.LaunchCycleBeacon.recordCleanExit(this)
        } catch (t: Throwable) {
            Log.w("MinisApp", "LaunchCycleBeacon.recordCleanExit failed: ${t.message}")
        }
        super.onTerminate()
    }

}
