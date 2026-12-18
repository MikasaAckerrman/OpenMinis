package com.openminis.app.sandbox

import android.content.Context
import android.util.Log
import com.openminis.app.data.ContextOffload
import com.openminis.app.data.EnvVarRedactor
import com.openminis.app.data.ToolResultCap
import com.openminis.app.data.repository.EnvVarRepository
import com.openminis.app.diagnostics.JankMonitor
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages per-session persistent shell processes.
 *
 * Architecture:
 * - PRootKernel (rootfs + proot binary): global singleton, booted once
 * - PersistentShell: one per sessionId, owns its bind mounts and /bin/sh process
 * - Per-session Mutex: different sessions can run commands concurrently
 * - ConcurrentHashMap: thread-safe shell/mutex registry
 *
 * Concurrency guarantees:
 * - Same session: commands are serialized by the per-session Mutex
 * - Different sessions: run concurrently (each has its own Mutex)
 * - Shell creation: protected by globalLock to prevent duplicate shells
 * - Shell death: detected on next command, shell is recreated with same bind mounts
 */
object ExecutionCoordinator {

    /**
     * [T-android-leak-measure] How many sessions currently hold a shell.
     *
     * Every shell is one proot process plus its reader threads, so a count
     * that only ever grows is the leak signal for EC-1 and EC-2. Exposed so
     * debug.appInfo can report it: until this existed there was no way to
     * ask the app whether a background task had actually released its
     * session.
     */
    fun liveShellCount(): Int = shells.size

    /**
     * [T-android-leak-measure] Reader threads still alive across every shell
     * we own. Must fall back to zero once the sessions have been terminated.
     */
    fun liveReaderThreadCount(): Int {
        var n = 0
        for (shell in shells.values) {
            runCatching { n += shell.liveReaderThreadCount() }
        }
        return n
    }

    /**
     * [T-android-leak-measure] Session ids currently holding a shell, for
     * spotting which caller failed to release.
     */
    fun liveShellSessionIds(): List<String> = shells.keys.sorted()

    private const val TAG = "ExecutionCoordinator"

    data class CommandResult(
        val output: String,
        val exitCode: Int,
        val durationMs: Long
    )

    /**
     * [P-16] Per-call result-cap policy. Default keeps the shell contract
     * (30K head+tail preview + artifact); internal callers that apply their
     * own cap (MCP 8K, PDF) pass `maxChars = null` to receive the raw text.
     */
    data class OutputOptions(
        val maxChars: Int? = ToolResultCap.SHELL_MAX_CHARS,
        val artifactToolName: String = "shell",
    )

    private lateinit var appContext: Context
    var envVarRepository: EnvVarRepository? = null

    /** Thread-safe per-session shell registry. */
    private val shells = ConcurrentHashMap<String, PersistentShell>()

    /** Thread-safe per-session mutex registry. */
    private val mutexes = ConcurrentHashMap<String, Mutex>()

    /**
     * Per-session snapshot of the env-var keys injected on the previous
     * `applyEnvironment` call. Used to issue `unset` for keys the user has
     * since deleted from EnvVarRepository. Long-lived shells would otherwise
     * keep the stale value around indefinitely.
     */
    private val lastInjectedKeys = ConcurrentHashMap<String, Set<String>>()

    /**
     * [W2-14] What was already applied to a session's shell: the shell
     * INSTANCE (a recreated shell starts empty, so it needs the env again)
     * and the EnvVarRepository revision. `allAsDict()` decrypts every value
     * on EncryptedSharedPreferences, and the injector used to pay that on
     * EVERY shell call and re-apply an unchanged environment each time.
     */
    private class AppliedEnv(val shell: PersistentShell, val revision: Int)

    private val lastAppliedEnv = ConcurrentHashMap<String, AppliedEnv>()
    @Volatile
    private var envCacheRevision = Int.MIN_VALUE
    @Volatile
    private var envCacheValues: Map<String, String> = emptyMap()

