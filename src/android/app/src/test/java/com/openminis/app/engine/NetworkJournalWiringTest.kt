package com.openminis.app.engine

import com.openminis.app.data.NetworkDiagnostics
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.data.model.LLMFailureCode
import com.openminis.app.tools.ToolExecutionResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-48] The engine retry loop now feeds NetworkJournal's record methods
 * through the app-side NetworkDiagnostics seam: failure, retry, recovery,
 * give-up. Non-transport failures stay out of the network journal.
 */
class NetworkJournalWiringTest {

    private class RecordingDiagnostics : NetworkDiagnostics {
        val events = mutableListOf<String>()

        override fun recordFailure(
            sessionId: String,
            host: String?,
            kind: String,
            attempt: Int,
            maxAttempts: Int,
            message: String?,
        ) {
            events += "FAIL|$sessionId|$host|$kind|$attempt/$maxAttempts|$message"
        }

        override fun recordRetry(
            sessionId: String,
            host: String?,
            kind: String,
            attempt: Int,
            waitedMs: Long,
            evictedPool: Boolean,
        ) {
            events += "RETRY|$sessionId|$host|$kind|$attempt|waited=$waitedMs|evicted=$evictedPool"
        }

        override fun recordRecovery(
            sessionId: String,
            host: String?,
            kind: String,
            attempts: Int,
        ) {
            events += "OK|$sessionId|$host|$kind|attempts=$attempts"
        }

        override fun recordGiveUp(
            sessionId: String,
            host: String?,
            kind: String,
            attempts: Int,
            message: String?,
        ) {
            events += "GIVEUP|$sessionId|$host|$kind|attempts=$attempts|$message"
        }

        override fun recordFallback(
            sessionId: String,
            fromHost: String?,
            toHost: String?,
            modelId: String,
            sameModel: Boolean,
            reason: String?,
        ) {
            events += "FALLBACK|$sessionId|$fromHost|$toHost|$modelId|same=$sameModel|$reason"
        }
    }

    private class ScriptedGateway(
        private val script: List<List<StreamEvent>>,
        override val diagnosticHost: String? = "api.test",
    ) : ModelGateway {
        override val modelId = "fake"
        private var index = 0

        override fun stream(
            messages: List<EngineMessage>,
            tools: List<AgentToolDefinition>,
            maxTokens: Int,
        ) = flow {
            script[index++].forEach { emit(it) }
        }
    }

    private fun input() = TurnInput(
        sessionId = "s-journal",
        userText = "hi",
        history = emptyList(),
        mode = PermissionMode.AUTO,
    )

    private fun readRegistry() = ToolRegistry().apply {
        register(object : EngineTool {
            override val name = "file_read"
            override val mutation = MutationKind.READ
            override fun definition() = AgentToolDefinition(
                name = "file_read",
                description = "Read",
                parameters = mapOf("path" to AgentToolParam(type = "string", description = "p")),
                required = listOf("path"),
            )

            override suspend fun execute(argsJson: String, ctx: ToolContext): ToolExecutionResult =
                ToolExecutionResult("ok", true)
        })
    }

    private suspend fun execute(
        script: List<List<StreamEvent>>,
        diagnostics: RecordingDiagnostics,
        fallbackAvailable: Boolean = false,
    ): List<AgentEvent> = EngineAgentLoop(
        ScriptedGateway(script),
        ToolRegistry(),
        options = EngineLoopOptions(
            retryJitterFraction = 0.0,
            networkDiagnostics = diagnostics,
            fallbackAvailable = fallbackAvailable,
        ),
    ).runTurn(input()).toList()

    @Test
    fun `retry then recovery records FAIL RETRY OK with host and kind`() = runTest {
        val diagnostics = RecordingDiagnostics()
        val failure = StreamEvent.Failure(
            "connection closed",
            recoverable = true,
            transient = true,
            code = LLMFailureCode.NETWORK,
        )
        val events = execute(
            listOf(
                listOf(failure),
                listOf(StreamEvent.TextDelta("ok"), StreamEvent.Done),
            ),
            diagnostics,
        )
        assertTrue(events.last() is AgentEvent.TurnFinished)
        assertEquals(3, diagnostics.events.size)
        assertTrue(diagnostics.events[0].startsWith("FAIL|s-journal|api.test|CONNECTION|1/3|"))
        assertTrue(diagnostics.events[1].startsWith("RETRY|s-journal|api.test|CONNECTION|1|"))
        assertEquals("OK|s-journal|api.test|CONNECTION|attempts=1", diagnostics.events[2])
    }

    @Test
    fun `exhausted retries record FAIL for each retry and one GIVEUP`() = runTest {
        val diagnostics = RecordingDiagnostics()
        val failure = StreamEvent.Failure(
            "no response from server (120s) — check network/proxy",
            recoverable = true,
            transient = true,
            code = LLMFailureCode.TIMEOUT,
        )
        val events = execute(
            List(4) { listOf(failure) },
            diagnostics,
        )
        assertTrue(events.last() is AgentEvent.Error)
        assertEquals(3, diagnostics.events.count { it.startsWith("FAIL|") })
        assertEquals(3, diagnostics.events.count { it.startsWith("RETRY|") })
        assertEquals(1, diagnostics.events.count { it.startsWith("GIVEUP|") })
        assertTrue(
            diagnostics.events.last().startsWith(
                "GIVEUP|s-journal|api.test|NO_RESPONSE|attempts=3|",
            ),
        )
        assertTrue("recovery must not be recorded on give-up", diagnostics.events.none { it.startsWith("OK|") })
    }

