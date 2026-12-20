package com.openminis.app.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * [P-20] `/v1/models` refresh must not overwrite an existing baseModel with a
 * sparse catalog row; it only fills fields the existing record lacks.
 */
class ModelCatalogMergeTest {

    private val existing = LLMModel(
        id = "model-1",
        displayName = "My Model",
        provider = "OpenAI",
        contextWindow = 128_000,
        maxOutputTokens = 16_384,
        supportsReasoning = false,
        interleavedReasoningField = "reasoning_content",
        inputModalities = listOf("text", "image"),
        outputModalities = listOf("text"),
        supportsToolCall = true,
        supportsJsonSchemaOutput = true,
    )

    @Test
    fun `sparse catalog row does not overwrite existing base model`() {
        val fetched = LLMModel(
            id = "model-1",
            displayName = "model-1",
            provider = "Custom",
        )
        val merged = ModelCatalogMerge.mergeBaseModel(existing, fetched)
        assertEquals(existing, merged)
    }

    @Test
    fun `different non-null catalog values never replace existing fields`() {
        val fetched = LLMModel(
            id = "model-1",
            displayName = "Renamed by API",
            provider = "OpenRouter",
            contextWindow = 256_000,
            maxOutputTokens = 32_768,
            supportsReasoning = true,
            inputModalities = listOf("text"),
            outputModalities = listOf("text", "audio"),
            supportsToolCall = false,
            supportsJsonSchemaOutput = false,
        )
        val merged = ModelCatalogMerge.mergeBaseModel(existing, fetched)
        assertEquals(existing, merged)
    }

    @Test
    fun `missing existing fields are filled from the fetched model`() {
        val sparse = LLMModel(
            id = "model-2",
            displayName = "model-2",
            provider = "OpenAI",
        )
        val fetched = LLMModel(
            id = "model-2",
            displayName = "Model Two",
            provider = "OpenAI",
            contextWindow = 64_000,
            maxOutputTokens = 8_192,
            supportsReasoning = true,
            inputModalities = listOf("text", "pdf"),
            outputModalities = listOf("text"),
            supportsToolCall = false,
            supportsJsonSchemaOutput = true,
        )
        val merged = ModelCatalogMerge.mergeBaseModel(sparse, fetched)
        assertEquals("model-2", merged.id)
        assertEquals("model-2", merged.displayName) // existing non-blank wins
        assertEquals(64_000, merged.contextWindow)
        assertEquals(8_192, merged.maxOutputTokens)
        assertEquals(true, merged.supportsReasoning)
        assertEquals(listOf("text", "pdf"), merged.inputModalities)
        assertEquals(listOf("text"), merged.outputModalities)
        assertEquals(false, merged.supportsToolCall)
        assertEquals(true, merged.supportsJsonSchemaOutput)
    }

    @Test
    fun `a different model id is returned as a new model`() {
        val fetched = LLMModel(id = "model-3", displayName = "New", provider = "OpenAI")
        assertSame(fetched, ModelCatalogMerge.mergeBaseModel(existing, fetched))
    }
}
