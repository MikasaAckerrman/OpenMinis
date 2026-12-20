package com.openminis.app.provider

import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.ThinkingLevel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [P-20] Golden coverage for the immutable [ModelDescriptor] capability
 * contract: every built-in model resolves to a complete snapshot and nullable
 * legacy metadata is resolved through the documented rules.
 */
class ModelDescriptorTest {

    @Test
    fun `all built-in models resolve to complete immutable descriptors`() {
        assertTrue(LLMModel.allModels.isNotEmpty())
        for (model in LLMModel.allModels) {
            val snapshot = ModelSnapshot.capture(model)
            val descriptor = snapshot.descriptor
            assertEquals(1, descriptor.schemaVersion)
            assertEquals(model.id, descriptor.id)
            assertEquals(model.id, snapshot.descriptor.id)
            assertTrue("${model.id}: context window", descriptor.contextWindowTokens > 0)
            assertTrue("${model.id}: max output", descriptor.maxOutputTokens >= 0)
            assertNotNull(descriptor.capabilities)
            // Text chat models: text in/out and tool call allowed.
            assertTrue("${model.id}: text input", descriptor.capabilities.supportsTextInput)
            assertTrue("${model.id}: text output", descriptor.capabilities.supportsTextOutput)
            assertTrue("${model.id}: tool call", descriptor.capabilities.supportsToolCall)
            assertFalse("${model.id}: native web search", descriptor.capabilities.supportsNativeWebSearch)
            assertFalse("${model.id}: mid-conversation system", descriptor.capabilities.supportsMidConversationSystem)
            // The descriptor is immutable data: recapturing yields the same value.
            assertEquals(snapshot, ModelSnapshot.capture(model))
        }
    }

    @Test
    fun `claude reasoning models advertise signature capability and catalog ceiling`() {
        val opus = LLMModel.claudeOpus48.toModelDescriptor()
        assertEquals(ThinkingLevel.MAX, opus.maxReasoningLevel)
        assertTrue(opus.capabilities.supportsReasoning)
        assertTrue(opus.capabilities.supportsReasoningSignature)
        assertFalse(opus.capabilities.supportsImageInput) // built-in modalities unset
        assertEquals(128_000, opus.maxOutputTokens)

        val gpt = LLMModel.gpt55.toModelDescriptor()
        assertTrue(gpt.capabilities.supportsReasoning)
        assertFalse(gpt.capabilities.supportsReasoningSignature)
        assertEquals(ThinkingLevel.HIGH, gpt.maxReasoningLevel)
        assertEquals(0, gpt.maxOutputTokens)
    }

    @Test
    fun `nullable metadata resolves explicitly for null modalities and flags`() {
        val descriptor = LLMModel(
            id = "custom-chat",
            displayName = "Custom Chat",
            provider = "Custom",
        ).toModelDescriptor()

        assertEquals(setOf("text"), modalities(descriptor))
        assertTrue(descriptor.capabilities.supportsTextInput)
        assertTrue(descriptor.capabilities.supportsTextOutput)
        assertTrue(descriptor.capabilities.supportsToolCall)
        assertFalse(descriptor.capabilities.supportsJsonSchemaOutput)
        // supportsReasoning=null keeps the historical permissive behaviour.
        assertTrue(descriptor.capabilities.supportsReasoning)
        assertEquals(ThinkingLevel.HIGH, descriptor.maxReasoningLevel)
        assertFalse(descriptor.capabilities.supportsAudioInput)
        assertFalse(descriptor.capabilities.supportsImageInput)
        assertEquals(0, descriptor.maxOutputTokens)
    }

    @Test
    fun `image-only generator has no text output and no tool calling`() {
        val descriptor = LLMModel(
            id = "gpt-image-2",
            displayName = "GPT Image 2",
            provider = "OpenAI",
            inputModalities = listOf("text", "image"),
            outputModalities = listOf("image"),
        ).toModelDescriptor()

        assertFalse(descriptor.capabilities.supportsTextOutput)
        assertTrue(descriptor.capabilities.supportsImageOutput)
        assertTrue(descriptor.capabilities.supportsImageInput)
        assertFalse(descriptor.capabilities.supportsToolCall)
    }

    @Test
    fun `explicit capability metadata wins over defaults`() {
        val descriptor = LLMModel(
            id = "claude-opus-4-8",
            displayName = "Claude Opus 4.8",
            provider = "Anthropic",
            contextWindow = 1_000_000,
            maxOutputTokens = 128_000,
            supportsReasoning = true,
            inputModalities = listOf("text", "image", "pdf", "audio"),
            outputModalities = listOf("text", "audio"),
            supportsToolCall = true,
            supportsJsonSchemaOutput = true,
        ).toModelDescriptor()

        assertTrue(descriptor.capabilities.supportsReasoningSignature)
        assertTrue(descriptor.capabilities.supportsJsonSchemaOutput)
        assertTrue(descriptor.capabilities.supportsImageInput)
        assertTrue(descriptor.capabilities.supportsPdfInput)
        assertTrue(descriptor.capabilities.supportsAudioInput)
        assertTrue(descriptor.capabilities.supportsAudioOutput)
        assertEquals(ThinkingLevel.MAX, descriptor.maxReasoningLevel)
        assertEquals(1_000_000, descriptor.contextWindowTokens)
        assertEquals(128_000, descriptor.maxOutputTokens)
    }

