package com.openminis.app.data

import com.openminis.app.data.model.LLMMessage
import com.openminis.app.engine.ContextLiveDiet
import com.openminis.app.engine.EngineMessage
import com.openminis.app.logging.AppLogger
import com.openminis.app.nativecore.MinisCore

/**
 * [P5-context-native] Kotlin side of the native context kernel
 * (`miniscore::context`) and the `files/context_native` gate.
 *
 * The pure functions are the Kotlin objects next to this file; this object
 * only decides WHICH implementation runs:
 *
 *   OFF     every method returns null; callers keep the Kotlin reference path
 *           and nothing changes on the wire (byte-identical request).
 *   SHADOW  the Kotlin result is computed and returned, AND the same input is
 *           sent through the native op; both canonical JSON outputs are
 *           compared byte-for-byte and one `[ContextNative] mode=shadow ...`
 *           line is logged per call (`equal=true/false`, first diff + preview
 *           on mismatch, `native=unavailable` when the .so is missing).
 *   ON      the native result is decoded and returned; null/failure returns
 *           null so the caller's `?: KotlinReference` falls back safely.
 *
 * Callers (engine path only — loop/UI/state/network stay Kotlin):
 *  - [TurnPressure.estimateTokens] / [ProviderModelGateway.contextOverheadTokens]
 *    → [estimateTokens] (TokenEstimator);
 *  - [TurnPressure.thresholdFor] → [policy] (ContextPolicy);
 *  - EngineAgentLoop `[Context]` line → [budget] (ContextWindowBudget);
 *  - EngineAgentLoop diet view → [liveDietView] (ContextLiveDiet);
 *  - [ImageCountDiet.gate] → [imageCountDietView] (ImageCountDiet).
 *
 * `nativeCall` is an internal test seam; production uses
 * [MinisCore.contextOp] (guarded: null when the .so is absent or anything
 * fails, including a Rust panic).
 */
object ContextNative {

    @Volatile
    var mode: ContextNativeMode = ContextNativeMode.OFF

    /** Log seam: null -> AppLogger; tests install a recorder. */
    @Volatile
    var sink: ((String) -> Unit)? = null

    /** Test seam: production calls the guarded JNI wrapper. */
    @Volatile
    internal var nativeCall: (Int, ByteArray) -> ByteArray? = { op, input ->
        MinisCore.contextOp(op, input)
    }

    internal const val OP_ESTIMATE = 1
    internal const val OP_BUDGET = 2
    internal const val OP_POLICY = 3
    internal const val OP_LIVE_DIET = 4
    internal const val OP_IMAGE_DIET = 5

    data class Budget(val reserve: Int, val threshold: Int)

    // ---- ops ----

    fun estimateTokens(chars: Long): Int? {
        val armed = mode
        if (armed == ContextNativeMode.OFF) return null
        val input = ContextCodec.estimateInput(chars).toByteArray(Charsets.UTF_8)
        val nativeOut = nativeCall(OP_ESTIMATE, input)
        if (armed == ContextNativeMode.SHADOW) {
            val legacy = TokenEstimator.ofChars(chars)
            shadowReport(
                "estimate",
                ContextCodec.estimateOutput(legacy).toByteArray(Charsets.UTF_8),
                nativeOut,
            )
            return legacy
        }
        val decoded = nativeOut?.let { ContextCodec.decodeEstimate(it) }
        if (decoded == null) onFailure("estimate", nativeOut, armed)
        return decoded
    }

    fun budget(window: Int, maxOutputTokens: Int = 0): Budget? {
        val armed = mode
        if (armed == ContextNativeMode.OFF) return null
        val input = ContextCodec.budgetInput(window, maxOutputTokens).toByteArray(Charsets.UTF_8)
        val nativeOut = nativeCall(OP_BUDGET, input)
        if (armed == ContextNativeMode.SHADOW) {
            val legacy = Budget(
                ContextWindowBudget.reserveTokens(window, maxOutputTokens),
                ContextWindowBudget.threshold(window, maxOutputTokens),
            )
            shadowReport(
                "budget",
                ContextCodec.budgetOutput(legacy.reserve, legacy.threshold)
                    .toByteArray(Charsets.UTF_8),
                nativeOut,
            )
            return legacy
        }
        val decoded = nativeOut?.let { ContextCodec.decodeBudget(it) }
        if (decoded == null) onFailure("budget", nativeOut, armed)
        return decoded
    }

