package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.tools.ToolExecutionResult
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-27] Metadata-driven scheduler: only safe reads pre-execute, unsafe
 * calls wait for end-of-stream, early and end-of-stream dispatch are
 * equivalent and retry stays forbidden after dispatch.
 */
class EngineSchedulerMetadataTest {

    private class RecordingGateway(
        private val script: List<List<StreamEvent>>,
    ) : ModelGateway {
        override val modelId = "fake"
        private var index = 0
        val requests = mutableListOf<List<EngineMessage>>()

        override fun stream(
            messages: List<EngineMessage>,
            tools: List<AgentToolDefinition>,
            maxTokens: Int,
        ) = flow {
            requests.add(messages.toList())
            script[index++].forEach { emit(it) }
        }
    }

    private fun registry(): ToolRegistry = ToolRegistry().apply {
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
                ToolExecutionResult("read", true)
        })
        register(object : EngineTool {
            override val name = "file_write"
            override val mutation = MutationKind.WRITE
            override fun definition() = AgentToolDefinition(
                name = "file_write",
                description = "Write",
                parameters = mapOf("path" to AgentToolParam(type = "string", description = "p")),
                required = listOf("path"),
            )
            override suspend fun execute(argsJson: String, ctx: ToolContext) =
                ToolExecutionResult("written", true)
        })
    }

    private fun scheduler() = ToolScheduler(
        resourceKeysOf = { _, argsJson ->
            val path = argsJson.substringAfter("\"path\":\"").substringBefore("\"")
            if (path.isEmpty()) null else setOf("fs:$path")
        },
        maxConcurrent = 4,
        ioMaxConcurrent = 4,
    )

    private fun script() = listOf(
        listOf(
            StreamEvent.ToolCall(EngineToolCall("c1", "file_read", """{"path":"/a"}""")),
            StreamEvent.ToolCall(EngineToolCall("c2", "file_write", """{"path":"/a"}""")),
            StreamEvent.ToolCall(EngineToolCall("c3", "file_read", """{"path":"/a"}""")),
            StreamEvent.Done,
        ),
        listOf(StreamEvent.TextDelta("done"), StreamEvent.Done),
    )

    @Test
    fun `capability metadata decides streaming pre-exec eligibility`() {
        assertTrue(requireNotNull(ToolCapabilitiesCatalog.find("file_read")).streamingPreExecSafe)
        assertFalse(requireNotNull(ToolCapabilitiesCatalog.find("file_write")).streamingPreExecSafe)
        assertFalse(requireNotNull(ToolCapabilitiesCatalog.find("shell_execute")).streamingPreExecSafe)
        assertFalse(requireNotNull(ToolCapabilitiesCatalog.find("mcp")).streamingPreExecSafe)
        assertFalse(requireNotNull(ToolCapabilitiesCatalog.find("ask_user")).streamingPreExecSafe)
        val approvalRead = ToolCapabilities(
            name = "approval_read",
            mutation = MutationKind.READ,
            readOnly = true,
            destructive = false,
            needsApproval = true,
            alwaysAsk = false,
            risk = RiskLevel.LOW,
            effect = ToolScheduler.Effect.READ,
            io = true,
        )
        assertFalse(approvalRead.streamingPreExecSafe)
    }

    @Test
    fun `unsafe write emitted mid-stream waits for end of stream`() = runTest {
        val executed = AtomicBoolean(false)
        val executedBeforeDone = AtomicBoolean(true)
        val gateway = object : ModelGateway {
            override val modelId = "fake"
            private var called = false
            override fun stream(
                messages: List<EngineMessage>,
                tools: List<AgentToolDefinition>,
                maxTokens: Int,
            ) = flow {
                if (!called) {
                    called = true
                    emit(
                        StreamEvent.ToolCall(
                            EngineToolCall("w1", "file_write", """{"path":"/a"}"""),
                        ),
                    )
                    Thread.sleep(120)
                    executedBeforeDone.set(executed.get())
                    emit(StreamEvent.Done)
                } else {
                    emit(StreamEvent.Done)
                }
            }
        }
        val events = EngineAgentLoop(gateway, registry(), toolScheduler = scheduler()) { _, _ ->
            executed.set(true)
            EngineAgentLoop.ToolOutcome("written", true)
        }.runTurn(
            TurnInput("s1", "hi", emptyList(), PermissionMode.AUTO),
        ).toList()
        assertFalse("write must not start before Done", executedBeforeDone.get())
        assertTrue(executed.get())
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertTrue(finished.success)
        assertEquals(0, finished.blockIndex)
    }

    @Test
    fun `early and end-of-stream dispatch produce equivalent results and history`() = runTest {
        val early = captureRun(streamingPreExec = true)
        val late = captureRun(streamingPreExec = false)
        assertEquals(early.executed, late.executed)
        assertEquals(listOf("file_read", "file_write", "file_read"), early.executed.map { it.substringBefore(':') })
        assertEquals(early.requests, late.requests)
        assertEquals(early.finished, late.finished)
        assertEquals(early.started, late.started)
        assertEquals(listOf(0, 1, 2), early.started.values.toList())
    }

    @Test
    fun `transient failure before a deferred write retries without executing it`() = runTest {
        val executed = AtomicInteger(0)
        val requests = mutableListOf<List<EngineMessage>>()
        val gateway = object : ModelGateway {
            override val modelId = "fake"
            private var attempt = 0
            override fun stream(
                messages: List<EngineMessage>,
                tools: List<AgentToolDefinition>,
                maxTokens: Int,
            ) = flow {
                requests.add(messages.toList())
                attempt++
                if (attempt == 1) {
                    emit(
                        StreamEvent.ToolCall(
                            EngineToolCall("w1", "file_write", """{"path":"/a"}"""),
                        ),
                    )
                    emit(
                        StreamEvent.Failure(
                            "stream idle timeout",
                            recoverable = true,
                            transient = true,
                        ),
                    )
                } else {
                    emit(StreamEvent.Done)
                }
            }
        }
        val events = EngineAgentLoop(gateway, registry(), toolScheduler = scheduler()) { _, _ ->
            executed.incrementAndGet()
            EngineAgentLoop.ToolOutcome("written", true)
        }.runTurn(
            TurnInput("s1", "hi", emptyList(), PermissionMode.AUTO),
        ).toList()
        assertEquals(1, events.filterIsInstance<AgentEvent.RoundRetrying>().size)
        assertEquals("deferred write was never dispatched", 0, executed.get())
        assertEquals(2, requests.size)
        assertTrue(events.none { it is AgentEvent.ToolCallFinished })
        assertTrue(events.last() is AgentEvent.TurnFinished)
    }

    private data class RunCapture(
        val executed: List<String>,
        val requests: List<List<EngineMessage>>,
        val finished: Map<String, AgentEvent.ToolCallFinished>,
        val started: Map<String, Int>,
    )

    private suspend fun captureRun(streamingPreExec: Boolean): RunCapture {
        val gateway = RecordingGateway(script())
        val executed = mutableListOf<String>()
        val loop = EngineAgentLoop(
            gateway,
            registry(),
            toolScheduler = scheduler(),
            options = EngineLoopOptions(streamingPreExec = streamingPreExec),
        ) { name, argsJson ->
            synchronized(executed) { executed.add("$name:$argsJson") }
            EngineAgentLoop.ToolOutcome("out:$name:$argsJson", true)
        }
        val events = loop.runTurn(
            TurnInput("s1", "hi", emptyList(), PermissionMode.AUTO),
        ).toList()
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>()
            .associateBy { it.callId }
        val started = events.filterIsInstance<AgentEvent.ToolCallStarted>()
            .associate { it.callId to it.blockIndex }
        return RunCapture(
            executed = synchronized(executed) { executed.toList() },
            requests = gateway.requests,
            finished = finished,
            started = started,
        )
    }
}
