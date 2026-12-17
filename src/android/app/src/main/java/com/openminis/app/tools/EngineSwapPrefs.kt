package com.openminis.app.tools

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager

/**
 * [T-m12-engine-swap] Persistent store behind the legacy engine-swap
 * debug seam. Historically this was the strangler switch for the
 * agent-loop migration (M6–M12): when enabled, the streaming send/resume
 * path routed through [com.openminis.app.engine.EngineAgentLoop] + the
 * production adapters (ProviderModelGateway, ChatTurnReducer) instead of
 * the legacy in-ViewModel loop. Default was flipped ON 06.11
 * ([B29-engine-swap-default]) once the blocker list was closed.
 *
 * [B39-hygiene] There is one turn pipeline now and no production routing
 * reads this store anymore. REM-22 (owner decision, option A) keeps the
 * store as a debug-RPC/diagnostics seam only: `debug.engineSwap` writes
 * and reads the global flag and per-session override set for manual
 * debugging and on-device smoke protocol compatibility.
 *
 *   debug.engineSwap {"enabled":false}  — RPC, stored only (no routing)
 *
 * [T-swap-flag-cross-build] A debug-RPC experiment must NOT survive an app
 * update. SharedPreferences persist across reinstalls of the same package
 * — a stale enabled=true (flipped on vc98 while the engine path still had
 * the user-text annihilation bug) silently routed the vc99/vc100 installs
 * through the broken chain with nobody asking for it, and looked exactly
 * like "the new build regressed". The flag is now stamped with the
 * versionCode it was armed on; init() resets it whenever the app version
 * changed — to the stored default (true, the historical engine-ON
 * default). The per-session override set is reset the same way.
 */
object EngineSwapPrefs {
    private const val PREFS = "minis_debug_engine_swap"
    private const val KEY = "enabled"
    private const val KEY_ARMED_AT_VERSION = "armedAtVersionCode"
    // [T-engine-shadow-sessions] Per-session override set kept for the
    // debug.engineSwap RPC seam (no production routing call sites remain
    // since [B39-hygiene]). Same cross-build hygiene as the flag: the set
    // is cleared on version change.
    private const val KEY_SESSION_OVERRIDES = "engine_session_overrides"

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        }
        val current = currentVersionCode(context)
        val stored = prefs?.getInt(KEY_ARMED_AT_VERSION, Int.MIN_VALUE) ?: Int.MIN_VALUE
        if (mustResetOnUpgrade(stored, current)) {
            // Cross-build (or first run): reset to the stored default
            // (true, the historical engine-ON default of 06.11, see
            // [B29-engine-swap-default]). The vc98/vc120 landmine this
            // guard exists for stays defused: no stale flag survives an
            // upgrade in EITHER direction; nothing routes on it anymore
            // (REM-22 keeps the debug-RPC seam).
            prefs?.edit()
                ?.putBoolean(KEY, true)
                ?.putInt(KEY_ARMED_AT_VERSION, current)
                ?.putStringSet(KEY_SESSION_OVERRIDES, null)
                ?.apply()
        }
    }

    fun isEnabled(): Boolean {
        // [B29-engine-swap-default] Stored default is true since 06.11:
        // a missing key or a wiped store returns true. The null-prefs
        // pre-init state returns false — init() runs in MinisApp before
        // any send can happen, so that branch is a broken-setup guard
        // only. The value is kept for the debug-RPC seam/diagnostics and
        // no longer routes any turn ([B39-hygiene]).
        val p = prefs ?: return false
        return p.getBoolean(KEY, true)
    }

    fun setEnabled(value: Boolean) {
        prefs?.edit()?.putBoolean(KEY, value)?.apply()
    }

    /**
     * [T-engine-shadow-sessions] Override lookup for one session: the
     * per-session override wins when set, otherwise the global flag.
     * Retained as part of the debug-RPC seam and its tests; production
     * send/resume paths no longer call it ([B39-hygiene], REM-22 A).
     */
    fun isEnabledFor(sessionId: String?): Boolean {
        if (sessionId != null && isSessionOverridden(sessionId)) return true
        return isEnabled()
    }

    fun isSessionOverridden(sessionId: String): Boolean {
        val p = prefs ?: return false
        if (sessionId.isBlank()) return false
        return p.getStringSet(KEY_SESSION_OVERRIDES, emptySet())
            ?.contains(sessionId) == true
    }

    fun setSessionOverride(sessionId: String, enabled: Boolean) {
        if (sessionId.isBlank()) return
        val current = prefs?.getStringSet(KEY_SESSION_OVERRIDES, emptySet()) ?: emptySet()
        val next = if (enabled) current + sessionId else current - sessionId
        prefs?.edit()?.putStringSet(KEY_SESSION_OVERRIDES, next)?.apply()
    }

    /** For diagnostics: the stored per-session override set (read-only copy). */
    fun sessionOverrides(): Set<String> =
        prefs?.getStringSet(KEY_SESSION_OVERRIDES, emptySet())?.toSet() ?: emptySet()

    /**
     * Pure decision for unit tests: reset unless the flag was armed on
     * exactly this build. Int.MIN_VALUE = never stamped (pre-stamp install
     * or fresh prefs) → reset (the pre-stamp builds carried the vc98-era
     * landmine this guard exists to defuse).
     */
    fun mustResetOnUpgrade(storedArmedAt: Int, currentVersionCode: Int): Boolean =
        storedArmedAt != currentVersionCode

    private fun currentVersionCode(context: Context): Int = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        info.versionCode
    } catch (_: PackageManager.NameNotFoundException) {
        Int.MIN_VALUE
    }
}
