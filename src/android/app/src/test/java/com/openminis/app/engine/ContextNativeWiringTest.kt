package com.openminis.app.engine

import com.openminis.app.data.ContextCodec
import com.openminis.app.data.ContextNative
import com.openminis.app.data.ContextNativeMode
import com.openminis.app.data.ImageCountDiet
import com.openminis.app.data.LiveDietMode
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.nativecore.MinisCore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P5-context-native] Call-site wiring: in SHADOW the engine path must
 * actually send the same inputs through the native ops (and keep the Kotlin
 * result), and ImageCountDiet.gate must take its view from ContextNative
 * (so ON can drive the wire from the Rust plan and SHADOW can compare).
 * Pure ContextNativeTest alone would stay green if a call site dropped the
 * gate.
 */
class ContextNativeWiringTest {

    private val lines = ArrayList<String>()
    private val calls = ArrayList<Int>()

    @After
    fun tearDown() {
        ContextNative.mode = ContextNativeMode.OFF
        ContextNative.sink = null
        ContextNative.nativeCall = { op, input -> MinisCore.contextOp(op, input) }
        ImageCountDiet.mode = LiveDietMode.OFF
        ImageCountDiet.sink = null
        ContextLiveDiet.mode = LiveDietMode.OFF
    }

    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8)

    private fun imageHistory(n: Int = 7): List<LLMMessage> = (1..n).map { id ->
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

    private class RecordingGateway(
        override val contextWindowTokens: Int = 200_000,
    ) : ModelGateway {
        override val modelId = "fake"
        val requests = mutableListOf<List<EngineMessage>>()

        override fun stream(
            messages: List<EngineMessage>,
            tools: List<AgentToolDefinition>,
            maxTokens: Int,
        ): Flow<StreamEvent> = flow {
            requests += messages
            emit(StreamEvent.Done)
        }
    }

    private fun loopHistory(): List<EngineMessage> = buildList {
        add(EngineMessage(EngineRole.USER, text = "go"))
        for (i in 1..7) {
            add(
                EngineMessage(
                    role = EngineRole.ASSISTANT,
                    text = "round $i",
                    toolCalls = listOf(
                        EngineToolCall("c$i", "file_read", """{"path":"/tmp/f$i.txt"}"""),
                    ),
                ),
            )
            add(
                EngineMessage(
                    role = EngineRole.TOOL,
                    text = "x".repeat(8_000),
                    toolCallId = "c$i",
                    toolName = "file_read",
                ),
            )
        }
    }

    @Test
    fun `turn pressure estimator and policy consult the context native gate`() {
        ContextNative.mode = ContextNativeMode.SHADOW
        ContextNative.sink = { lines += it }
        ContextNative.nativeCall = { op, _ -> calls += op; null }

        val history = listOf(EngineMessage(EngineRole.USER, text = "x".repeat(35)))
        assertEquals(10, TurnPressure.estimateTokens(TurnWireStats.measure(history)))
        assertEquals(166_000, TurnPressure.thresholdFor(200_000, 0))

        assertTrue("ops=$calls", calls.contains(1))
        assertTrue("ops=$calls", calls.contains(3))
        assertTrue(lines.any { it.contains("op=estimate equal=false native=unavailable") })
        assertTrue(lines.any { it.contains("op=policy equal=false native=unavailable") })
    }

    @Test
    fun `image count gate consults context native in shadow and on`() {
        val messages = imageHistory()

        // SHADOW: native returns null -> legacy view still drives the gate.
        ContextNative.mode = ContextNativeMode.SHADOW
        ContextNative.sink = { lines += it }
        ContextNative.nativeCall = { op, _ -> calls += op; null }
        ImageCountDiet.mode = LiveDietMode.ON
        ImageCountDiet.sink = { }

        val shadowOut = ImageCountDiet.gate(messages)
        val shadowElided = shadowOut.count { m ->
            (m.contentParts.single() as AgentContentPart.ToolResult).imageData == null
        }
        assertEquals(2, shadowElided)
        assertEquals(listOf(5), calls)
        assertTrue(lines.any { it.contains("op=imageDiet equal=false native=unavailable") })

        // ON: the native plan is decoded and applied to the gate's messages.
        calls.clear()
        lines.clear()
        val legacy = ImageCountDiet.view(messages)
        ContextNative.mode = ContextNativeMode.ON
        ContextNative.nativeCall = { op, _ ->
            calls += op
            bytes(ContextCodec.imageDietOutput(messages, legacy))
        }
        val onOut = ImageCountDiet.gate(messages)
        assertEquals(legacy.messages, onOut)
        assertEquals(listOf(5), calls)
    }

    @Test
    fun `engine loop shadow compares all context ops with diet flags off and leaves the wire alone`() =
        runTest {
            ContextNative.mode = ContextNativeMode.SHADOW
            ContextNative.sink = { lines += it }
            ContextNative.nativeCall = { op, _ -> calls += op; null }
            ContextLiveDiet.mode = LiveDietMode.OFF

            val input = loopHistory()
            val gateway = RecordingGateway()
            val engineLines = mutableListOf<String>()
            EngineAgentLoop(
                gateway,
                ToolRegistry(),
                onEngineEvent = { engineLines += it },
            ) { _, _ -> EngineAgentLoop.ToolOutcome("unused", true) }.runTurn(
                TurnInput(
                    sessionId = "s1",
                    userText = "",
                    history = input,
                    mode = PermissionMode.AUTO,
                ),
            ).toList()

            val sent = gateway.requests.single()
            val c1 = sent.first { it.role == EngineRole.TOOL && it.toolCallId == "c1" }
            assertEquals(8_000, c1.text.length)

            assertTrue(engineLines.any { it.startsWith("[Context] est=") })
            assertTrue("ops=$calls", calls.containsAll(listOf(1, 2, 3, 4)))
            assertTrue(lines.any { it.contains("op=liveDiet") })
            assertTrue(lines.any { it.contains("op=budget") })
            assertTrue(lines.any { it.contains("op=estimate") })
            assertTrue(lines.any { it.contains("op=policy") })
        }

    @Test
    fun `engine loop on uses the native live diet plan on the wire`() = runTest {
        ContextNative.mode = ContextNativeMode.ON
        ContextNative.sink = { lines += it }
        // Only the live-diet op is answered; the primitive ops fall back to
        // Kotlin (null) so this test isolates the loop's diet-view use.
        // The plan carries counters that match the actual messages and edits:
        // two old TOOL results of 8000 chars (indices 2/4) become stubs with a
        // native-only path, so the wire proves the native plan was applied.
        val stub1 = "${ContextLiveDiet.MARKER_PREFIX} — 8000 chars; re-read /native/f1.txt]"
        val stub2 = "${ContextLiveDiet.MARKER_PREFIX} — 8000 chars; re-read /native/f2.txt]"
        val before = 7 * 8_000
        val after = 5 * 8_000 + stub1.length + stub2.length
        val nativePlan = """{"groupsTotal":7,"groupsKept":5,"cleared":2,"keptOld":0,""" +
            """"resultCharsBefore":$before,"resultCharsAfter":$after,""" +
            """"charsSaved":${before - after},""" +
            """"edits":[{"index":2,"text":"$stub1"},{"index":4,"text":"$stub2"}]}"""
        ContextNative.nativeCall = { op, _ ->
            calls += op
            if (op == 4) bytes(nativePlan) else null
        }
        ContextLiveDiet.mode = LiveDietMode.ON
        ContextLiveDiet.sink = { }

        val input = loopHistory()
        val gateway = RecordingGateway()
        EngineAgentLoop(
            gateway,
            ToolRegistry(),
            onEngineEvent = { },
        ) { _, _ -> EngineAgentLoop.ToolOutcome("unused", true) }.runTurn(
            TurnInput(
                sessionId = "s1",
                userText = "",
                history = input,
                mode = PermissionMode.AUTO,
            ),
        ).toList()

        val sent = gateway.requests.single()
        val c1 = sent.first { it.role == EngineRole.TOOL && it.toolCallId == "c1" }
        val c2 = sent.first { it.role == EngineRole.TOOL && it.toolCallId == "c2" }
        val c7 = sent.first { it.role == EngineRole.TOOL && it.toolCallId == "c7" }
        assertEquals(stub1, c1.text)
        assertEquals(stub2, c2.text)
        assertEquals(8_000, c7.text.length)
        assertEquals(1, sent.count { it.role == EngineRole.ASSISTANT && it.toolCalls.any { c -> c.id == "c1" } })
        assertTrue("ops=$calls", calls.contains(4))
    }
}
