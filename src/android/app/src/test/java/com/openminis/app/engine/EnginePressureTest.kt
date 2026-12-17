package com.openminis.app.engine

import com.openminis.app.data.TokenEstimator
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMResponse
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.LLMUsage
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.provider.LLMProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Pressure] The pre-round context line: estimate → usage+delta, the threshold
 * from ContextPolicy, and the loop emitting both lines. runBlocking, not
 * runTest: the gateway answers at once.
 */
class EnginePressureTest {

    private val args = "{\"path\":\"a\"}"

    // ---- the math ----

    @Test
    fun `tokens are characters over 3 point 5 rounded up`() {
        // [P2-context-budget] one ratio for the wire log and the UI estimate.
        fun history(chars: Int) = listOf(EngineMessage(EngineRole.USER, text = "x".repeat(chars)))
        assertEquals(0, TurnPressure.estimateTokens(emptyList()))
        assertEquals(0, TurnPressure.estimateTokens(history(0)))
        assertEquals(1, TurnPressure.estimateTokens(history(1)))
        assertEquals(2, TurnPressure.estimateTokens(history(4)))
        assertEquals(2, TurnPressure.estimateTokens(history(5)))
        assertEquals(29, TurnPressure.estimateTokens(history(100)))
    }

    @Test
    fun `every category on the wire counts toward the estimate`() {
        val statsHistory = listOf(
            EngineMessage(EngineRole.SYSTEM, text = "sys"),
            EngineMessage(EngineRole.USER, text = "user"),
            EngineMessage(
                EngineRole.ASSISTANT,
                text = "answer",
                reasoningContent = "think",
                toolCalls = listOf(EngineToolCall("c1", "file_read", args)),
            ),
            EngineMessage(EngineRole.TOOL, text = "result", toolCallId = "c1"),
        )
        val chars = 3 + 4 + 6 + 5 + args.length + 6
        assertEquals(11, TurnPressure.estimateTokens(statsHistory))
    }

    @Test
    fun `threshold follows the production policy tiers`() {
        // unknown window
        assertEquals(0, TurnPressure.thresholdFor(0))
        assertEquals(0, TurnPressure.thresholdFor(-1))
        // <32K: exhausted-only, no offload line → 90% of the window
        assertEquals(9_000, TurnPressure.thresholdFor(10_000))
        // 32–64K: offload line = window − 10k
        assertEquals(30_000, TurnPressure.thresholdFor(40_000))
        // 64–128K: zcode budget T = W − 21K − 13K (reserve floor)
        assertEquals(70_000, TurnPressure.thresholdFor(104_000))
        // ≥128K: zcode budget (200K → 166K = 83%)
        assertEquals(166_000, TurnPressure.thresholdFor(200_000))
        assertEquals(955_000, TurnPressure.thresholdFor(1_000_000))
        // [F4] A declared output ceiling shrinks the reserve's floor: Claude
        // 128K/64K outputs on a 1M window.
        assertEquals(907_000, TurnPressure.thresholdFor(1_000_000, 128_000))
        assertEquals(923_000, TurnPressure.thresholdFor(1_000_000, 64_000))
    }

    @Test
    fun `without usage the whole history is estimated`() {
        val history = listOf(EngineMessage(EngineRole.USER, text = "x".repeat(100)))
        val p = TurnPressure.of(history, lastUsage = null, estimateAtUsage = 0, window = 200_000)
        assertEquals(29, p.tokens)
        assertEquals(0, p.delta)
        assertEquals(TurnPressure.SOURCE_ESTIMATE, p.source)
        assertEquals(null, p.usage)
        assertEquals(
            "tokens=29 threshold=166000 source=estimate usage=- delta=0 window=200000",
            p.describe(),
        )
    }

