package com.openminis.app.provider

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.LLMFailureCode
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMResponse
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.engine.EngineMessage
import com.openminis.app.engine.EngineRole
import com.openminis.app.engine.ProviderModelGateway
import com.openminis.app.engine.StreamEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [P-20] Request validation before the provider executor, golden capability
 * projection, and mapping of local rejections inside the engine gateway.
 */
class ModelRequestValidationTest {

    private val tool = AgentToolDefinition(
        name = "file_read",
        description = "Read a file",
        parameters = emptyMap(),
    )

    private val userMessage = LLMMessage(LLMMessage.Role.USER, "hi")

    private fun model(
        id: String = "m1",
        supportsToolCall: Boolean? = true,
        supportsJsonSchemaOutput: Boolean? = null,
        supportsReasoning: Boolean? = null,
        modalities: List<String>? = null,
    ) = LLMModel(
        id = id,
        displayName = id,
        provider = "OpenAI",
        supportsToolCall = supportsToolCall,
        supportsJsonSchemaOutput = supportsJsonSchemaOutput,
        supportsReasoning = supportsReasoning,
        inputModalities = modalities,
    )

    private class RecordingProvider(override val model: LLMModel) : LLMProvider {
        override val name = "fake"
        var sendCalls = 0
        var streamCalls = 0

        override suspend fun sendMessageClamped(
            messages: List<LLMMessage>,
            systemPrompt: String?,
            maxTokens: Int,
            temperature: Double?,
            imageParts: List<LLMMessage.ImagePart>,
            tools: List<AgentToolDefinition>,
            thinkingLevel: ThinkingLevel,
        ): LLMResponse {
            sendCalls++
            return LLMResponse("ok", "stop", null)
        }

        override fun streamMessageClamped(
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
    }

    private fun expectInvalidRequest(block: () -> Unit): LLMError.InvalidRequest {
        try {
            block()
            fail("expected InvalidRequest")
        } catch (e: LLMError.InvalidRequest) {
            assertEquals(LLMFailureCode.INVALID_REQUEST, e.code)
            assertFalse(e.isRetryable)
            assertFalse(e.isFallbackable)
            return e
        }
        error("unreachable")
    }

    @Test
    fun `tools are rejected locally on a model without tool calling`() = runBlocking {
        val provider = RecordingProvider(model(supportsToolCall = false))
        val sendError = expectInvalidRequest {
            runBlocking { provider.sendMessage(listOf(userMessage), null, 100, tools = listOf(tool)) }
        }
        assertTrue(sendError.message.orEmpty().contains("tool calls are not supported"))
        assertEquals(0, provider.sendCalls)

        val streamError = expectInvalidRequest {
            runBlocking { provider.streamMessage(listOf(userMessage), null, 100, tools = listOf(tool)).toList() }
        }
        assertTrue(streamError.message.orEmpty().contains("m1"))
        assertEquals(0, provider.streamCalls)
    }

    @Test
    fun `tools are allowed on a tool-capable model`() = runBlocking {
        val provider = RecordingProvider(model(supportsToolCall = true))
        val response = provider.sendMessage(listOf(userMessage), null, 100, tools = listOf(tool))
        assertEquals("ok", response.text)
        assertEquals(1, provider.sendCalls)
    }

    @Test
    fun `json schema output is rejected on a model without structured output`() {
        val provider = RecordingProvider(model(supportsJsonSchemaOutput = false))
        val error = expectInvalidRequest {
            provider.validateRequest(
                messages = listOf(userMessage),
                maxTokens = 100,
                tools = emptyList(),
                thinkingLevel = ThinkingLevel.OFF,
                responseJsonSchema = """{"type":"object"}""",
            )
        }
        assertTrue(error.message.orEmpty().contains("JSON-schema output is not supported"))

        val capable = RecordingProvider(model(supportsJsonSchemaOutput = true))
        val projection = capable.validateRequest(
            messages = listOf(userMessage),
            maxTokens = 100,
            tools = emptyList(),
            thinkingLevel = ThinkingLevel.OFF,
            responseJsonSchema = """{"type":"object"}""",
        )
        assertTrue(projection.jsonSchemaRequested)
        assertTrue(projection.jsonSchemaEnabled)
    }

    @Test
    fun `reasoning is rejected on a non-reasoning model before executor`() = runBlocking {
        val provider = RecordingProvider(
            model(supportsReasoning = false, supportsToolCall = true),
        )
        // ensure the descriptor has supportsReasoning=false despite id heuristic
        provider.model.toModelDescriptor().also { descriptor ->
            assertFalse(descriptor.capabilities.supportsReasoning)
            assertEquals(ThinkingLevel.OFF, descriptor.maxReasoningLevel)
        }
        val error = expectInvalidRequest {
            runBlocking {
                provider.sendMessage(
                    listOf(userMessage), null, 100, thinkingLevel = ThinkingLevel.HIGH,
                )
            }
        }
        assertTrue(error.message.orEmpty().contains("reasoning is not supported"))
        assertEquals(0, provider.sendCalls)
    }

