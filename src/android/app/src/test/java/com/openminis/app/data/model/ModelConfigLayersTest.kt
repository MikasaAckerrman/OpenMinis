package com.openminis.app.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-21] Tests for the explicit builtin → fetched → overrides layers, override
 * validation/sanitization, deterministic model selection and strict reasoning
 * decisions. All pure JVM — no Room/Android wiring is reimplemented here.
 */
class ModelConfigLayersTest {

    private fun model(
        id: String = "m1",
        contextWindow: Int? = null,
        maxOutputTokens: Int? = null,
        supportsReasoning: Boolean? = null,
        outputs: List<String>? = null,
    ) = LLMModel(
        id = id,
        displayName = "Model 1",
        provider = "Test",
        contextWindow = contextWindow,
        maxOutputTokens = maxOutputTokens,
        supportsReasoning = supportsReasoning,
        outputModalities = outputs,
    )

    private fun instance(
        id: String = "p1",
        createdAt: Long = 100L,
        enabled: Boolean = true,
    ) = ProviderInstance(
        id = id,
        label = id,
        providerType = ProviderType.openAI,
        credentialType = ProviderCredential.apiKey,
        isEnabled = enabled,
        createdAt = createdAt,
    )

    private fun entry(
        base: LLMModel = model(),
        instanceId: String = "p1",
        uuid: String = "e1",
        overrides: ModelOverrides = ModelOverrides(),
        hidden: Boolean = false,
    ) = ModelEntry(
        providerInstanceId = instanceId,
        baseModel = base,
        overrides = overrides,
        isHidden = hidden,
        uuid = uuid,
    )

    // -- builtin -> fetched -> overrides layers --

    @Test
    fun `builtin non-null fields win and fetched fills null gaps`() {
        val builtin = model(
            id = "claude-x",
            contextWindow = 1_000_000,
            supportsReasoning = true,
        ).copy(displayName = "Builtin")
        val fetched = model(
            id = "claude-x",
            contextWindow = 200_000,
            maxOutputTokens = 64_000,
            supportsReasoning = false,
        ).copy(
            displayName = "Fetched",
            inputModalities = listOf("text", "image"),
        )

        val resolved = ModelConfigLayers.resolveBaseModel(builtin, fetched)

        assertEquals("Builtin", resolved.displayName)
        assertEquals(1_000_000, resolved.contextWindow)
        assertEquals(true, resolved.supportsReasoning)
        assertEquals(64_000, resolved.maxOutputTokens)
        assertEquals(listOf("text", "image"), resolved.inputModalities)
    }

    @Test
    fun `voice template modality is applied last over an existing fetched row`() {
        val existing = model(contextWindow = 128_000).copy(inputModalities = listOf("text"))
        val fetched = model(contextWindow = 64_000).copy(inputModalities = listOf("text", "image"))
        val template = LLMModel(
            id = existing.id,
            displayName = "Voice",
            provider = "Test",
            inputModalities = listOf("audio"),
            outputModalities = listOf("audio"),
        )
        val resolved = ModelConfigLayers.resolveFetchedEntry(existing, fetched, template)
        assertEquals(128_000, resolved.contextWindow)
        assertEquals(listOf("audio"), resolved.inputModalities)
        assertEquals(listOf("audio"), resolved.outputModalities)
    }

    @Test
    fun `fetched-only layer passes through and id mismatch is rejected`() {
        val fetched = model(id = "third-party")
        assertEquals(fetched, ModelConfigLayers.resolveBaseModel(null, fetched))
        assertThrows(IllegalArgumentException::class.java) {
            ModelConfigLayers.resolveBaseModel(model(id = "a"), model(id = "b"))
        }
    }

    @Test
    fun `overrides are highest priority and modalities are normalized`() {
        val base = model(contextWindow = 128_000, maxOutputTokens = 4_096)
        val overrides = ModelOverrides(
            displayName = "Renamed",
            contextWindow = 64_000,
            maxOutputTokens = 8_192,
            supportsReasoning = false,
            inputModalities = listOf("image_input", "audio", "image"),
            outputModalities = listOf("text_output"),
        )
        val resolved = ModelConfigLayers.applyOverrides(base, overrides)

        assertEquals("Renamed", resolved.displayName)
        assertEquals(64_000, resolved.contextWindow)
        assertEquals(8_192, resolved.maxOutputTokens)
        assertEquals(false, resolved.supportsReasoning)
        assertEquals(listOf("image", "audio"), resolved.inputModalities)
        assertEquals(listOf("text"), resolved.outputModalities)
        assertTrue(ModelConfigLayers.validateOverrides(base, overrides).isEmpty())
    }

