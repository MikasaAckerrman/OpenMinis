package com.openminis.app.data

import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.engine.ContextLiveDiet
import com.openminis.app.engine.EngineMessage
import com.openminis.app.engine.EngineRole
import org.json.JSONObject

/**
 * [P5-context-native] Canonical JSON codec for the native context kernel
 * (`miniscore::context`): request encoders, canonical response writers (the
 * legacy side of the shadow byte comparison) and native-response decoders.
 *
 * Canonical form (must match `src/native/miniscore/src/context/json.rs`
 * byte-for-byte — pinned by the shared vectors in
 * `src/shared/context/context_vectors.json`):
 *
 *  - fixed field order per schema (native context/mod.rs documents each op);
 *  - no whitespace; integers plain decimal; booleans `true`/`false`;
 *  - strings escape `"` `\` and the short control chars `\b \f \n \r \t`,
 *    other < 0x20 as lowercase `\u00xx`; `/` is NOT escaped and non-ASCII
 *    rides as raw UTF-8. This is deliberately NOT org.json.toString():
 *    Android escapes `/` as `\/` and the upstream JVM jar does not, so the
 *    shadow comparison needs one canonical writer both languages implement.
 *
 * The two diet results are EDIT PLANS (index/msg/part → new text or
 * placeholder) rather than full message copies: Kotlin owns the messages and
 * applies the plan to its own parts, so fat tool bodies and image bytes never
 * cross JNI (tool bodies stay in Kotlin entirely) and untouched instances stay
 * untouched.
 */
internal object ContextCodec {

    // ---- canonical string writer ----

