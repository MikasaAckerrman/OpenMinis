package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.tools.ToolExecutionResult
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [P-27] Fault-injection and recovery: persist-before-effect, crash after a
 * side effect must not duplicate the call, completed journal results replay
 * without execution and blockIndex is restored.
 */
class DurableTurnRuntimeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class ScriptedGateway(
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
            requests.add(messages)
            val events = script[index]
            index++
            for (event in events) emit(event)
        }
    }

    /**
     * Delegating journal wrapper: logs intent/result order and can throw on
     * the first result record of [failResultFor], simulating process death
     * AFTER the executor side effect and BEFORE its result was durable.
     */
    private class CrashJournal(
        private val delegate: FileTurnJournal,
        private val failResultFor: String? = null,
        private val order: MutableList<String>? = null,
    ) : TurnJournal by delegate {
        private var armed = failResultFor != null
        val intents = mutableMapOf<String, ToolIntentRecord>()
        val results = mutableListOf<ToolIntentRecord>()
        val phases = mutableListOf<TurnPhase>()

        override fun saveSnapshot(snapshot: TurnSnapshot) {
            delegate.saveSnapshot(snapshot)
            phases.add(snapshot.phase)
        }

        override fun recordIntent(turnId: String, record: ToolIntentRecord) {
            delegate.recordIntent(turnId, record)
            intents[record.callId] = record
            order?.add("intent:${record.callId}:${record.blockIndex}")
        }

        override fun recordResult(turnId: String, record: ToolIntentRecord) {
            if (armed && record.callId == failResultFor) {
                armed = false
                throw IOException("simulated process death after side effect")
            }
            delegate.recordResult(turnId, record)
            results.add(record)
            order?.add("result:${record.callId}:${record.state}")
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

    private fun input(turnId: String) = TurnInput(
        sessionId = "s1",
        userText = "hi",
        history = emptyList(),
        mode = PermissionMode.AUTO,
        turnId = turnId,
    )

    private fun writeThenDone() = listOf(
        listOf(
            StreamEvent.ToolCall(EngineToolCall("c1", "file_write", """{"path":"/x"}""")),
            StreamEvent.Done,
        ),
        listOf(StreamEvent.Done),
    )

    @Test
    fun `crash after side effect does not repeat the call on cold resume`() = runTest {
        val fileJournal = FileTurnJournal(tmp.newFolder("crash"))
        val crash = CrashJournal(fileJournal, failResultFor = "c1")
        val sideEffects = AtomicInteger(0)
        val first = EngineAgentLoop(
            ScriptedGateway(writeThenDone()),
            registry(),
            options = EngineLoopOptions(turnJournal = crash),
        ) { _, _ ->
            sideEffects.incrementAndGet()
            EngineAgentLoop.ToolOutcome("written", true)
        }
        val thrown = try {
            first.runTurn(input("t-crash")).toList()
            null
        } catch (e: IOException) {
            e
        }
        assertNotNull("the simulated crash must surface", thrown)
        assertEquals(1, sideEffects.get())

        val mid = fileJournal.read("t-crash")
        assertNotNull("snapshot must be durable", mid.snapshot)
        val snapshot = requireNotNull(mid.snapshot)
        assertFalse(snapshot.phase.isTerminal)
        val intent = requireNotNull(mid.intentFor("c1"))
        assertEquals(ToolIntentState.PREPARED, intent.state)
        assertEquals(0, intent.blockIndex)
        assertTrue(intent.sideEffect)
        assertEquals(listOf("c1"), mid.assistantRound?.calls?.map { it.id })

        // Cold resume: same turn id and journal, gateway replays the same call.
        val secondGateway = ScriptedGateway(writeThenDone())
        val events = EngineAgentLoop(
            secondGateway,
            registry(),
            options = EngineLoopOptions(turnJournal = crash),
        ) { _, _ ->
            sideEffects.incrementAndGet()
            EngineAgentLoop.ToolOutcome("written", true)
        }.runTurn(input("t-crash")).toList()

        assertEquals("side effect must run exactly once", 1, sideEffects.get())
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertFalse(finished.success)
        assertEquals(ToolErrorCode.INTERRUPTED, finished.errorCode)
        assertEquals(0, finished.blockIndex)
        assertTrue(events.last() is AgentEvent.TurnFinished)
        assertTrue(
            crash.results.any {
                it.callId == "c1" && it.state == ToolIntentState.INTERRUPTED
            },
        )
        assertEquals(2, secondGateway.requests.size)
        assertTrue("normal completion clears the journal", fileJournal.read("t-crash").intents.isEmpty())
    }

    @Test
    fun `side effect intent is durable before the executor runs`() = runTest {
        val fileJournal = FileTurnJournal(tmp.newFolder("order"))
        val order = mutableListOf<String>()
        val journal = CrashJournal(fileJournal, order = order)
        val loop = EngineAgentLoop(
            ScriptedGateway(writeThenDone()),
            registry(),
            options = EngineLoopOptions(turnJournal = journal),
        ) { _, _ ->
            order.add("exec:c1")
            assertEquals(ToolIntentState.PREPARED, journal.intents["c1"]?.state)
            EngineAgentLoop.ToolOutcome("written", true)
        }
        val events = loop.runTurn(input("t-order")).toList()
        val relevant = order.filter {
            it.startsWith("intent:c1") || it.startsWith("exec:c1") || it.startsWith("result:c1")
        }
        assertEquals(
            listOf("intent:c1:0", "exec:c1", "result:c1:COMPLETED"),
            relevant,
        )
        assertEquals(
            listOf(
                TurnPhase.PREPARING,
                TurnPhase.AWAITING_MODEL,
                TurnPhase.SCHEDULING_TOOLS,
                TurnPhase.EXECUTING_TOOLS,
                TurnPhase.AGGREGATING,
                TurnPhase.PREPARING,
                TurnPhase.AWAITING_MODEL,
                TurnPhase.COMPLETED,
            ),
            journal.phases,
        )
        assertTrue(events.any { it is AgentEvent.ToolCallFinished && it.success })
    }

    @Test
    fun `completed journaled result replays without executing again`() = runTest {
        val fileJournal = FileTurnJournal(tmp.newFolder("replay"))
        fileJournal.saveSnapshot(TurnSnapshot("t-done", "s1", TurnPhase.AGGREGATING, 1, 1L))
        fileJournal.recordAssistantRound(
            "t-done",
            AssistantRoundRecord(
                round = 1,
                text = "",
                reasoning = null,
                calls = listOf(EngineToolCall("c1", "file_write", """{"path":"/x"}""", 0)),
            ),
        )
        fileJournal.recordResult(
            "t-done",
            ToolIntentRecord(
                "c1", "file_write", """{"path":"/x"}""", 0, sideEffect = true,
                state = ToolIntentState.COMPLETED,
                success = true,
                output = "cached",
                artifactPath = "/tmp/art.txt",
            ),
        )
        var executed = 0
        val loop = EngineAgentLoop(
            ScriptedGateway(writeThenDone()),
            registry(),
            options = EngineLoopOptions(turnJournal = fileJournal),
        ) { _, _ ->
            executed++
            EngineAgentLoop.ToolOutcome("new", true)
        }
        val events = loop.runTurn(input("t-done")).toList()
        assertEquals("completed prior must not re-execute", 0, executed)
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertTrue(finished.success)
        assertEquals("cached", finished.summary)
        assertEquals("/tmp/art.txt", finished.artifactPath)
        assertEquals(0, finished.blockIndex)
        assertTrue(events.last() is AgentEvent.TurnFinished)
    }

    private fun seedBlockJournal(folder: String): FileTurnJournal {
        val journal = FileTurnJournal(tmp.newFolder(folder))
        journal.saveSnapshot(TurnSnapshot("t-blocks", "s1", TurnPhase.AWAITING_MODEL, 1, 1L))
        journal.recordAssistantRound(
            "t-blocks",
            AssistantRoundRecord(
                round = 1,
                text = "both",
                reasoning = null,
                calls = listOf(
                    EngineToolCall("c2", "file_write", """{"path":"/b"}""", 1),
                    EngineToolCall("c1", "file_read", """{"path":"/a"}""", 0),
                ),
            ),
        )
        journal.recordResult(
            "t-blocks",
            ToolIntentRecord(
                "c1", "file_read", """{"path":"/a"}""", 0, sideEffect = false,
                state = ToolIntentState.COMPLETED, success = true, output = "a",
            ),
        )
        journal.recordResult(
            "t-blocks",
            ToolIntentRecord(
                "c2", "file_write", """{"path":"/b"}""", 1, sideEffect = true,
                state = ToolIntentState.COMPLETED, success = true, output = "b",
            ),
        )
        return journal
    }

    @Test
    fun `journal recovery restores block order and blockIndex`() {
        val recovery = seedBlockJournal("blocks-read").read("t-blocks")
        assertEquals(listOf("c1", "c2"), recovery.callsInBlockOrder().map { it.id })
        assertEquals(listOf(0, 1), recovery.callsInBlockOrder().map { it.blockIndex })
        assertEquals(listOf(0, 1), recovery.intents.map { it.blockIndex })
    }

    @Test
    fun `engine replay preserves recovered blockIndex in events and history`() = runTest {
        val fileJournal = seedBlockJournal("blocks-run")
        val gateway = ScriptedGateway(
            listOf(
                listOf(
                    StreamEvent.ToolCall(EngineToolCall("c1", "file_read", """{"path":"/a"}""")),
                    StreamEvent.ToolCall(EngineToolCall("c2", "file_write", """{"path":"/b"}""")),
                    StreamEvent.Done,
                ),
                listOf(StreamEvent.Done),
            ),
        )
        var executed = 0
        val events = EngineAgentLoop(
            gateway,
            registry(),
            options = EngineLoopOptions(turnJournal = fileJournal),
        ) { _, _ ->
            executed++
            EngineAgentLoop.ToolOutcome("new", true)
        }.runTurn(input("t-blocks")).toList()
        assertEquals(0, executed)
        val byId = events.filterIsInstance<AgentEvent.ToolCallFinished>().associateBy { it.callId }
        assertEquals(0, byId.getValue("c1").blockIndex)
        assertEquals(1, byId.getValue("c2").blockIndex)
        val secondRequest = gateway.requests[1]
        val assistant = secondRequest.last { it.role == EngineRole.ASSISTANT }
        assertEquals(listOf("c1", "c2"), assistant.toolCalls.map { it.id })
        assertEquals(listOf(0, 1), assistant.toolCalls.map { it.blockIndex })
    }
}
