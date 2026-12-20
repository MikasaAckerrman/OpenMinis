package com.openminis.app.data.repository

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.ModelEntry
import com.openminis.app.data.model.ProviderCredential
import com.openminis.app.data.model.ProviderInstance
import com.openminis.app.data.model.ProviderType
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * [P-20 follow-up / P-21] Provider share export/import (also the implementation
 * of duplicateInstance) must round-trip the P-20 capability flags in addition
 * to the catalog fields and overrides.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProviderCapabilityExportTest {

    @Test
    fun `export and import preserve supportsToolCall and supportsJsonSchemaOutput`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val repo = ProviderRepository(ctx)
        withTimeout(10_000) { repo.awaitConfigLoaded() }

        val instanceId = UUID.randomUUID().toString()
        val instance = ProviderInstance(
            id = instanceId,
            label = "cap-export-${System.nanoTime()}",
            providerType = ProviderType.openRouter,
            credentialType = ProviderCredential.apiKey,
        )
        repo.addInstance(instance)
        // Robolectric has no AndroidKeyStore; inject a plain SharedPreferences
        // only for this repository's credential delegate (export reads the key).
        val delegateField = ProviderRepository::class.java.getDeclaredField("encryptedPrefs\$delegate")
        delegateField.isAccessible = true
        delegateField.set(
            repo,
            lazyOf(ctx.getSharedPreferences("p21_export_test_secrets", Context.MODE_PRIVATE)),
        )
        repo.addEntry(
            ModelEntry(
                providerInstanceId = instanceId,
                baseModel = LLMModel(
                    id = "cap-model",
                    displayName = "Capability Model",
                    provider = "OpenRouter",
                    supportsToolCall = false,
                    supportsJsonSchemaOutput = true,
                ),
                isCustom = true,
                uuid = "$instanceId/cap-model",
            ),
        )

        val exported = repo.exportInstanceJSON(instanceId)
        assertNotNull(exported)
        val exportedJson = exported ?: error("export returned null")
        val models = JSONObject(exportedJson).getJSONArray("models")
        var foundModel: JSONObject? = null
        for (i in 0 until models.length()) {
            val candidate = models.getJSONObject(i)
            if (candidate.optString("modelId") == "cap-model") foundModel = candidate
        }
        val modelJson = foundModel ?: error("export must contain the custom model")
        assertFalse(modelJson.getBoolean("supportsToolCall"))
        assertTrue(modelJson.getBoolean("supportsJsonSchemaOutput"))

        val importedLabel = repo.importInstanceJSON(exportedJson)
        assertNotNull(importedLabel)
        val importedInstance = repo.config.value.instances.first { it.label == importedLabel }
        val importedEntry = repo.config.value.modelEntries.first {
            it.providerInstanceId == importedInstance.id && it.baseModel.id == "cap-model"
        }
        assertEquals(false, importedEntry.baseModel.supportsToolCall)
        assertEquals(true, importedEntry.baseModel.supportsJsonSchemaOutput)
    }
}
