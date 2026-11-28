package com.openminis.app.debug

import com.openminis.app.util.SafeDir

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import com.openminis.app.BuildConfig
import com.openminis.app.diagnostics.AllocProbe
import com.openminis.app.diagnostics.JankMonitor
import com.openminis.app.logging.AppLogger
import com.openminis.app.sandbox.ExecutionCoordinator
import com.openminis.app.sandbox.PRootKernel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.WeakReference
import kotlin.coroutines.resume

/**
 * JSON-RPC 2.0 method dispatcher for the debug server.
 * Mirrors iOS DebugServer methods for cross-platform parity.
 *
 * Call `rpc.discover` to retrieve the full method catalogue with parameter
 * schemas and examples. See [DebugMethodRegistry] for the source of truth.
 */
class DebugRPCHandler(private val context: Context) {

    companion object {
        /**
         * [T-agent-board-rpc] The live statuses of agent_tasks - the same
         * triple the DAO's activeTasks() selects on; completed/failed/
         * cancelled rows are history and only served with activeOnly=false.
         */
        private val ACTIVE_BOARD_STATUSES = setOf("PENDING", "RUNNING", "BLOCKED")
        /** Set this from MainActivity to enable screenshot capture. */
        var currentActivity: WeakReference<Activity>? = null

        /**
         * Depth/entry caps for [dirSize]. Deep enough for every real Minis
         * layout (rootfs, repo checkouts, session trees), low enough that a
         * runaway tree cannot hold a dispatcher thread indefinitely.
         */
        const val MAX_WALK_DEPTH = 12

        /**
         * Entries visited per subtree, per `debug.appInfo` call.
         *
         * Measured, not guessed: with the previous 200_000 a single call took
         * 27s on an idle device, because handleAppInfo walks filesDir, the
         * sessions tree and the global tree separately and every visited entry
         * costs a stat() through proot - so the cap was in practice 600_000
         * stats, which is the opposite of "low enough that a runaway tree
         * cannot hold a dispatcher thread". 15_000 keeps the whole call in the
         * low seconds even when all three trees are full.
         *
         * Hitting the cap is reported as `truncated`, and `entries` says how
         * much was actually visited, so a capped answer can be recognised
         * instead of being read as a total.
         */
        const val MAX_WALK_ENTRIES = 15_000
    }

    suspend fun handle(json: String): String {
        val parsed = try {
            JSONObject(json)
        } catch (_: Exception) {
            return errorResponse(-32700, "Parse error", null)
        }

        val id = parsed.opt("id")
        val jsonrpc = parsed.optString("jsonrpc")
        if (jsonrpc != "2.0") {
            return errorResponse(-32600, "Invalid Request: missing jsonrpc 2.0", id)
        }

        val method = parsed.optString("method")
        if (method.isEmpty()) {
            return errorResponse(-32600, "Invalid Request: missing method", id)
        }

        val params = parsed.optJSONObject("params") ?: JSONObject()

        return try {
            val result = dispatch(method, params)
            successResponse(result, id)
        } catch (e: RPCException) {
            errorResponse(e.code, e.message ?: "Unknown error", id)
        } catch (e: Exception) {
            errorResponse(-32000, e.message ?: "Internal error", id)
        }
    }

    private suspend fun dispatch(method: String, params: JSONObject): Any {
        return when (method) {
            "rpc.discover" -> DebugMethodRegistry.discover()
            "debug.appInfo" -> handleAppInfo()
            "debug.crashSelfTest" -> handleCrashSelfTest()
            "debug.installHistory" -> handleInstallHistory()
            "debug.screenshot" -> handleScreenshot(params)
            "debug.ls" -> handleLS(params)
            "debug.rawLs" -> handleRawLS(params)
            "debug.readFile" -> handleReadFile(params)
            "debug.logs.list" -> handleLogsList()
            "debug.logs.read" -> handleLogsRead(params)
            "debug.logs.setEnabled" -> handleLogsSetEnabled(params)
            "debug.tap" -> handleTap(params)
            "debug.scroll" -> handleScroll(params)
            "debug.inputText" -> handleInputText(params)
            "debug.llmRequests" -> handleLLMRequests(params)
            "debug.llmRequests.clear" -> { LLMRequestLog.clear(); JSONObject().put("cleared", true) }
            // [T-jank-stats-rpc] Remote lag instrument: the user's device
            // reports the frames it ACTUALLY dropped (count, worst, recent
            // UI-operation markers with ages) — a lag complaint becomes
            // measurable evidence instead of an adjective.
            "debug.jankStats" -> JankMonitor.statsJson()
            // [T-m12-engine-swap] The strangler switch for the engine-loop
            // migration: ON routes the streaming resume path through the
            // engine chain (M6–M11). Reversible at runtime — the live
            // experiment that retires (or rolls back) the legacy loop.
            "debug.memoryFts" -> {
                if (params.has("enabled")) {
                    val enable = params.optBoolean("enabled", true)
                    com.openminis.app.memory.MemorySearchPrefs.setUseFts(enable)
                }
                val selfTest = com.openminis.app.memory.FtsMemoryIndex.selfTest()
                JSONObject()
                    .put("fts", com.openminis.app.memory.MemorySearchPrefs.useFts())
                    .put("docs", selfTest["docs"])
                    .put("engine", selfTest["engine"])
                    .put("lastIndexError", selfTest["lastIndexError"] ?: JSONObject.NULL)
                    .put("hint", "selfTest reports the live engine; enabled:N reverts to the server")
            }
            "debug.engineSwap" -> {
                // [T-engine-shadow-sessions] Two modes: global flag (no
                // sessionId) or ONE shadow session (sessionId + enabled).
                // Shadow mode routes exactly that session through the
                // engine chain while the global flag stays untouched —
                // the user's live test protocol: one conversation on the
                // new engine, monitored from a legacy conversation.
                val sessionId = params.optString("sessionId", "").trim()
                val enable = params.optBoolean("enabled", false)
                if (sessionId.isNotEmpty()) {
                    com.openminis.app.tools.EngineSwapPrefs.setSessionOverride(sessionId, enable)
                    JSONObject()
                        .put("mode", "session")
                        .put("sessionId", sessionId)
                        .put("overridden", com.openminis.app.tools.EngineSwapPrefs.isSessionOverridden(sessionId))
                        .put("globalEnabled", com.openminis.app.tools.EngineSwapPrefs.isEnabled())
                        .put("hint", "per-session shadow routing; takes effect next turn in that session")
                } else {
                    com.openminis.app.tools.EngineSwapPrefs.setEnabled(enable)
                    JSONObject()
                        .put("enabled", com.openminis.app.tools.EngineSwapPrefs.isEnabled())
                        .put("hint", "resume-path engine chain; takes effect next stream turn")
                }
            }
            // [T-device-load-awareness] Cached snapshot by default now:
            // the reviewer polls this every cycle and each force=true walk
            // re-read /proc battery/thermal/mem for the same answer.
            // [W1-debug-day] Pass {"force": true} explicitly for a fresh read.
            "debug.deviceState" -> {
                val snap = com.openminis.app.diagnostics.DeviceLoadMonitor.snapshot(
                    context,
                    force = params.optBoolean("force", false),
                )
                buildString {
                    append("{\"topZoneC\":").append(snap.topZoneC)
                    append(",\"hot\":").append(snap.hot)
                    append(",\"warm\":").append(snap.warm)
                    snap.batteryPct?.let { append(",\"batteryPct\":").append(it) }
                    snap.charging?.let { append(",\"charging\":").append(it) }
                    append(",\"activeSessions\":").append(snap.activeSessions)
                    append(",\"promptLine\":\"")
                    append(
                        com.openminis.app.diagnostics.DeviceLoadMonitor.describe(snap)
                            .replace("\"", "'").replace("\n", " "),
                    )
                    append("\"}")
                }
            }
            "debug.jankReset" -> { JankMonitor.resetWindow(); JSONObject().put("reset", true) }
            // [T-gc-churn] Allocation-rate probe. The 19.10 logcat showed 70-140MB
            // freed every ~1.5s with a flat post-GC heap, which reads as churn,
            // but no log line can prove churn vs a bounded leak. This returns the
            // live allocation RATE plus the live set, so repeated calls during a
            // long session separate the two: a leak grows liveSetMB, churn does not.
            "debug.alloc.measure" -> {
                val interval = params.optLong("intervalMs", 3000L)
                AllocProbe.measure(interval)
            }
            "debug.alloc.snapshot" -> AllocProbe.snapshot()
            "debug.agentTrace" -> handleAgentTrace(params)
            "debug.agentBoard" -> handleAgentBoard(params)
            "debug.fetch" -> handleFetch(params)
            "debug.shellExecute" -> handleShellExecute(params)
            "debug.update.check" -> handleUpdateCheck()
            "debug.update.download" -> handleUpdateDownload(params)
            "debug.update.install" -> handleUpdateInstall(params)
            "debug.permissions.list" -> handlePermissionsList()

            // UI introspection (Layer A parity with iOS)
            "debug.viewTree" -> handleViewTree(params)
            "debug.search" -> handleSearch(params)
            "debug.inspect" -> handleInspect(params)
            "debug.highlight" -> handleHighlight(params)
            "debug.writeFile" -> handleWriteFile(params)
            "debug.screenshot.capture" -> handleScreenshotCapture(params)
            "debug.screenshot.list" -> DebugScreenshotRing.listJson()
            "debug.screenshot.get" -> handleScreenshotGet(params)
            "debug.screenshot.clear" -> JSONObject().put("cleared", DebugScreenshotRing.clearAll())

            // Browser
            "debug.browser.listTabs" -> BrowserDebugMethods.listTabs(context)
            "debug.browser.pageInfo" -> BrowserDebugMethods.pageInfo(context, params)
            "debug.browser.executeJS" -> BrowserDebugMethods.executeJS(context, params)
            "debug.browser.getReadable" -> BrowserDebugMethods.getReadable(context, params)
            "debug.browser.getText" -> BrowserDebugMethods.getText(context, params)
            "debug.browser.screenshot" -> BrowserDebugMethods.screenshot(context, params)

            // Provider (read)
            "provider.types" -> ProviderDebugMethods.types()
            "provider.instances.list" -> ProviderDebugMethods.instancesList(context, params)
            "provider.models.list" -> ProviderDebugMethods.modelsList(context, params)
            "provider.groups.list" -> ProviderDebugMethods.groupsList(context, params)
            "provider.export" -> ProviderDebugMethods.export(context, params)
            "provider.import" -> ProviderDebugMethods.import(context, params)

            // Provider (mutate)
            "provider.instances.create" -> ProviderMutationMethods.instancesCreate(context, params)
            "provider.instances.update" -> ProviderMutationMethods.instancesUpdate(context, params)
            "provider.instances.delete" -> ProviderMutationMethods.instancesDelete(context, params)
            "provider.instances.test" -> ProviderMutationMethods.instancesTest(context, params)
            "provider.models.add" -> ProviderMutationMethods.modelsAdd(context, params)
            "provider.models.update" -> ProviderMutationMethods.modelsUpdate(context, params)
            "provider.models.delete" -> ProviderMutationMethods.modelsDelete(context, params)
            "provider.models.refresh" -> ProviderMutationMethods.modelsRefresh(context, params)
            "provider.models.setAgentLoop" -> ProviderMutationMethods.modelsSetAgentLoop(context, params)
            "provider.groups.create" -> ProviderMutationMethods.groupsCreate(context, params)
            "provider.groups.update" -> ProviderMutationMethods.groupsUpdate(context, params)
            "provider.groups.delete" -> ProviderMutationMethods.groupsDelete(context, params)
            "provider.groups.setDefault" -> ProviderMutationMethods.groupsSetDefault(context, params)
            "provider.groups.setAgentLoop" -> ProviderMutationMethods.groupsSetAgentLoop(context, params)

            // Chat (read)
            "chat.sessions.list" -> ChatDebugMethods.sessionsList(context, params)
            "chat.sessions.get" -> ChatDebugMethods.sessionsGet(context, params)
            "chat.sessions.usage" -> ChatDebugMethods.sessionsUsage(context, params)
            "chat.messages.list" -> ChatDebugMethods.messagesList(context, params)
            "chat.models.list" -> ChatDebugMethods.modelsList(context, params)

            // Chat (mutate)
            "chat.prompt" -> ChatMutationMethods.prompt(context, params)
            "chat.uiPrompt" -> ChatMutationMethods.uiPrompt(context, params)
            "chat.retry" -> ChatMutationMethods.retry(context, params)
            "chat.rerunFromToolBlock" -> ChatMutationMethods.rerunFromToolBlock(context, params)
            "chat.session.status" -> ChatMutationMethods.status(context, params)
            "chat.session.cancel" -> ChatMutationMethods.cancel(context, params)
            "chat.session.selectModel" -> ChatMutationMethods.selectModel(context, params)
            "chat.session.delete" -> ChatMutationMethods.delete(context, params)

            // Chat compact (mirrors iOS chat.compact.* namespace).
            "chat.compact.before" -> ChatMutationMethods.compactBefore(context, params)
            "chat.compact.markers.list" -> ChatMutationMethods.compactMarkersList(context, params)
            "chat.compact.revert" -> ChatMutationMethods.compactRevert(context, params)
            "chat.session.rescue" -> ChatMutationMethods.sessionRescue(context, params)

            // [T-deleted-archive-rpc] Archive of rows removed by retry/edit.
            "chat.deleted.list" -> DeletedMessagesMethods.list(context, params)
            "chat.deleted.restore" -> DeletedMessagesMethods.restore(context, params)
            // [T-mutation-journal] Always-on record of destructive DB operations.
            "chat.journal.read" -> MutationJournalMethods.read(context, params)
            // [T-network-journal] Always-on record of transient network failures
            // WITH their context (concurrent streams, screen state, connectivity)
            // and the retry outcome — the file that answers "why did the session
            // stop with a network error".
            "chat.network.journal" -> MutationJournalMethods.readNetwork(context, params)

            // Debug-only: direct CLI / offload-handler invocation (T344).
            // Registered solely on DEBUG builds so release APKs cannot expose it.
            "debug.shizuku.exec" -> {
                if (!BuildConfig.DEBUG) {
                    throw RPCException(-32601, "Method not found: $method. Call 'rpc.discover' to list available methods.")
                }
                handleShizukuExec(params)
            }
            "debug.modelUse.exec" -> {
                if (!BuildConfig.DEBUG) {
                    throw RPCException(-32601, "Method not found: $method. Call 'rpc.discover' to list available methods.")
                }
                handleModelUseExec(params)
            }
            // [T-android-sessions-cli-full] DEBUG-only invocation of the
            // SessionsOffloadHandler — parallels debug.modelUse.exec so test
            // harnesses can verify minis-sessions-cli (list / search /
            // messages, incl. --full) end-to-end without an in-shell prompt.
            "debug.sessions.exec" -> {
                if (!BuildConfig.DEBUG) {
                    throw RPCException(-32601, "Method not found: $method. Call 'rpc.discover' to list available methods.")
                }
                handleSessionsExec(params)
            }
            // [T-minis-config-provider-add] DEBUG-only invocation of the
            // ConfigOffloadHandler — parallels debug.modelUse.exec so test
            // harnesses can exercise minis-config (get / set / set-batch /
            // audit-*) without driving an in-shell prompt. The handler
            // re-uses the production ConfigBridge code path; we override
            // skipConfirmation under the hood via a dedicated arg the
            // production CLI never exposes.
            "debug.minisConfig.exec" -> {
                if (!BuildConfig.DEBUG) {
                    throw RPCException(-32601, "Method not found: $method. Call 'rpc.discover' to list available methods.")
                }
                handleMinisConfigExec(params)
            }

            // Agent Graph methods
            "agent.graph.list" -> handleAgentGraphList(params)
            "agent.graph.get" -> handleAgentGraphGet(params)
            "agent.graph.run" -> handleAgentGraphRun(params)
            "agent.graph.trace" -> handleAgentGraphTrace(params)
            "agent.graph.validate" -> handleAgentGraphValidate(params)
            "agent.graph.preflight" -> handleAgentGraphPreflight(params)
            "agent.graph.seed" -> handleAgentGraphSeed(params)

            else -> throw RPCException(-32601, "Method not found: $method. Call 'rpc.discover' to list available methods.")
        }
    }

