package com.openminis.app.engine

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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-wire-stats] The round's wire line: the categories, the fresh window of
 * the legacy per-round rule, and the loop emitting both lines.
 * runBlocking, not runTest: the gateway here answers at once, nothing waits
 * on virtual time.
 */
class EngineWireStatsTest {

    private val args = "{\"path\":\"a\"}"

    private fun result(id: String, text: String) =
        EngineMessage(EngineRole.TOOL, text = text, toolCallId = id, toolName = "file_read")

    @Test
    fun `each role is weighed into its own category`() {
        val stats = TurnWireStats.measure(
            listOf(
                EngineMessage(EngineRole.SYSTEM, text = "sys"),
                EngineMessage(EngineRole.USER, text = "user"),
                EngineMessage(
                    EngineRole.ASSISTANT,
                    text = "answer",
                    reasoningContent = "think",
                    toolCalls = listOf(EngineToolCall("c1", "file_read", args)),
                ),
                result("c1", "result"),
            ),
        )
        assertEquals(3, stats.systemChars)
        assertEquals(4, stats.userChars)
        assertEquals(6, stats.assistantChars)
        assertEquals(5, stats.reasoningChars)
        assertEquals(args.length, stats.toolCallChars)
        assertEquals(6, stats.toolResultChars)
        assertEquals(4, stats.messages)
        // One result inside the fresh window of its turn: nothing trimmable.
        assertEquals(0, stats.olderToolChars)
    }

    @Test
    fun `only results before the last eight of the current turn are trimmable`() {
        val fat = "x".repeat(2000)
        val history = buildList {
            add(EngineMessage(EngineRole.USER, text = "first turn"))
            add(result("t0", fat))
            add(EngineMessage(EngineRole.USER, text = "second turn"))
            repeat(10) { i -> add(result("t${i + 1}", fat)) }
        }
        // The previous turn's result, plus the first two of the current turn's ten.
        assertEquals(3 * fat.length, TurnWireStats.olderToolChars(history))
        assertEquals(11 * fat.length, TurnWireStats.measure(history).toolResultChars)
    }

    @Test
    fun `a result at the compressor minimum is not trimmable`() {
        fun history(oldest: String) = buildList {
            add(EngineMessage(EngineRole.USER, text = "turn"))
            add(result("r0", oldest))
            repeat(8) { i -> add(result("r${i + 1}", "x".repeat(2000))) }
        }
        // Nine results: the oldest sits outside the fresh window either way.
        assertEquals(0, TurnWireStats.olderToolChars(history("x".repeat(1500))))
        assertEquals(1501, TurnWireStats.olderToolChars(history("x".repeat(1501))))
    }

    @Test
    fun `without a user turn nothing is fresh`() {
        val fat = "x".repeat(2000)
        val history = (1..3).map { result("t$it", fat) }
        assertEquals(3 * fat.length, TurnWireStats.olderToolChars(history))
    }

    private class ScriptedGateway(private val script: List<List<StreamEvent>>) : ModelGateway {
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

