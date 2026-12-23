package com.openminis.app.data

import android.content.Context
import com.openminis.app.data.db.AppDatabase
import com.openminis.app.data.db.ChatSessionEntity
import com.openminis.app.data.db.MessageEntity
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.ModelEntry
import com.openminis.app.data.model.ProviderConfig
import com.openminis.app.data.model.ProviderCredential
import com.openminis.app.data.model.ProviderInstance
import com.openminis.app.data.model.ProviderType
import com.openminis.app.data.storage.MediaStore
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * [P-42] Synthetic performance fixtures. Test-only: production sources never
 * reference this object, fake keys are generated here (never stored in tracked
 * files), and the fake prefix stays below the `check_secrets.py` threshold
 * (`sk-` followed by fewer than 20 characters).
 *
 * Fixtures:
 *  - `providers-200`: 200 provider instances across all provider types, mixed
 *    API-key/OAuth credentials, folders and model entries; fake keys are
 *    returned separately via [providerApiKeys] (a ProviderConfig never stores
 *    raw keys).
 *  - `session-100/400/1000`: deterministic message histories with text,
 *    markdown tables/fenced code, tool_use/tool_result pairs and tiny PNG
 *    media refs; every fixture stays at >= 1,000,000 bytes of `parts_json`.
 *
 * Network is never touched by this factory; refresh is never started.
 */
object PerfFixtureFactory {
    const val PROVIDER_COUNT = 200
    const val FAKE_KEY_PREFIX = "sk-test-perf-"
    val SESSION_SIZES: List<Int> = listOf(100, 400, 1000)
    const val MIN_SESSION_PARTS_BYTES: Long = 1_000_000L
    const val TINY_PNG_BYTES: Int = 70

    private const val BASE_TIME_MS = 1_700_000_000_000L
    private const val MEDIA_EVERY = 10
    private const val TARGET_PARTS_CHARS = 1_100_000

    // Valid 1x1 transparent RGBA PNG (70 bytes), generated deterministically.
    private val TINY_PNG: ByteArray = hexBytes(
        "89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c489" +
            "0000000d49444154789c6360606060000000050001a5f645400000000049454e44ae426082",
    )

    private val configJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    data class SessionFixture(
        val sessionId: String,
        val size: Int,
        val session: ChatSessionEntity,
        val messages: List<MessageEntity>,
        val mediaRelativePaths: List<String>,
        val totalPartsBytes: Long,
    )

    fun fakeKey(index: Int): String =
        FAKE_KEY_PREFIX + String.format(Locale.US, "%04d", index + 1)

    /** 200 synthetic instances + model entries; keys are not stored in config. */
    fun providerConfig(): ProviderConfig {
        val instances = mutableListOf<ProviderInstance>()
        val entries = mutableListOf<ModelEntry>()
        val types = ProviderType.entries
        for (i in 0 until PROVIDER_COUNT) {
            val n = i + 1
            val type = types[i % types.size]
            val id = String.format(Locale.US, "perf-provider-%04d", n)
            val credential = if (n % 10 == 0) ProviderCredential.oauth else ProviderCredential.apiKey
            val folder = when (i % 5) {
                0 -> null
                1 -> "Perf Folder A"
                2 -> "Perf Folder B"
                3 -> "Perf Folder C"
                else -> "Perf Folder D"
            }
            instances += ProviderInstance(
                id = id,
                label = String.format(Locale.US, "Perf Provider %04d", n),
                providerType = type,
                credentialType = credential,
                isEnabled = true,
                createdAt = BASE_TIME_MS + i,
                folder = folder,
                customBaseURL = if (i % 7 == 0) "https://perf.invalid/provider-$n" else null,
            )
            val builtIns = type.builtInModels
            val modelCount = 2 + (i % 4)
            for (j in 0 until modelCount) {
                val base = builtIns.getOrNull(j) ?: LLMModel(
                    id = "perf-$id-model-$j",
                    displayName = "Perf Model $n-$j",
                    provider = type.name,
                )
                entries += ModelEntry(
                    providerInstanceId = id,
                    baseModel = base,
                    uuid = String.format(Locale.US, "perf-entry-%04d-%02d", n, j),
                )
            }
        }
        return ProviderConfig(instances = instances, modelEntries = entries)
    }

    /** 200 fake API keys, one per fixture instance; values never leave tests. */
    fun providerApiKeys(): Map<String, String> =
        (0 until PROVIDER_COUNT).associate { i ->
            String.format(Locale.US, "perf-provider-%04d", i + 1) to fakeKey(i)
        }

    fun encodeProviderConfig(config: ProviderConfig): String =
        configJson.encodeToString(ProviderConfig.serializer(), config)

    fun decodeProviderConfig(raw: String): ProviderConfig =
        configJson.decodeFromString(ProviderConfig.serializer(), raw)

