package com.openminis.app.data

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import java.io.File

/**
 * [P5-context-native] Gate for the native context kernel
 * ([ContextNative] over `miniscore::context`).
 *
 * Same file-flag convention as `context_live_diet` / `context_image_diet` /
 * `sse_native` / `body_native`, so the mode flips with no UI and no rebuild:
 *
 *   files/context_native  ->  `off` | `shadow` | `on`   (read once per start)
 *
 *   off     default; every call returns null and the Kotlin reference path
 *           runs unchanged (byte-identical to before this slice).
 *   shadow  Kotlin drives; the same input is also rendered and executed in
 *           Rust and the two canonical JSON outputs are compared byte-for-byte
 *           (`[ContextNative] mode=shadow op=... equal=...` logged per call).
 *   on      the Rust result is decoded and used; if the .so is missing or the
 *           native side returns null/unreadable output, callers fall back to
 *           the Kotlin reference (`?:` at the call site).
 *
 * The flag is stamped with the versionCode it was armed on and reset to OFF
 * when the app is upgraded — an experiment must not outlive its build.
 *
 * ## Arming on a device (G2)
 *
 * The flag ALONE does not arm: [init] rewrites a flag whose versionCode stamp
 * is missing or differs. Write BOTH files, then restart the app:
 *
 *   PKG=com.openminis.app.clone
 *   V=$(adb shell dumpsys package $PKG | sed -n 's/^.*versionCode=\([0-9][0-9]*\).*$/\1/p' | head -1)
 *   adb shell run-as $PKG sh -c 'echo shadow > files/context_native'
 *   adb shell run-as $PKG sh -c "echo $V > files/context_native.vc"
 *   adb shell run-as $PKG cat files/context_native.vc      # must be digits only
 *   adb shell am force-stop $PKG
 *
 * (arm `context_live_diet` / `context_image_diet` the same way when the
 * diet views should run too; `context_native=shadow` alone still compares
 * the diet views once per turn/round and the estimator/budget/policy on the
 * engine path).
 *
 * For the G2 token check prefer `context_live_diet=on` with
 * `context_native=off` (same token win, zero JNI overhead); use
 * `context_native=shadow` first to collect `equal=true` parity lines for all
 * five ops, and only arm `context_native=on` after that.
 *
 * [F5-recipe] `dumpsys package` prints `versionCode=152 minSdk=26 targetSdk=35`
 * on ONE line, so an `awk -F=` split yields `152 minSdk`, the stamp fails to
 * parse and the gate silently starts OFF. The sed above takes only the digits;
 * the `cat` is the acceptance check — a stamp that is not exactly [V] means
 * the gate did not arm.
 */
enum class ContextNativeMode { OFF, SHADOW, ON }

internal object ContextNativeFlag {

    private const val TAG = "ContextNative"
    const val FLAG_FILE = "context_native"
    const val STAMP_FILE = "context_native.vc"

    /** Read the flag once at process start and return the armed mode. */
    fun init(context: Context): ContextNativeMode {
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
                ContextNativeMode.OFF
            } else {
                val parsed = parseMode(if (flag.exists()) flag.readText() else null)
                if (parsed != ContextNativeMode.OFF) stamp.writeText(current.toString())
                parsed
            }
        } catch (e: Exception) {
            Log.w(TAG, "init failed: ${e.message}")
            ContextNativeMode.OFF
        }
        Log.i(TAG, "context_native mode=$mode")
        return mode
    }

    fun parseMode(raw: String?): ContextNativeMode = when (raw?.trim()?.lowercase()) {
        "shadow" -> ContextNativeMode.SHADOW
        "on" -> ContextNativeMode.ON
        else -> ContextNativeMode.OFF
    }

    fun mustResetOnUpgrade(storedArmedAt: Int, currentVersionCode: Int): Boolean =
        storedArmedAt != currentVersionCode

    /**
     * The stamp must be the bare versionCode. Anything else — including the
     * `152 minSdk=26` a naive `dumpsys` parse produces — is "not armed":
     * folding it to Int.MIN_VALUE makes [mustResetOnUpgrade] reset the flag.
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
