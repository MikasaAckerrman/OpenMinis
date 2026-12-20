package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMResponse
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.ProviderCredential
import com.openminis.app.data.model.ProviderInstance
import com.openminis.app.data.model.ProviderType
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.provider.LLMProvider
import com.openminis.app.provider.ProviderFactory
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-20] Frozen model snapshot at provider creation and at turn (gateway)
 * creation: hot config/model changes build a new binding and never reshape an
 * in-flight request.
 */
class ModelFrozenSnapshotTest {

    private val tool = AgentToolDefinition("file_read", "read", emptyMap())

    private val oldModel = LLMModel(
        id = "old-model",
        displayName = "Old model",
        provider = "OpenAI",
        contextWindow = 128_000,
        maxOutputTokens = 4_096,
        supportsReasoning = true,
        supportsToolCall = true,
        supportsJsonSchemaOutput = true,
        inputModalities = listOf("text", "image"),
        outputModalities = listOf("text"),
    )

    private val newModel = LLMModel(
        id = "new-model",
        displayName = "New model",
        provider = "OpenAI",
        contextWindow = 8_000,
        maxOutputTokens = 512,
        supportsReasoning = false,
        supportsToolCall = false,
        supportsJsonSchemaOutput = false,
        inputModalities = listOf("text"),
        outputModalities = listOf("image"),
    )

    /**
     * Deliberately exposes a mutable [model] to simulate hot config in a fake
     * provider: the gateway must keep using the snapshot captured when the
     * turn started even if this field is reassigned mid-turn.
     */
    private class MutableProvider(override var model: LLMModel) : LLMProvider {
        override val name = "fake"
        var streamCalls = 0

        override fun streamMessage(
            messages: List<LLMMessage>,
            systemPrompt: String?,
            maxTokens: Int,
            temperature: Double?,
            imageParts: List<LLMMessage.ImagePart>,
            tools: List<AgentToolDefinition>,
            thinkingLevel: ThinkingLevel,
        ): Flow<LLMStreamChunk> {
            streamCalls++
            return flowOf(LLMStreamChunk.Finished("stop"))
        }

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
        ): Flow<LLMStreamChunk> = error("unused")
    }

    @Test
    fun `split reasoning is clamped off in projection without changing descriptor`() {
        // Sanity: the mutable fake can switch models; the old descriptor stays
        // in the gateway while a new gateway gets the new model.
        val provider = MutableProvider(oldModel)
        val gateway = ProviderModelGateway(provider)
        assertEquals("old-model", gateway.modelSnapshot.descriptor.id)
        assertEquals(128_000, gateway.contextWindowTokens)
        assertEquals(4_096, gateway.contextMaxOutputTokens)

        provider.model = newModel
        assertEquals("new-model", provider.model.id)
        // In-flight turn's snapshot did not change.
        assertEquals("old-model", gateway.modelSnapshot.descriptor.id)
        assertEquals(128_000, gateway.contextWindowTokens)
        assertEquals(4_096, gateway.contextMaxOutputTokens)
        assertNotEquals(
            gateway.modelSnapshot.descriptor,
            provider.modelSnapshot.descriptor,
        )
    }

    @Test
    fun `in-flight gateway keeps allowing tools after model switch`() = runBlocking {
        val provider = MutableProvider(oldModel)
        val gateway = ProviderModelGateway(provider)
        provider.model = newModel
        val events = gateway.stream(
            listOf(EngineMessage(EngineRole.USER, text = "hi")),
            tools = listOf(tool),
            maxTokens = 128,
        ).toList()
        // Captured snapshot allowed tools; no Failure event, provider invoked.
        assertTrue(events.none { it is StreamEvent.Failure })
        assertEquals(1, provider.streamCalls)

        // A new turn built after the switch sees the new capabilities.
        val nextGateway = ProviderModelGateway(provider)
        val nextEvents = nextGateway.stream(
            listOf(EngineMessage(EngineRole.USER, text = "hi")),
            tools = listOf(tool),
            maxTokens = 128,
        ).toList()
        val failure = nextEvents.filterIsInstance<StreamEvent.Failure>().single()
        assertEquals("invalid_request", failure.code.reason)
        assertFalse(failure.recoverable)
        assertEquals(1, provider.streamCalls)
    }

    @Test
    fun `provider factory binds an immutable model snapshot`() {
        val instance = ProviderInstance(
            id = "inst-1",
            label = "Test",
            providerType = ProviderType.openAI,
            credentialType = ProviderCredential.apiKey,
            customBaseURL = "https://first.example/v1",
        )
        val provider = ProviderFactory.create(instance, "key", oldModel)
        val before = provider.modelSnapshot
        assertEquals("old-model", before.descriptor.id)
        assertEquals(128_000, before.descriptor.contextWindowTokens)
        assertTrue(before.descriptor.capabilities.supportsToolCall)

        // Mutating the config object afterwards cannot reshape the bound snapshot.
        instance.customBaseURL = "https://second.example/v1"
        instance.label = "Renamed"
        assertEquals(before, provider.modelSnapshot)
        assertEquals(oldModel, provider.model)

        val next = ProviderFactory.create(instance, "key", newModel)
        assertEquals("new-model", next.modelSnapshot.descriptor.id)
        assertFalse(next.modelSnapshot.descriptor.capabilities.supportsToolCall)
    }
}