    @Test
    fun `the loop logs the round sizes before the request and the usage after it`() = runBlocking {
        val gateway = ScriptedGateway(
            listOf(
                listOf(
                    StreamEvent.ToolCall(EngineToolCall("c1", "file_read", args)),
                    StreamEvent.Usage(100, 10, cacheReadTokens = 40, cacheWriteTokens = 5),
                    StreamEvent.Done,
                ),
                listOf(
                    StreamEvent.Usage(900, 7),
                    StreamEvent.Done,
                ),
            ),
        )
        val registry = ToolRegistry().apply {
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
        val lines = mutableListOf<String>()
        val events = EngineAgentLoop(
            gateway,
            registry,
            onEngineEvent = { lines += it },
        ) { _, _ ->
            EngineAgentLoop.ToolOutcome("x".repeat(3000), true)
        }.runTurn(
            TurnInput(
                sessionId = "s1",
                userText = "",
                history = listOf(EngineMessage(EngineRole.USER, text = "do it")),
                mode = PermissionMode.AUTO,
            ),
        ).toList()

        val wire = lines.filter { it.startsWith("[Wire]") }
        assertEquals(
            listOf(
                "[Wire] round=1 msgs=1 system=0 user=5 asst=0 reasoning=0 toolCall=0 toolResult=0 olderTool=0",
                "[Wire] round=1 usage attempt=0 in=100 out=10 cacheRead=40 cacheWrite=5",
                "[Wire] round=2 msgs=3 system=0 user=5 asst=0 reasoning=0 " +
                    "toolCall=${args.length} toolResult=3000 olderTool=0",
                "[Wire] round=2 usage attempt=0 in=900 out=7 cacheRead=0 cacheWrite=0",
            ),
            wire,
        )
        // The gateway got the history as it was measured: nothing trimmed.
        assertEquals(listOf(1, 3), gateway.requests.map { it.size })
        assertTrue(events.contains(AgentEvent.Usage(100, 10, 40, 5)))
        assertTrue(events.contains(AgentEvent.Usage(900, 7)))
    }

    @Test
    fun `the context lines expose the system prompt and category breakdown`() = runBlocking {
        val prompt = "You are Minis.\n\n" +
            "Skills:\nReusable instruction sets stored at /var/minis/skills/\n" +
            "<available_skills></available_skills>\n\n" +
            "Runtime context:\n- Current date: 2026-12-18"
        val fake = FakeProvider(flowOf(LLMStreamChunk.Finished(stopReason = "stop")))
        val gateway = ProviderModelGateway(fake, systemPrompt = prompt)
        val lines = mutableListOf<String>()
        EngineAgentLoop(
            gateway,
            ToolRegistry(),
            onEngineEvent = { lines += it },
        ).runTurn(
            TurnInput(
                sessionId = "s1",
                userText = "hi",
                history = emptyList(),
                mode = PermissionMode.AUTO,
            ),
        ).toList()
        val wire = lines.first { it.startsWith("[Wire] round=1 msgs=") }
        val systemChars = Regex("system=(\\d+)").find(wire)!!.groupValues[1].toInt()
        assertEquals(prompt.length, systemChars)
        assertTrue(systemChars > 0)

        val context = lines.first { it.startsWith("[Context]") }
        val est = Regex("est=(\\d+)").find(context)!!.groupValues[1].toInt()
        val breakdown = Regex("breakdown=([^\\s]+)").find(context)!!.groupValues[1]
        val tokens = breakdown.split(',').associate { part ->
            val (name, value) = part.split(':')
            name to value.toInt()
        }
        assertEquals(est, tokens.getValue("total"))
        assertEquals(
            est,
            listOf("system", "tools", "history", "memory", "skills", "mcp", "runtime", "attachments")
                .sumOf { tokens.getValue(it) },
        )
        assertTrue(tokens.getValue("system") > 0)
        assertTrue(tokens.getValue("skills") > 0)
        assertTrue(tokens.getValue("runtime") > 0)
    }

    private class FakeProvider(private val chunks: kotlinx.coroutines.flow.Flow<LLMStreamChunk>) : LLMProvider {
        override val name = "fake"
        override var model = LLMModel(id = "fake-model", displayName = "Fake", provider = "fake")

        override fun streamMessageClamped(
            messages: List<LLMMessage>,
            systemPrompt: String?,
            maxTokens: Int,
            temperature: Double?,
            imageParts: List<LLMMessage.ImagePart>,
            tools: List<AgentToolDefinition>,
            thinkingLevel: ThinkingLevel,
        ): Flow<LLMStreamChunk> = chunks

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
    fun `the gateway carries the cache split the provider parsed`() = runBlocking {
        val gateway = ProviderModelGateway(
            FakeProvider(
                flowOf(
                    LLMStreamChunk.Usage(
                        LLMUsage(
                            inputTokens = 100, outputTokens = 10,
                            cacheReadInputTokens = 40, cacheCreationInputTokens = 5,
                        ),
                    ),
                    // No cache block in the usage: the split is zero, not the provider's null.
                    LLMStreamChunk.Usage(LLMUsage(inputTokens = 90, outputTokens = 1)),
                    LLMStreamChunk.Finished(stopReason = "stop"),
                ),
            ),
        )
        val usage = gateway.stream(emptyList(), emptyList(), 100)
            .toList()
            .filterIsInstance<StreamEvent.Usage>()
        assertEquals(
            listOf(StreamEvent.Usage(100, 10, 40, 5), StreamEvent.Usage(90, 1)),
            usage,
        )
    }
}
