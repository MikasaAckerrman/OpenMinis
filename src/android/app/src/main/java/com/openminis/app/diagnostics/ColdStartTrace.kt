package com.openminis.app.diagnostics

import android.os.SystemClock
import android.util.Log
import com.openminis.app.logging.AppLogger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * [T-cold-start-trace] The one leg of the lag hunt that never had data:
 * cold start. jankStats covers frames and HangDetector covers stalls, but
 * process-spawn → first usable frame was only ever visible as a user
 * complaint («после обновления лаги»). Elapsed-realtime stamps (immune to
 * wall-clock jumps):
 *
 *  1. [appCreateStart] — MinisApp.onCreate entry (as close to process
 *     start as Application code gets; ART/classload before us is the
 *     fixed cost we cannot reduce anyway).
 *  2. [mark] — critical-path stages (prefs/logging, monitors, core repos,
 *     config, UI wiring) and deferred stages executed after the first frame.
 *  3. [appCreateDone] — end of the CRITICAL bring-up (the UI can compose;
 *     rootfs/mounts/offload/telegram/network work is deferred, see
 *     [StagedStartup]).
 *  4. [firstFrame] — the first frame the main Choreographer completes
 *     after MainActivity sets its content. Also opens [FirstFrameGate] so
 *     deferred startup can begin.
 *
 * [P-38 / ZC-UP-029] T0–T6 style stage trace: a fixed, bounded map holds
 * stage name → elapsed ms from process start. [StartupTelemetry] exports
 * the same map together with TTFT and heap/RSS aggregates. The map is
 * bounded so late marks can never grow it without limit.
 *
 * Logcat tag "Minis.ColdStart" + AppLogger "ColdStart" so the numbers
 * survive to the daily file AND are readable via debug.logs.read.
 */
@Suppress("TooManyFunctions")
object ColdStartTrace {

    private const val TAG = "Minis.ColdStart"
    private const val MAX_STAGE_ENTRIES = 32

    /**
     * One-shot first-frame gate shared by [ColdStartTrace.awaitFirstFrame]
     * and [StagedStartup]. A timeout still lets deferred startup proceed —
     * a process without a visible Activity (foreground service start) must
     * not be left with an uninitialised sandbox forever.
     */
    internal class FirstFrameGate {
        private val latch = CountDownLatch(1)

        @Volatile
        private var signalled = false

        fun signal() {
            signalled = true
            latch.countDown()
        }

        fun isSignalled(): Boolean = signalled

        fun await(timeoutMs: Long): Boolean {
            if (signalled) return true
            return try {
                latch.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }
    }

    private val stageLock = Any()
    private val stages = LinkedHashMap<String, Long>()

    @Volatile
    private var firstFrameGate = FirstFrameGate()

    @Volatile
    private var appCreateStartMs: Long = 0L

    @Volatile
    private var appCreateDoneMs: Long = 0L

    @Volatile
    private var activityCreatedMs: Long = 0L

    @Volatile
    private var firstFrameLogged = false

    fun appCreateStart() {
        if (appCreateStartMs != 0L) return
        appCreateStartMs = SystemClock.elapsedRealtime()
    }

    /**
     * Record a named stage with its elapsed time from process start.
     * Bounded to [MAX_STAGE_ENTRIES] names; repeated marks update the
     * timestamp in place instead of adding entries.
     */
    fun mark(label: String, detail: String = "") {
        val elapsed = elapsedFromStart()
        recordStage(label, elapsed)
        val suffix = if (detail.isBlank()) "" else " $detail"
        Log.i(TAG, "coldStart $label ${elapsed}ms$suffix")
        AppLogger.info("ColdStart", "$label at ${elapsed}ms$suffix")
    }

    fun appCreateDone() {
        if (appCreateStartMs == 0L) return
        appCreateDoneMs = SystemClock.elapsedRealtime()
        val ms = appCreateDoneMs - appCreateStartMs
        recordStage("appInit", ms)
        Log.i(TAG, "coldStart appInit ${ms}ms")
        AppLogger.info("ColdStart", "appInit done in ${ms}ms (critical path ready)")
    }

    /** Call from MainActivity right after setContent — stamps activity setup. */
    fun activityCreated() {
        if (appCreateStartMs == 0L) return
        activityCreatedMs = SystemClock.elapsedRealtime()
        val ms = activityCreatedMs - appCreateStartMs
        recordStage("activityCreated", ms)
        Log.i(TAG, "coldStart activityCreated ${ms}ms")
        AppLogger.info("ColdStart", "activityCreated at ${ms}ms from process start")
    }

    /**
     * Call after content is set; the NEXT completed frame is the first
     * drawn frame. Idempotent across recompositions/navigation.
     */
    fun awaitFirstFrame() {
        if (firstFrameLogged) return
        firstFrameLogged = true
        android.view.Choreographer.getInstance().postFrameCallback { _ ->
            val now = SystemClock.elapsedRealtime()
            val ms = if (appCreateStartMs > 0) now - appCreateStartMs else 0L
            val activityToFrame =
                if (activityCreatedMs > 0) now - activityCreatedMs else -1L
            recordStage("firstFrame", ms)
            firstFrameGate.signal()
            Log.i(TAG, "coldStart firstFrame ${ms}ms (activity→frame ${activityToFrame}ms)")
            AppLogger.info(
                "ColdStart",
                "firstFrame at ${ms}ms from process start (activity→frame ${activityToFrame}ms)",
            )
        }
    }

    /**
     * Called once when all deferred startup stages finished or were
     * skipped because one failed. [durationMs] is the deferred work span,
     * while the stored stage map keeps elapsed-from-process-start ordering.
     */
    fun deferredDone(durationMs: Long) {
        val elapsed = elapsedFromStart()
        recordStage("deferredDone", elapsed)
        Log.i(TAG, "coldStart deferredDone ${durationMs}ms (at ${elapsed}ms from start)")
        AppLogger.info(
            "ColdStart",
            "deferredDone in ${durationMs}ms (at ${elapsed}ms from process start)",
        )
    }

    /** Suspend-free wait for the first drawn frame, bounded by [timeoutMs]. */
    fun awaitFirstFrameSignal(timeoutMs: Long): Boolean = firstFrameGate.await(timeoutMs)

    fun firstFrameObserved(): Boolean = firstFrameGate.isSignalled()

    internal fun stageSnapshot(): Map<String, Long> = synchronized(stageLock) {
        LinkedHashMap(stages)
    }

    internal fun resetForTest() {
        synchronized(stageLock) {
            stages.clear()
        }
        appCreateStartMs = 0L
        appCreateDoneMs = 0L
        activityCreatedMs = 0L
        firstFrameLogged = false
        firstFrameGate = FirstFrameGate()
    }

    private fun elapsedFromStart(): Long {
        val start = appCreateStartMs
        return if (start == 0L) 0L else SystemClock.elapsedRealtime() - start
    }

    private fun recordStage(name: String, elapsedMs: Long) {
        synchronized(stageLock) {
            if (stages.containsKey(name) || stages.size < MAX_STAGE_ENTRIES) {
                stages[name] = elapsedMs
            }
        }
    }
}