    @Test
    fun `invalid overrides are reported and ignored deterministically`() {
        val base = model(contextWindow = 128_000, maxOutputTokens = 4_096)
        val overrides = ModelOverrides(
            displayName = "   ",
            contextWindow = 0,
            maxOutputTokens = -1,
            supportsReasoning = false,
            inputModalities = listOf("bogus"),
            outputModalities = emptyList(),
            maxThinkingLevel = ThinkingLevel.HIGH,
        )
        val resolved = ModelConfigLayers.applyOverrides(base, overrides)

        assertEquals("Model 1", resolved.displayName)
        assertEquals(128_000, resolved.contextWindow)
        assertEquals(4_096, resolved.maxOutputTokens)
        assertNull(resolved.inputModalities)
        assertNull(resolved.outputModalities)
        val fields = ModelConfigLayers.validateOverrides(base, overrides).map { it.field }.toSet()
        assertEquals(
            setOf(
                "displayName",
                "contextWindow",
                "maxOutputTokens",
                "inputModalities",
                "outputModalities",
                "maxThinkingLevel",
            ),
            fields,
        )
    }

    @Test
    fun `entry resolution mirrors model getter and exposes issues`() {
        val base = model()
        val clean = entry(base)
        assertEquals(base, clean.model)
        assertTrue(clean.isExecutable)
        assertTrue(clean.validationIssues.isEmpty())

        val broken = entry(
            base = base,
            overrides = ModelOverrides(contextWindow = -10),
        )
        assertFalse(broken.isExecutable)
        assertEquals(listOf("contextWindow"), broken.validationIssues.map { it.field })
        assertEquals(base.contextWindow, broken.model.contextWindow)
    }

    @Test
    fun `empty overrides return the same base model instance`() {
        val base = model()
        assertSame(base, ModelConfigLayers.applyOverrides(base, ModelOverrides()))
    }

    @Test
    fun `base model structural validation catches blank id and non-positive limits`() {
        val bad = model(id = " ", contextWindow = 0, maxOutputTokens = -1)
        assertEquals(
            setOf("id", "contextWindow", "maxOutputTokens"),
            ModelConfigLayers.validateModel(bad).map { it.field }.toSet(),
        )
    }

    // -- reasoning decisions --

    @Test
    fun `effective ceiling caps override and never lifts non-reasoning model`() {
        assertEquals(
            ThinkingLevel.HIGH,
            ModelConfigLayers.capThinkingCeiling(ThinkingLevel.HIGH, ThinkingLevel.MAX),
        )
        assertEquals(
            ThinkingLevel.MEDIUM,
            ModelConfigLayers.capThinkingCeiling(ThinkingLevel.HIGH, ThinkingLevel.MEDIUM),
        )
        assertEquals(
            ThinkingLevel.HIGH,
            ModelConfigLayers.capThinkingCeiling(ThinkingLevel.HIGH, null),
        )
        assertEquals(
            ThinkingLevel.OFF,
            ModelConfigLayers.capThinkingCeiling(ThinkingLevel.OFF, ThinkingLevel.MAX),
        )
        assertEquals(
            ThinkingLevel.OFF,
            ModelConfigLayers.capThinkingCeiling(ThinkingLevel.MAX, ThinkingLevel.OFF),
        )
    }

    @Test
    fun `reasoning resolution rejects unsupported and over-ceiling levels explicitly`() {
        val off = ModelConfigLayers.resolveReasoning(
            ThinkingLevel.OFF,
            supportsReasoning = false,
            ceiling = ThinkingLevel.OFF,
        )
        assertFalse(off.isRejected)
        assertEquals(ThinkingLevel.OFF, off.effective)

        val unsupported = ModelConfigLayers.resolveReasoning(
            ThinkingLevel.HIGH,
            supportsReasoning = false,
            ceiling = ThinkingLevel.OFF,
        )
        assertTrue(unsupported.isRejected)
        assertTrue(unsupported.rejection.orEmpty().contains("does not support reasoning"))

        val overCeiling = ModelConfigLayers.resolveReasoning(
            ThinkingLevel.MAX,
            supportsReasoning = true,
            ceiling = ThinkingLevel.HIGH,
        )
        assertTrue(overCeiling.isRejected)
        assertTrue(overCeiling.rejection.orEmpty().contains("exceeds ceiling"))

        val ok = ModelConfigLayers.resolveReasoning(
            ThinkingLevel.MEDIUM,
            supportsReasoning = true,
            ceiling = ThinkingLevel.HIGH,
        )
        assertFalse(ok.isRejected)
        assertEquals(ThinkingLevel.MEDIUM, ok.effective)
    }