    @Test
    fun `fallback suggestion records FALLBACK with the model id`() = runTest {
        val diagnostics = RecordingDiagnostics()
        val events = execute(
            listOf(
                listOf(
                    StreamEvent.Failure(
                        "rate limited",
                        recoverable = true,
                        transient = true,
                        code = LLMFailureCode.RATE_LIMITED,
                    ),
                ),
            ),
            diagnostics,
            fallbackAvailable = true,
        )
        val error = events.last() as AgentEvent.Error
        assertTrue(error.fallbackSuggested)
        val fallback = diagnostics.events.single { it.startsWith("FALLBACK|") }
        assertTrue(fallback.startsWith("FALLBACK|s-journal|api.test|null|fake|same=false|handover suggested"))
    }

    @Test
    fun `non-transport failure is not written to the network journal`() = runTest {
        val diagnostics = RecordingDiagnostics()
        val events = execute(
            listOf(
                listOf(
                    StreamEvent.Failure(
                        "content filter",
                        recoverable = true,
                        transient = false,
                        code = LLMFailureCode.CONTENT_FILTER,
                    ),
                ),
            ),
            diagnostics,
        )
        assertTrue(events.last() is AgentEvent.Error)
        assertTrue(diagnostics.events.isEmpty())
    }

    @Test
    fun `terminal transient failure after partial output records FAIL and GIVEUP`() = runTest {
        val diagnostics = RecordingDiagnostics()
        val events = execute(
            listOf(
                listOf(
                    StreamEvent.TextDelta("partial answer"),
                    StreamEvent.Failure(
                        "connection closed",
                        recoverable = true,
                        transient = true,
                        code = LLMFailureCode.NETWORK,
                    ),
                ),
            ),
            diagnostics,
        )
        assertTrue(events.last() is AgentEvent.Error)
        assertTrue("visible output blocks retry", diagnostics.events.none { it.startsWith("RETRY|") })
        assertEquals(2, diagnostics.events.size)
        assertTrue(
            diagnostics.events[0].startsWith("FAIL|s-journal|api.test|CONNECTION|1/1|connection closed"),
        )
        assertEquals(
            "GIVEUP|s-journal|api.test|CONNECTION|attempts=1|connection closed",
            diagnostics.events[1],
        )
    }

    @Test
    fun `terminal transient failure after dispatched tools records FAIL and GIVEUP`() = runTest {
        val diagnostics = RecordingDiagnostics()
        val started = CountDownLatch(1)
        val gateway = object : ModelGateway {
            override val modelId = "fake"
            override val diagnosticHost: String? = "api.test"
            private var calls = 0

            override fun stream(
                messages: List<EngineMessage>,
                tools: List<AgentToolDefinition>,
                maxTokens: Int,
            ) = flow {
                if (calls++ == 0) {
                    emit(StreamEvent.ToolCall(EngineToolCall("c1", "file_read", """{"path":"/a"}""")))
                    assertTrue("tool must be dispatched while streaming", started.await(5, TimeUnit.SECONDS))
                    emit(
                        StreamEvent.Failure(
                            "connection closed",
                            recoverable = true,
                            transient = true,
                            code = LLMFailureCode.NETWORK,
                        ),
                    )
                } else {
                    emit(StreamEvent.Done)
                }
            }
        }
        val events = EngineAgentLoop(
            gateway,
            readRegistry(),
            options = EngineLoopOptions(
                retryJitterFraction = 0.0,
                networkDiagnostics = diagnostics,
            ),
        ) { _, _ ->
            started.countDown()
            EngineAgentLoop.ToolOutcome("ok", true)
        }.runTurn(input()).toList()
        assertTrue(events.last() is AgentEvent.Error)
        assertTrue("dispatched tools block retry", diagnostics.events.none { it.startsWith("RETRY|") })
        assertEquals(2, diagnostics.events.size)
        assertTrue(
            diagnostics.events[0].startsWith("FAIL|s-journal|api.test|CONNECTION|1/1|connection closed"),
        )
        assertTrue(
            diagnostics.events[1].startsWith(
                "GIVEUP|s-journal|api.test|CONNECTION|attempts=1|",
            ),
        )
    }

    @Test
    fun `local repetition and empty response are not written to the network journal`() = runTest {
        val diagnostics = RecordingDiagnostics()
        val journal = RoundNetworkJournal(
            EngineLoopOptions(
                retryJitterFraction = 0.0,
                networkDiagnostics = diagnostics,
                fallbackAvailable = true,
            ),
            sessionId = "s-journal",
            host = "api.test",
        )
        val cases = listOf(
            LLMFailureCode.MODEL_REPETITION_LOOP to true,
            LLMFailureCode.EMPTY_RESPONSE to false,
        )
        for ((code, transient) in cases) {
            val failure = StreamEvent.Failure(
                "local condition",
                recoverable = true,
                transient = transient,
                code = code,
            )
            val decision = TurnFailureDecision(
                action = TurnFailureAction.RETRY,
                waitMs = 10L,
                retryAttempt = 1,
                maxRetries = 3,
                fallbackSuggested = false,
                recoverable = true,
                usageFailed = false,
                discardPartialOutput = code == LLMFailureCode.MODEL_REPETITION_LOOP,
            )
            val record = journal.onFailure(failure, code, decision, "fake")
            assertNull("$code must not enter the network journal", record)
        }
        assertTrue("local events must not reach the network journal", diagnostics.events.isEmpty())
    }
}