    @Test
    fun `reasoning above model ceiling is rejected locally`() = runBlocking {
        val provider = RecordingProvider(
            model(id = "some-model", supportsReasoning = true, supportsToolCall = true),
        )
        // default catalog ceiling for an unknown reasoning model is HIGH
        val error = expectInvalidRequest {
            runBlocking {
                provider.sendMessage(
                    listOf(userMessage), null, 100, thinkingLevel = ThinkingLevel.MAX,
                )
            }
        }
        assertTrue(error.message.orEmpty().contains("exceeds model max HIGH"))
        assertEquals(0, provider.sendCalls)

        val allowed = provider.sendMessage(
            listOf(userMessage), null, 100, thinkingLevel = ThinkingLevel.HIGH,
        )
        assertEquals("ok", allowed.text)
        assertEquals(1, provider.sendCalls)
    }

    @Test
    fun `audio input parts require audio capability`() = runBlocking {
        val audioMessage = LLMMessage(
            role = LLMMessage.Role.USER,
            content = "listen",
            audioParts = listOf(LLMMessage.AudioPart("wav", "AAAA")),
        )
        val textOnly = RecordingProvider(model(modalities = listOf("text")))
        val error = expectInvalidRequest {
            runBlocking { textOnly.sendMessage(listOf(audioMessage), null, 100) }
        }
        assertTrue(error.message.orEmpty().contains("audio input is not supported"))
        assertEquals(0, textOnly.sendCalls)

        val audioCapable = RecordingProvider(model(modalities = listOf("text", "audio")))
        audioCapable.sendMessage(listOf(audioMessage), null, 100)
        assertEquals(1, audioCapable.sendCalls)
    }

    @Test
    fun `non-positive max tokens is rejected`() {
        val provider = RecordingProvider(model())
        val error = expectInvalidRequest {
            provider.validateRequest(listOf(userMessage), 0, emptyList(), ThinkingLevel.OFF)
        }
        assertTrue(error.message.orEmpty().contains("maxTokens must be positive"))
    }

    @Test
    fun `golden capability projection for a model with full capabilities`() {
        val descriptor = LLMModel(
            id = "full-model",
            displayName = "Full",
            provider = "OpenAI",
            contextWindow = 200_000,
            maxOutputTokens = 16_384,
            supportsReasoning = true,
            supportsToolCall = true,
            supportsJsonSchemaOutput = true,
            inputModalities = listOf("text", "image"),
            outputModalities = listOf("text"),
        ).toModelDescriptor()
        val projection = ModelRequestValidator.validate(
            descriptor,
            ModelRequestShape(
                tools = listOf(tool),
                thinkingLevel = ThinkingLevel.MEDIUM,
                maxTokens = 1024,
                responseJsonSchema = """{"type":"object"}""",
                hasImageInput = true,
            ),
        )
        assertEquals(
            ModelRequestProjection(
                modelId = "full-model",
                tools = 1,
                toolCallEnabled = true,
                reasoningRequested = ThinkingLevel.MEDIUM,
                reasoningEffective = ThinkingLevel.MEDIUM,
                jsonSchemaRequested = true,
                jsonSchemaEnabled = true,
                nativeWebSearch = false,
                audioInputAccepted = false,
                imageInput = ImageAttachmentProjection.NATIVE,
            ),
            projection,
        )
    }

    @Test
    fun `golden projection turns unsupported image into text placeholder`() {
        val descriptor = LLMModel(
            id = "text-only",
            displayName = "Text only",
            provider = "OpenAI",
            supportsToolCall = true,
            inputModalities = listOf("text"),
            outputModalities = listOf("text"),
        ).toModelDescriptor()
        val projection = ModelRequestValidator.project(
            descriptor,
            ModelRequestShape(hasImageInput = true, thinkingLevel = ThinkingLevel.HIGH),
        )
        assertEquals(ImageAttachmentProjection.TEXT_PLACEHOLDER, projection.imageInput)
        assertEquals(ThinkingLevel.HIGH, projection.reasoningEffective)
        assertFalse(projection.toolCallEnabled)
    }

    @Test
    fun `gateway converts local validation rejection into non-retryable failure`() = runBlocking {
        val provider = RecordingProvider(
            LLMVideoOnlyModel.imageOnly,
        )
        val gateway = ProviderModelGateway(provider)
        val events = gateway.stream(
            listOf(EngineMessage(EngineRole.USER, text = "hi")),
            tools = listOf(tool),
            maxTokens = 128,
        ).toList()
        val failure = events.filterIsInstance<StreamEvent.Failure>().single()
        assertEquals(LLMFailureCode.INVALID_REQUEST, failure.code)
        assertFalse(failure.recoverable)
        assertFalse(failure.transient)
        assertTrue(failure.message.contains("tool calls are not supported"))
        assertEquals(0, provider.streamCalls)
    }

    private object LLMVideoOnlyModel {
        val imageOnly = LLMModel(
            id = "image-only",
            displayName = "Image only",
            provider = "OpenAI",
            outputModalities = listOf("image"),
            supportsReasoning = false,
        )
    }
}
