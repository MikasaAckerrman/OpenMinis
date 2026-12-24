package com.openminis.app.engine

import com.openminis.app.data.NetworkDiagnostics
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMFailureCode
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
}
