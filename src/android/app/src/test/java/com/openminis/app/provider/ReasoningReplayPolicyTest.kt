package com.openminis.app.provider

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.LLMFailureCode
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMResponse
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.ReasoningBlock
import com.openminis.app.data.model.ReasoningProviders
import com.openminis.app.data.model.ThinkingLevel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-23] Cross-model reasoning replay rules, error classification and reset marker. */
class ReasoningReplayPolicyTest {

    private val modelA = "claude-haiku-4-5"
    private val modelB = "claude-sonnet-4-6"

    private fun signed(text: String = "t", signature: String? = "sig", model: String? = modelA) =
        ReasoningBlock.Thinking(text = text, signature = signature, modelId = model)

    private fun redacted(data: String = "RD==", model: String? = modelA) =
        ReasoningBlock.Redacted(data = data, modelId = model)

    private fun opaque(
        id: String = "rs_1",
        encrypted: String? = "ENC",
        model: String? = "gpt-5.5",
        provider: String = ReasoningProviders.OPENAI_RESPONSES,
    ) = ReasoningBlock.Opaque(
        rawJson = buildString {
            append("""{"type":"reasoning"""")
            if (id.isNotEmpty()) append(""","id":"$id"""")
            if (encrypted != null) append(""","encrypted_content":"$encrypted"""")
            append("}")
        },
        provider = provider,
        modelId = model,
    )

    @Test
    fun `anthropic keeps signed and redacted blocks for same model only`() {
        val blocks = listOf(
            signed(),
            redacted(),
            signed(model = modelB),
            redacted(model = modelB),
            ReasoningBlock.Thinking(
                text = "t", signature = "sig",
                provider = ReasoningProviders.OPENAI_RESPONSES, modelId = modelA,
            ),
            opaque(),
        )
        val kept = ReasoningReplayPolicy.blocksForAnthropic(blocks, modelA, allowUnsigned = false)
        assertEquals(2, kept.size)
        assertTrue(kept[0] is ReasoningBlock.Thinking)
        assertTrue(kept[1] is ReasoningBlock.Redacted)
    }

    @Test
    fun `anthropic unsigned blocks are dropped unless custom compat allows them`() {
        val unsigned = signed(signature = null)
        assertTrue(ReasoningReplayPolicy.blocksForAnthropic(listOf(unsigned), modelA, allowUnsigned = false).isEmpty())
        assertEquals(
            listOf(unsigned),
            ReasoningReplayPolicy.blocksForAnthropic(listOf(unsigned), modelA, allowUnsigned = true),
        )
    }

    @Test
    fun `openai responses requires same provider model item id and encrypted content`() {
        val valid = opaque()
        val blocks = listOf(
            valid,
            opaque(id = ""),
            opaque(encrypted = null),
            opaque(encrypted = ""),
            opaque(model = "gpt-4o-mini"),
            opaque(provider = ReasoningProviders.ANTHROPIC),
            ReasoningBlock.Thinking(text = "t", signature = "s", modelId = "gpt-5.5"),
        )
        val kept = ReasoningReplayPolicy.blocksForOpenAIResponses(blocks, "gpt-5.5")
        assertEquals(listOf(valid), kept)
    }

    @Test
    fun `hasReasoning detects blocks and legacy text`() {
        val plain = LLMMessage(role = LLMMessage.Role.USER, content = "hi")
        assertFalse(ReasoningReplayPolicy.hasReasoning(listOf(plain)))
        assertTrue(
            ReasoningReplayPolicy.hasReasoning(
                listOf(LLMMessage(role = LLMMessage.Role.ASSISTANT, content = "x", reasoningContent = "r")),
            ),
        )
        assertTrue(
            ReasoningReplayPolicy.hasReasoning(
                listOf(LLMMessage(role = LLMMessage.Role.ASSISTANT, content = "x", reasoningBlocks = listOf(signed()))),
            ),
        )
    }

    @Test
    fun `repairable reasoning errors are matched by detail hint`() {
        assertTrue(
            ReasoningReplayPolicy.isRepairableReasoningError(
                LLMError.ProviderError("messages.1.content.0.thinking.signature: Field required"),
            ),
        )
        assertTrue(
            ReasoningReplayPolicy.isRepairableReasoningError(
                LLMError.ProviderError("thinking block not found in the last assistant message"),
            ),
        )
        assertTrue(
            ReasoningReplayPolicy.isRepairableReasoningError(
                LLMError.ProviderError("[invalid_encrypted_content] encrypted content could not be verified"),
            ),
        )
        assertTrue(
            ReasoningReplayPolicy.isRepairableReasoningError(
                LLMError.ProviderError("redacted_thinking block is invalid"),
            ),
        )
        assertFalse(ReasoningReplayPolicy.isRepairableReasoningError(LLMError.ProviderError("rate limit exceeded")))
        assertFalse(ReasoningReplayPolicy.isRepairableReasoningError(LLMError.InvalidApiKey("signature")))
        assertFalse(ReasoningReplayPolicy.isRepairableReasoningError(LLMError.TransientError("signature")))
        assertFalse(ReasoningReplayPolicy.isRepairableReasoningError(RuntimeException("signature")))
    }

    @Test
    fun `stripReasoning removes blocks and legacy text without mutating input`() {
        val withReasoning = LLMMessage(
            role = LLMMessage.Role.ASSISTANT,
            content = "visible",
            reasoningContent = "legacy",
            reasoningBlocks = listOf(signed()),
        )
        val plain = LLMMessage(role = LLMMessage.Role.USER, content = "hi")
        val mixed = listOf(plain, withReasoning)
        val stripped = ReasoningReplayPolicy.stripReasoning(mixed)
        assertSame(plain, stripped[0])
        val out = stripped[1]
        assertTrue(out.reasoningBlocks.isEmpty())
        assertEquals(null, out.reasoningContent)
        assertEquals("visible", out.content)
        // Original immutable value is untouched.
        assertEquals(1, withReasoning.reasoningBlocks.size)
        assertEquals("legacy", withReasoning.reasoningContent)
    }

    @Test
    fun `fingerprints are stable and sensitive to bytes`() {
        val a = ReasoningReplayPolicy.fingerprint(signed(text = "hello"))
        val b = ReasoningReplayPolicy.fingerprint(signed(text = "hello"))
        val c = ReasoningReplayPolicy.fingerprint(signed(text = "hellp"))
        assertEquals(a, b)
        assertNotEquals(a, c)
        assertEquals(64, a.length)
    }

    @Test
    fun `repair registry strips all reasoning after mark and clears on demand`() {
        val provider = DummyProvider()
        val history = listOf(
            LLMMessage(
                role = LLMMessage.Role.ASSISTANT,
                content = "visible",
                reasoningContent = "legacy",
                reasoningBlocks = listOf(signed()),
            ),
        )
        assertSame(history, ReasoningRepairRegistry.filter(provider, history))
        ReasoningRepairRegistry.markReset(provider, history)
        assertTrue(ReasoningRepairRegistry.isReset(provider))
        val filtered = ReasoningRepairRegistry.filter(provider, history)
        val out = filtered.single()
        assertTrue(out.reasoningBlocks.isEmpty())
        assertEquals(null, out.reasoningContent)
        ReasoningRepairRegistry.clear(provider)
        assertFalse(ReasoningRepairRegistry.isReset(provider))
        assertSame(history, ReasoningRepairRegistry.filter(provider, history))
    }

    @Test
    fun `repair registry ignores history without reasoning`() {
        val provider = DummyProvider()
        ReasoningRepairRegistry.clear(provider)
        val plain = listOf(LLMMessage(role = LLMMessage.Role.USER, content = "hi"))
        ReasoningRepairRegistry.markReset(provider, plain)
        assertFalse(ReasoningRepairRegistry.isReset(provider))
    }

    private class DummyProvider : LLMProvider {
        override val name = "Dummy"
        override val model = LLMModel.gpt4oMini
        override suspend fun sendMessageClamped(
            messages: List<LLMMessage>,
            systemPrompt: String?,
            maxTokens: Int,
            temperature: Double?,
            imageParts: List<LLMMessage.ImagePart>,
            tools: List<AgentToolDefinition>,
            thinkingLevel: ThinkingLevel,
        ): LLMResponse = error("unused")

        override fun streamMessageClamped(
            messages: List<LLMMessage>,
            systemPrompt: String?,
            maxTokens: Int,
            temperature: Double?,
            imageParts: List<LLMMessage.ImagePart>,
            tools: List<AgentToolDefinition>,
            thinkingLevel: ThinkingLevel,
        ): Flow<LLMStreamChunk> = emptyFlow()
    }
}
