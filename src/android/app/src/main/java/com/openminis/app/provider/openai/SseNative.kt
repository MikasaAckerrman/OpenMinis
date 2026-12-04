package com.openminis.app.provider.openai

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.openminis.app.logging.AppLogger
import com.openminis.app.nativecore.MinisCore
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

/**
 * [W3-D1] Gate, decoder and shadow oracle for the native SSE fast path
 * (miniscore R2 — `sse.rs`).
 *
 * What the fast path is: instead of org.json building the FULL tree of
 * every chat-completions chunk, Rust walks only the ~12 keys
 * OpenAIProvider's loop reads and hands back a binary tree-record of that
 * subtree; [decodeRecord] rebuilds the same org.json objects from it
 * without parsing a character. The loop is handed the tree and stays
 * untouched.
 *
 * The gate is a file, so it flips with no UI and no rebuild:
 *
 *   files/sse_native   →  `off` | `shadow` | `on`    (read once per start)
 *
 *   off     default, and anything the file does not spell out above.
 *           [newStats] returns null and the loop runs the plain org.json
 *           parse it always has — the .so is never even loaded.
 *   shadow  org.json drives (behavior is EXACTLY the off-state) while the
 *           native tree is built on the side and held against it per
 *           event. Produces the numbers the on-state has to earn: both
 *           paths are timed, every difference is counted.
 *   on      the native tree feeds the loop. Whatever Rust does not mirror
 *           strictly still goes through org.json (scanner fallback).
 *
 * [T-swap-flag-cross-build] Like the engine-swap flag, this one is stamped
 * with the versionCode it was armed on and reset to OFF when the app is
 * upgraded — an experiment must not outlive its build.
 *
 * Stats are plain fields: one [Stats] belongs to one stream, and a stream
 * is read by one thread.
 */
internal object SseNative {

    private const val TAG = "SseNative"
    private const val FLAG_FILE = "sse_native"
    private const val STAMP_FILE = "sse_native.vc"

    enum class Mode { OFF, SHADOW, ON }

    @Volatile
    private var mode: Mode = Mode.OFF

    // ---- gate ----

    fun init(context: Context) {
        try {
            val dir = context.filesDir
            val flag = File(dir, FLAG_FILE)
            val stamp = File(dir, STAMP_FILE)
            val current = currentVersionCode(context)
            val stored = try {
                stamp.readText().trim().toIntOrNull() ?: Int.MIN_VALUE
            } catch (_: Exception) {
                Int.MIN_VALUE
            }
            // The flag belongs to one build. A version that cannot be read is
            // no version to trust a flag with either — that resets as well.
            if (current == Int.MIN_VALUE || mustResetOnUpgrade(stored, current)) {
                // remove the previous build's experiment — or at least neutralize it
                if (!flag.delete() && flag.exists()) {
                    try {
                        flag.writeText("off")
                    } catch (_: Exception) {
                        // unreadable below anyway → OFF
                    }
                }
                if (current != Int.MIN_VALUE) {
                    try {
                        stamp.writeText(current.toString())
                    } catch (_: Exception) {
                        // unsaved stamp → the next start resets again, which is the safe side
                    }
                }
            }
            mode = parseMode(try {
                if (flag.exists()) flag.readText() else null
            } catch (_: Exception) {
                null
            })
        } catch (e: Exception) {
            mode = Mode.OFF
            Log.w(TAG, "gate unreadable — staying off: ${e.message}")
        }
        // The .so loads lazily on the first armed stream; never touch it while off.
        if (mode == Mode.OFF) Log.i(TAG, "sse_native mode=off") else Log.i(TAG, "sse_native mode=$mode available=${MinisCore.available}")
    }

    /** Pure: `on` / `shadow` / anything else at all → OFF. Deny by default. */
    fun parseMode(raw: String?): Mode = when (raw?.trim()?.lowercase()) {
        "on" -> Mode.ON
        "shadow" -> Mode.SHADOW
        else -> Mode.OFF
    }

    /** Pure: reset unless the flag was armed on exactly this build. [Int.MIN_VALUE] = never stamped. */
    fun mustResetOnUpgrade(storedArmedAt: Int, currentVersionCode: Int): Boolean =
        storedArmedAt != currentVersionCode

