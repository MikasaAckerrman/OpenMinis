package com.openminis.app.engine

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.openminis.app.diagnostics.ColdStartTrace
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * [B20 Thermal & RAM Guard] The mechanical hardware watchdog the user asked
 * for: when the device overheats or runs out of memory, the engine's
 * parallelism shrinks AUTOMATICALLY (divider 1 -> 2 -> 3 -> 6), so long
 * agent runs never push the phone into "sandbox not responding". The guard
 * only clamps ceilings — it never cancels running work, so mini-agents
 * already in flight finish their task.
 *
 * Pure decision core ([dividerFor]) is unit-pinned; the Android listeners
 * (PowerManager.OnThermalStatusListener API 29+, ActivityManager.MemoryInfo
 * poll) are thin adapters started from MinisApp.
 */
object DeviceGuard {

    private const val TAG = "DeviceGuard"

    /** [P-44] Initial Binder reads run here, never on the main thread. */
    private val initialExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "minis-device-guard").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    @Volatile
    private var lowRamCached = false

    @Volatile
    private var initialGate: CountDownLatch? = null

    /** [P-44] Test seam for the initial thermal/low-RAM read. */
    @Volatile
    internal var stateReaderForTest: (() -> Pair<Int, Boolean>)? = null

    /** PowerManager.THERMAL_STATUS_* -> parallelism divider. */
    fun dividerFor(thermalStatus: Int, lowRam: Boolean): Int {
        val thermal = when {
            thermalStatus >= PowerManager.THERMAL_STATUS_EMERGENCY -> 6
            thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> 3
            thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE -> 2
            else -> 1
        }
        val ram = if (lowRam) 2 else 1
        return (thermal * ram).coerceIn(1, 6)
    }

    /**
     * Wire the listener (cheap registration is allowed on the main thread) and
     * read the initial thermal/RAM state on a background thread. Worker
     * spawns call [awaitInitialized] before taking permits, so the clamp is
     * applied before the first worker starts without blocking startup.
     */
    fun start(context: Context) {
        val app = context.applicationContext
        try {
            val pm = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
                pm.addThermalStatusListener { status -> apply(status, lowRamCached) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "DeviceGuard listener registration failed: ${e.message}")
        }
        val gate = CountDownLatch(1)
        initialGate = gate
        initialExecutor.execute {
            try {
                val reader = stateReaderForTest
                val (thermal, lowRam) = if (reader != null) {
                    reader()
                } else {
                    currentThermal(app) to isLowRam(app)
                }
                lowRamCached = lowRam
                apply(thermal, lowRam)
                ColdStartTrace.mark(
                    "deviceGuard.initial",
                    "thermal=$thermal lowRam=$lowRam divider=${AgentConcurrency.thermalDivider}",
                )
            } catch (e: Exception) {
                Log.w(TAG, "DeviceGuard initial read failed: ${e.message}")
            } finally {
                gate.countDown()
            }
        }
    }

    /** [P-44] Wait until the initial thermal/RAM read has been applied. */
    fun awaitInitialized() {
        val gate = initialGate ?: return
        try {
            gate.await()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    internal fun resetForTest() {
        stateReaderForTest = null
        initialGate = null
        lowRamCached = false
        AgentConcurrency.thermalStatus = 0
        AgentConcurrency.thermalDivider = 1
    }

    private fun currentThermal(context: Context): Int = try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
            pm.currentThermalStatus
        } else 0
    } catch (e: Exception) {
        0
    }

    private fun isLowRam(context: Context): Boolean = try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        mi.lowMemory
    } catch (e: Exception) {
        false
    }

    private fun apply(thermalStatus: Int, lowRam: Boolean) {
        val divider = dividerFor(thermalStatus, lowRam)
        // [B48-thermal-steps] The raw status feeds the stepped ceilings in
        // AgentConcurrency (SEVERE -> 1 worker, MODERATE -> 2, background
        // single-filed) — division alone left three workers on a throttling
        // chip in the vc162 incident.
        val statusChanged = AgentConcurrency.thermalStatus != thermalStatus
        val dividerChanged = divider != AgentConcurrency.thermalDivider
        AgentConcurrency.thermalStatus = thermalStatus
        if (dividerChanged) {
            AgentConcurrency.thermalDivider = divider
            Log.w(
                TAG,
                "thermal=$thermalStatus lowRam=$lowRam -> parallelism divider $divider " +
                    "(ceiling now ${AgentConcurrency.parallel})",
            )
        }
        // [P-48] Waiters park on a signal instead of polling; wake them when
        // either ceiling input changes so an INCREASE admits new work at once.
        if (statusChanged || dividerChanged) {
            DynamicGate.notifyAllCeilingChanged()
        }
    }
}