    /**
     * Global lock used only for shell creation to prevent duplicate shells
     * when the same session's first command arrives concurrently.
     */
    private val globalLock = Mutex()

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * Execute a command in the session's persistent shell.
     *
     * Flow:
     * 1. Get or create per-session Mutex (thread-safe via ConcurrentHashMap)
     * 2. Acquire per-session Mutex (serializes commands within same session)
     * 3. Get or create PersistentShell (protected by globalLock on creation)
     * 4. Execute command
     */
    suspend fun execute(
        sessionId: String,
        command: String,
        timeout: Long = 600_000L,
        lineCallback: ((String) -> Unit)? = null,
        output: OutputOptions = OutputOptions(),
    ): CommandResult {
        // computeIfAbsent, not getOrPut.
        //
        // ConcurrentHashMap.getOrPut is a get-then-put: two threads racing
        // on a session that has no mutex yet can each install their own
        // Mutex, and both then hold a different lock for the same session.
        // That defeats the whole point of this registry - two commands in
        // one session would run concurrently and interleave their output in
        // the same PTY.
        //
        // computeIfAbsent runs the factory exactly once per key and
        // publishes the result, so every caller gets the same Mutex.
        val mutex = mutexes.computeIfAbsent(sessionId) { Mutex() }

        return mutex.withLock {
            val startTime = System.currentTimeMillis()

            // Auto-boot PRoot if not already booted
            if (!PRootKernel.isBooted) {
                Log.i(TAG, "[$sessionId] Auto-booting PRootKernel")
                PRootKernel.boot(appContext)
            }

            // [diag] trace the sessionId that shell_execute is dispatched with —
            // suspected source of the Chinese-emoji filename vanishing bug.
            // [W2-19] Debug-only: it built a 120-char preview and wrote a WARN
            // line on EVERY shell call in release builds.
            if (com.openminis.app.BuildConfig.DEBUG) {
                Log.w(TAG, "[diag] execute sessionId=$sessionId cmd=${command.take(120).replace('\n', ' ')}")
            }

            // [self-update-guard] A `pm install` of our own package makes
            // PackageManager kill THIS process one second into the shell
            // command — the in-flight turn dies and the user sees a "crash"
            // (observed 2026-09-21 13:12, logcat: "app died, no saved state"
            // 1s after pm install). Guard BEFORE the shell runs it: log the
            // reason and, when it is us, schedule the relaunch alarm.
            if (SelfUpdateGuard.isPackageInstall(command)) {
                SelfUpdateGuard.beforePackageInstall(appContext, command)
            }
            JankMonitor.mark("shell cmd len=${command.length}")

            // Get or create shell — protected by globalLock to avoid duplicate creation
            val shell = getOrCreateShell(sessionId)

            // Inject user-defined environment variables as a *full snapshot*
            // (T124a). Pass the previously-injected key set so applyEnvironment
            // can `unset` anything the user has since removed from settings;
            // otherwise the long-lived shell would keep stale values.
            // [W2-14] Read once per repository revision, not once per call:
            // with unchanged env this path now costs no decryption and no
            // shell round-trip at all.
            val envRepo = envVarRepository
            if (envRepo != null) {
                val revision = envRepo.revision
                val applied = lastAppliedEnv[sessionId]
                if (applied == null || applied.shell !== shell || applied.revision != revision) {
                    val envVars = if (envCacheRevision == revision) {
                        envCacheValues
                    } else {
                        envRepo.allAsDict().also {
                            envCacheValues = it
                            envCacheRevision = revision
                        }
                    }
                    val previousKeys = lastInjectedKeys[sessionId] ?: emptySet()
                    if (envVars.isNotEmpty() || previousKeys.isNotEmpty()) {
                        shell.applyEnvironment(envVars, previousKeys = previousKeys)
                        lastInjectedKeys[sessionId] = envVars.keys.toSet()
                    }
                    lastAppliedEnv[sessionId] = AppliedEnv(shell, revision)
                }
            }

            val (rawOutput, exitCode) = shell.executeCommand(
                command = command,
                timeout = timeout,
                lineCallback = lineCallback,
            )

            val durationMs = System.currentTimeMillis() - startTime
            val processed = processShellOutput(rawOutput, sessionId, output)
            CommandResult(
                output = withExitCode(processed, exitCode),
                exitCode = exitCode,
                durationMs = durationMs,
            )
        }
    }