    // ── App Info ─────────────────────────────────────────────────────────────

    /**
     * [T-native-crash-selftest] Runs the native crash capture path and
     * returns the report it wrote.
     *
     * The native crash reports were unreadable: the unwinder stopped at the
     * signal trampoline, so every one of them contained a single frame
     * pointing into the crash handler itself. Fixing that is only worth
     * anything if the result is seen to work, and crashing the app on
     * purpose to find out would kill the session in progress. The native
     * side builds a synthetic faulting context instead, so this produces a
     * real report with a real frame chain without killing anything.
     */
    private fun handleCrashSelfTest(): JSONObject {
        val logsDir = java.io.File(context.filesDir, "logs")
        if (!logsDir.exists()) logsDir.mkdirs()
        val report = com.openminis.app.crash.NativeCrashHandler.selfTest(logsDir)
            ?: return JSONObject().apply {
                put("ok", false)
                put("error", "the native crash handler is not installed")
            }
        return JSONObject().apply {
            put("ok", true)
            put("path", report.absolutePath)
            put("sizeBytes", report.length())
            put("content", runCatching { report.readText() }.getOrDefault(""))
        }
    }

    private fun handleAppInfo(): JSONObject {
        val filesDir = context.filesDir
        return JSONObject().apply {
            // Build provenance — [T-build-tracking] so the agent knows which
            // tree/commit/branch it runs on without manual investigation.
            put("versionCode", BuildConfig.VERSION_CODE)
            put("versionName", BuildConfig.VERSION_NAME)
            put("gitSha", BuildConfig.GIT_SHA)
            put("gitBranch", BuildConfig.GIT_BRANCH)
            put("ciRunId", BuildConfig.CI_RUN_ID)
            put("buildDate", BuildConfig.BUILD_DATE)
            put("isDebugBuild", BuildConfig.DEBUG)

            put("platform", "android")
            put("sdkVersion", Build.VERSION.SDK_INT)
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("androidVersion", Build.VERSION.RELEASE)
            put("prootBooted", PRootKernel.isBooted)
            put("filesDir", filesDir.absolutePath)
            put("logFiles", AppLogger.listLogFiles().size)
            put("totalLogSize", AppLogger.totalSize())
            put("diskUsage", diskUsageCached(filesDir))
            // [T-android-leak-measure] Resource-lifecycle counters.
            //
            // EC-1, EC-2 and SE-1 all produced orphans that nothing could
            // see. These three numbers are the check: after background tasks
            // and sessions are done they must all be zero, and a non-zero
            // value names the caller in liveShellSessionIds.
            put("shellLeaks", JSONObject().apply {
                put("liveShells", runCatching { com.openminis.app.sandbox.ExecutionCoordinator.liveShellCount() }.getOrDefault(-1))
                put("liveShellSessions", runCatching { com.openminis.app.sandbox.ExecutionCoordinator.liveShellSessionIds() }.getOrDefault(emptyList<String>()))
                put("liveShellReaderThreads", runCatching { com.openminis.app.sandbox.ExecutionCoordinator.liveReaderThreadCount() }.getOrDefault(-1))
                put("liveShellExecuteProcesses", 0) // [W0-dead-weight] process-per-command executor removed
            })
            // [T-perf-resource-monitor-split] What the resource sampler is
            // actually doing. The memory half calls Debug.getMemoryInfo(),
            // which walks /proc for every process on the device, so its cost
            // and frequency have to be visible to be judged.
            put("resourceMonitor", JSONObject().apply {
                val m = com.openminis.app.ui.chat.SystemResourceMonitor.lastInstance
                if (m == null) {
                    put("active", false)
                } else {
                    put("active", true)
                    put("cpuSampleCount", m.cpuSampleCount)
                    put("memorySampleCount", m.memorySampleCount)
                    put("lastCpuSampleMs", m.lastCpuSampleMs)
                    put("lastMemorySampleMs", m.lastMemorySampleMs)
                    put("memorySampleEveryTicks", com.openminis.app.ui.chat.SystemResourceMonitor.MEMORY_SAMPLE_EVERY)
                }
            })
            // [T-hangdetector-threshold-vs-heartbeat] The hang detector's own
            // state, so its behaviour can be watched instead of inferred from
            // logcat.
            //
            // The counter is the thing that trips the two circuit breakers -
            // at 2 the streaming markdown degrades to plain text, at 3 the app
            // opens on home instead of the chosen session. It used to be
            // invisible from here, and it grew to 35 while every one of those
            // "hangs" was a false positive caused by the heartbeat interval
            // being longer than the detection threshold.
            //
            // stallLogBytes is here for the same reason: a detector that fires
            // every second wrote 9MB of stack traces a day, and the size of
            // that file is the cheapest proof of whether it is still firing.
            put("hangDetector", JSONObject().apply {
                put(
                    "hangCount",
                    runCatching {
                        com.openminis.app.diagnostics.HangDetector.currentHangCount(context)
                    }.getOrDefault(-1),
                )
                put(
                    "lastHangAtMs",
                    runCatching {
                        context.getSharedPreferences(
                            "hang_detector_prefs",
                            android.content.Context.MODE_PRIVATE,
                        ).getLong("last_hang_at_ms", 0L)
                    }.getOrDefault(0L),
                )
                put(
                    "stallLogBytes",
                    runCatching {
                        val logs = java.io.File(context.filesDir, "logs")
                        // SafeDir, not File.listFiles: the platform listing
                        // aborts the process on a file name with a character
                        // outside the BMP, and the source guard test enforces
                        // that here. The call stays on one line because the
                        // guard's pattern looks for "SafeDir" immediately
                        // before ".listFiles".
                        val stallFiles = com.openminis.app.util.SafeDir.listFiles(logs) { f ->
                            f.name.startsWith("stall-")
                        }
                        stallFiles?.sumOf { it.length() } ?: 0L
                    }.getOrDefault(-1L),
                )
            })
        }
    }