    private fun currentVersionCode(context: Context): Int = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        info.versionCode
    } catch (_: PackageManager.NameNotFoundException) {
        Int.MIN_VALUE
    }

    /** Null = the fast path is off: the loop pays nothing but this call. */
    fun newStats(): Stats? {
        val m = mode
        return if (m == Mode.OFF || !MinisCore.available) null else Stats(m)
    }

    // ---- the seam OpenAIProvider calls, in loop order ----

    class Resolved internal constructor(
        /** The tree the loop consumes — null tells the caller to run the org.json parse. */
        val event: JSONObject?,
        /** Shadow mode: native's tree, held against org.json's once that exists. */
        val shadow: JSONObject?,
    ) {
        private var judged = false

        /** Shadow: org.json produced [orgEvent] — a mismatch if native's tree tells another story. */
        fun verify(orgEvent: JSONObject, stats: Stats?) {
            if (shadow == null || judged || stats == null) return
            judged = true
            val same = try {
                sameSurface(orgEvent, shadow)
            } catch (_: Exception) {
                false
            }
            if (!same) stats.mismatches++
        }

        /** Shadow: org.json refused the event. Native having a tree for it is a mismatch. */
        fun dropped(stats: Stats?) {
            if (shadow == null || judged || stats == null) return
            judged = true
            stats.mismatches++
        }
    }

    fun parse(payload: String, stats: Stats?): Resolved? =
        parseWith(payload, stats) { MinisCore.parseSse(payload.toByteArray(Charsets.UTF_8)) }

    /** [parse] with the record source as a parameter — the bookkeeping is the production one. */
    internal fun parseWith(payload: String, stats: Stats?, record: () -> ByteArray?): Resolved? {
        stats ?: return null
        stats.events++
        stats.chars += payload.length
        val t0 = System.nanoTime()
        var tree: JSONObject? = null
        try {
            val bytes = record()
            if (bytes == null) {
                // the scanner delegates: not strict JSON in the consumed shape,
                // or nothing the loop reads
                stats.rejected++
            } else {
                try {
                    tree = decodeRecord(bytes)
                } catch (_: Exception) {
                    // the record and this decoder disagree — a contract bug;
                    // org.json decides, and the first one is logged
                    stats.corrupt++
                    stats.noteCorrupt(bytes)
                }
            }
        } catch (_: Exception) {
            // the bridge itself failed (a JNI exception, …) — org.json decides
            stats.bridgeErrors++
        }
        stats.nativeNs += System.nanoTime() - t0
        val t = tree
        if (t == null) {
            // no tree: the caller's org.json parse is the fallback, and the
            // counter that says why was already bumped above
            return null
        }
        stats.hits++
        return if (stats.mode == Mode.ON) Resolved(t, null) else Resolved(null, t)
    }

    /** The org.json parse the loop has always run — timed where shadow needs it. */
    fun legacy(payload: String, stats: Stats?): JSONObject {
        if (stats == null || stats.mode != Mode.SHADOW) return JSONObject(payload)
        val t0 = System.nanoTime()
        try {
            return JSONObject(payload)
        } finally {
            stats.orgJsonNs += System.nanoTime() - t0
        }
    }

    /** One line per stream — the numbers the default has to be earned on. */
    fun logSummary(stats: Stats, model: String) {
        AppLogger.info("OpenAIProvider", "[T321] sseNative ${stats.summary()} model=$model")
    }

    class Stats internal constructor(val mode: Mode) {
        // Plain fields on purpose: one Stats belongs to one stream, and a
        // stream is read by one thread.
        var events = 0
        var hits = 0
        /** Scanner delegated: fallback by design. */
        var rejected = 0
        /** Rust produced a record this decoder refused — a contract bug, never silent. */
        var corrupt = 0
        /** The bridge call itself failed. */
        var bridgeErrors = 0
        /** Shadow: native's tree and org.json's disagree. */
        var mismatches = 0
        var chars = 0L
        var nativeNs = 0L
        var orgJsonNs = 0L
        private var corruptLogged = false

        val fallbacks: Int get() = rejected + corrupt + bridgeErrors

        fun summary(): String =
            "mode=${mode.name.lowercase()} events=$events hits=$hits fallbacks=$fallbacks" +
                "(rejected=$rejected corrupt=$corrupt bridge=$bridgeErrors) mismatches=$mismatches" +
                " chars=$chars nativeUs=${nativeNs / 1000} orgJsonUs=${orgJsonNs / 1000}"

        fun noteCorrupt(bytes: ByteArray) {
            if (corruptLogged) return
            corruptLogged = true
            AppLogger.warning(
                TAG,
                "[T321] sseNative: record refused by the decoder (len=${bytes.size}): " +
                    bytes.take(64).joinToString("") { "%02x".format(it) }
            )
        }
    }

    // ---- record decoder: the layout of sse.rs `record`, mirrored 1:1 ----

    private const val FORMAT = 0x01
    private const val T_NULL = 0x00
    private const val T_STRING = 0x01
    private const val T_INT = 0x02
    private const val T_RAW = 0x03
    private const val T_OBJECT = 0x04
    private const val T_ARRAY = 0x05

    /** A record defect: truncation, a foreign tag, a key out of place. */
    private class Bad : RuntimeException("bad sse record")

    /** One keyed value of the tree: its JSON name, its tag, and — for a container — what sits inside. */
    private class Slot(val name: String, val tag: Int, val inner: Slots?)

    /** The keys an object of this tree may carry, by key id. Anything else there is a defect. */
    private class Slots(val byId: Map<Int, Slot>)

    private val FUNCTION_S = Slots(
        mapOf(
            12 to Slot("name", T_STRING, null),
            13 to Slot("arguments", T_STRING, null),
        )
    )
    private val TOOL_CALL_S = Slots(
        mapOf(
            9 to Slot("index", T_INT, null),
            10 to Slot("id", T_STRING, null),
            11 to Slot("function", T_OBJECT, FUNCTION_S),
        )
    )
    private val DELTA_S = Slots(
        mapOf(
            3 to Slot("content", T_STRING, null),
            4 to Slot("reasoning_content", T_STRING, null),
            5 to Slot("reasoning", T_STRING, null),
            6 to Slot("tool_calls", T_ARRAY, TOOL_CALL_S),
        )
    )
    private val CHOICE_S = Slots(
        mapOf(
            2 to Slot("delta", T_OBJECT, DELTA_S),
            7 to Slot("finish_reason", T_STRING, null),
        )
    )
    private val ROOT_S = Slots(
        mapOf(
            1 to Slot("choices", T_ARRAY, CHOICE_S),
            8 to Slot("usage", T_RAW, null),
        )
    )

    /** Bounds-checked cursor over a record. */
    private class Rec(val b: ByteArray) {
        var p = 0

        fun u8(): Int {
            if (p >= b.size) throw Bad()
            return b[p++].toInt() and 0xff
        }

        fun i32(): Int {
            if (p + 4 > b.size) throw Bad()
            val v = (b[p].toLong() and 0xff) or
                ((b[p + 1].toLong() and 0xff) shl 8) or
                ((b[p + 2].toLong() and 0xff) shl 16) or
                ((b[p + 3].toLong() and 0xff) shl 24)
            p += 4
            return v.toInt()
        }

        /** `i32 len + bytes`. A negative length, or one running past the end, is a defect. */
        fun bytes(): ByteArray {
            val n = i32()
            if (n < 0 || n > b.size - p) throw Bad()
            return b.copyOfRange(p, p + n).also { p += n }
        }
    }

    /**
     * Record bytes → the org.json tree the loop reads. Throws on any defect;
     * the caller turns that into the org.json path.
     *
     * Every proper prefix of a valid record throws: lengths are checked
     * against the bytes actually present, and the root must end exactly
     * where the record does.
     */
    fun decodeRecord(bytes: ByteArray): JSONObject {
        val r = Rec(bytes)
        if (r.u8() != FORMAT) throw Bad()
        if (r.u8() != T_OBJECT) throw Bad()
        val root = obj(r, ROOT_S)
        if (r.p != bytes.size) throw Bad()
        return root
    }

    /** A value as [slot] describes it: `null`, or exactly the slot's own tag. */
    private fun value(r: Rec, slot: Slot): Any {
        val tag = r.u8()
        if (tag == T_NULL) return JSONObject.NULL
        if (tag != slot.tag) throw Bad()
        return when (tag) {
            T_STRING -> String(r.bytes(), Charsets.UTF_8)
            T_INT -> r.i32()
            T_RAW -> parseUsage(String(r.bytes(), Charsets.UTF_8))
            T_OBJECT -> obj(r, slot.inner!!)
            T_ARRAY -> arr(r, slot.inner!!)
            else -> throw Bad()
        }
    }

    private fun obj(r: Rec, schema: Slots): JSONObject {
        val out = JSONObject()
        var n = r.i32()
        // more members than the position has keys is a defect, and so is any key twice
        if (n < 0 || n > schema.byId.size) throw Bad()
        var seen = 0
        while (n-- > 0) {
            val id = r.u8()
            if (id >= 32 || (seen and (1 shl id)) != 0) throw Bad()
            seen = seen or (1 shl id)
            val slot = schema.byId[id] ?: throw Bad()
            out.put(slot.name, value(r, slot))
        }
        return out
    }

    /** An array of objects — each takes the schema of the array's slot. */
    private fun arr(r: Rec, schema: Slots): JSONArray {
        val out = JSONArray()
        var n = r.i32()
        if (n < 0) throw Bad()
        while (n-- > 0) {
            if (r.u8() != T_OBJECT) throw Bad()
            out.put(obj(r, schema))
        }
        return out
    }

    /**
     * `usage` travels as its verbatim wire text: org.json parses it exactly
     * as it would have inside the event, schema unknown to Rust.
     */
    private fun parseUsage(text: String): JSONObject {
        val tokener = JSONTokener(text)
        val v = tokener.nextValue()
        if (v !is JSONObject) throw Bad()
        // nothing may follow the object; how the tokener reports EOF is its business
        val trailing = try {
            tokener.nextClean()
        } catch (_: JSONException) {
            '\u0000'
        }
        if (trailing != '\u0000') throw Bad()
        return v
    }

    // ---- shadow oracle: what the loop reads is all that may differ ----

    private val DELTA_KEYS = listOf("content", "reasoning_content", "reasoning")
    private val FUNCTION_KEYS = listOf("name", "arguments")

    /**
     * The part of an event the loop reads — the native tree must equal
     * exactly this. Every consumed key keeps its absent / null / value
     * distinction (the record mirrors presence, and so must the oracle); of
     * `choices` only element 0 exists for the loop.
     */
    fun prune(event: JSONObject): JSONObject {
        val out = JSONObject()
        if (event.has("choices")) {
            if (event.isNull("choices")) {
                out.put("choices", JSONObject.NULL)
            } else event.optJSONArray("choices")?.let { choices ->
                val kept = JSONArray()
                if (choices.length() > 0) kept.put(pruneChoice(choices.getJSONObject(0)))
                out.put("choices", kept)
            }
        }
        if (event.has("usage")) out.put("usage", event.get("usage"))
        return out
    }

    private fun pruneChoice(c: JSONObject): JSONObject {
        val choice = JSONObject()
        if (c.has("delta")) {
            if (c.isNull("delta")) {
                choice.put("delta", JSONObject.NULL)
            } else c.optJSONObject("delta")?.let { choice.put("delta", pruneDelta(it)) }
        }
        if (c.has("finish_reason")) choice.put("finish_reason", c.get("finish_reason"))
        return choice
    }

    private fun pruneDelta(d: JSONObject): JSONObject {
        val delta = JSONObject()
        for (k in DELTA_KEYS) if (d.has(k)) delta.put(k, d.get(k))
        if (d.has("tool_calls")) {
            if (d.isNull("tool_calls")) {
                delta.put("tool_calls", JSONObject.NULL)
            } else d.optJSONArray("tool_calls")?.let { calls ->
                val kept = JSONArray()
                for (i in 0 until calls.length()) kept.put(pruneToolCall(calls.getJSONObject(i)))
                delta.put("tool_calls", kept)
            }
        }
        return delta
    }

    private fun pruneToolCall(tc: JSONObject): JSONObject {
        val call = JSONObject()
        if (tc.has("index")) call.put("index", tc.get("index"))
        if (tc.has("id")) call.put("id", tc.get("id"))
        if (tc.has("function")) {
            if (tc.isNull("function")) {
                call.put("function", JSONObject.NULL)
            } else tc.optJSONObject("function")?.let { fn ->
                val f = JSONObject()
                for (k in FUNCTION_KEYS) if (fn.has(k)) f.put(k, fn.get(k))
                call.put("function", f)
            }
        }
        return call
    }

    /** Order-insensitive fingerprint of a tree: keys sorted, strings quoted. */
    fun canonical(v: Any?): String = when (v) {
        is JSONObject -> v.keys().asSequence().sorted()
            .joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(v.get(it)) }
        is JSONArray -> (0 until v.length()).joinToString(",", "[", "]") { canonical(v.get(it)) }
        is String -> JSONObject.quote(v)
        null, JSONObject.NULL -> "null"
        is Boolean, is Number -> v.toString()
        else -> JSONObject.quote(v.toString())
    }

    /** Do the two events read the same to the loop? (Everything else is ignored.) */
    fun sameSurface(a: JSONObject, b: JSONObject): Boolean =
        canonical(prune(a)) == canonical(prune(b))
}
