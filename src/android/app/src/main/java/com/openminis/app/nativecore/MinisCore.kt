package com.openminis.app.nativecore

import android.util.Log
import androidx.annotation.Keep

/**
 * [W3-subplan Phase B] JNI bridge to the Rust `miniscore` core — the phone-side
 * hot path for the LLM round: SSE event scanning (R2) and one-pass wire-body
 * rendering (R1). The .so is built by the APK workflow (build.yml Phase C) for
 * both ABIs; on any device or ABI where it is absent, [available] is false and
 * every bridge call returns null — callers fall back to the existing
 * org.json path. Correctness is delegated, never assumed.
 *
 * Contracts:
 * - Pure ByteArray in/out (standard UTF-8) — JNI String crossing uses
 *   modified UTF-8 and re-encodes supplementary chars, so chat text with
 *   emoji must NOT cross as String. Bytes are immune.
 * - Null on any native failure, including a Rust panic (the glue catches
 *   unwinds — the cdylib must never abort the app).
 * - All calls are pure functions with no shared state — safe under the
 *   32-stream concurrency by design (W3-subplan risk note).
 *
 * [B2] @Keep + proguard-rules.pro: the JNI symbol names bind the class and
 * method names at the Rust side (Java_com_openminis_app_nativecore_*), so
 * minification must not rename either.
 */
@Keep
object MinisCore {

    private const val TAG = "MinisCore"

    /** True once libminiscore.so loaded; false → callers use the Kotlin path. */
    @Volatile
    var available: Boolean = false
        private set

    init {
        available = try {
            System.loadLibrary("miniscore")
            true
        } catch (t: Throwable) {
            // Missing .so (ABI without the lib, CI unit tests, degraded build) —
            // not an error for the user; the Kotlin path is the fallback.
            Log.w(TAG, "libminiscore.so unavailable: ${t.message}")
            false
        }
    }

    /**
     * SSE event payload (UTF-8 bytes of the text after `data:`) → the binary
     * tree-record of the consumed subtree (layout in sse.rs `record`), or
     * null when the payload is not mirrorable (not strict JSON in the
     * consumed shape, nothing the loop reads, a Responses-API event), the
     * input is not valid UTF-8, or the native side failed. Null always
     * means: org.json parses it.
     */
    external fun nativeParseSse(payload: ByteArray): ByteArray?

    /**
     * Header + messages record streams → the full openai-chat wire body bytes
     * (see body::render_body_openai in the crate), or null on any malformed
     * stream / native failure.
     */
    external fun nativeRenderBody(header: ByteArray, messages: ByteArray): ByteArray?

    /**
     * [P5-context-native] One context op over the JSON protocol: UTF-8 JSON
     * request in, canonical UTF-8 JSON out (op codes and schema in
     * `native/miniscore/src/context/mod.rs`). Null on any malformed input,
     * unknown op, native failure or panic → the caller keeps the Kotlin
     * reference path.
     */
    external fun nativeContextOp(op: Int, input: ByteArray): ByteArray?

    /** Guarded bridge call: null whenever the native path is not usable. */
    fun parseSse(payload: ByteArray): ByteArray? =
        if (available) {
            runCatching { nativeParseSse(payload) }.getOrNull()
        } else {
            null
        }

    /** Guarded bridge call: null whenever the native path is not usable. */
    fun renderBody(header: ByteArray, messages: ByteArray): ByteArray? =
        if (available) {
            runCatching { nativeRenderBody(header, messages) }.getOrNull()
        } else {
            null
        }

    /** Guarded bridge call: null whenever the native path is not usable. */
    fun contextOp(op: Int, input: ByteArray): ByteArray? =
        if (available) {
            runCatching { nativeContextOp(op, input) }.getOrNull()
        } else {
            null
        }
}
