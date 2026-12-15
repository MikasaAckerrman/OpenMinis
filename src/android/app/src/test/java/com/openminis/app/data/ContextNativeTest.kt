package com.openminis.app.data

import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.engine.ContextLiveDiet
import com.openminis.app.engine.EngineMessage
import com.openminis.app.engine.EngineRole
import com.openminis.app.engine.EngineToolCall
import com.openminis.app.nativecore.MinisCore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P5-context-native] Gate semantics: OFF is silent and never calls native,
 * SHADOW returns the Kotlin result while logging byte equality (or mismatch /
 * unavailable), ON uses the native response and falls back on failure.
 *
 * `ContextNative.nativeCall` is the test seam; production routes to
 * `MinisCore.contextOp`, which returns null in this JVM test environment.
 */
class ContextNativeTest {

    private val lines = ArrayList<String>()
    private val calls = ArrayList<Int>()

    @After
    fun tearDown() {
        ContextNative.mode = ContextNativeMode.OFF
        ContextNative.sink = null
        ContextNative.nativeCall = { op, input -> MinisCore.contextOp(op, input) }
    }

    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8)

    private fun liveHistory(): List<EngineMessage> = buildList {
        add(EngineMessage(EngineRole.USER, text = "go"))
        for (i in 1..7) {
            add(
                EngineMessage(
                    role = EngineRole.ASSISTANT,
                    toolCalls = listOf(EngineToolCall("c$i", "file_read", """{"path":"/tmp/f$i.txt"}""")),
                ),
            )
            add(
                EngineMessage(
                    role = EngineRole.TOOL,
                    text = "x".repeat(2_000),
                    toolCallId = "c$i",
                    toolName = "file_read",
                ),
            )
        }
    }

    private fun imageHistory(): List<LLMMessage> = (1..7).map { id ->
        LLMMessage(
            role = LLMMessage.Role.USER,
            content = "",
            contentParts = listOf(
                AgentContentPart.ToolResult(
                    id = "c$id",
                    name = "browser_use",
                    content = "shot $id",
                    imageData = ByteArray(8) { it.toByte() },
                    imageMimeType = "image/jpeg",
                    imageLinuxPath = "/var/minis/browser/shot_$id.jpg",
                ),
            ),
        )
    }

    @Test
    fun `off returns null silently and never calls native`() {
        ContextNative.sink = { lines += it }
        ContextNative.nativeCall = { op, _ -> calls += op; null }
        ContextNative.mode = ContextNativeMode.OFF

        assertNull(ContextNative.estimateTokens(3500))
        assertNull(ContextNative.budget(200_000, 0))
        assertNull(ContextNative.policy(200_000, 0, 166_000))
        assertNull(ContextNative.liveDietView(liveHistory()))
        assertNull(ContextNative.imageCountDietView(imageHistory()))
        assertTrue("off must never call native: $calls", calls.isEmpty())
        assertTrue("off must stay silent: $lines", lines.isEmpty())
    }

    @Test
    fun `live diet request is metadata only and never carries tool bodies or argsJson`() {
        val history = buildList {
            add(EngineMessage(EngineRole.USER, text = "go"))
            for (i in 1..7) {
                add(
                    EngineMessage(
                        role = EngineRole.ASSISTANT,
                        toolCalls = listOf(
                            EngineToolCall("c$i", "file_read", """{"path":"/tmp/f$i.txt"}"""),
                        ),
                    ),
                )
                add(
                    EngineMessage(
                        role = EngineRole.TOOL,
                        text = "y".repeat(100_000),
                        toolCallId = "c$i",
                        toolName = "file_read",
                    ),
                )
            }
        }
        val input = ContextCodec.liveDietInput(history, 5, 1_500)
        // 14 messages of metadata stay tiny even with 700K chars of history.
        assertTrue("input=${input.length}", input.length < 4_096)
        assertFalse(input, input.contains("yyyy"))
        assertFalse(input, input.contains("argsJson"))
        assertTrue(input, input.contains("\"textLen\":100000"))
        assertTrue(input, input.contains("\"path\":\"/tmp/f1.txt\""))
        assertTrue(input, input.contains("\"hasToolCalls\":true"))
    }

    @Test
    fun `live diet decoder rejects plans whose counters or edits disagree with messages`() {
        val live = liveHistory() // 7 groups of 2000 chars, keep 5, min 1500
        val keep = ContextLiveDiet.DEFAULT_KEEP_RECENT_GROUPS
        val minChars = ContextLiveDiet.DEFAULT_MIN_CHARS_TO_CLEAR
        val view = ContextLiveDiet.view(live, keep, minChars)
        val good = ContextCodec.liveDietOutput(live, view)
        assertNotNull("sanity: real plan decodes", ContextCodec.decodeLiveDiet(
            bytes(good), live, keep, minChars,
        ))

        // The reviewer's example: saved == before - after still holds, but the
        // counters disagree with the actual edited texts.
        val wrongAfter = good.replace(
            "\"resultCharsAfter\":${view.resultCharsAfter}",
            "\"resultCharsAfter\":${view.resultCharsAfter + 1}",
        ).replace(
            "\"charsSaved\":${view.charsSaved}",
            "\"charsSaved\":${view.charsSaved - 1}",
        )
        assertTrue("tamper applied", wrongAfter != good)
        assertNull(ContextCodec.decodeLiveDiet(bytes(wrongAfter), live, keep, minChars))

        // Edit pointing at a fresh (kept) TOOL message is refused even when
        // the counters are adjusted to keep saved == before - after.
        val freshIdx = live.indexOfLast { it.role == EngineRole.TOOL }
        val freshStub = "${ContextLiveDiet.MARKER_PREFIX} — 2000 chars; re-read /tmp/x.txt]"
        val freshAfter = view.resultCharsAfter + freshStub.length - 2_000
        val freshPlan = """{"groupsTotal":7,"groupsKept":5,"cleared":3,"keptOld":0,""" +
            """"resultCharsBefore":14000,"resultCharsAfter":$freshAfter,""" +
            """"charsSaved":${14_000 - freshAfter},"edits":[""" +
            """{"index":2,"text":${quote(view.messages[2].text)}},""" +
            """{"index":4,"text":${quote(view.messages[4].text)}},""" +
            """{"index":$freshIdx,"text":${quote(freshStub)}}]}"""
        assertNull(ContextCodec.decodeLiveDiet(bytes(freshPlan), live, keep, minChars))

        // Edit without the stub marker/length head is refused as well.
        val badStub = good.replace(
            view.messages[2].text.replace("\"", "\\\""),
            "NATIVE STUB",
        )
        assertTrue("tamper applied", badStub != good)
        val drop = view.messages[2].text.length - "NATIVE STUB".length
        val adjusted = badStub.replace(
            "\"resultCharsAfter\":${view.resultCharsAfter}",
            "\"resultCharsAfter\":${view.resultCharsAfter - drop}",
        ).replace(
            "\"charsSaved\":${view.charsSaved}",
            "\"charsSaved\":${view.charsSaved + drop}",
        )
        assertNull(ContextCodec.decodeLiveDiet(bytes(adjusted), live, keep, minChars))
    }

    private fun quote(s: String): String {
        val sb = StringBuilder()
        ContextCodec.appendJsonString(sb, s)
        return sb.toString()
    }

    @Test
    fun `shadow logs equal true for all five ops and returns the kotlin result`() {
        ContextNative.sink = { lines += it }
        ContextNative.mode = ContextNativeMode.SHADOW

        ContextNative.nativeCall = { op, _ ->
            calls += op
            bytes(ContextCodec.estimateOutput(1000))
        }
        assertEquals(1000, ContextNative.estimateTokens(3500))
        assertTrue(lines.last().contains("mode=shadow op=estimate equal=true"))

        ContextNative.nativeCall = { op, _ ->
            calls += op
            bytes(ContextCodec.budgetOutput(21_000, 166_000))
        }
        assertEquals(
            ContextNative.Budget(21_000, 166_000),
            ContextNative.budget(200_000, 0),
        )
        assertTrue(lines.last().contains("mode=shadow op=budget equal=true"))

        ContextNative.nativeCall = { op, _ ->
            calls += op
            val legacy = ContextPolicy.forContextWindow(200_000, 0)
            bytes(ContextCodec.policyOutput(legacy, 166_000, 200_000))
        }
        assertEquals(
            166_000,
            ContextNative.policy(200_000, 0, 166_000)!!.compactThreshold,
        )
        assertTrue(lines.last().contains("mode=shadow op=policy equal=true"))

        val live = liveHistory()
        val liveLegacy = ContextLiveDiet.view(live)
        ContextNative.nativeCall = { op, _ ->
            calls += op
            bytes(ContextCodec.liveDietOutput(live, liveLegacy))
        }
        val liveShadow = ContextNative.liveDietView(live)
        assertEquals(liveLegacy.cleared, liveShadow!!.cleared)
        assertEquals(liveLegacy, liveShadow)
        assertTrue(lines.last().contains("mode=shadow op=liveDiet equal=true"))

        val images = imageHistory()
        val imageLegacy = ImageCountDiet.view(images)
        ContextNative.nativeCall = { op, _ ->
            calls += op
            bytes(ContextCodec.imageDietOutput(images, imageLegacy))
        }
        val imageShadow = ContextNative.imageCountDietView(images)
        assertEquals(imageLegacy.imagesElided, imageShadow!!.imagesElided)
        assertEquals(imageLegacy, imageShadow)
        assertTrue(lines.last().contains("mode=shadow op=imageDiet equal=true"))

        assertEquals(listOf(1, 2, 3, 4, 5), calls)
    }

    @Test
    fun `shadow reports mismatch and unavailable but still returns legacy`() {
        ContextNative.sink = { lines += it }
        ContextNative.mode = ContextNativeMode.SHADOW

        ContextNative.nativeCall = { op, _ -> calls += op; bytes("""{"tokens":999}""") }
        assertEquals(1000, ContextNative.estimateTokens(3500))
        val mismatch = lines.last()
        assertTrue(mismatch, mismatch.contains("op=estimate equal=false"))
        assertTrue(mismatch, mismatch.contains("firstDiff="))
        assertTrue(mismatch, mismatch.contains("legacy="))
        assertTrue(mismatch, mismatch.contains("native="))

        lines.clear()
        ContextNative.nativeCall = { op, _ -> calls += op; null }
        val live = liveHistory()
        val legacy = ContextNative.liveDietView(live)!!
        assertEquals(ContextLiveDiet.view(live), legacy)
        assertTrue(lines.last().contains("op=liveDiet equal=false native=unavailable"))
    }

    @Test
    fun `on decodes the native result for all five ops`() {
        ContextNative.sink = { lines += it }
        ContextNative.mode = ContextNativeMode.ON

        ContextNative.nativeCall = { op, _ -> calls += op; bytes("""{"tokens":1000}""") }
        assertEquals(1000, ContextNative.estimateTokens(3500))

        ContextNative.nativeCall = { op, _ ->
            calls += op
            bytes("""{"reserve":21000,"threshold":166000}""")
        }
        assertEquals(
            ContextNative.Budget(21_000, 166_000),
            ContextNative.budget(200_000, 0),
        )

        val policy = ContextPolicy.forContextWindow(200_000, 0)
        ContextNative.nativeCall = { op, _ ->
            calls += op
            bytes(ContextCodec.policyOutput(policy, 166_000, 200_000))
        }
        assertEquals(policy, ContextNative.policy(200_000, 0, 166_000))

        val live = liveHistory()
        val liveView = ContextLiveDiet.view(live)
        ContextNative.nativeCall = { op, _ ->
            calls += op
            bytes(ContextCodec.liveDietOutput(live, liveView))
        }
        val liveNative = ContextNative.liveDietView(live)
        assertEquals(liveView, liveNative)
        assertTrue(liveNative!!.messages[2].text.startsWith(ContextLiveDiet.MARKER_PREFIX))

        val images = imageHistory()
        val imageView = ImageCountDiet.view(images)
        ContextNative.nativeCall = { op, _ ->
            calls += op
            bytes(ContextCodec.imageDietOutput(images, imageView))
        }
        val imageNative = ContextNative.imageCountDietView(images)
        assertEquals(imageView, imageNative)
        val stubbed = imageNative!!.messages[0].contentParts.single() as AgentContentPart.ToolResult
        assertNull(stubbed.imageData)
        assertNull(stubbed.imageMimeType)
        assertNull(stubbed.imageLinuxPath)
        assertTrue(stubbed.content.contains("/var/minis/browser/shot_1.jpg"))

        assertEquals(listOf(1, 2, 3, 4, 5), calls)
    }

    @Test
    fun `on falls back on null or unreadable native output`() {
        ContextNative.sink = { lines += it }
        ContextNative.mode = ContextNativeMode.ON

        ContextNative.nativeCall = { _, _ -> null }
        assertNull(ContextNative.estimateTokens(3500))
        assertTrue(lines.last().contains("mode=on op=estimate native=null fallback=kotlin"))

        lines.clear()
        ContextNative.nativeCall = { _, _ -> bytes("not json") }
        assertNull(ContextNative.budget(200_000, 0))
        assertTrue(lines.last().contains("mode=on op=budget native=unreadable fallback=kotlin"))

        // Corrupt plan is refused by the decoder (counters/edits mismatch).
        val images = imageHistory()
        val badPlan = """{"imagesTotal":7,"imagesKept":5,"imagesElided":2,"currentImagesKept":1,"bytesElided":16,"edits":[]}"""
        ContextNative.nativeCall = { _, _ -> bytes(badPlan) }
        assertNull(ContextNative.imageCountDietView(images))
    }
}
