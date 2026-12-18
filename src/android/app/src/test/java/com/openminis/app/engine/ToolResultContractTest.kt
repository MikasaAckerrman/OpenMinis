package com.openminis.app.engine

import com.openminis.app.data.ToolResultCap
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.AgentToolParam
import com.openminis.app.tools.ToolExecutionResult
import com.openminis.app.tools.toEngineOutcome
import java.io.File
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [P-27] Unified result budget: preview + full artifact, never silent loss. */
class ToolResultContractTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun storeInto(file: File): ToolResultCap.ArtifactStore =
        ToolResultCap.ArtifactStore { full ->
            file.writeText(full)
            "/var/minis/offloads/tools/${file.name}"
        }

    @Test
    fun `over-budget result keeps a preview and stores the complete text`() {
        val fullText = "abcdefghij".repeat(20)
        val artifact = File(tmp.root, "full.txt")
        val envelope = ToolResultContract.envelope(
            fullOutput = fullText,
            success = true,
            errorCode = null,
            budget = ToolResultBudget(
                maxChars = 40,
                store = storeInto(artifact),
                shape = ToolResultCap.PreviewShape.HEAD_TAIL,
            ),
        )
        assertTrue(envelope.truncated)
        assertEquals(fullText.length, envelope.originalChars)
        assertEquals(40, envelope.previewChars)
        assertEquals("/var/minis/offloads/tools/full.txt", envelope.artifactPath)
        assertTrue(envelope.output.contains("/var/minis/offloads/tools/full.txt"))
        assertTrue(envelope.output.contains("full result saved"))
        assertEquals(fullText, artifact.readText())
    }

    @Test
    fun `within-budget result passes through unchanged with no artifact`() {
        val fullText = "short"
        val envelope = ToolResultContract.envelope(
            fullOutput = fullText,
            success = false,
            errorCode = ToolErrorCode.EXECUTION_FAILED,
            budget = ToolResultBudget(maxChars = 100),
        )
        assertEquals(fullText, envelope.output)
        assertFalse(envelope.truncated)
        assertEquals(fullText.length, envelope.originalChars)
        assertEquals(ToolErrorCode.EXECUTION_FAILED, envelope.errorCode)
        assertNull(envelope.artifactPath)
    }

    @Test
    fun `engine loop applies budget and exposes artifact path on the finished event`() = runTest {
        val fullText = "z".repeat(120)
        val artifact = File(tmp.root, "engine-full.txt")
        val requests = mutableListOf<List<EngineMessage>>()
        val gateway = object : ModelGateway {
            override val modelId = "fake"
            private var index = 0
            override fun stream(
                messages: List<EngineMessage>,
                tools: List<AgentToolDefinition>,
                maxTokens: Int,
            ) = flow {
                requests.add(messages)
                val script = listOf(
                    listOf(
                        StreamEvent.ToolCall(
                            EngineToolCall("c1", "file_read", """{"path":"/a"}"""),
                        ),
                        StreamEvent.Done,
                    ),
                    listOf(StreamEvent.Done),
                )
                script[index++].forEach { emit(it) }
            }
        }
        val registry = ToolRegistry().apply {
            register(object : EngineTool {
                override val name = "file_read"
                override val mutation = MutationKind.READ
                override fun definition() = AgentToolDefinition(
                    name = "file_read",
                    description = "Read",
                    parameters = mapOf(
                        "path" to AgentToolParam(type = "string", description = "p"),
                    ),
                    required = listOf("path"),
                )
                override suspend fun execute(argsJson: String, ctx: ToolContext) =
                    ToolExecutionResult(fullText, true)
            })
        }
        val loop = EngineAgentLoop(
            gateway,
            registry,
            options = EngineLoopOptions(
                resultBudget = ToolResultBudget(
                    maxChars = 30,
                    store = storeInto(artifact),
                    shape = ToolResultCap.PreviewShape.HEAD_TAIL,
                ),
            ),
        ) { _, _ ->
            EngineAgentLoop.ToolOutcome(fullText, true)
        }
        val events = loop.runTurn(
            TurnInput("s1", "hi", emptyList(), PermissionMode.AUTO),
        ).toList()
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertEquals("/var/minis/offloads/tools/engine-full.txt", finished.artifactPath)
        assertTrue(finished.summary.contains("/var/minis/offloads/tools/engine-full.txt"))
        val toolMessage = requests[1].last { it.role == EngineRole.TOOL }
        assertTrue(toolMessage.text.contains("/var/minis/offloads/tools/engine-full.txt"))
        assertTrue(toolMessage.text.contains("truncated"))
        assertTrue(toolMessage.text != fullText)
        assertEquals(fullText, artifact.readText())
    }

    @Test
    fun `execution result maps timeout and failure into stable engine codes`() {
        assertEquals(
            ToolErrorCode.TIMEOUT,
            ToolExecutionResult("slow", false, timedOut = true).toEngineOutcome().errorCode,
        )
        assertEquals(
            ToolErrorCode.EXECUTION_FAILED,
            ToolExecutionResult("boom", false).toEngineOutcome().errorCode,
        )
        assertNull(ToolExecutionResult("ok", true).toEngineOutcome().errorCode)
    }
}