    /**
     * Bounded recursive size of [dir].
     *
     * [T-android-debugserver-dirsize] The previous version was
     * `SafeDir.walk(dir).filter { it.isFile }.sumOf { it.length() }` with no
     * depth limit, no entry limit and no cancellation. Under filesDir that
     * includes minis-global, which holds the shared folder with the whole
     * source tree and every bundle built so far - so a single debug.appInfo
     * call stat'ed hundreds of thousands of files and never answered (it was
     * observed to run past 60 s, inside runBlocking, holding a dispatcher
     * thread for the whole time).
     *
     * Returns the size together with a flag saying whether the walk hit a
     * cap, so the caller can report a partial number as partial.
     */
    // ── [W1-debug-day] appInfo is the FIRST RPC every reviewer run makes;
    // its diskUsage block walked up to ~45k files per call. 30s TTL cache —
    // mirror of DeviceLoadMonitor's cadence. Pass {"force": true} — no:
    // appInfo takes no params by contract; a fresh read happens every 30s.
    @Volatile
    private var diskUsageCache: JSONObject? = null
    @Volatile
    private var diskUsageCacheAtMs: Long = 0L

    private fun diskUsageCached(filesDir: File): JSONObject {
        val now = System.currentTimeMillis()
        val cached = diskUsageCache
        if (cached != null && now - diskUsageCacheAtMs < 30_000L) return cached
        val obj = JSONObject().apply {
            // [T-android-debugserver-dirsize] The sessions and global
            // trees are measured on their own below, so they are skipped
            // here: the previous version walked filesDir and then walked
            // minis-global a SECOND time, paying for every file twice.
            val sessionsDir = File(filesDir, "minis-sessions")
            val globalDir = File(filesDir, "minis-global")
            val (filesSize, filesTrunc, filesEntries) =
                dirSize(filesDir, skipSubtrees = setOf(sessionsDir, globalDir))
            val (sessionsSize, sessionsTrunc, sessionsEntries) = dirSize(sessionsDir)
            val (globalSize, globalTrunc, globalEntries) = dirSize(globalDir)
            put("filesDirExclSubtrees", filesSize)
            put("sessions", sessionsSize)
            put("global", globalSize)
            // A truncated number is worse than no number: without this
            // flag a capped walk is indistinguishable from a complete one.
            put("truncated", filesTrunc || sessionsTrunc || globalTrunc)
            put("maxDepth", MAX_WALK_DEPTH)
            put("maxEntries", MAX_WALK_ENTRIES)
            // How much was actually visited. Without it a capped walk could
            // only be recognised by the boolean, not sized against the cap.
            put("entriesVisited", filesEntries + sessionsEntries + globalEntries)
        }
        diskUsageCache = obj
        diskUsageCacheAtMs = now
        return obj
    }

    private fun dirSize(dir: File, skipSubtrees: Set<File> = emptySet()): Triple<Long, Boolean, Int> {
        if (!dir.exists()) return Triple(0L, false, 0)
        if (!dir.isDirectory) {
            return Triple(if (dir.isFile) dir.length() else 0L, false, 1)
        }

        val skipPrefixes = skipSubtrees
            .filter { it.exists() }
            .map { it.absolutePath + File.separator }

        var total = 0L
        var seen = 0
        val entries = SafeDir.walk(dir, MAX_WALK_DEPTH)
            .filter { f -> skipPrefixes.none { p -> f.absolutePath.startsWith(p) } }
            // +1 so hitting the cap exactly is still detectable.
            .take(MAX_WALK_ENTRIES + 1)

        for (f in entries) {
            if (seen >= MAX_WALK_ENTRIES) return Triple(total, true, seen)
            if (f.isFile) total += f.length()
            seen++
        }
        return Triple(total, false, seen)
    }

    // ── Install history [T-build-tracking] ────────────────────────────────

    private fun handleInstallHistory(): JSONObject {
        val history = com.openminis.app.data.InstallHistory.read(context)
        return JSONObject().apply {
            put("count", history.length())
            put("current", JSONObject().apply {
                put("versionCode", BuildConfig.VERSION_CODE)
                put("versionName", BuildConfig.VERSION_NAME)
                put("gitSha", BuildConfig.GIT_SHA)
                put("gitBranch", BuildConfig.GIT_BRANCH)
                put("ciRunId", BuildConfig.CI_RUN_ID)
                put("buildDate", BuildConfig.BUILD_DATE)
                put("isDebugBuild", BuildConfig.DEBUG)
            })
            put("history", history)
        }
    }

    // ── Screenshot ──────────────────────────────────────────────────────────

    private suspend fun handleScreenshot(params: JSONObject): JSONObject {
        val scale = params.optDouble("scale", 1.0).toFloat()

        val activity = currentActivity?.get()
            ?: throw RPCException(-32000, "No active Activity for screenshot")

        val bitmap = withContext(Dispatchers.Main) {
            captureActivityScreenshot(activity, scale)
        }

        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
        bitmap.recycle()
        val pngBytes = baos.toByteArray()
        val base64 = android.util.Base64.encodeToString(pngBytes, android.util.Base64.NO_WRAP)

        return JSONObject().apply {
            put("base64", base64)
            put("size", pngBytes.size)
            put("encoding", "png")
        }
    }