    @Test
    fun `non-reasoning audio ASR model resolves OFF reasoning and no text input`() {
        val descriptor = LLMModel(
            id = "asr-model",
            displayName = "ASR",
            provider = "Custom",
            inputModalities = listOf("audio"),
            supportsReasoning = false,
            supportsToolCall = false,
        ).toModelDescriptor()

        assertFalse(descriptor.capabilities.supportsTextInput)
        assertTrue(descriptor.capabilities.supportsAudioInput)
        assertTrue(descriptor.capabilities.supportsTextOutput)
        assertFalse(descriptor.capabilities.supportsReasoning)
        assertEquals(ThinkingLevel.OFF, descriptor.maxReasoningLevel)
        assertFalse(descriptor.capabilities.supportsToolCall)
    }

    @Test
    fun `invalid descriptor inputs fail loudly`() {
        assertThrowsIllegalArgument {
            LLMModel(id = "", displayName = "x", provider = "test").toModelDescriptor()
        }
        assertThrowsIllegalArgument {
            LLMModel(id = "x", displayName = "x", provider = "test", maxOutputTokens = -1)
                .toModelDescriptor()
        }
        assertThrowsIllegalArgument {
            ModelDescriptor(
                id = "x",
                displayName = "x",
                provider = "test",
                contextWindowTokens = 0,
                maxOutputTokens = 0,
                maxReasoningLevel = ThinkingLevel.HIGH,
                capabilities = baseCapabilities(),
            )
        }
    }

    @Test
    fun `models dev tool call and structured output flags reach the descriptor`() {
        val entry = ModelsDevApi.parseModelDevEntry(
            "m1",
            JSONObject(
                """
                {
                  "id": "m1",
                  "name": "Model One",
                  "family": "chat",
                  "reasoning": true,
                  "tool_call": false,
                  "structured_output": true,
                  "modalities": {"input": ["text", "image"], "output": ["text"]},
                  "limit": {"context": 128000, "output": 16384}
                }
                """.trimIndent(),
            ),
        )
        assertEquals(false, entry.toolCall)
        assertEquals(true, entry.structuredOutput)
        val enriched = ModelsDevApi.applyDevData(
            LLMModel(id = "m1", displayName = "m1", provider = "OpenAI"),
            entry,
        )
        assertEquals(false, enriched.supportsToolCall)
        assertEquals(true, enriched.supportsJsonSchemaOutput)
        assertEquals(true, enriched.supportsReasoning)
        assertEquals(128_000, enriched.contextWindow)
        assertEquals(16_384, enriched.maxOutputTokens)

        val descriptor = enriched.toModelDescriptor()
        assertFalse(descriptor.capabilities.supportsToolCall)
        assertTrue(descriptor.capabilities.supportsJsonSchemaOutput)
        assertTrue(descriptor.capabilities.supportsReasoning)
        assertTrue(descriptor.capabilities.supportsImageInput)
        assertEquals(ThinkingLevel.HIGH, descriptor.maxReasoningLevel)
    }

    @Test
    fun `snapshot captures model and descriptor together`() {
        val model = LLMModel.claudeSonnet5
        val snapshot = ModelSnapshot.capture(model)
        assertEquals(model, snapshot.model)
        assertEquals("claude-sonnet-5", snapshot.descriptor.id)
        assertEquals("Anthropic", snapshot.descriptor.provider)
        assertEquals("Claude Sonnet 5", snapshot.descriptor.displayName)
    }

    private fun modalities(descriptor: ModelDescriptor): Set<String> {
        val caps = descriptor.capabilities
        return buildSet {
            if (caps.supportsTextInput) add("text")
            if (caps.supportsImageInput) add("image")
            if (caps.supportsPdfInput) add("pdf")
            if (caps.supportsAudioInput) add("audio")
            if (caps.supportsVideoInput) add("video")
        }
    }

    private fun baseCapabilities() = ModelCapabilities(
        supportsToolCall = true,
        supportsJsonSchemaOutput = true,
        supportsReasoning = true,
        supportsReasoningSignature = false,
        supportsNativeWebSearch = false,
        supportsMidConversationSystem = false,
        supportsTextInput = true,
        supportsImageInput = false,
        supportsPdfInput = false,
        supportsAudioInput = false,
        supportsVideoInput = false,
        supportsTextOutput = true,
        supportsImageOutput = false,
        supportsAudioOutput = false,
        supportsVideoOutput = false,
    )

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
