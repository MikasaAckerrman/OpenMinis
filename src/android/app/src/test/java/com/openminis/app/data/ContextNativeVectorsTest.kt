package com.openminis.app.data

import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.engine.ContextLiveDiet
import com.openminis.app.engine.EngineMessage
import com.openminis.app.engine.EngineRole
import com.openminis.app.engine.EngineToolCall
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [P5-context-native] Cross-language parity vectors.
 *
 * The single stored copy of the vectors is `src/shared/context/context_vectors.json`;
 * `cargo test` (context_vectors.rs) proves the Rust context kernel returns the
 * stored `expected` bytes for the stored `input` bytes. This test proves the
 * Kotlin reference implementations (TokenEstimator / ContextWindowBudget /
 * ContextPolicy / ContextLiveDiet / ImageCountDiet) and the production
 * `ContextCodec` input encoders / canonical output writers produce the SAME
 * bytes, and that the ON-path decoders reproduce the same results.
 */
class ContextNativeVectorsTest {

    private val vectorsFile: File = sequenceOf(
        File("../shared/context/context_vectors.json"),
        File("../../shared/context/context_vectors.json"),
    ).firstOrNull { it.isFile } ?: File("../../shared/context/context_vectors.json")

    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8)

    private fun nullableString(o: JSONObject, key: String): String? =
        if (!o.has(key) || o.isNull(key)) null else o.getString(key)

    /**
     * Op-4 vectors carry the full messages under the test-only `fixture` key
     * (the protocol `input` itself is metadata only: no tool bodies/argsJson).
     */
    private fun engineFixtureMessages(arr: JSONArray): List<EngineMessage> =
        (0 until arr.length()).map { idx ->
            val m = arr.getJSONObject(idx)
            val role = EngineRole.valueOf(m.getString("role"))
            val callsArr = m.optJSONArray("toolCalls")
            val calls = if (callsArr == null) emptyList() else (0 until callsArr.length()).map { ci ->
                val c = callsArr.getJSONObject(ci)
                EngineToolCall(
                    id = c.getString("id"),
                    name = "tool",
                    argsJson = c.getString("argsJson"),
                )
            }
            EngineMessage(
                role = role,
                text = if (m.has("text")) m.getString("text") else "",
                toolCalls = calls,
                toolCallId = nullableString(m, "toolCallId"),
                toolFailed = if (m.has("toolFailed")) m.getBoolean("toolFailed") else false,
            )
        }

    private fun llmMessages(o: JSONObject): List<LLMMessage> {
        val arr = o.getJSONArray("messages")
        return (0 until arr.length()).map { idx ->
            val m = arr.getJSONObject(idx)
            val partsArr = m.getJSONArray("contentParts")
            val parts = (0 until partsArr.length()).map { pi ->
                val p = partsArr.getJSONObject(pi)
                when (p.getString("kind")) {
                    "TEXT" -> AgentContentPart.Text("")
                    "TOOL_USE" -> AgentContentPart.ToolUse("", "", JSONObject("{}"))
                    "IMAGE_DATA" -> AgentContentPart.ImageData(
                        data = ByteArray(p.getInt("dataLen")),
                        mimeType = "image/jpeg",
                        linuxPath = nullableString(p, "linuxPath"),
                    )
                    "TOOL_RESULT" -> {
                        if (p.getBoolean("hasImage")) {
                            AgentContentPart.ToolResult(
                                id = "c",
                                name = "browser_use",
                                content = "",
                                imageData = ByteArray(p.getInt("imageDataLen")),
                                imageMimeType = "image/jpeg",
                                imageLinuxPath = nullableString(p, "imageLinuxPath"),
                            )
                        } else {
                            AgentContentPart.ToolResult(id = "c", name = "browser_use", content = "")
                        }
                    }
                    else -> throw AssertionError("unknown part kind in vector $idx/$pi")
                }
            }
            LLMMessage(role = LLMMessage.Role.USER, content = "", contentParts = parts)
        }
    }

    @Test
    fun `kotlin reference and codec match every stored vector byte-for-byte`() {
        assertTrue("vectors file missing: ${vectorsFile.absolutePath}", vectorsFile.isFile)
        val root = JSONObject(vectorsFile.readText())
        val arr = root.getJSONArray("vectors")
        assertTrue("vector list shrank: ${arr.length()}", arr.length() >= 20)

        for (i in 0 until arr.length()) {
            val v = arr.getJSONObject(i)
            val id = v.getString("id")
            val input = v.getString("input")
            val expected = v.getString("expected")
            val op = v.getInt("op")
            when (op) {
                1 -> {
                    val o = JSONObject(input)
                    val chars = o.getLong("chars")
                    assertEquals("$id input", input, ContextCodec.estimateInput(chars))
                    val tokens = TokenEstimator.ofChars(chars)
                    assertEquals("$id output", expected, ContextCodec.estimateOutput(tokens))
                    assertEquals(
                        "$id decode",
                        tokens,
                        ContextCodec.decodeEstimate(bytes(expected)),
                    )
                }
                2 -> {
                    val o = JSONObject(input)
                    val window = o.getInt("window")
                    val maxOut = o.getInt("maxOutputTokens")
                    assertEquals(id, input, ContextCodec.budgetInput(window, maxOut))
                    val reserve = ContextWindowBudget.reserveTokens(window, maxOut)
                    val threshold = ContextWindowBudget.threshold(window, maxOut)
                    assertEquals(id, expected, ContextCodec.budgetOutput(reserve, threshold))
                    assertEquals(
                        id,
                        ContextNative.Budget(reserve, threshold),
                        ContextCodec.decodeBudget(bytes(expected)),
                    )
                }
                3 -> {
                    val o = JSONObject(input)
                    val window = o.getInt("contextWindow")
                    val maxOut = o.getInt("maxOutputTokens")
                    val estimated = o.getInt("estimatedTokens")
                    assertEquals(id, input, ContextCodec.policyInput(window, maxOut, estimated))
                    val policy = ContextPolicy.forContextWindow(window, maxOut)
                    assertEquals(
                        id,
                        expected,
                        ContextCodec.policyOutput(policy, estimated, window),
                    )
                    assertEquals(
                        id,
                        policy,
                        ContextCodec.decodePolicy(bytes(expected), estimated, window),
                    )
                }
                4 -> {
                    val o = JSONObject(input)
                    val keep = o.getInt("keepRecentGroups")
                    val minChars = o.getInt("minCharsToClear")
                    val messages = engineFixtureMessages(v.getJSONArray("fixture"))
                    assertEquals(id, input, ContextCodec.liveDietInput(messages, keep, minChars))
                    val view = ContextLiveDiet.view(messages, keep, minChars)
                    assertEquals(id, expected, ContextCodec.liveDietOutput(messages, view))
                    val decoded = ContextCodec.decodeLiveDiet(
                        bytes(expected), messages, keep, minChars,
                    )
                    assertNotNull("$id decode", decoded)
                    assertEquals(id, view, decoded)
                }
                5 -> {
                    val o = JSONObject(input)
                    val keep = o.getInt("keepRecentImages")
                    val current = o.getInt("currentImageCount")
                    val messages = llmMessages(o)
                    assertEquals(
                        id,
                        input,
                        ContextCodec.imageDietInput(messages, keep, current),
                    )
                    val view = ImageCountDiet.view(messages, keep, current)
                    assertEquals(id, expected, ContextCodec.imageDietOutput(messages, view))
                    val decoded = ContextCodec.decodeImageDiet(bytes(expected), messages)
                    assertNotNull("$id decode", decoded)
                    assertEquals(id, view, decoded)
                }
                else -> throw AssertionError("$id: unknown op $op")
            }
        }
    }
}
