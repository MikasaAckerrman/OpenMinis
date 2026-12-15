package com.openminis.app.engine

import com.openminis.app.data.LiveDietMode
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMResponse
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.provider.LLMProvider
import com.openminis.app.tools.ToolExecutionResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P0-context-curve] + [P1-acceptance] The headless 20-round curve.
 *
 * One synthetic turn: 20 rounds, each carrying 3 KB of reasoning, 0.5 KB of
 * text, ~1 KB of tool args and two tool results (8 KB file_read + 40 KB
 * shell). The fake provider records EXACTLY the message list the real
 * ProviderModelGateway hands to a provider — so the numbers are what would
 * ride the wire, not an estimate of the engine's working copy.
 *
 * The test prints one `[P0]` line per round per mode (captured in the JUnit
 * XML system-out) and asserts the P1 acceptance shape:
 *  - off: toolResult grows ~48 KB per round (the regression this slice fixes);
 *  - on:  after the five-group window toolResult is flat (bounded);
 *  - both: same message count/order/ids, same reasoning (P1b is separate).
 */
class ContextLiveDietGrowthTest {

    private companion object {
        const val ROUNDS = 20
        const val FILE_RESULT = 8_000
        const val SHELL_RESULT = 40_000
        const val REASONING = 3_000
        const val TEXT = 500
    }

    private class ScriptedProvider(
        private val rounds: List<List<LLMStreamChunk>>,
    ) : LLMProvider {
        val calls = mutableListOf<List<LLMMessage>>()
        override val name = "p0"
        override var model = LLMModel(id = "p0-model", displayName = "P0", provider = "p0")

        override fun streamMessageClamped(
            messages: List<LLMMessage>,
            systemPrompt: String?,
            maxTokens: Int,
            temperature: Double?,
            imageParts: List<LLMMessage.ImagePart>,
            tools: List<AgentToolDefinition>,
            thinkingLevel: ThinkingLevel,
        ): Flow<LLMStreamChunk> {
            calls += messages
            val idx = (calls.size - 1).coerceAtMost(rounds.lastIndex)
            return flowOf(*rounds[idx].toTypedArray())
        }

        override suspend fun sendMessageClamped(
            messages: List<LLMMessage>,
            systemPrompt: String?,
            maxTokens: Int,
            temperature: Double?,
            imageParts: List<LLMMessage.ImagePart>,
            tools: List<AgentToolDefinition>,
            thinkingLevel: ThinkingLevel,
        ): LLMResponse = throw UnsupportedOperationException()
    }

    private fun script(): List<List<LLMStreamChunk>> =
        (1..ROUNDS).map { r ->
            // A ~1 KB path keeps the args cost of the round realistic; the
            // stub builder refuses >300-char paths and falls back to
            // "re-run", so the cleared bodies stay tiny.
            val longPath = "/tmp/" + "p".repeat(1_000) + "/f$r.txt"
            listOf(
                LLMStreamChunk.ThinkingDelta("r".repeat(REASONING)),
                LLMStreamChunk.Text("t".repeat(TEXT)),
                LLMStreamChunk.ToolCallComplete(
                    "r${r}a", "file_read", JSONObject(mapOf("path" to longPath)),
                ),
                LLMStreamChunk.ToolCallComplete(
                    "r${r}b", "shell_execute", JSONObject(mapOf("command" to "cat /tmp/f$r.txt")),
                ),
                LLMStreamChunk.Finished("tool_calls"),
            )
        } + listOf(
            listOf(LLMStreamChunk.Text("done"), LLMStreamChunk.Finished(null)),
        )

    private fun tool(name: String, kind: MutationKind): EngineTool = object : EngineTool {
        override val name = name
        override val mutation = kind
        override fun definition() = AgentToolDefinition(
            name = name,
            description = "p0 synthetic",
            parameters = mapOf(
                "path" to AgentToolParam(type = "string", description = ""),
                "command" to AgentToolParam(type = "string", description = ""),
            ),
            required = emptyList(),
        )
        override suspend fun execute(argsJson: String, ctx: ToolContext) =
            ToolExecutionResult("unused", true)
    }

    private suspend fun run(mode: LiveDietMode): List<List<LLMMessage>> {
        ContextLiveDiet.mode = mode
        ContextLiveDiet.sink = {}
        val provider = ScriptedProvider(script())
        val registry = ToolRegistry().apply {
            register(tool("file_read", MutationKind.READ))
            register(tool("shell_execute", MutationKind.EXECUTE))
        }
        val loop = EngineAgentLoop(ProviderModelGateway(provider), registry) { name, _ ->
            if (name == "file_read") {
                EngineAgentLoop.ToolOutcome("F".repeat(FILE_RESULT), true)
            } else {
                EngineAgentLoop.ToolOutcome("S".repeat(SHELL_RESULT), true)
            }
        }
        loop.runTurn(
            TurnInput(
                sessionId = "p0",
                userText = "go",
                history = emptyList(),
                mode = PermissionMode.AUTO,
                limits = LoopLimits(maxRounds = 30),
            ),
        ).toList()
        return provider.calls
    }

    private fun toolResultChars(messages: List<LLMMessage>): Int =
        messages.sumOf { msg ->
            msg.contentParts.sumOf { part ->
                if (part is AgentContentPart.ToolResult) part.content.length else 0
            }
        }

    private fun reasoningChars(messages: List<LLMMessage>): Int =
        messages.sumOf { it.reasoningContent?.length ?: 0 }

    private fun resultIds(messages: List<LLMMessage>): List<String> =
        messages.flatMap { it.contentParts }.filterIsInstance<AgentContentPart.ToolResult>()
            .map { it.id }

    @After
    fun resetGate() {
        ContextLiveDiet.mode = LiveDietMode.OFF
        ContextLiveDiet.sink = null
    }

    @Test
    fun `the curve is linear without the diet and bounded with it`() = runTest {
        val off = run(LiveDietMode.OFF)
        val on = run(LiveDietMode.ON)

        assertEquals(ROUNDS + 1, off.size)
        for (i in off.indices) {
            println(
                "[P0] diet=off round=${i + 1} msgs=${off[i].size} " +
                    "toolResult=${toolResultChars(off[i])} reasoning=${reasoningChars(off[i])}",
            )
            println(
                "[P0] diet=on  round=${i + 1} msgs=${on[i].size} " +
                    "toolResult=${toolResultChars(on[i])} reasoning=${reasoningChars(on[i])}",
            )
        }

        // Same protocol shape in both modes: every call answered, same order.
        for (i in off.indices) {
            assertEquals(off[i].size, on[i].size)
            assertEquals(resultIds(off[i]), resultIds(on[i]))
        }
        // P1 does not touch reasoning (P1b is a separate gate).
        assertEquals(reasoningChars(off[19]), reasoningChars(on[19]))

        // off: ten more rounds upload ten more 48 KB groups.
        assertTrue(
            "off must grow ~48KB/round",
            toolResultChars(off[19]) - toolResultChars(off[9]) > 400_000,
        )
        // on: after the five-group window the results are flat.
        assertTrue(
            "on must stop growing after the five-group window",
            toolResultChars(on[19]) - toolResultChars(on[9]) < 5_000,
        )
        assertTrue(
            "on must stay bounded by the five kept groups",
            toolResultChars(on[19]) < 250_000,
        )

        val oldFile = on[19].flatMap { it.contentParts }
            .filterIsInstance<AgentContentPart.ToolResult>()
            .first { it.id == "r1a" }
        assertTrue(oldFile.content.startsWith(ContextLiveDiet.MARKER_PREFIX))
    }
}