    /**
     * [P-16] Sanitize → privacy mask → cap/artifact. Masking runs BEFORE the
     * preview is built and BEFORE the full text is persisted, so an env-var
     * value cannot survive in the offload artifact that the preview's
     * file_read hint points at. The default shell path appends the
     * SYSTEM_REMINDER once; internal maxChars=null tools are masked without
     * the reminder so structured JSON output stays parseable.
     */
    internal fun processShellOutput(
        rawOutput: String,
        sessionId: String,
        options: OutputOptions,
    ): String {
        val sanitized = TerminalSanitizer.sanitize(rawOutput)
        val redacted = if (options.maxChars != null) {
            EnvVarRedactor.redactIfEnabled(sanitized).first
        } else {
            EnvVarRedactor.redactValuesIfEnabled(sanitized).first
        }
        return capShellOutput(redacted, sessionId, options)
    }

    private fun withExitCode(text: String, exitCode: Int): String =
        if (exitCode != 0 && exitCode != 124) "$text\n(exit code: $exitCode)" else text

    /**
     * [P-16] Shell preview/artifact contract: 30K head+tail preview plus the
     * full sanitized output written to the session offload store when cut.
     */
    internal fun capShellOutput(text: String, sessionId: String, options: OutputOptions): String {
        val maxChars = options.maxChars ?: return text
        return ToolResultCap.capAndStore(
            fullText = text,
            maxChars = maxChars,
            shape = ToolResultCap.PreviewShape.HEAD_TAIL,
            marker = { omitted -> "[... $omitted characters omitted ...]" },
            store = ToolResultCap.ArtifactStore { fullText ->
                if (::appContext.isInitialized) {
                    ContextOffload.offloadToolResult(
                        context = appContext,
                        sessionId = sessionId,
                        content = fullText,
                        toolName = options.artifactToolName,
                    )
                } else {
                    ""
                }
            },
        ).output
    }

    /**
     * Get the existing shell for this session, or create a new one.
     * Uses globalLock to prevent two coroutines from simultaneously creating
     * a shell for the same session (e.g. if the old shell just died).
     */
    private suspend fun getOrCreateShell(sessionId: String): PersistentShell {
        // Fast path: existing alive shell
        val existing = shells[sessionId]
        if (existing != null && existing.isAlive) {
            // [W2-19] Debug-only: this WARN line (with a mount dump) was
            // written on EVERY shell call's reuse fast path.
            if (com.openminis.app.BuildConfig.DEBUG) {
                Log.w(TAG, "[diag] reuse existing shell for sessionId=$sessionId attachmentsMount=${existing.debugBindMount("/var/minis/attachments")}")
            }
            return existing
        }

        // Slow path: need to create (or recreate after crash)
        return globalLock.withLock {
            // Double-check after acquiring lock
            val recheck = shells[sessionId]
            if (recheck != null && recheck.isAlive) {
                if (com.openminis.app.BuildConfig.DEBUG) {
                    Log.w(TAG, "[diag] reuse existing shell (post-lock) for sessionId=$sessionId attachmentsMount=${recheck.debugBindMount("/var/minis/attachments")}")
                }
                return@withLock recheck
            }

            // Shell is dead or missing — clean up and create fresh
            if (recheck != null) {
                Log.w(TAG, "[$sessionId] Shell died unexpectedly, recreating")
                recheck.stop()
            }

            val bindMounts = buildSessionBindMounts(sessionId)
            val shell = PersistentShell(appContext, sessionId, bindMounts)
            // [T-exec-coordinator-partial-start] Publish only after the shell is
            // actually up.
            //
            // The old order was `shells[sessionId] = shell` then
            // `shell.ensureStarted()`. If the start failed - proot spawn
            // refused, rootfs busy, process limit reached - the entry stayed
            // in the map pointing at a shell that may already own a live
            // proot process. The next attempt saw it, found it not alive,
            // built a replacement and OVERWROTE the entry, dropping the only
            // reference to the half-started shell: a proot process nobody owns,
            // for the rest of the process lifetime.
            //
            // Stopping on failure closes the other half: a shell that never
            // became reachable still must not keep a process alive.
            try {
                shell.ensureStarted()
            } catch (t: Throwable) {
                runCatching { shell.stop() }
                    .onFailure { Log.w(TAG, "[$sessionId] stop after failed start threw: ${it.message}") }
                throw t
            }
            shells[sessionId] = shell
            Log.i(TAG, "[$sessionId] Shell created with ${bindMounts.size} bind mounts")
            Log.w(TAG, "[diag] new shell created sessionId=$sessionId attachmentsMount=${bindMounts["/var/minis/attachments"]}")
            shell
        }
    }

