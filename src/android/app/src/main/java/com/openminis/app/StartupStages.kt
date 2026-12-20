package com.openminis.app

import com.openminis.app.crash.CrashFrequencyDetector
import com.openminis.app.diagnostics.ColdStartTrace
import com.openminis.app.diagnostics.StartupTelemetry
import com.openminis.app.logging.AppLogger
import org.acra.ACRA
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** A named deferred startup stage; failures are isolated per stage. */
data class StartupStage(
    val name: String,
    val action: () -> Unit,
)

/**
 * [P-38 / ZC-UP-025] Pure startup-mode policy shared by MinisApp and tests:
 * the :acra reporter process and safe-mode short-circuit must never schedule
 * heavy/deferred subsystem bring-up.
 */
object StartupModePolicy {
    fun shouldScheduleDeferred(isAcraReporter: Boolean, isSafeMode: Boolean): Boolean =
        !isAcraReporter && !isSafeMode
}

/**
 * Runs deferred startup stages on a background executor only after the first
 * drawn frame (or a bounded fallback timeout for headless/service-only
 * processes). Kept clock/executor-injectable so the ordering contract can be
 * pinned without Android/Robolectric.
 */
@Suppress("LongParameterList")
class StagedStartup(
    private val awaitFirstFrame: (Long) -> Boolean,
    private val execute: (() -> Unit) -> Unit,
    private val nowNanos: () -> Long = System::nanoTime,
    private val onFirstFrameWait: (Boolean) -> Unit = {},
    private val onStageDone: (String, Long) -> Unit = { _, _ -> },
    private val onStageFailure: (String, Throwable) -> Unit = { _, _ -> },
    private val onComplete: (Long) -> Unit = {},
    private val onFatal: (Throwable) -> Unit = {},
) {
    private val scheduled = AtomicBoolean(false)

    /**
     * Schedule [stages] once. Returns immediately; the actual work runs inside
     * [execute] after waiting for the first frame. One broken stage never
     * prevents the remaining stages from running.
     */
    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    fun schedule(
        stages: List<StartupStage>,
        waitTimeoutMs: Long = FIRST_FRAME_WAIT_MS,
    ) {
        if (!scheduled.compareAndSet(false, true)) return
        execute {
            val startNs = nowNanos()
            val frameSeen = try {
                awaitFirstFrame(waitTimeoutMs)
            } catch (t: Throwable) {
                onFatal(t)
                false
            }
            onFirstFrameWait(frameSeen)
            for (stage in stages) {
                val stageStartNs = nowNanos()
                try {
                    stage.action()
                    onStageDone(stage.name, (nowNanos() - stageStartNs) / NANOS_PER_MILLI)
                } catch (t: Throwable) {
                    onStageFailure(stage.name, t)
                }
            }
            onComplete((nowNanos() - startNs) / NANOS_PER_MILLI)
        }
    }

    companion object {
        const val FIRST_FRAME_WAIT_MS = 1_500L
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}

/**
 * Process-wide deferred startup hook. MinisApp calls [scheduleDeferred] at the
 * end of its critical path; the stages (rootfs/mounts/offload/telegram/network
 * /ghost alarms) run after the first frame on a daemon thread.
 */
object StartupStages {
    private const val TAG = "StartupStages"

    private val deferredExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "minis-deferred-startup").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    private val scheduler = StagedStartup(
        awaitFirstFrame = { timeoutMs -> ColdStartTrace.awaitFirstFrameSignal(timeoutMs) },
        execute = { task -> deferredExecutor.execute(task) },
        onFirstFrameWait = { seen ->
            if (!seen) {
                ColdStartTrace.mark(
                    "deferred.fallback",
                    "afterMs=${StagedStartup.FIRST_FRAME_WAIT_MS}",
                )
                AppLogger.warning(
                    TAG,
                    "first frame not observed in ${StagedStartup.FIRST_FRAME_WAIT_MS}ms — " +
                        "running deferred startup anyway",
                )
            }
        },
        onStageDone = { name, durationMs ->
            ColdStartTrace.mark("deferred.$name", "stageMs=$durationMs")
        },
        onStageFailure = { name, error ->
            ColdStartTrace.mark("deferred.$name.failed")
            AppLogger.warning(TAG, "deferred stage $name failed: ${error.message}")
        },
        onComplete = { durationMs ->
            ColdStartTrace.deferredDone(durationMs)
            StartupTelemetry.sampleNow()
        },
        onFatal = { error ->
            AppLogger.warning(TAG, "deferred startup aborted: ${error.message}")
        },
    )

    fun scheduleDeferred(app: MinisApp) {
        if (!StartupModePolicy.shouldScheduleDeferred(
                isAcraReporter = ACRA.isACRASenderServiceProcess(),
                isSafeMode = CrashFrequencyDetector.isSafeMode(),
            )
        ) {
            AppLogger.info(TAG, "deferred startup skipped (reporter/safe-mode)")
            return
        }
        scheduler.schedule(AppDeferredStartup.stages(app))
    }
}