    fun appendJsonString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') {
                    sb.append("\\u")
                    val hex = c.code.toString(16)
                    repeat(4 - hex.length) { sb.append('0') }
                    sb.append(hex)
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
    }

    private fun appendNullableJsonString(sb: StringBuilder, s: String?) {
        if (s == null) sb.append("null") else appendJsonString(sb, s)
    }

    // ---- request encoders ----

    fun estimateInput(chars: Long): String = "{\"chars\":$chars}"

    fun budgetInput(window: Int, maxOutputTokens: Int): String =
        "{\"window\":$window,\"maxOutputTokens\":$maxOutputTokens}"

    fun policyInput(contextWindow: Int, maxOutputTokens: Int, estimatedTokens: Int): String =
        "{\"contextWindow\":$contextWindow,\"maxOutputTokens\":$maxOutputTokens," +
            "\"estimatedTokens\":$estimatedTokens}"

    /**
     * [P5-context-native] Metadata-only live-diet request: tool-result bodies
     * and `argsJson` never cross JNI. Each TOOL message sends only its length
     * (`String.length` = UTF-16 units), whether it already starts with the
     * marker, `toolFailed`, and the paired call's path candidate ALREADY
     * resolved by [ContextLiveDiet.pathFrom] — the same org.json-lenient
     * oracle the Kotlin reference uses, so Rust never parses arguments JSON
     * and parity holds even for non-RFC args JSON (single quotes, trailing
     * commas). Assistant rounds only report `hasToolCalls`.
     */
    fun liveDietInput(
        messages: List<EngineMessage>,
        keepRecentGroups: Int,
        minCharsToClear: Int,
    ): String {
        // Same last-call-wins pairing map as ContextLiveDiet.view.
        val argsById = HashMap<String, String>()
        for (m in messages) {
            for (call in m.toolCalls) argsById[call.id] = call.argsJson
        }
        val sb = StringBuilder()
        sb.append("{\"keepRecentGroups\":").append(keepRecentGroups)
            .append(",\"minCharsToClear\":").append(minCharsToClear)
            .append(",\"messages\":[")
        messages.forEachIndexed { i, m ->
            if (i > 0) sb.append(',')
            sb.append("{\"role\":\"").append(m.role.name).append('"')
            if (m.role == EngineRole.ASSISTANT && m.toolCalls.isNotEmpty()) {
                sb.append(",\"hasToolCalls\":true")
            }
            if (m.role == EngineRole.TOOL) {
                sb.append(",\"textLen\":").append(m.text.length)
                sb.append(",\"isStub\":")
                    .append(m.text.startsWith(ContextLiveDiet.MARKER_PREFIX))
                sb.append(",\"toolFailed\":").append(m.toolFailed)
                val path = m.toolCallId?.let { argsById[it] }
                    ?.let { ContextLiveDiet.pathFrom(it) }
                sb.append(",\"path\":")
                appendNullableJsonString(sb, path)
            }
            sb.append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    fun imageDietInput(
        messages: List<LLMMessage>,
        keepRecentImages: Int,
        currentImageCount: Int,
    ): String {
        val sb = StringBuilder()
        sb.append("{\"keepRecentImages\":").append(keepRecentImages)
            .append(",\"currentImageCount\":").append(currentImageCount)
            .append(",\"messages\":[")
        messages.forEachIndexed { i, m ->
            if (i > 0) sb.append(',')
            sb.append("{\"contentParts\":[")
            m.contentParts.forEachIndexed { j, part ->
                if (j > 0) sb.append(',')
                when (part) {
                    is AgentContentPart.Text -> sb.append("{\"kind\":\"TEXT\"}")
                    is AgentContentPart.ToolUse -> sb.append("{\"kind\":\"TOOL_USE\"}")
                    is AgentContentPart.ImageData -> {
                        sb.append("{\"kind\":\"IMAGE_DATA\",\"dataLen\":")
                            .append(part.data.size)
                            .append(",\"linuxPath\":")
                        appendNullableJsonString(sb, part.linuxPath)
                        sb.append('}')
                    }
                    is AgentContentPart.ToolResult -> {
                        sb.append("{\"kind\":\"TOOL_RESULT\",\"hasImage\":")
                            .append(part.imageData != null)
                        if (part.imageData != null) {
                            sb.append(",\"imageDataLen\":").append(part.imageData.size)
                                .append(",\"imageLinuxPath\":")
                            appendNullableJsonString(sb, part.imageLinuxPath)
                        }
                        sb.append('}')
                    }
                }
            }
            sb.append("]}")
        }
        sb.append("]}")
        return sb.toString()
    }

    // ---- canonical response writers (shadow legacy side) ----

    fun estimateOutput(tokens: Int): String = "{\"tokens\":$tokens}"

    fun budgetOutput(reserve: Int, threshold: Int): String =
        "{\"reserve\":$reserve,\"threshold\":$threshold}"

    fun policyOutput(
        policy: ContextPolicy,
        estimatedTokens: Int,
        contextWindow: Int,
    ): String {
        val check = policy.check(estimatedTokens, contextWindow).name
        val warning = policy.checkWarning(estimatedTokens, contextWindow).name
        return "{\"offloadThreshold\":${policy.offloadThreshold}," +
            "\"offloadTarget\":${policy.offloadTarget}," +
            "\"compactThreshold\":${policy.compactThreshold}," +
            "\"autoCompactThreshold\":${policy.autoCompactThreshold}," +
            "\"exhaustedOnly\":${policy.exhaustedOnly}," +
            "\"manualCompactAllowed\":${policy.manualCompactAllowed}," +
            "\"check\":\"$check\",\"checkWarning\":\"$warning\"," +
            "\"shouldOffload\":${policy.shouldOffload(estimatedTokens)}}"
    }

    fun liveDietOutput(messages: List<EngineMessage>, view: ContextLiveDiet.View): String {
        val sb = StringBuilder()
        sb.append("{\"groupsTotal\":").append(view.groupsTotal)
            .append(",\"groupsKept\":").append(view.groupsKept)
            .append(",\"cleared\":").append(view.cleared)
            .append(",\"keptOld\":").append(view.keptOld)
            .append(",\"resultCharsBefore\":").append(view.resultCharsBefore)
            .append(",\"resultCharsAfter\":").append(view.resultCharsAfter)
            .append(",\"charsSaved\":").append(view.charsSaved)
            .append(",\"edits\":[")
        var first = true
        for (i in messages.indices) {
            val out = view.messages[i]
            if (out.text == messages[i].text) continue
            if (!first) sb.append(',')
            first = false
            sb.append("{\"index\":").append(i).append(",\"text\":")
            appendJsonString(sb, out.text)
            sb.append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    fun imageDietOutput(messages: List<LLMMessage>, view: ImageCountDiet.View): String {
        val sb = StringBuilder()
        sb.append("{\"imagesTotal\":").append(view.imagesTotal)
            .append(",\"imagesKept\":").append(view.imagesKept)
            .append(",\"imagesElided\":").append(view.imagesElided)
            .append(",\"currentImagesKept\":").append(view.currentImagesKept)
            .append(",\"bytesElided\":").append(view.bytesElided)
            .append(",\"edits\":[")
        var first = true
        for (i in messages.indices) {
            val before = messages[i].contentParts
            val after = view.messages[i].contentParts
            if (before === after) continue
            for (j in before.indices) {
                val a = before[j]
                val b = after[j]
                val kind: String
                val bytes: Int
                val placeholder: String
                when {
                    a is AgentContentPart.ImageData && b is AgentContentPart.Text -> {
                        kind = "IMAGE_DATA"
                        bytes = a.data.size
                        placeholder = b.text
                    }
                    a is AgentContentPart.ToolResult && a.imageData != null &&
                        b is AgentContentPart.ToolResult && b.imageData == null -> {
                        kind = "TOOL_RESULT"
                        bytes = a.imageData.size
                        val prefix = a.content + "\n"
                        placeholder = if (a.content.isEmpty()) b.content
                        else if (b.content.startsWith(prefix)) b.content.substring(prefix.length)
                        else b.content
                    }
                    else -> continue
                }
                if (!first) sb.append(',')
                first = false
                sb.append("{\"msg\":").append(i)
                    .append(",\"part\":").append(j)
                    .append(",\"kind\":\"").append(kind)
                    .append("\",\"bytes\":").append(bytes)
                    .append(",\"placeholder\":")
                appendJsonString(sb, placeholder)
                sb.append('}')
            }
        }
        sb.append("]}")
        return sb.toString()
    }

    // ---- native response decoders (ON path) ----

    fun decodeEstimate(bytes: ByteArray): Int? = runCatching {
        JSONObject(String(bytes, Charsets.UTF_8)).getInt("tokens")
    }.getOrNull()

    fun decodeBudget(bytes: ByteArray): ContextNative.Budget? = runCatching {
        val o = JSONObject(String(bytes, Charsets.UTF_8))
        ContextNative.Budget(o.getInt("reserve"), o.getInt("threshold"))
    }.getOrNull()

    fun decodePolicy(
        bytes: ByteArray,
        estimatedTokens: Int,
        contextWindow: Int,
    ): ContextPolicy? = runCatching {
        val o = JSONObject(String(bytes, Charsets.UTF_8))
        val policy = ContextPolicy(
            offloadThreshold = o.getInt("offloadThreshold"),
            offloadTarget = o.getInt("offloadTarget"),
            compactThreshold = o.getInt("compactThreshold"),
            autoCompactThreshold = o.getInt("autoCompactThreshold"),
            exhaustedOnly = o.getBoolean("exhaustedOnly"),
            manualCompactAllowed = o.getBoolean("manualCompactAllowed"),
        )
        require(policy.check(estimatedTokens, contextWindow).name == o.getString("check"))
        require(
            policy.checkWarning(estimatedTokens, contextWindow).name ==
                o.getString("checkWarning"),
        )
        require(policy.shouldOffload(estimatedTokens) == o.getBoolean("shouldOffload"))
        policy
    }.getOrNull()

    /**
     * Decode and VALIDATE a native live-diet plan against the messages it
     * applies to. The decoder refuses (→ Kotlin fallback) a plan whose
     * counters disagree with the actual TOOL texts plus applied edits, whose
     * group counts disagree with the assistant tool-call rounds, or whose
     * edits target a fresh/failed/small/already-stub message or do not carry
     * the stub marker and original length. This closes the ON path against a
     * stale/buggy native plan silently diverging from the wire.
     */
    fun decodeLiveDiet(
        bytes: ByteArray,
        messages: List<EngineMessage>,
        keepRecentGroups: Int,
        minCharsToClear: Int,
    ): ContextLiveDiet.View? = runCatching {
        val o = JSONObject(String(bytes, Charsets.UTF_8))
        val groupsTotal = o.getInt("groupsTotal")
        val groupsKept = o.getInt("groupsKept")
        val cleared = o.getInt("cleared")
        val keptOld = o.getInt("keptOld")
        val before = o.getInt("resultCharsBefore")
        val after = o.getInt("resultCharsAfter")
        val saved = o.getInt("charsSaved")
        require(groupsTotal >= 0 && groupsKept >= 0 && cleared >= 0 && keptOld >= 0)
        require(before >= 0 && after >= 0)
        require(saved == before - after)
        val edits = o.getJSONArray("edits")
        require(edits.length() == cleared)

        val groupStarts = ArrayList<Int>()
        for (i in messages.indices) {
            val m = messages[i]
            if (m.role == EngineRole.ASSISTANT && m.toolCalls.isNotEmpty()) groupStarts.add(i)
        }
        require(groupsTotal == groupStarts.size)
        require(groupsKept == minOf(groupsTotal, keepRecentGroups))
        val boundary = if (groupsTotal <= keepRecentGroups) {
            0
        } else {
            require(keepRecentGroups > 0)
            groupStarts[groupsTotal - keepRecentGroups]
        }

        val editByIdx = HashMap<Int, String>()
        for (i in 0 until edits.length()) {
            val e = edits.getJSONObject(i)
            val idx = e.getInt("index")
            val newText = e.getString("text")
            require(idx in messages.indices && !editByIdx.containsKey(idx))
            val old = messages[idx]
            require(old.role == EngineRole.TOOL)
            require(idx < boundary)
            require(!old.toolFailed)
            require(old.text.length > minCharsToClear)
            require(!old.text.startsWith(ContextLiveDiet.MARKER_PREFIX))
            val head = "${ContextLiveDiet.MARKER_PREFIX} — ${old.text.length} chars; "
            require(newText.startsWith(head) && newText.endsWith("]"))
            editByIdx[idx] = newText
        }

        var actualBefore = 0
        var actualAfter = 0
        var actualCleared = 0
        var actualKeptOld = 0
        for ((idx, m) in messages.withIndex()) {
            if (m.role != EngineRole.TOOL) continue
            val n = m.text.length
            actualBefore += n
            val newText = editByIdx[idx]
            if (newText != null) {
                actualCleared++
                actualAfter += newText.length
            } else {
                if (idx < boundary) actualKeptOld++
                actualAfter += n
            }
        }
        require(cleared == actualCleared)
        require(keptOld == actualKeptOld)
        require(before == actualBefore)
        require(after == actualAfter)
        require(saved == before - after)

        val out = messages.toMutableList()
        for ((idx, newText) in editByIdx) out[idx] = messages[idx].copy(text = newText)
        ContextLiveDiet.View(
            messages = out,
            groupsTotal = groupsTotal,
            groupsKept = groupsKept,
            cleared = cleared,
            keptOld = keptOld,
            resultCharsBefore = before,
            resultCharsAfter = after,
        )
    }.getOrNull()

    fun decodeImageDiet(
        bytes: ByteArray,
        messages: List<LLMMessage>,
    ): ImageCountDiet.View? = runCatching {
        val o = JSONObject(String(bytes, Charsets.UTF_8))
        val total = o.getInt("imagesTotal")
        val kept = o.getInt("imagesKept")
        val elided = o.getInt("imagesElided")
        val current = o.getInt("currentImagesKept")
        val bytesElided = o.getInt("bytesElided")
        require(total >= 0 && kept >= 0 && elided >= 0 && current >= 0 && bytesElided >= 0)
        require(kept == total - elided)
        val editsArr = o.getJSONArray("edits")
        require(editsArr.length() == elided)

        data class Edit(val kind: String, val placeholder: String)
        val byMsg = HashMap<Int, MutableMap<Int, Edit>>()
        for (i in 0 until editsArr.length()) {
            val e = editsArr.getJSONObject(i)
            val msg = e.getInt("msg")
            val part = e.getInt("part")
            val kind = e.getString("kind")
            val bytesIn = e.getInt("bytes")
            val placeholder = e.getString("placeholder")
            require(msg in messages.indices)
            val partsBefore = messages[msg].contentParts
            require(part in partsBefore.indices)
            val orig = partsBefore[part]
            when (kind) {
                "IMAGE_DATA" -> require(
                    orig is AgentContentPart.ImageData && orig.data.size == bytesIn,
                )
                "TOOL_RESULT" -> require(
                    orig is AgentContentPart.ToolResult &&
                        orig.imageData != null && orig.imageData.size == bytesIn,
                )
                else -> throw IllegalArgumentException("unknown image edit kind $kind")
            }
            val perMsg = byMsg.getOrPut(msg) { HashMap() }
            require(perMsg.put(part, Edit(kind, placeholder)) == null)
        }

        val out = ArrayList<LLMMessage>(messages.size)
        for (i in messages.indices) {
            val edits = byMsg[i]
            if (edits == null) {
                out.add(messages[i])
                continue
            }
            val parts = messages[i].contentParts.toMutableList()
            for ((pi, edit) in edits) {
                val orig = parts[pi]
                parts[pi] = when (edit.kind) {
                    "IMAGE_DATA" -> AgentContentPart.Text(edit.placeholder)
                    else -> {
                        val tr = orig as AgentContentPart.ToolResult
                        val content = if (tr.content.isEmpty()) edit.placeholder
                        else tr.content + "\n" + edit.placeholder
                        tr.copy(
                            content = content,
                            imageData = null,
                            imageMimeType = null,
                            imageLinuxPath = null,
                        )
                    }
                }
            }
            out.add(messages[i].copy(contentParts = parts))
        }
        ImageCountDiet.View(
            messages = out,
            imagesTotal = total,
            imagesKept = kept,
            imagesElided = elided,
            currentImagesKept = current,
            bytesElided = bytesElided,
        )
    }.getOrNull()
}