    /**
     * Build bind mounts for a session:
     * - Session-level: workspace, attachments, offloads, browser → per-session dirs
     * - Global: memory, skills, shared → shared dirs across all sessions
     */
    private fun buildSessionBindMounts(sessionId: String): Map<String, String> {
        val filesDir = appContext.filesDir
        val mounts = linkedMapOf<String, String>()

        // [diag] previous attachments mount target — exposes cross-session
        // overwrite of the global bindMounts map (the suspected cause of
        // the "file disappears after first download" bug)
        val prevAttachments = PRootKernel.bindMounts["/var/minis/attachments"]

        // Session-specific directories
        val sessionBase = File(filesDir, "minis-sessions/$sessionId")
        val sharedWorkspace = com.openminis.app.tools.AgentWorkspaceStore.get(sessionId)
        listOf("attachments", "offloads", "browser").forEach { subdir ->
            val hostDir = File(sessionBase, subdir).also { it.mkdirs() }
            val linuxPath = "/var/minis/$subdir"
            mounts[linuxPath] = hostDir.absolutePath
            PRootKernel.addBindMount(linuxPath, hostDir.absolutePath)
        }
        val workspaceDir = (sharedWorkspace?.let { File(it) }
            ?: File(sessionBase, "workspace")).also { it.mkdirs() }
        mounts["/var/minis/workspace"] = workspaceDir.absolutePath
        PRootKernel.addBindMount("/var/minis/workspace", workspaceDir.absolutePath)

        Log.w(TAG, "[diag] buildSessionBindMounts sessionId=$sessionId " +
            "attachments: prev=$prevAttachments new=${mounts["/var/minis/attachments"]}")

        // Global shared directories.
        // [T-android-mcp-bind-mount] mcp-servers MUST be here, not only in
        // PRootKernel.registerGlobalBindMounts: PersistentShell builds PRoot's
        // `-b` argv from THIS map, so a subdir missing here is invisible to the
        // shell that runs minis-mcp-cli — /var/minis/mcp-servers/servers.json
        // then resolves to the empty rootfs placeholder and `minis-mcp-cli list`
        // returns {"servers": [], "count": 0} even though the UI wrote the
        // server (the UI / debug.ls read via resolveHostPath, a separate map,
        // which is why they disagreed). Same trap as the external-mounts note
        // below.
        val globalBase = File(filesDir, "minis-global")
        listOf("memory", "skills", "shared", "mcp-servers").forEach { subdir ->
            val hostDir = File(globalBase, subdir).also { it.mkdirs() }
            val linuxPath = "/var/minis/$subdir"
            mounts[linuxPath] = hostDir.absolutePath
            PRootKernel.addBindMount(linuxPath, hostDir.absolutePath)
        }

        // T277: user-mounted external folders (SAF-picked trees). PersistentShell
        // uses this map verbatim as PRoot's `-b` argv, so any mount missing here
        // is invisible to the shell — `ls /var/minis/mounts/<name>/` then shows
        // only the empty rootfs placeholder. PRootKernel.bindMounts is kept in
        // sync separately by applyMountedFoldersSnapshot for the resolveHostPath
        // path (debug.ls, file_read, …) but does NOT feed the live PRoot argv.
        // Skip entries whose SAF tree URI didn't decode to a POSIX path
        // (cloud providers, unmounted removable storage).
        PRootKernel.mountedFoldersStore?.entries?.value?.forEach { entry ->
            val host = entry.resolvedHostPath ?: return@forEach
            val linuxPath = "/var/minis/mounts/${entry.name}"
            mounts[linuxPath] = host
        }

        return mounts
    }