    // -- deterministic model selection --

    @Test
    fun `last-used entry accepts canonical and legacy ids only when selectable`() {
        val entries = listOf(entry())
        val instances = listOf(instance())

        assertEquals("e1", ModelConfigLayers.selectLastUsedEntry(entries, instances, "e1")?.id)
        assertEquals("e1", ModelConfigLayers.selectLastUsedEntry(entries, instances, "p1/m1")?.id)
        assertNull(ModelConfigLayers.selectLastUsedEntry(entries, instances, "missing"))
        assertNull(ModelConfigLayers.selectLastUsedEntry(entries, instances, null))
    }

    @Test
    fun `last-used entry is rejected when hidden, disabled, non-text or invalid`() {
        val hidden = entry(hidden = true)
        assertNull(
            ModelConfigLayers.selectLastUsedEntry(listOf(hidden), listOf(instance()), "e1"),
        )
        assertNull(
            ModelConfigLayers.selectLastUsedEntry(
                listOf(entry()),
                listOf(instance(enabled = false)),
                "e1",
            ),
        )
        val imageOnly = entry(base = model(outputs = listOf("image")))
        assertNull(
            ModelConfigLayers.selectLastUsedEntry(listOf(imageOnly), listOf(instance()), "e1"),
        )
        val invalid = entry(overrides = ModelOverrides(contextWindow = 0))
        assertNull(
            ModelConfigLayers.selectLastUsedEntry(listOf(invalid), listOf(instance()), "e1"),
        )
    }

    @Test
    fun `newest text entry orders by provider createdAt then list position`() {
        val older = instance(id = "p-old", createdAt = 100L)
        val newer = instance(id = "p-new", createdAt = 200L)
        val entries = listOf(
            entry(base = model(id = "old-model"), instanceId = "p-old", uuid = "old"),
            entry(base = model(id = "new-model"), instanceId = "p-new", uuid = "new"),
        )
        assertEquals(
            "new",
            ModelConfigLayers.selectNewestTextEntry(entries, listOf(older, newer))?.id,
        )

        val tieA = instance(id = "p-a", createdAt = 200L)
        val tieB = instance(id = "p-b", createdAt = 200L)
        val tiedEntries = listOf(
            entry(base = model(id = "a-model"), instanceId = "p-a", uuid = "a"),
            entry(base = model(id = "b-model"), instanceId = "p-b", uuid = "b"),
        )
        assertEquals(
            "b",
            ModelConfigLayers.selectNewestTextEntry(tiedEntries, listOf(tieA, tieB))?.id,
        )
    }

    @Test
    fun `newest text entry skips unusable newest provider and non-text models`() {
        val old = instance(id = "p-old", createdAt = 10L)
        val newest = instance(id = "p-new", createdAt = 20L)
        val entries = listOf(
            entry(base = model(id = "old-text"), instanceId = "p-old", uuid = "old-text"),
            entry(base = model(id = "new-image", outputs = listOf("image")), instanceId = "p-new", uuid = "new-image"),
            entry(base = model(id = "new-hidden"), instanceId = "p-new", uuid = "new-hidden", hidden = true),
        )
        assertEquals(
            "old-text",
            ModelConfigLayers.selectNewestTextEntry(entries, listOf(old, newest))?.id,
        )
        assertNull(ModelConfigLayers.selectNewestTextEntry(emptyList(), listOf(old, newest)))
    }

    @Test
    fun `new chat entry prefers valid last-used and falls back deterministically`() {
        val old = instance(id = "p-old", createdAt = 10L)
        val newer = instance(id = "p-new", createdAt = 20L)
        val entries = listOf(
            entry(base = model(id = "old-text"), instanceId = "p-old", uuid = "old-text"),
            entry(base = model(id = "new-text"), instanceId = "p-new", uuid = "new-text"),
        )
        assertEquals(
            "old-text",
            ModelConfigLayers.selectNewChatEntry(entries, listOf(old, newer), "old-text")?.id,
        )
        assertEquals(
            "new-text",
            ModelConfigLayers.selectNewChatEntry(entries, listOf(old, newer), "deleted-id")?.id,
        )
    }
}