    fun policy(
        contextWindow: Int,
        maxOutputTokens: Int = 0,
        estimatedTokens: Int = 0,
    ): ContextPolicy? {
        val armed = mode
        if (armed == ContextNativeMode.OFF) return null
        val input = ContextCodec.policyInput(contextWindow, maxOutputTokens, estimatedTokens)
            .toByteArray(Charsets.UTF_8)
        val nativeOut = nativeCall(OP_POLICY, input)
        if (armed == ContextNativeMode.SHADOW) {
            val legacy = ContextPolicy.forContextWindow(contextWindow, maxOutputTokens)
            shadowReport(
                "policy",
                ContextCodec.policyOutput(legacy, estimatedTokens, contextWindow)
                    .toByteArray(Charsets.UTF_8),
                nativeOut,
            )
            return legacy
        }
        val decoded = nativeOut?.let {
            ContextCodec.decodePolicy(it, estimatedTokens, contextWindow)
        }
        if (decoded == null) onFailure("policy", nativeOut, armed)
        return decoded
    }

    fun liveDietView(
        messages: List<EngineMessage>,
        keepRecentGroups: Int = ContextLiveDiet.DEFAULT_KEEP_RECENT_GROUPS,
        minCharsToClear: Int = ContextLiveDiet.DEFAULT_MIN_CHARS_TO_CLEAR,
    ): ContextLiveDiet.View? {
        val armed = mode
        if (armed == ContextNativeMode.OFF) return null
        val input = ContextCodec.liveDietInput(messages, keepRecentGroups, minCharsToClear)
            .toByteArray(Charsets.UTF_8)
        val nativeOut = nativeCall(OP_LIVE_DIET, input)
        if (armed == ContextNativeMode.SHADOW) {
            val legacy = ContextLiveDiet.view(messages, keepRecentGroups, minCharsToClear)
            shadowReport(
                "liveDiet",
                ContextCodec.liveDietOutput(messages, legacy).toByteArray(Charsets.UTF_8),
                nativeOut,
            )
            return legacy
        }
        val decoded = nativeOut?.let {
            ContextCodec.decodeLiveDiet(it, messages, keepRecentGroups, minCharsToClear)
        }
        if (decoded == null) onFailure("liveDiet", nativeOut, armed)
        return decoded
    }

    fun imageCountDietView(
        messages: List<LLMMessage>,
        keepRecentImages: Int = ImageCountDiet.DEFAULT_KEEP_RECENT_IMAGES,
        currentImageCount: Int = 0,
    ): ImageCountDiet.View? {
        val armed = mode
        if (armed == ContextNativeMode.OFF) return null
        val input = ContextCodec.imageDietInput(messages, keepRecentImages, currentImageCount)
            .toByteArray(Charsets.UTF_8)
        val nativeOut = nativeCall(OP_IMAGE_DIET, input)
        if (armed == ContextNativeMode.SHADOW) {
            val legacy = ImageCountDiet.view(messages, keepRecentImages, currentImageCount)
            shadowReport(
                "imageDiet",
                ContextCodec.imageDietOutput(messages, legacy).toByteArray(Charsets.UTF_8),
                nativeOut,
            )
            return legacy
        }
        val decoded = nativeOut?.let { ContextCodec.decodeImageDiet(it, messages) }
        if (decoded == null) onFailure("imageDiet", nativeOut, armed)
        return decoded
    }

    // ---- logging ----

    private fun shadowReport(op: String, legacy: ByteArray, nativeOut: ByteArray?) {
        if (nativeOut == null) {
            log(
                "[ContextNative] mode=shadow op=$op equal=false native=unavailable " +
                    "legacyBytes=${legacy.size}",
            )
            return
        }
        if (nativeOut.contentEquals(legacy)) {
            log("[ContextNative] mode=shadow op=$op equal=true bytes=${legacy.size}")
            return
        }
        log(
            "[ContextNative] mode=shadow op=$op equal=false legacyBytes=${legacy.size} " +
                "nativeBytes=${nativeOut.size} firstDiff=${firstDiff(legacy, nativeOut)} " +
                "legacy=${preview(legacy)} native=${preview(nativeOut)}",
        )
    }

    private fun onFailure(op: String, raw: ByteArray?, armed: ContextNativeMode) {
        if (armed != ContextNativeMode.ON) return
        log(
            "[ContextNative] mode=on op=$op " +
                "native=${if (raw == null) "null" else "unreadable"} fallback=kotlin",
        )
    }

    private fun log(line: String) {
        val recorder = sink
        if (recorder != null) {
            recorder(line)
        } else {
            AppLogger.info("ContextNative", line)
        }
    }

    private fun firstDiff(a: ByteArray, b: ByteArray): Int {
        val n = minOf(a.size, b.size)
        for (i in 0 until n) if (a[i] != b[i]) return i
        return if (a.size == b.size) -1 else n
    }

    private fun preview(bytes: ByteArray): String {
        val n = minOf(bytes.size, 120)
        return String(bytes, 0, n, Charsets.UTF_8)
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace('\t', ' ')
    }
}