    /**
     * [T-bg-steer] Write one line into the RUNNING command's stdin of a
     * session's shell (message steering for background tasks). No-op-safe:
     * missing shell / dead shell returns false.
     */
    fun steerSession(sessionId: String, text: String): Boolean =
        shells[sessionId]?.steerInput(text) ?: false

    /**
     * Called when a session is closed. Stops and removes the shell.
     */
    fun sessionDidTerminate(sessionId: String) {
        val shell = shells.remove(sessionId)
        mutexes.remove(sessionId)
        // T124a: drop the snapshot too — a future shell for the same id
        // restarts from a clean baseline, so the next applyEnvironment
        // shouldn't try to `unset` keys that don't exist in the new shell.
        lastInjectedKeys.remove(sessionId)
        lastAppliedEnv.remove(sessionId)
        shell?.stop()
        if (shell != null) Log.i(TAG, "[$sessionId] Shell terminated")
    }

    /**
     * Stop the shell for a specific session (e.g. user tapped cancel).
     * The shell process is killed; next command will recreate it.
     */
    fun stopCurrentCommand(sessionId: String? = null) {
        if (sessionId != null) {
            val shell = shells.remove(sessionId)
            // T124a: snapshot belongs to the now-dead shell.
            lastInjectedKeys.remove(sessionId)
            lastAppliedEnv.remove(sessionId)
            shell?.stop()
            Log.i(TAG, "[$sessionId] Shell stopped by user")
        } else {
            // Stop all sessions (legacy/fallback)
            shells.values.forEach { it.stop() }
            shells.clear()
            lastInjectedKeys.clear()
            lastAppliedEnv.clear()
            // [W0-dead-weight] The process-per-command ShellExecutor is gone:
            // every live shell lives in `shells` and is stopped above.
        }
    }

    /** Legacy overload for callers without sessionId. */
    fun stopCurrentCommand() = stopCurrentCommand(sessionId = null)

    /**
     * Propagate a system-timezone change to every live shell.
     *
     * - Updates [PRootKernel.customEnvironment]["TZ"] so future shells inherit
     *   the new value at spawn time.
     * - Exports the new TZ into every already-running [PersistentShell] via
     *   `export TZ=...` on stdin.
     * - Asks [TerminalSession] to do the same for every live interactive PTY.
     *
     * Safe to call before PRoot has booted — it's a no-op in that case.
     */
    suspend fun broadcastTimezoneChange() {
        if (!PRootKernel.isBooted) return
        val tz = PRootKernel.updateTimezone()
        val tzMap = mapOf("TZ" to tz)
        for ((_, shell) in shells) {
            if (shell.isAlive) shell.applyEnvironment(tzMap)
        }
        TerminalSession.broadcastTimezone(tz)
    }

    /**
     * Propagate a system-proxy change to every live shell. Exports all six
     * proxy keys as a block — empty strings when no proxy is configured, so
     * a disable transition clears the old values in-place without needing
     * a separate `unset`.
     *
     * Safe to call before PRoot has booted — it's a no-op in that case.
     */
    suspend fun broadcastProxyChange() {
        if (!PRootKernel.isBooted) return
        val env = PRootKernel.updateProxy(appContext)
        for ((_, shell) in shells) {
            if (shell.isAlive) shell.applyEnvironment(env)
        }
        TerminalSession.broadcastProxy(env)
    }
}