    @Test
    fun `with usage the appended tail is the delta`() {
        val history = listOf(EngineMessage(EngineRole.USER, text = "x".repeat(100)))
        // the request measured 1000 input tokens when the estimated history
        // was 6 tokens; now it estimates 29 → 23 tokens were appended
        val p = TurnPressure.of(history, lastUsage = 1_000, estimateAtUsage = 6, window = 200_000)
        assertEquals(1_023, p.tokens)
        assertEquals(23, p.delta)
        assertEquals(1_000, p.usage)
        assertEquals(TurnPressure.SOURCE_USAGE, p.source)
        assertTrue(p.describe().contains("source=usage+delta usage=1000 delta=23"))
    }

    @Test
    fun `a shrunken history never produces a negative delta`() {
        // nothing shrinks inside a turn; guard anyway (hand-built callers)
        val history = listOf(EngineMessage(EngineRole.USER, text = "x".repeat(4)))
        val p = TurnPressure.of(history, lastUsage = 1_000, estimateAtUsage = 500, window = 0)
        assertEquals(1_000, p.tokens)
        assertEquals(0, p.delta)
        assertEquals(0, p.threshold)
    }

    // ---- the loop ----

    private class ScriptedGateway(
        private val script: List<List<StreamEvent>>,
        override val contextWindowTokens: Int = 0,
    ) : ModelGateway {
        override val modelId = "fake"
        private var index = 0
        val requests = mutableListOf<List<EngineMessage>>()

        override fun stream(
            messages: List<EngineMessage>,
            tools: List<AgentToolDefinition>,
            maxTokens: Int,
        ) = flow {
            requests += messages
            val events = script[index]
            index++
            for (e in events) emit(e)
        }
    }

    private fun registryWithFileRead() = ToolRegistry().apply {
        register(object : EngineTool {
            override val name = "file_read"
            override val mutation = MutationKind.READ
            override fun definition() = AgentToolDefinition(
                name = "file_read",
                description = "Read",
                parameters = mapOf("path" to AgentToolParam(type = "string", description = "p")),
                required = listOf("path"),
            )
            override suspend fun execute(argsJson: String, ctx: ToolContext) =
                com.openminis.app.tools.ToolExecutionResult("unused", true)
        })
    }

    @Test
    fun `the loop logs the estimate first and usage plus delta from the second round`() = runBlocking {
        val gateway = ScriptedGateway(
            script = listOf(
                listOf(
                    StreamEvent.ToolCall(EngineToolCall("c1", "file_read", args)),
                    StreamEvent.Usage(1_000, 10),
                    StreamEvent.Done,
                ),
                listOf(
                    StreamEvent.Usage(2_000, 7),
                    StreamEvent.Done,
                ),
            ),
            contextWindowTokens = 200_000,
        )
        val lines = mutableListOf<String>()
        EngineAgentLoop(
            gateway,
            registryWithFileRead(),
            onEngineEvent = { lines += it },
        ) { _, _ ->
            // 3000 chars of tool output appended after the first usage
            EngineAgentLoop.ToolOutcome("x".repeat(3000), true)
        }.runTurn(
            TurnInput(
                sessionId = "s1",
                userText = "",
                history = listOf(EngineMessage(EngineRole.USER, text = "do it")),
                mode = PermissionMode.AUTO,
            ),
        ).toList()

        val pressure = lines.filter { it.startsWith("[Pressure]") }
        // Round 1 request: only the 5-char user text → 2 estimated tokens.
        // Round 2 request: user(5) + toolCall args(12) + toolResult(3000) =
        // 3017 chars → 862 tokens; at usage time the history was 5 chars → 2,
        // so the delta is 860 on top of the measured 1000.
        assertEquals(
            listOf(
                "[Pressure] round=0 tokens=2 threshold=166000 source=estimate usage=- delta=0 window=200000",
                "[Pressure] round=1 tokens=2 threshold=166000 source=estimate usage=- delta=0 window=200000",
                "[Pressure] round=2 tokens=1860 threshold=166000 source=usage+delta " +
                    "usage=1000 delta=860 window=200000",
            ),
            pressure,
        )
        // [P2-context-budget] The budget frame asks the same question with the
        // zcode parity formula; a fake gateway carries no overhead and declares
        // no output ceiling (0 → 21K reserve on a 200K window).
        assertEquals(
            listOf(
                "[Context] est=2 overhead=0 window=200000 reserve=21000 T=166000 " +
                    "breakdown=system:0,tools:0,history:2,memory:0,skills:0,mcp:0," +
                    "runtime:0,attachments:0,total:2",
                "[Context] est=862 overhead=0 window=200000 reserve=21000 T=166000 " +
                    "breakdown=system:0,tools:0,history:862,memory:0,skills:0,mcp:0," +
                    "runtime:0,attachments:0,total:862",
            ),
            lines.filter { it.startsWith("[Context]") },
        )
        assertEquals(listOf(1, 3), gateway.requests.map { it.size })
    }

