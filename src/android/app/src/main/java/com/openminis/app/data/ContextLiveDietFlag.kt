package com.openminis.app.data

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import java.io.File

/**
 * [P1-context-live-diet] Gate for the in-turn microcompact view
 * ([com.openminis.app.engine.ContextLiveDiet]).
 *
 * Same file-flag convention as `sse_native` / `body_native`, so the mode
 * flips with no UI and no rebuild:
 *
 *   files/context_live_diet  ->  `off` | `shadow` | `on`   (read once per start)
 *
 *   off     default; the loop never builds a view and behaviour is
 *           byte-identical to before this slice.
 *   shadow  the view is computed and logged (`[LiveDiet] ... wire=legacy`);
 *           the legacy list still goes on the wire.
 *   on      the view goes on the wire.
 *
 * The flag is stamped with the versionCode it was armed on and reset to OFF
 * when the app is upgraded — an experiment must not outlive its build.
 *
 * ## [F5-gate] Arming on a device (G2)
 *
 * The flag ALONE does not arm: [init] rewrites a flag whose versionCode stamp
 * is missing or differs. Write BOTH files, then restart the app:
 *
 *   PKG=com.openminis.app.clone
 *   V=$(adb shell dumpsys package $PKG | sed -n 's/^.*versionCode=\([0-9][0-9]*\).*$/\1/p' | head -1)
 *   adb shell run-as $PKG sh -c 'echo on > files/context_live_diet'
 *   adb shell run-as $PKG sh -c "echo $V > files/context_live_diet.vc"
 *   adb shell run-as $PKG cat files/context_live_diet.vc      # must be digits only
 *   adb shell am force-stop $PKG
 *
 * [F5-recipe] `dumpsys package` prints `versionCode=152 minSdk=26 targetSdk=35`
 * on ONE line, so an `awk -F=` split yields `152 minSdk`, the stamp fails to
 * parse and the gate silently starts OFF. The sed above takes only the digits;
 * the `cat` is the acceptance check — a stamp that is not exactly [V] means
 * the gate did not arm. A bare `echo on > files/context_live_diet` is
 * rewritten to `off` on the next start by design — the same rule as
 * sse_native/body_native.
 *
 * The enum and the gate live in `data/` (Android layer); the view itself
 * lives in `engine/` because it operates on EngineMessage. Splitting them
 * keeps `engine/` free of Android imports.
 */
enum class LiveDietMode { OFF, SHADOW, ON }

internal object ContextLiveDietFlag {

    private const val TAG = "ContextLiveDiet"
    private const val FLAG_FILE = "context_live_diet"
    private const val STAMP_FILE = "context_live_diet.vc"

    /** Read the flag once at process start and return the armed mode. */
    fun init(context: Context): LiveDietMode {
        val mode = try {
            val dir = context.filesDir
            val flag = File(dir, FLAG_FILE)
            val stamp = File(dir, STAMP_FILE)
            val stored = parseStamp(if (stamp.exists()) stamp.readText() else null)
            val current = currentVersionCode(context)
            if (current == Int.MIN_VALUE || mustResetOnUpgrade(stored, current)) {
                // Upgrade (or unknown build): never let an experiment outlive it.
                if (flag.exists()) flag.writeText("off")
                if (current != Int.MIN_VALUE) stamp.writeText(current.toString())
                LiveDietMode.OFF
            } else {
                val parsed = parseMode(if (flag.exists()) flag.readText() else null)
                if (parsed != LiveDietMode.OFF) stamp.writeText(current.toString())
                parsed
            }
        } catch (e: Exception) {
            Log.w(TAG, "init failed: ${e.message}")
            LiveDietMode.OFF
        }
        Log.i(TAG, "context_live_diet mode=$mode")
        return mode
    }

    fun parseMode(raw: String?): LiveDietMode = when (raw?.trim()?.lowercase()) {
        "shadow" -> LiveDietMode.SHADOW
        "on" -> LiveDietMode.ON
        else -> LiveDietMode.OFF
    }

    fun mustResetOnUpgrade(storedArmedAt: Int, currentVersionCode: Int): Boolean =
        storedArmedAt != currentVersionCode

    /**
     * The stamp must be the bare versionCode. Anything else — including the
     * `152 minSdk=26` a naive `dumpsys` parse produces — is "not armed":
     * folding it to Int.MIN_VALUE makes [mustResetOnUpgrade] reset the flag
     * instead of letting a malformed experiment run.
     */
    fun parseStamp(raw: String?): Int = raw?.trim()?.toIntOrNull() ?: Int.MIN_VALUE

    private fun currentVersionCode(context: Context): Int = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        // same minSdk-26-safe read as BodyNative/SseNative (longVersionCode is API 28)
        @Suppress("DEPRECATION")
        info.versionCode
    } catch (_: PackageManager.NameNotFoundException) {
        Int.MIN_VALUE
    } catch (_: Exception) {
        Int.MIN_VALUE
    }
}