    private suspend fun captureActivityScreenshot(activity: Activity, scale: Float): Bitmap =
        suspendCancellableCoroutine { cont ->
            val rootView = activity.window.decorView.rootView
            // Use PixelCopy for accurate capture on API 26+
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val width = (rootView.width * scale).toInt().coerceAtLeast(1)
                val height = (rootView.height * scale).toInt().coerceAtLeast(1)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                android.view.PixelCopy.request(
                    activity.window, bitmap,
                    { result ->
                        if (result == android.view.PixelCopy.SUCCESS) {
                            cont.resume(bitmap)
                        } else {
                            // Fallback to canvas draw
                            cont.resume(canvasCapture(rootView, scale))
                        }
                    },
                    Handler(Looper.getMainLooper()),
                )
            } else {
                cont.resume(canvasCapture(rootView, scale))
            }
        }

    private fun canvasCapture(view: android.view.View, scale: Float): Bitmap {
        val width = (view.width * scale).toInt().coerceAtLeast(1)
        val height = (view.height * scale).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        if (scale != 1f) canvas.scale(scale, scale)
        view.draw(canvas)
        return bitmap
    }

    // ── File System ─────────────────────────────────────────────────────────

    private fun handleLS(params: JSONObject): Any {
        val path = params.optString("path", "/")
        if (path.contains("..")) throw RPCException(-32602, "Invalid path: '..' not allowed")

        val recursive = params.optBoolean("recursive", false)
        val maxDepth = params.optInt("maxDepth", 3)

        val hostFile = PRootKernel.resolveHostPath(path)
            ?: throw RPCException(-32602, "Cannot resolve path: $path")

        if (!hostFile.isDirectory) throw RPCException(-32602, "Not a directory: $path")

        return if (recursive) {
            listRecursive(hostFile, path, maxDepth, 0)
        } else {
            listFlat(hostFile)
        }
    }

    /**
     * [diag] Raw list of a host-filesystem directory, bypassing the PRoot
     * bindMounts/rootfs resolver. Constrained to filesDir to avoid poking
     * at arbitrary paths. Use `minis-sessions` (default) to enumerate every
     * session's attachments/workspace/... directories and find files that
     * were written into a session we no longer have mounted.
     */
    private fun handleRawLS(params: JSONObject): Any {
        val subPath = params.optString("path", "minis-sessions")
        if (subPath.contains("..")) throw RPCException(-32602, "Invalid path: '..' not allowed")
        val recursive = params.optBoolean("recursive", true)
        val maxDepth = params.optInt("maxDepth", 4)

        val base = context.filesDir
        val target = if (subPath.isEmpty() || subPath == "/") base else File(base, subPath)
        if (!target.exists()) throw RPCException(-32602, "Not found: ${target.absolutePath}")
        if (!target.isDirectory) throw RPCException(-32602, "Not a directory: ${target.absolutePath}")

        val root = JSONObject()
        root.put("root", target.absolutePath)
        root.put("entries",
            if (recursive) listRecursive(target, target.absolutePath, maxDepth, 0)
            else listFlat(target)
        )
        return root
    }

    private fun listFlat(dir: File): JSONArray {
        val files = SafeDir.listFiles(dir) ?: return JSONArray()
        val array = JSONArray()
        for (file in files.sortedBy { it.name }) {
            array.put(JSONObject().apply {
                put("name", file.name)
                put("type", if (file.isDirectory) "directory" else "file")
                put("size", file.length())
                put("modified", file.lastModified())
            })
        }
        return array
    }

    private fun listRecursive(dir: File, virtualPath: String, maxDepth: Int, depth: Int): JSONArray {
        val array = JSONArray()
        val files = SafeDir.listFiles(dir)?.sortedBy { it.name } ?: return array
        for (file in files) {
            val childPath = if (virtualPath == "/") "/${file.name}" else "$virtualPath/${file.name}"
            val entry = JSONObject().apply {
                put("name", file.name)
                put("path", childPath)
                put("type", if (file.isDirectory) "directory" else "file")
                put("size", file.length())
                put("modified", file.lastModified())
            }
            if (file.isDirectory && depth < maxDepth) {
                entry.put("children", listRecursive(file, childPath, maxDepth, depth + 1))
            }
            array.put(entry)
        }
        return array
    }

    private fun handleReadFile(params: JSONObject): JSONObject {
        val path = params.optString("path")
        if (path.isEmpty()) throw RPCException(-32602, "Invalid params: 'path' is required")
        if (path.contains("..")) throw RPCException(-32602, "Invalid path: '..' not allowed")

        val hostFile = PRootKernel.resolveHostPath(path)
            ?: throw RPCException(-32602, "Cannot resolve path: $path")

        if (!hostFile.exists()) throw RPCException(-32602, "File not found: $path")

        val fileSize = hostFile.length()
        val offset = params.optLong("offset", 0)
        val limit = params.optInt("limit", 524_288)
        val forceBase64 = params.optBoolean("base64", false)

        val bytes = hostFile.inputStream().use { stream ->
            if (offset > 0) stream.skip(offset)
            stream.readNBytes(limit)
        }

        val isText = !forceBase64 && bytes.all {
            it in 0x09..0x0D || it in 0x20..0x7E || it.toInt() and 0xFF > 0x7F
        }

        return JSONObject().apply {
            put("size", fileSize)
            if (isText) {
                put("content", String(bytes, Charsets.UTF_8))
                put("encoding", "utf8")
            } else {
                put("content", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
                put("encoding", "base64")
            }
            put("bytesRead", bytes.size)
            if (offset + bytes.size < fileSize) put("truncated", true)
        }
    }

    // ── Logging ──────────────────────────────────────────────────────────────

    private fun handleLogsList(): JSONObject {
        val files = AppLogger.listLogFiles()
        val array = JSONArray()
        for (file in files) {
            array.put(JSONObject().apply {
                put("name", file.name)
                put("size", file.length())
                put("modified", file.lastModified())
            })
        }
        return JSONObject().apply {
            put("totalSize", AppLogger.totalSize())
            put("files", array)
        }
    }

    private fun handleLogsRead(params: JSONObject): JSONObject {
        val name = params.optString("name")
        if (name.isEmpty()) throw RPCException(-32602, "Invalid params: 'name' is required")
        if (name.contains("/") || name.contains("..")) {
            throw RPCException(-32602, "Invalid params: 'name' must be a filename")
        }

        val content = AppLogger.readLog(name)
            ?: throw RPCException(-32602, "Log file not found: $name")

        val offset = params.optInt("offset", 0).coerceAtLeast(0)
        val limit = params.optInt("limit", 524_288).coerceAtLeast(0)
        // [T-debug-rpc-clamp] Night wave-2 F1: a negative offset/limit used
        // to reach String.substring unclamped → uncaught
        // StringIndexOutOfBoundsException → an RPC 500 with no diagnosis.
        // Negative inputs are client mistakes; they clamp to an empty
        // window with an honest "size" in the envelope, not a crash.
        val sliced = content.substring(
            offset.coerceAtMost(content.length),
            (offset + limit).coerceAtMost(content.length),
        )

        return JSONObject().apply {
            put("name", name)
            put("size", content.length)
            put("content", sliced)
            put("bytesRead", sliced.length)
            if (sliced.length < content.length - offset) put("truncated", true)
        }
    }

    // ── Touch & Input Simulation ────────────────────────────────────────────

    private suspend fun handleTap(params: JSONObject): JSONObject {
        val x = params.optDouble("x", -1.0).toFloat()
        val y = params.optDouble("y", -1.0).toFloat()
        if (x < 0 || y < 0) throw RPCException(-32602, "Invalid params: 'x' and 'y' are required")

        val activity = currentActivity?.get()
            ?: throw RPCException(-32000, "No active Activity")

        withContext(Dispatchers.Main) {
            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
            down.source = InputDevice.SOURCE_TOUCHSCREEN
            activity.dispatchTouchEvent(down)
            down.recycle()

            val up = MotionEvent.obtain(downTime, downTime + 50, MotionEvent.ACTION_UP, x, y, 0)
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            activity.dispatchTouchEvent(up)
            up.recycle()
        }

        return JSONObject().apply {
            put("ok", true)
            put("point", JSONObject().put("x", x).put("y", y))
        }
    }

    private suspend fun handleScroll(params: JSONObject): JSONObject {
        val x = params.optDouble("x", -1.0).toFloat()
        val y = params.optDouble("y", -1.0).toFloat()
        val deltaX = params.optDouble("deltaX", 0.0).toFloat()
        val deltaY = params.optDouble("deltaY", 0.0).toFloat()

        if (x < 0 || y < 0) throw RPCException(-32602, "Invalid params: 'x' and 'y' are required")
        if (deltaX == 0f && deltaY == 0f) throw RPCException(-32602, "At least one of deltaX/deltaY must be non-zero")

        val activity = currentActivity?.get()
            ?: throw RPCException(-32000, "No active Activity")

        withContext(Dispatchers.Main) {
            val downTime = SystemClock.uptimeMillis()
            val steps = 10
            val stepDuration = 16L // ~60fps

            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
            down.source = InputDevice.SOURCE_TOUCHSCREEN
            activity.dispatchTouchEvent(down)
            down.recycle()

            for (i in 1..steps) {
                val frac = i.toFloat() / steps
                val moveX = x + deltaX * frac
                val moveY = y + deltaY * frac
                val move = MotionEvent.obtain(downTime, downTime + i * stepDuration, MotionEvent.ACTION_MOVE, moveX, moveY, 0)
                move.source = InputDevice.SOURCE_TOUCHSCREEN
                activity.dispatchTouchEvent(move)
                move.recycle()
            }

            val up = MotionEvent.obtain(downTime, downTime + (steps + 1) * stepDuration, MotionEvent.ACTION_UP, x + deltaX, y + deltaY, 0)
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            activity.dispatchTouchEvent(up)
            up.recycle()
        }

        return JSONObject().apply {
            put("ok", true)
            put("start", JSONObject().put("x", x).put("y", y))
            put("delta", JSONObject().put("x", deltaX).put("y", deltaY))
        }
    }

    private suspend fun handleInputText(params: JSONObject): JSONObject {
        val text = params.optString("text")
        if (text.isEmpty()) throw RPCException(-32602, "Invalid params: 'text' is required")

        val activity = currentActivity?.get()
            ?: throw RPCException(-32000, "No active Activity")

        // [T-debug-inputtext-mainthread] Instrumentation.sendStringSync throws
        // "This method can not be called from the main application thread" —
        // it BLOCKS waiting for the injected key events to be processed by the
        // main thread, so it must be dispatched off-main. Note it maps chars
        // through KeyCharacterMap, so only ASCII-typable text lands; CJK input
        // needs the IME path and is out of scope for this harness hook.
        withContext(Dispatchers.IO) {
            val instrumentation = android.app.Instrumentation()
            instrumentation.sendStringSync(text)
        }

        return JSONObject().apply {
            put("ok", true)
            put("length", text.length)
        }
    }

    // ── LLM Request Tracking ──────────────────────────────────────────────

    private fun handleLLMRequests(params: JSONObject): JSONObject {
        // [T-debug-rpc-clamp] Night wave-2 F2/F3: `last` now accepts BOTH
        // shapes the two aliases documented — an int (count) and a boolean
        // (true = the single most recent). Previously this handler coerced
        // `last:true` to fallback -1 (full log) while handleAgentTrace
        // coerced `last:5` to onlyLast (one trace) — the same key meant
        // different things on different methods.
        val last: Int? = when {
            params.has("last") && !params.isNull("last") -> {
                val raw = params.opt("last")
                when (raw) {
                    is Boolean -> if (raw) 1 else null
                    else -> params.optInt("last", -1).takeIf { it > 0 }
                }
            }
            else -> null
        }
        val raw = LLMRequestLog.toJSON(last)
        if (!params.optBoolean("formatted", false)) return raw
        return JSONObject().apply {
            put("count", raw.optInt("count", 0))
            put("text", formatLLMRequestsText(raw))
        }
    }

    private fun formatLLMRequestsText(raw: JSONObject): String {
        val arr = raw.optJSONArray("requests") ?: return ""
        val sb = StringBuilder()
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            val provider = e.optString("provider")
            val timestamp = e.optLong("timestamp", 0)
            val durMs = e.optLong("durationMs", 0)
            val status = e.optInt("responseStatusCode", 0)
            val usage = e.optJSONObject("usage")
            val usageStr = if (usage != null) {
                buildString {
                    append("in:").append(usage.optInt("inputTokens", usage.optInt("input_tokens", 0)))
                    append(" out:").append(usage.optInt("outputTokens", usage.optInt("output_tokens", 0)))
                    val cr = usage.optInt("cacheReadTokens", usage.optInt("cache_read_tokens", 0))
                    if (cr > 0) append(" cache_read:").append(cr)
                }
            } else ""
            sb.append("// --- #").append(i + 1).append(' ')
                .append(provider).append(' ')
                .append(if (timestamp > 0) ts.format(java.util.Date(timestamp)) else "")
                .append(' ').append(durMs).append("ms")
                .append(" HTTP ").append(status)
                .append(if (usageStr.isNotEmpty()) " | $usageStr" else "")
                .append(" ---\n")
            sb.append("// ").append(e.optString("requestMethod"))
                .append(' ').append(e.optString("requestURL")).append('\n')
            val body = e.opt("requestBody")
            if (body != null) sb.append(body.toString()).append('\n')
            val resp = e.optString("responseBody", "")
            if (resp.isNotEmpty()) {
                sb.append("// --- Response (").append(resp.length).append(" chars) ---\n")
                sb.append(resp).append('\n')
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    /**
     * Aggregate "agent trace" view — alias for `debug.llmRequests` exposed
     * under the iOS-compatible name. `last=true` returns just the most recent
     * trace object instead of an array (mirrors iOS docs).
     */
    private fun handleAgentTrace(params: JSONObject): JSONObject {
        // [T-debug-rpc-clamp] Night wave-2 F2/F3 (the mirror side): a
        // NUMERIC `last` on this alias used to coerce non-zero→true and
        // silently return ONE trace, discarding the requested count.
        // Unify: int N = the last N traces; boolean true = 1; anything
        // else = all.
        val raw = params.opt("last")
        val onlyLast: Boolean = when (raw) {
            is Boolean -> raw
            is Int -> raw == 1
            is Long -> raw == 1L
            else -> false
        }
        val count: Int? = when (raw) {
            is Int -> raw.takeIf { it > 0 }
            is Long -> raw.toInt().takeIf { it > 0 }
            else -> if (onlyLast) 1 else null
        }
        if (onlyLast || count != null) {
            val n = count ?: 1
            val tail = LLMRequestLog.getLast(n)
            if (tail.isEmpty()) return JSONObject().put("traces", org.json.JSONArray())
            // Reuse the same JSON shape `debug.llmRequests` produces so callers
            // get a consistent envelope (the underlying Entry → JSON mapping
            // lives in LLMRequestLog).
            val full = LLMRequestLog.toJSON(n)
            val arr = full.optJSONArray("requests")
            // n == 1 → the iOS-compatible single-trace object; n > 1 → the
            // array envelope (same shape as the no-`last` path).
            return if (n == 1) {
                arr?.optJSONObject(0) ?: JSONObject().put("traces", org.json.JSONArray())
            } else {
                JSONObject().put("traces", arr ?: org.json.JSONArray())
            }
        }
        val full = LLMRequestLog.toJSON(null)
        return JSONObject().put("traces", full.optJSONArray("requests") ?: org.json.JSONArray())
    }

    private fun handleLogsSetEnabled(params: JSONObject): JSONObject {
        if (!params.has("enabled")) throw RPCException(-32602, "Missing 'enabled' param")
        val enabled = params.optBoolean("enabled", false)
        AppLogger.setEnabled(context, enabled)
        return JSONObject().put("enabled", AppLogger.isEnabled(context))
    }

    /**
     * [T-agent-board-rpc] Live read of the subagent task board.
     *
     * The spawning chat (and the agent that spawned a worker) must be able
     * to see "my workers are RUNNING, one FAILED with reason X" DURING the
     * turn - not only when (or never, if the worker died silently) the
     * final result arrives. This is the read-only companion to
     * AgentBoardRecorder's writes; rows come from agent_tasks the recorder
     * already maintains, so no new state is introduced.
     *
     * Row sources, both from the existing DAO:
     *  - teamId given: tasksForTeam() (newest first, limited);
     *  - no teamId: activeTasks() - live rows across ALL teams. The all-teams
     *    finished history is deliberately not served here: live observation
     *    does not need it, and per-team history is one teamId away.
     */
    private fun handleAgentBoard(params: JSONObject): JSONObject {
        val teamId = params.optString("teamId", "").takeIf { it.isNotEmpty() }
        val raw = params.opt("activeOnly")
        val active = when (raw) {
            is Boolean -> raw
            is Int -> raw != 0
            is Long -> raw != 0L
            else -> true
        }
        val limit = params.optInt("limit", 20).coerceIn(1, 100)
        val dao = com.openminis.app.data.db.ProviderDatabase
            .getInstance(context).agentBoardDao()
        val rows = kotlinx.coroutines.runBlocking {
            when {
                teamId != null && active -> dao.activeTasksForTeam(teamId, limit)
                teamId != null -> dao.tasksForTeam(teamId, limit)
                else -> dao.activeTasks()
            }
        }
        val statuses = org.json.JSONObject()
        for (t in rows) statuses.put(t.status, statuses.optInt(t.status) + 1)
        val tasks = org.json.JSONArray()
        for (t in rows.take(limit * 3)) {
            tasks.put(org.json.JSONObject().apply {
                put("id", t.id)
                put("teamId", t.teamId)
                put("title", t.title.take(120))
                put("status", t.status)
                put("updatedAt", t.updatedAt)
                t.resultArtifact?.let { put("result", it.take(600)) }
            })
        }
        return JSONObject()
            .put("activeCount", rows.count { it.status in ACTIVE_BOARD_STATUSES })
            .put("statuses", statuses)
            .put("tasks", tasks)
    }

    // ── Response helpers ────────────────────────────────────────────────────

    private fun metaObject(): JSONObject {
        return JSONObject().apply {
            put("app", "MinisApp")
            put("version", BuildConfig.VERSION_NAME)
            put("build", BuildConfig.VERSION_CODE)
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("platform", "android")
        }
    }

    private fun successResponse(result: Any, id: Any?): String {
        return JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", id ?: JSONObject.NULL)
            put("result", result)
            put("_meta", metaObject())
        }.toString()
    }

    fun errorJSON(code: Int, message: String): String {
        return JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", JSONObject.NULL)
            put("error", JSONObject().apply {
                put("code", code)
                put("message", message)
            })
            put("_meta", metaObject())
        }.toString()
    }

    private fun errorResponse(code: Int, message: String, id: Any?): String {
        return JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", id ?: JSONObject.NULL)
            put("error", JSONObject().apply {
                put("code", code)
                put("message", message)
            })
            put("_meta", metaObject())
        }.toString()
    }

    private fun handleFetch(params: JSONObject): JSONObject {
        val url = params.optString("url").ifEmpty { throw RPCException(-32602, "Missing 'url' param") }
        val result = JSONObject()

        // Test 1: DNS
        try {
            val host = java.net.URI(url).host
            val addrs = java.net.InetAddress.getAllByName(host)
            result.put("dns", addrs.joinToString(", ") { it.hostAddress })
        } catch (e: Exception) {
            result.put("dns_error", "${e.javaClass.simpleName}: ${e.message}")
        }

        // Test 2: HttpURLConnection
        try {
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.requestMethod = "GET"
            result.put("httpurlconn_status", conn.responseCode)
            conn.disconnect()
        } catch (e: Exception) {
            result.put("httpurlconn_error", "${e.javaClass.simpleName}: ${e.message}")
        }

        // Test 3: OkHttp
        try {
            val client = okhttp3.OkHttpClient.Builder()
                .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val req = okhttp3.Request.Builder().url(url).get().build()
            val resp = client.newCall(req).execute()
            result.put("okhttp_status", resp.code)
            resp.close()
        } catch (e: Exception) {
            result.put("okhttp_error", "${e.javaClass.simpleName}: ${e.message}")
        }

        // Test 4: Proxy info
        try {
            val selector = java.net.ProxySelector.getDefault()
            val proxies = selector.select(java.net.URI(url))
            result.put("proxies", proxies.joinToString(", ") { it.toString() })
        } catch (e: Exception) {
            result.put("proxy_error", e.message)
        }

        return result
    }

    // ── Shell Execute (PRoot sandbox) ────────────────────────────────────────

    /**
     * Run a command inside the PRoot sandbox for the given session and return
     * `{ output, exit_code }`. Mirrors iOS `debug.shellExecute`. Debug-only;
     * meant for integration-test harnesses that need to drive shell tools
     * (`minis-browser-use`, `minis-open`, …) without going through the agent.
     *
     * Params:
     *   command  (string, required) — command line to run under /bin/sh -c.
     *   session  (string)           — session id. Defaults to "debug-rpc" so
     *                                 callers don't accidentally mutate a
     *                                 real chat's shell state.
     *   timeout  (int)              — timeout in seconds. Default 60.
     */
    private suspend fun handleShellExecute(params: JSONObject): JSONObject {
        val command = params.optString("command").ifEmpty {
            throw RPCException(-32602, "Missing 'command' param")
        }
        val session = params.optString("session", "debug-rpc").ifEmpty { "debug-rpc" }
        val timeoutSec = params.optInt("timeout", 60).coerceIn(1, 900)

        // Mirror ChatViewModel's terminal lineCallback: scan raw lines for
        // OSC MinisOpenURL markers before TerminalSanitizer strips them and
        // hand captured URLs to the broker so test harnesses driving
        // `minis-open` via this RPC trigger the same in-app preview flow as
        // real chat shell output.
        val capturedUrls = mutableListOf<String>()
        val result = try {
            ExecutionCoordinator.execute(
                sessionId = session,
                command = command,
                timeout = timeoutSec * 1000L,
                lineCallback = { rawLine ->
                    val (_, urls) = com.openminis.app.terminal.MinisUrlMarker.extract(rawLine)
                    capturedUrls.addAll(urls)
                },
            )
        } catch (e: Exception) {
            throw RPCException(-32000, "Shell execute failed: ${e.message}")
        }
        for (raw in capturedUrls) {
            com.openminis.app.terminal.MinisOpenUrlBroker.offer(raw)
        }
        return JSONObject()
            .put("output", result.output)
            .put("exit_code", result.exitCode)
            .put("session", session)
    }

    // ── Update checker (T33) — exposed only via DebugRPC so the e2e flow can
    // be exercised before the production UI entry point lands.
    private suspend fun handleUpdateCheck(): JSONObject {
        return when (val r = com.openminis.app.data.UpdateChecker.check()) {
            is com.openminis.app.data.UpdateChecker.CheckResult.UpdateAvailable -> JSONObject()
                .put("status", "update_available")
                .put("tag_name", r.tagName)
                .put("version_name", r.versionName)
                .put("release_name", r.releaseName)
                .put("apk_url", r.apkUrl)
                .put("apk_size", r.apkSizeBytes)
                .put("changelog", r.changelog)
            com.openminis.app.data.UpdateChecker.CheckResult.UpToDate ->
                JSONObject().put("status", "up_to_date")
            com.openminis.app.data.UpdateChecker.CheckResult.NoReleaseAvailable ->
                JSONObject().put("status", "no_release")
            is com.openminis.app.data.UpdateChecker.CheckResult.NoApkAsset ->
                JSONObject().put("status", "no_apk_asset").put("tag_name", r.tagName)
            com.openminis.app.data.UpdateChecker.CheckResult.Forbidden ->
                JSONObject().put("status", "forbidden")
            com.openminis.app.data.UpdateChecker.CheckResult.NetworkUnreachable ->
                JSONObject().put("status", "network_unreachable")
            is com.openminis.app.data.UpdateChecker.CheckResult.Error ->
                JSONObject().put("status", "error").put("message", r.message)
        }
    }

    private suspend fun handleUpdateDownload(params: JSONObject): JSONObject {
        val url = params.optString("url").ifEmpty {
            throw RPCException(-32602, "Missing 'url' parameter")
        }
        return when (val r = com.openminis.app.data.UpdateChecker.download(context, url)) {
            is com.openminis.app.data.UpdateChecker.DownloadResult.Success -> JSONObject()
                .put("status", "ok")
                .put("path", r.file.absolutePath)
                .put("size", r.file.length())
            is com.openminis.app.data.UpdateChecker.DownloadResult.Error -> JSONObject()
                .put("status", "error")
                .put("message", r.message)
        }
    }

    private fun handleUpdateInstall(params: JSONObject): JSONObject {
        val path = params.optString("path").ifEmpty {
            throw RPCException(-32602, "Missing 'path' parameter")
        }
        val file = java.io.File(path)
        if (!file.exists()) throw RPCException(-32000, "APK not found: $path")
        val canInstall = com.openminis.app.data.UpdateChecker.canInstall(context)
        return try {
            com.openminis.app.data.UpdateChecker.installApk(context, file)
            JSONObject().put("status", "launched").put("can_install", canInstall)
        } catch (e: Exception) {
            JSONObject()
                .put("status", "error")
                .put("can_install", canInstall)
                .put("message", e.message ?: e.javaClass.simpleName)
        }
    }

    // ── UI introspection (Layer A) ───────────────────────────────────────────

    private suspend fun handleViewTree(params: JSONObject): Any {
        val maxDepth = params.optInt("maxDepth", 50).coerceIn(1, 200)
        val activity = currentActivity?.get()
            ?: throw RPCException(-32000, "No active Activity")
        val trees = DebugInspectorMethods.viewTree(activity, maxDepth)
        return if (trees.length() == 1) trees.get(0) else trees
    }

    private suspend fun handleSearch(params: JSONObject): JSONArray {
        val keyword = params.optString("keyword").ifEmpty {
            throw RPCException(-32602, "Invalid params: 'keyword' is required")
        }
        val scope = params.optString("scope", "all").ifEmpty { "all" }
        val activity = currentActivity?.get()
            ?: throw RPCException(-32000, "No active Activity")
        return DebugInspectorMethods.search(activity, keyword, scope)
    }

    private suspend fun handleInspect(params: JSONObject): JSONObject {
        val address = params.optString("address").ifEmpty {
            throw RPCException(-32602, "Invalid params: 'address' is required")
        }
        val activity = currentActivity?.get()
            ?: throw RPCException(-32000, "No active Activity")
        return DebugInspectorMethods.inspect(activity, address)
            ?: JSONObject().put("error", "Node not found at address $address (call viewTree/search first)")
    }

    private suspend fun handleHighlight(params: JSONObject): JSONObject {
        val address = params.optString("address").ifEmpty {
            throw RPCException(-32602, "Invalid params: 'address' is required")
        }
        val color = params.optString("color", "red").ifEmpty { "red" }
        val duration = params.optDouble("duration", 2.0)
        val activity = currentActivity?.get()
            ?: throw RPCException(-32000, "No active Activity")
        val ok = DebugInspectorMethods.highlight(activity, address, color, duration)
        return JSONObject().put("ok", ok)
    }

    /**
     * Write a file into the proot-mounted Linux namespace. Resolves the
     * Linux path through PRootKernel.resolveHostPath, creates parent dirs,
     * writes the bytes, and best-effort applies the requested mode bits.
     * No fakefs registration is needed — proot reads the host directly,
     * so the guest sees the file the moment it lands on disk.
     */
    private fun handleWriteFile(params: JSONObject): JSONObject {
        val path = params.optString("path").ifEmpty {
            throw RPCException(-32602, "Invalid params: 'path' is required")
        }
        if (path.contains("..")) throw RPCException(-32602, "Invalid path: '..' not allowed")
        if (!params.has("content")) throw RPCException(-32602, "Invalid params: 'content' is required")
        val content = params.optString("content")
        val encoding = params.optString("encoding", "utf8").lowercase().ifEmpty { "utf8" }
        val overwrite = params.optBoolean("overwrite", true)
        val modeStr = params.optString("mode", "0644")

        // Pre-boot fallback: resolveHostPath returns null until proot boots
        // (it lazy-initializes its RootfsManager). Test harnesses commonly
        // want to stage files BEFORE booting, so route through the rootfs
        // dir directly when the kernel isn't ready yet.
        val hostFile = PRootKernel.resolveHostPath(path) ?: run {
            val rootfsDir = com.openminis.app.sandbox.RootfsManager.getInstance(context).rootfsDir
            File(rootfsDir, path.removePrefix("/"))
        }

        if (hostFile.exists() && !overwrite) {
            throw RPCException(-32000, "File exists and overwrite=false: $path")
        }

        val bytes = when (encoding) {
            "utf8" -> content.toByteArray(Charsets.UTF_8)
            "base64" -> try {
                android.util.Base64.decode(content, android.util.Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                throw RPCException(-32602, "Invalid base64 content: ${e.message}")
            }
            else -> throw RPCException(-32602, "Invalid encoding: '$encoding' (must be utf8 or base64)")
        }

        hostFile.parentFile?.mkdirs()
        hostFile.writeBytes(bytes)

        // Best-effort mode application — on most Android filesystems we can
        // only set readable/writable/executable via java.io.File flags.
        runCatching {
            val modeOct = if (modeStr.startsWith("0")) modeStr.toInt(8) else modeStr.toInt(10)
            val ownerExec = (modeOct and 0b001_000_000) != 0
            val ownerWrite = (modeOct and 0b010_000_000) != 0
            val ownerRead = (modeOct and 0b100_000_000) != 0
            hostFile.setReadable(ownerRead, true)
            hostFile.setWritable(ownerWrite, true)
            hostFile.setExecutable(ownerExec, true)
        }

        return JSONObject().apply {
            put("ok", true)
            put("path", path)
            put("hostPath", hostFile.absolutePath)
            put("size", bytes.size)
        }
    }

    private suspend fun handleScreenshotCapture(params: JSONObject): JSONObject {
        val label = params.optString("label", "")
        val scale = params.optDouble("scale", 0.5).toFloat().coerceIn(0.05f, 1.0f)
        val activity = currentActivity?.get()
            ?: throw RPCException(-32000, "No active Activity")
        val entry = DebugScreenshotRing.capture(activity, label, scale)
        return DebugScreenshotRing.summary(entry)
    }

    private fun handleScreenshotGet(params: JSONObject): JSONObject {
        val id = if (params.has("id") && !params.isNull("id")) params.optInt("id") else null
        val entry = DebugScreenshotRing.get(id)
            ?: throw RPCException(-32602, "Screenshot not found${if (id != null) " for id=$id" else " (buffer empty)"}")
        return JSONObject().apply {
            put("id", entry.id)
            put("label", entry.label)
            put("timestamp", entry.timestamp)
            put("base64", android.util.Base64.encodeToString(entry.pngBytes, android.util.Base64.NO_WRAP))
            put("size", entry.pngBytes.size)
            put("encoding", "png")
        }
    }

    /**
     * Dump the live OffloadPermissionManager registry — one entry per tool with
     * the resolved level (default + persisted overrides applied). Used to
     * verify T34/T35 alignment without driving the Settings UI.
     */
    private fun handlePermissionsList(): JSONObject {
        val arr = org.json.JSONArray()
        for (tool in com.openminis.app.offload.OffloadPermissionManager.toolRegistry) {
            arr.put(JSONObject()
                .put("toolName", tool.toolName)
                .put("displayName", tool.displayName)
                .put("category", tool.category.name)
                .put("defaultLevel", tool.defaultLevel.name)
                .put("currentLevel", com.openminis.app.offload.OffloadPermissionManager.getLevel(tool.toolName).name)
                .put("showInSettings", tool.showInSettings))
        }
        return JSONObject().put("tools", arr).put("count", arr.length())
    }

    /**
     * T344: Direct invocation of [com.openminis.app.sandbox.offload.ShizukuOffloadHandler]
     * for e2e harnesses. Bypasses the agent loop so debug clients can verify Shizuku
     * CLI behavior without driving a chat. DEBUG-build only — gated in [dispatch].
     *
     * Params (one of):
     *   - {"args": ["exec", "id"]}            — argv past `android-shizuku-cli`
     *   - {"command": "exec id"}              — single string, whitespace-split
     */
    private fun handleShizukuExec(params: JSONObject): JSONObject {
        val argvTail: List<String> = when {
            params.has("args") -> {
                val arr = params.optJSONArray("args")
                    ?: throw RPCException(-32602, "args must be an array of strings")
                List(arr.length()) { arr.optString(it) }
            }
            params.has("command") -> {
                params.optString("command").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            }
            else -> throw RPCException(-32602, "Missing 'args' (array) or 'command' (string)")
        }
        AppLogger.info("DebugRPC", "debug.shizuku.exec argv=${argvTail.joinToString(" ")}")
        val handler = com.openminis.app.sandbox.offload.ShizukuOffloadHandler(context)
        // ShizukuOffloadHandler.handle() drops argv[0]; prepend the CLI name so the
        // tail aligns with what `android-shizuku-cli` would receive in-shell.
        val request = com.openminis.app.sandbox.NativeOffloadRequest(
            pid = -1,
            argv = listOf("android-shizuku-cli") + argvTail,
            env = emptyMap(),
            cwd = "/",
            sessionId = null,
        )
        val result = handler.handle(request)
        return JSONObject().apply {
            put("exitCode", result.exitCode)
            put("output", result.output)
            put("argv", JSONArray(argvTail))
        }
    }

    /**
     * Direct invocation of [com.openminis.app.sandbox.offload.ModelUseOffloadHandler]
     * for e2e harnesses. Mirrors [handleShizukuExec]; lets callers exercise the
     * `minis-model-use` CLI without going through a real Alpine shell prompt.
     * DEBUG-only.
     */
    private fun handleModelUseExec(params: JSONObject): JSONObject {
        val argvTail: List<String> = when {
            params.has("args") -> {
                val arr = params.optJSONArray("args")
                    ?: throw RPCException(-32602, "args must be an array of strings")
                List(arr.length()) { arr.optString(it) }
            }
            params.has("command") -> {
                params.optString("command").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            }
            else -> throw RPCException(-32602, "Missing 'args' (array) or 'command' (string)")
        }

        // Optional `input` blob: write to host /tmp and inject `--input <linuxPath>`
        // so the handler reads it via readLinuxPath() exactly like a real shell
        // invocation would. We resolve the host path via PRootKernel to honour
        // the same rootfs layout the offload server uses.
        val finalArgv: List<String> = if (params.has("input")) {
            val inputBlob = params.optString("input", "")
            val linuxPath = "/tmp/.debug-modeluse-input-${System.currentTimeMillis()}.json"
            val hostFile = com.openminis.app.sandbox.PRootKernel.resolveHostPath(linuxPath)
                ?: throw RPCException(-32603, "cannot resolve $linuxPath under rootfs")
            hostFile.parentFile?.mkdirs()
            hostFile.writeText(inputBlob)
            argvTail + listOf("--input", linuxPath)
        } else argvTail

        AppLogger.info("DebugRPC", "debug.modelUse.exec argv=${finalArgv.joinToString(" ")}")
        val app = context.applicationContext as com.openminis.app.MinisApp
        val handler = com.openminis.app.sandbox.offload.ModelUseOffloadHandler(context, app.providerRepository)
        val request = com.openminis.app.sandbox.NativeOffloadRequest(
            pid = -1,
            argv = listOf("minis-model-use") + finalArgv,
            env = emptyMap(),
            cwd = "/",
            sessionId = null,
        )
        val result = handler.handle(request)
        return JSONObject().apply {
            put("exitCode", result.exitCode)
            put("output", result.output)
            put("argv", JSONArray(finalArgv))
        }
    }

    /**
     * [T-android-sessions-cli-full] Direct invocation of
     * [com.openminis.app.sandbox.offload.SessionsOffloadHandler] for e2e
     * harnesses. Mirrors [handleModelUseExec]; lets callers exercise the
     * `minis-sessions-cli` CLI (list / search / messages, incl. --full)
     * without going through a real Alpine shell prompt. DEBUG-only.
     */
    private fun handleSessionsExec(params: JSONObject): JSONObject {
        val argvTail: List<String> = when {
            params.has("args") -> {
                val arr = params.optJSONArray("args")
                    ?: throw RPCException(-32602, "args must be an array of strings")
                List(arr.length()) { arr.optString(it) }
            }
            params.has("command") -> {
                params.optString("command").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            }
            else -> throw RPCException(-32602, "Missing 'args' (array) or 'command' (string)")
        }

        AppLogger.info("DebugRPC", "debug.sessions.exec argv=${argvTail.joinToString(" ")}")
        val app = context.applicationContext as com.openminis.app.MinisApp
        val handler = com.openminis.app.sandbox.offload.SessionsOffloadHandler(app.chatRepository)
        val request = com.openminis.app.sandbox.NativeOffloadRequest(
            pid = -1,
            argv = listOf("minis-sessions-cli") + argvTail,
            env = emptyMap(),
            cwd = "/",
            sessionId = null,
        )
        val result = handler.handle(request)
        return JSONObject().apply {
            put("exitCode", result.exitCode)
            put("output", result.output)
            put("argv", JSONArray(argvTail))
        }
    }

    /**
     * [T-minis-config-provider-add] DEBUG-only minis-config invocation
     * that BYPASSES the user-confirmation gate. Targets the same code
     * path the offload CLI hits (ConfigBridge.performWriteBatch /
     * readField / auditList), so harnesses can verify add / set / get
     * end-to-end without driving the in-app confirm dialog.
     *
     * Params:
     *   - `subcommand` (required): "set" | "get" | "audit-list"
     *   - subcommand=set:    `path` (string) + `value_json` (string)
     *   - subcommand=get:    `path` (string)
     *   - subcommand=audit-list: optional `limit` (int)
     */
    private fun handleMinisConfigExec(params: JSONObject): JSONObject {
        val sub = params.optString("subcommand", "").takeIf { it.isNotEmpty() }
            ?: throw RPCException(-32602, "Missing 'subcommand' — one of: set, get, audit-list")

        return when (sub) {
            "set" -> {
                val path = params.optString("path", "").takeIf { it.isNotEmpty() }
                    ?: throw RPCException(-32602, "Missing 'path' for subcommand=set")
                val valueJson = params.optString("value_json", "").takeIf { it.isNotEmpty() }
                    ?: throw RPCException(-32602, "Missing 'value_json' for subcommand=set")
                val items = JSONArray().put(JSONObject().apply {
                    put("path", path)
                    put("value_json", valueJson)
                })
                AppLogger.info("DebugRPC", "debug.minisConfig.exec set path=$path")
                // Hop to the main thread because performWriteBatch is a
                // suspend fun that uses Dispatchers.Main internally.
                kotlinx.coroutines.runBlocking {
                    com.openminis.app.config.ConfigBridge.performWriteBatch(
                        items = items,
                        caption = "debug.minisConfig.exec",
                        actorRaw = "debug-rpc",
                        sessionId = null,
                        skipConfirmation = true,
                    )
                }
            }
            "get" -> {
                val path = params.optString("path", "").takeIf { it.isNotEmpty() }
                    ?: throw RPCException(-32602, "Missing 'path' for subcommand=get")
                AppLogger.info("DebugRPC", "debug.minisConfig.exec get path=$path")
                com.openminis.app.config.ConfigBridge.readField(
                    path = path,
                    filter = null,
                    page = 0,
                    pageSize = 0,
                )
            }
            "audit-list" -> {
                val limit = params.optInt("limit", 100).coerceIn(1, 1000)
                com.openminis.app.config.ConfigBridge.auditList(limit, null)
            }
            else -> throw RPCException(-32602, "Unknown subcommand '$sub'")
        }
    }

    // ── Agent Graph Handlers ────────────────────────────────────────────────

    private suspend fun handleAgentGraphList(params: JSONObject): JSONObject {
        val app = context.applicationContext as com.openminis.app.MinisApp
        val graphs = app.providerRepository.listAgentGraphs()
        val arr = JSONArray()
        for (graph in graphs) {
            arr.put(JSONObject().apply {
                put("id", graph.id)
                put("name", graph.name)
                put("version", graph.version)
                put("nodeCount", graph.nodes.size)
                put("edgeCount", graph.edges.size)
            })
        }
        return JSONObject().put("graphs", arr)
    }

    private suspend fun handleAgentGraphGet(params: JSONObject): JSONObject {
        val id = params.optString("id", "").takeIf { it.isNotEmpty() }
            ?: throw RPCException(-32602, "Missing required parameter: id")
        val app = context.applicationContext as com.openminis.app.MinisApp
        val graph = app.providerRepository.loadAgentGraph(id)
            ?: throw RPCException(-32602, "Graph not found: $id")

        val nodesArr = JSONArray()
        for (node in graph.nodes) {
            val toolsArr = JSONArray()
            for (t in node.allowedTools) toolsArr.put(t)
            nodesArr.put(JSONObject().apply {
                put("id", node.id)
                put("role", node.role.name)
                put("systemPrompt", node.systemPrompt)
                put("allowedTools", toolsArr)
                put("modelEntryId", node.modelEntryId)
                put("modelRole", node.modelRole)
                put("maxTurns", node.maxTurns)
                put("thinkingLevel", node.thinkingLevel?.name ?: "")
                put("temperature", node.temperature?.toDouble() ?: 0.0)
            })
        }

        val edgesArr = JSONArray()
        for (edge in graph.edges) {
            edgesArr.put(JSONObject().apply {
                put("from", edge.from)
                put("to", edge.to)
                put("type", edge.type.name)
                put("condition", edge.condition ?: "")
            })
        }

        val exitArr = JSONArray()
        for (e in graph.exitNodeIds) exitArr.put(e)

        return JSONObject().apply {
            put("id", graph.id)
            put("name", graph.name)
            put("version", graph.version)
            put("nodes", nodesArr)
            put("edges", edgesArr)
            put("entryNodeId", graph.entryNodeId)
            put("exitNodeIds", exitArr)
            put("config", JSONObject().apply {
                put("maxParallelNodes", graph.config.maxParallelNodes)
                put("defaultTimeoutMs", graph.config.defaultTimeoutMs)
                put("artifactDir", graph.config.artifactDir)
                put("enableTracing", graph.config.enableTracing)
            })
        }
    }

    private suspend fun handleAgentGraphRun(params: JSONObject): Any {
        val graphId = params.optString("graphId", "").takeIf { it.isNotEmpty() }
            ?: throw RPCException(-32602, "Missing required parameter: graphId")
        val input = params.optString("input", "").takeIf { it.isNotEmpty() }
            ?: throw RPCException(-32602, "Missing required parameter: input")
        val taskId = params.optString("taskId", "").takeIf { it.isNotEmpty() }
            ?: java.util.UUID.randomUUID().toString()

        val result = com.openminis.app.offload.AgentGraphRunner.run(
            context = context,
            graphId = graphId,
            input = input,
            taskId = taskId,
        )

        val artifactsObj = JSONObject()
        for ((k, v) in result.artifacts) artifactsObj.put(k, v)

        val traceArr = JSONArray()
        for (event in result.trace) {
            traceArr.put(JSONObject().apply {
                put("timestamp", event.timestamp)
                put("nodeId", event.nodeId)
                put("role", event.role.name)
                put("action", event.action)
                put("details", event.details)
            })
        }

        return JSONObject().apply {
            put("taskId", result.taskId)
            put("status", result.status.name)
            put("artifacts", artifactsObj)
            put("trace", traceArr)
            result.error?.let { put("error", it) }
            // Same field the chat turn renders, so a debug run and a routed chat
            // turn can be compared without digging through the artifact map.
            result.finalHandoff?.let { put("finalHandoff", it) }
        }
    }

    private suspend fun handleAgentGraphTrace(params: JSONObject): JSONObject {
        val taskId = params.optString("taskId", "").takeIf { it.isNotEmpty() }
            ?: throw RPCException(-32602, "Missing required parameter: taskId")
        // `/var/minis/offloads/...` is a path inside the PRoot rootfs, not a host
        // path — reading it with a bare File() looks in the app's real root, where
        // it never exists, so every trace read reported "not found" regardless of
        // whether the run wrote one. Same translation the writer does.
        val traceFile = PRootKernel
            .resolveHostPath("/var/minis/offloads/agent_graph_$taskId.json")
        if (traceFile == null || !traceFile.exists()) {
            throw RPCException(-32602, "Trace not found for taskId: $taskId")
        }
        val traceJson = traceFile.readText()
        val trace = JSONArray(traceJson)
        return JSONObject().apply {
            put("taskId", taskId)
            put("trace", trace)
        }
    }

    /**
     * [T-agent-graph] Readiness check before spending tokens.
     *
     * The two questions a first run always raises are "which model did this node
     * actually use" and "why could it not call the tool I expected". Both are
     * answerable statically, so answer them statically rather than after a
     * failed run.
     */
    private suspend fun handleAgentGraphPreflight(params: JSONObject): JSONObject {
        val graphId = params.optString("graphId", "").takeIf { it.isNotEmpty() }
            ?: throw RPCException(-32602, "Missing required parameter: graphId")
        val app = context.applicationContext as com.openminis.app.MinisApp
        val repo = app.providerRepository
        val graph = repo.loadAgentGraph(graphId)
            ?: throw RPCException(-32602, "Graph not found: $graphId")

        val graphIssues = JSONArray()
        for (e in graph.validate()) graphIssues.put(e)

        var ready = graph.validate().isEmpty()
        val nodesArr = JSONArray()

        for (node in graph.nodes) {
            val issues = JSONArray()

            // Which model, and via which step of the fallback chain.
            var modelSource = "unresolved"
            val entry = if (node.modelEntryId.isNotBlank()) {
                modelSource = "explicit modelEntryId"
                repo.config.value.modelEntries.firstOrNull { it.id == node.modelEntryId }
                    .also { if (it == null) issues.put("modelEntryId '${node.modelEntryId}' not found") }
            } else if (node.modelRole.isNotBlank()) {
                val log = StringBuilder()
                val resolved = repo.resolveModelEntryForRole(node.modelRole) { line ->
                    if (log.isNotEmpty()) log.append(" | ")
                    log.append(line)
                }
                modelSource = log.toString().ifBlank { "no resolution info" }
                resolved.also { if (it == null) issues.put("modelRole '${node.modelRole}' resolves to nothing") }
            } else {
                issues.put("node declares neither modelEntryId nor modelRole")
                null
            }
            if (entry == null) ready = false

            // Exactly the schema the model will receive.
            val tools = com.openminis.app.tools.AgentTools.makeAgentTools(
                allowedTools = node.allowedTools,
            ).map { it.name }
            if (node.allowedTools.isNotEmpty() && tools.isEmpty()) {
                issues.put(
                    "allowedTools=${node.allowedTools} resolves to an EMPTY schema — " +
                        "this node can call nothing"
                )
                ready = false
            }
            val unknownTools = com.openminis.app.offload.ToolAllowlistEnforcer
                .unknownTools(node.allowedTools)
            for (t in unknownTools) {
                issues.put("unknown tool name '$t'")
                ready = false
            }

            if (node.replicas > 1 && node.shardHint.size < node.replicas) {
                issues.put(
                    "replicas=${node.replicas} but ${node.shardHint.size} shardHint entries — " +
                        "replicas would receive identical prompts and duplicate work"
                )
                ready = false
            }
            if (node.ownedArtifact.isBlank()) {
                issues.put("ownedArtifact is empty — the scope guard has nothing to check against")
            }

            val toolsArr = JSONArray()
            for (t in tools) toolsArr.put(t)
            val shardArr = JSONArray()
            for (sh in node.shardHint) shardArr.put(sh.take(120))

            nodesArr.put(JSONObject().apply {
                put("id", node.id)
                put("role", node.role.name)
                put("replicas", node.replicas)
                put("runtimeIds", JSONArray().also { a -> node.replicaIds().forEach { a.put(it) } })
                put("model", entry?.model?.displayName ?: "NONE")
                put("modelId", entry?.baseModel?.id ?: "")
                put("modelSource", modelSource)
                put("tools", toolsArr)
                put("shardHint", shardArr)
                put("ownedArtifact", node.ownedArtifact)
                put("issues", issues)
            })
        }

        return JSONObject().apply {
            put("graphId", graph.id)
            put("graphName", graph.name)
            put("ready", ready)
            put("configNodes", graph.nodes.size)
            put("runtimeNodes", graph.nodes.sumOf { it.replicas })
            put("nodes", nodesArr)
            put("issues", graphIssues)
        }
    }

    /** Re-insert built-in graphs that are missing. Never overwrites. */
    private suspend fun handleAgentGraphSeed(params: JSONObject): JSONObject {
        val app = context.applicationContext as com.openminis.app.MinisApp
        val repo = app.providerRepository
        val before = repo.listAgentGraphs().map { it.id }.toSet()
        repo.seedBuiltinGraphs()
        val after = repo.listAgentGraphs().map { it.id }.toSet()

        val seeded = JSONArray()
        for (id in (after - before).sorted()) seeded.put(id)
        val present = JSONArray()
        for (g in com.openminis.app.offload.BuiltinGraphs.all()) {
            if (g.id in before) present.put(g.id)
        }
        return JSONObject().apply {
            put("seeded", seeded)
            put("alreadyPresent", present)
        }
    }

    private suspend fun handleAgentGraphValidate(params: JSONObject): JSONObject {
        val graphId = params.optString("graphId", "").takeIf { it.isNotEmpty() }
        val configJson = params.optJSONObject("config")

        val app = context.applicationContext as com.openminis.app.MinisApp
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }

        val graph: com.openminis.app.data.model.AgentGraph = when {
            graphId != null -> app.providerRepository.loadAgentGraph(graphId)
                ?: throw RPCException(-32602, "Graph not found: $graphId")
            configJson != null -> json.decodeFromString(
                com.openminis.app.data.model.AgentGraph.serializer(),
                configJson.toString(),
            )
            else -> throw RPCException(-32602, "Either graphId or config must be provided")
        }

        val errors = graph.validate()
        val errArr = JSONArray()
        for (e in errors) errArr.put(e)
        return JSONObject().apply {
            put("valid", errors.isEmpty())
            put("errors", errArr)
        }
    }
}

internal class RPCException(val code: Int, override val message: String) : Exception(message)