    @Test
    fun `usage cache fields stay on the pressure api and next round line`() = runBlocking {
        val p = TurnPressure.ofTokens(
            nowTokens = 120,
            lastUsage = 1_000,
            estimateAtUsage = 100,
            window = 200_000,
        ).withCache(TurnPressure.CacheSplit(readTokens = 400, writeTokens = 50))
        assertEquals(1_020, p.tokens)
        assertEquals(20, p.delta)
        assertEquals(400, p.cacheReadTokens)
        assertEquals(50, p.cacheWriteTokens)
        assertTrue(p.describe().contains("cacheRead=400 cacheWrite=50"))

        val gateway = ScriptedGateway(
            script = listOf(
                listOf(
                    StreamEvent.ToolCall(EngineToolCall("c1", "file_read", args)),
                    StreamEvent.Usage(1_000, 10, cacheReadTokens = 400, cacheWriteTokens = 50),
                    StreamEvent.Done,
                ),
                listOf(
                    StreamEvent.Usage(2_000, 7),
                    StreamEvent.Done,
                ),
            ),
            contextWindowTokens = 200_000,
        )
        val lines = mutableListOf<String>()
        EngineAgentLoop(gateway, registryWithFileRead(), onEngineEvent = { lines += it }) { _, _ ->
            EngineAgentLoop.ToolOutcome("x".repeat(3000), true)
        }.runTurn(
            TurnInput(
                sessionId = "s1",
                userText = "",
                history = listOf(EngineMessage(EngineRole.USER, text = "do it")),
                mode = PermissionMode.AUTO,
            ),
        ).toList()
        val round2 = lines.filter { it.startsWith("[Pressure]") }.last()
        assertTrue(round2, round2.contains("cacheRead=400 cacheWrite=50"))
    }

    @Test
    fun `a second usage event without input does not erase the measured input`() = runBlocking {
        // [review-F3] Anthropic emits Usage twice: message_start carries
        // input_tokens, message_delta carries output only (input parses as 0).
        // The zero must not overwrite the measurement.
        val gateway = ScriptedGateway(
            script = listOf(
                listOf(
                    StreamEvent.ToolCall(EngineToolCall("c1", "file_read", args)),
                    StreamEvent.Usage(1_000, 10),
                    StreamEvent.Usage(0, 5),
                    StreamEvent.Done,
                ),
                listOf(
                    StreamEvent.Usage(2_000, 7),
                    StreamEvent.Done,
                ),
            ),
            contextWindowTokens = 200_000,
        )
        val lines = mutableListOf<String>()
        EngineAgentLoop(gateway, registryWithFileRead(), onEngineEvent = { lines += it }) { _, _ ->
            EngineAgentLoop.ToolOutcome("x".repeat(3000), true)
        }.runTurn(
            TurnInput(
                sessionId = "s1",
                userText = "",
                history = listOf(EngineMessage(EngineRole.USER, text = "do it")),
                mode = PermissionMode.AUTO,
            ),
        ).toList()

        val pressure = lines.filter { it.startsWith("[Pressure]") }
        assertEquals(
            "[Pressure] round=2 tokens=1860 threshold=166000 source=usage+delta " +
                "usage=1000 delta=860 window=200000",
            pressure.last(),
        )
    }

