package com.openminis.app.engine

import com.openminis.app.data.SessionPlanStore
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMResponse
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.provider.LLMProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [W3-plan-state] Acceptance for item №3: the plan is SESSION state, so the
 * model still sees it after `/compact` (the transcript was rewritten) and
 * after a process restart (the in-memory store died).
 *
 * The last hop — appending the block to the system prompt on every request —
 * is the host's one-line wiring (U8 in the UI directive); this test exercises
 * the exact seam a production request goes through: [ProviderModelGateway] →
 * [LLMProvider.streamMessageClamped].
 */
class PlanStateVisibilityTest {

    /** Stands in for the SharedPreferences file across "processes". */
    private class FakePersistence : SessionPlanStore.Persistence {
        val map = HashMap<String, SessionPlanStore.Snapshot>()
        override fun load(sessionId: String): SessionPlanStore.Snapshot =
            map[sessionId] ?: SessionPlanStore.Snapshot()
        override fun save(sessionId: String, snapshot: SessionPlanStore.Snapshot) {
            if (snapshot.isEmpty()) map.remove(sessionId) else map[sessionId] = snapshot
        }
        override fun clear(sessionId: String) { map.remove(sessionId) }
    }

    private class CapturingProvider : LLMProvider {
        override val name = "fake"
        override var model = LLMModel(id = "fake-model", displayName = "Fake", provider = "fake")
        var systemPrompt: String? = null
        var messages: List<LLMMessage> = emptyList()

        override fun streamMessageClamped(
            messages: List<LLMMessage>,
            systemPrompt: String?,
            maxTokens: Int,
            temperature: Double?,
            imageParts: List<LLMMessage.ImagePart>,
            tools: List<AgentToolDefinition>,
            thinkingLevel: ThinkingLevel,
        ): Flow<LLMStreamChunk> = flow {
            this@CapturingProvider.systemPrompt = systemPrompt
            this@CapturingProvider.messages = messages
            emit(LLMStreamChunk.Finished(stopReason = "stop"))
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

    @Test
    fun `the plan reaches the model after a restart and a compacted transcript`() = runBlocking {
        val disk = FakePersistence()
        // Before the compact: the agent keeps a checklist and gets its plan approved.
        val before = TodoStore().apply { attach(disk) }
        before.write(
            "s1",
            listOf(
                TodoItem("read files", TodoStatus.DONE),
                TodoItem("write fix", TodoStatus.IN_PROGRESS),
            ),
        )
        before.saveApprovedPlan("s1", "## Plan\n1. read files\n2. write fix", "fix it")

        // /compact rewrote the transcript; then the process was killed. The
        // restarted store is a fresh instance over the same preferences file.
        val restarted = TodoStore().apply { attach(disk) }
        val block = restarted.planBlock("s1")
        assertTrue(block != null)

        // The host appends the ready block to the system prompt on every
        // request (U8). The compacted history below carries no plan text at all.
        val provider = CapturingProvider()
        val gateway = ProviderModelGateway(
            provider = provider,
            systemPrompt = "You are Minis.\n\n$block",
        )
        gateway.stream(
            messages = listOf(EngineMessage(EngineRole.USER, text = "continue the plan")),
            tools = emptyList(),
            maxTokens = 1024,
        ).toList()

        val sent = provider.systemPrompt ?: error("no system prompt on the wire")
        assertTrue(sent.startsWith("You are Minis."))
        assertTrue(sent.contains("CURRENT PLAN (session state"))
        assertTrue(sent.contains("▸ write fix"))
        assertTrue(sent.contains("APPROVED PLAN:\n## Plan\n1. read files\n2. write fix"))
        // The block rides the per-request system prompt, never the history:
        // a compacted transcript cannot summarize or duplicate it.
        assertTrue(provider.messages.none { it.content.contains("APPROVED PLAN") })
        assertEquals(1, provider.messages.size)
    }

    @Test
    fun `an ordinary chat sends no plan block`() {
        assertNull(TodoStore().planBlock("ordinary"))
    }
}