    /** Deterministic session fixture of [size] messages (100, 400 or 1000). */
    fun session(size: Int): SessionFixture {
        require(size in SESSION_SIZES) { "unsupported perf session size: $size" }
        val sessionId = "perf-session-$size"
        val perMessageChars = (TARGET_PARTS_CHARS + size - 1) / size
        val messages = mutableListOf<MessageEntity>()
        val mediaPaths = mutableListOf<String>()
        for (i in 0 until size) {
            val role = if (i % 2 == 0) "user" else "assistant"
            val body = payload(seed = i, targetChars = perMessageChars)
            val parts = partsFor(size, i, role, body, mediaPaths)
            messages += messageFor(sessionId, i, role, parts)
        }
        return SessionFixture(
            sessionId = sessionId,
            size = size,
            session = sessionRow(sessionId, size),
            messages = messages,
            mediaRelativePaths = mediaPaths,
            totalPartsBytes = messages.sumOf { it.partsJson.toByteArray(Charsets.UTF_8).size.toLong() },
        )
    }

    private fun partsFor(
        size: Int,
        index: Int,
        role: String,
        body: String,
        mediaPaths: MutableList<String>,
    ): JSONArray {
        val parts = JSONArray()
        when {
            role == "user" && index % 4 == 2 -> {
                parts.put(toolResultPart("perf-tool-$size-${index - 1}", body))
            }
            role == "assistant" && index % 4 == 1 -> {
                parts.put(toolUsePart("perf-tool-$size-$index"))
                parts.put(textPart(body))
            }
            else -> {
                parts.put(textPart(body))
                if (role == "user" && index % MEDIA_EVERY == 4) {
                    val relativePath = "perf/perf-$size-$index.png"
                    mediaPaths += relativePath
                    parts.put(mediaPart(size, index, relativePath))
                }
            }
        }
        return parts
    }

    private fun toolResultPart(toolId: String, body: String): JSONObject =
        JSONObject().apply {
            put("type", "toolResult")
            put(
                "value",
                JSONObject().apply {
                    put("toolUseId", toolId)
                    put("name", "file_read")
                    put("output", body)
                    put("success", true)
                    put("durationMs", 12L)
                },
            )
        }

    private fun toolUsePart(toolId: String): JSONObject =
        JSONObject().apply {
            put("type", "toolUse")
            put(
                "value",
                JSONObject().apply {
                    put("toolUseId", toolId)
                    put("name", "file_read")
                    put("input", "{\"path\":\"perf/file_${toolId.substringAfterLast('-')}.txt\"}")
                    put("description", "Read perf fixture file")
                },
            )
        }

    private fun textPart(body: String): JSONObject =
        JSONObject().apply {
            put("type", "text")
            put("value", body)
        }

    private fun mediaPart(size: Int, index: Int, relativePath: String): JSONObject =
        JSONObject().apply {
            put("type", "mediaRef")
            put(
                "value",
                JSONObject().apply {
                    put("id", "perf-media-$size-$index")
                    put("relativePath", relativePath)
                    put("mimeType", "image/png")
                    put("originalFileName", "perf-$size-$index.png")
                },
            )
        }

    private fun messageFor(
        sessionId: String,
        index: Int,
        role: String,
        parts: JSONArray,
    ): MessageEntity =
        MessageEntity(
            id = "$sessionId-msg-" + String.format(Locale.US, "%05d", index),
            sessionId = sessionId,
            role = role,
            partsJson = parts.toString(),
            createdAt = BASE_TIME_MS + index * 1_000L,
            sortOrder = index,
            updatedAt = BASE_TIME_MS + index * 1_000L,
            reasoningContent = if (role == "assistant" && index % 8 == 7) "perf reasoning $index" else null,
        )

    private fun sessionRow(sessionId: String, size: Int): ChatSessionEntity =
        ChatSessionEntity(
            id = sessionId,
            title = "Perf Session $size",
            modelId = "perf-model",
            createdAt = BASE_TIME_MS,
            updatedAt = BASE_TIME_MS + size * 1_000L,
            lastMessage = "Perf fixture session $size",
        )

    /** Insert the session + messages into a Room DB (in-memory test or clone fixture). */
    suspend fun insertSession(db: AppDatabase, fixture: SessionFixture) {
        db.chatDao().insertSession(fixture.session)
        fixture.messages.chunked(200).forEach { chunk ->
            db.chatDao().insertMessages(chunk)
        }
    }

    /** Write tiny 1x1 PNG files for every mediaRef part of [fixture]. */
    fun writeMediaFiles(context: Context, fixture: SessionFixture): List<File> {
        val base = MediaStore(context).mediaBaseDir
        return fixture.mediaRelativePaths.map { relative ->
            val file = File(base, relative)
            file.parentFile?.mkdirs()
            file.writeBytes(TINY_PNG)
            file
        }
    }

    private fun payload(seed: Int, targetChars: Int): String {
        val sb = StringBuilder(targetChars + 128)
        sb.append("## Perf markdown block $seed\n\n| key | value |\n|---|---|\n")
        var line = 0
        while (sb.length < targetChars) {
            when (line % 4) {
                0 -> sb.append("| row $line | value $seed-$line |\n")
                1 -> sb.append("```kotlin\nval perf$line = \"seed-$seed\"\n```\n")
                2 -> sb.append("- item $line: deterministic payload for the session fixture\n")
                else -> sb.append(
                    "Paragraph $line for perf session seed $seed with markdown **bold** and `code`.\n",
                )
            }
            line++
        }
        return sb.toString()
    }

    private fun hexBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0)
        return ByteArray(hex.length / 2) { index ->
            hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }
}