    @Test
    fun `an unknown window logs threshold zero instead of inventing one`() = runBlocking {
        val gateway = ScriptedGateway(
            script = listOf(listOf(StreamEvent.Usage(10, 1), StreamEvent.Done)),
            contextWindowTokens = 0,
        )
        val lines = mutableListOf<String>()
        EngineAgentLoop(gateway, ToolRegistry(), onEngineEvent = { lines += it })
            .runTurn(
                TurnInput(
                    sessionId = "s1",
                    userText = "hi",
                    history = emptyList(),
                    mode = PermissionMode.AUTO,
                ),
            ).toList()
        assertTrue(
            lines.filter { it.startsWith("[Pressure]") }
                .all { it.contains("threshold=0 ") && it.contains("window=0") },
        )
    }

    // ---- the gateway carries the window ----

    private class FakeProvider(override var model: LLMModel) : LLMProvider {
        override val name = "fake"

        override fun streamMessageClamped(
            messages: List<LLMMessage>,
            systemPrompt: String?,
            maxTokens: Int,
            temperature: Double?,
            imageParts: List<LLMMessage.ImagePart>,
            tools: List<AgentToolDefinition>,
            thinkingLevel: ThinkingLevel,
        ): Flow<LLMStreamChunk> = flow { emit(LLMStreamChunk.Finished(stopReason = "stop")) }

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

    @Test
    fun `the provider gateway measures prompt and schema overhead`() {
        // [P2-context-budget] `[Context] est` must be the whole request, so
        // the adapter reports the system prompt + the serialized tool schemas.
        val provider = FakeProvider(LLMModel(id = "fake-model", displayName = "Fake", provider = "fake"))
        val gateway = ProviderModelGateway(provider, systemPrompt = "s".repeat(700))
        assertEquals(TokenEstimator.ofChars(700), gateway.contextOverheadTokens(emptyList()))
        val tools = listOf(
            AgentToolDefinition(
                name = "file_read",
                description = "Read",
                parameters = mapOf("path" to AgentToolParam(type = "string", description = "p")),
                required = listOf("path"),
            ),
        )
        assertTrue(gateway.contextOverheadTokens(tools) > TokenEstimator.ofChars(700))
        // Undeclared output ceiling stays 0: ContextWindowBudget uses its default.
        assertEquals(0, gateway.contextMaxOutputTokens)
        // [F6] Images are counted with the same grid heuristic the UI uses.
        val withImage = ProviderModelGateway(
            provider = provider,
            systemPrompt = "s",
            imageParts = listOf(LLMMessage.ImagePart(byteArrayOf(1, 2), "image/png")),
            imageTokenCounter = { 85 },
        )
        assertEquals(TokenEstimator.ofChars(1) + 85, withImage.contextOverheadTokens(emptyList()))
    }

    @Test
    fun `the provider gateway exposes the model window`() {
        assertEquals(
            128_000,
            ProviderModelGateway(
                FakeProvider(
                    LLMModel(
                        id = "fake-model",
                        displayName = "Fake",
                        provider = "fake",
                        contextWindow = 128_000,
                    ),
                ),
            ).contextWindowTokens,
        )
        // no explicit window → the model-id heuristic decides, never 0
        assertTrue(
            ProviderModelGateway(
                FakeProvider(LLMModel(id = "fake-model", displayName = "Fake", provider = "fake")),
            ).contextWindowTokens > 0,
        )
        // [F4] The declared output ceiling rides through; undeclared stays 0.
        assertEquals(
            128_000,
            ProviderModelGateway(
                FakeProvider(
                    LLMModel(
                        id = "fake-model",
                        displayName = "Fake",
                        provider = "fake",
                        maxOutputTokens = 128_000,
                    ),
                ),
            ).contextMaxOutputTokens,
        )
    }
}
