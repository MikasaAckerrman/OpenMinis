package com.openminis.app.engine

import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/** [P-54] JSON codec for `skills_listing` metadata and history records. */
object SkillListingCodec {
    fun encodeEntry(entry: SkillListingEntry): String = JSONObject().apply {
        put("kind", entry.kind)
        put("content", entry.content)
        put("metadata", encodeMetadata(entry.metadata))
    }.toString()

    fun decodeEntry(raw: String): SkillListingEntry? {
        val json = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return null
        }
        val content = json.opt("content") as? String
        val metadataJson = json.optJSONObject("metadata")
        val metadata = metadataJson?.let(::decodeMetadata)
        val kind = json.optString("kind", "attachment")
        return if (content != null && metadata != null) {
            SkillListingEntry(content = content, metadata = metadata, kind = kind)
        } else {
            null
        }
    }

    fun encodeMetadata(metadata: SkillListingMetadata): JSONObject = JSONObject().apply {
        put("source", metadata.source)
        metadata.delta?.let { delta ->
            put(
                "skillsListingDelta",
                JSONObject().apply {
                    put("names", JSONArray(delta.names))
                    put("fingerprints", JSONArray(delta.fingerprints))
                },
            )
        }
    }

    fun decodeMetadata(json: JSONObject): SkillListingMetadata? {
        val source = json.opt("source") as? String ?: return null
        val delta = parseDelta(json.optJSONObject("skillsListingDelta"))
        return SkillListingMetadata(source = source, delta = delta)
    }

    /** Invalid/malformed delta metadata is ignored (legacy-compatible behavior). */
    fun parseDelta(json: JSONObject?): SkillListingDelta? {
        val names = json?.optJSONArray("names")?.let(::stringArray)
        val fingerprints = json?.optJSONArray("fingerprints")?.let(::stringArray)
        return if (names != null && fingerprints != null) {
            SkillListing.parseSkillsListingDelta(names, fingerprints)
        } else {
            null
        }
    }

    private fun stringArray(array: JSONArray?): List<String>? {
        if (array == null) return null
        val items = (0 until array.length()).map { array.opt(it) as? String }
        return if (items.any { it == null }) null else items.filterNotNull()
    }
}

/** [P-54] Durable append-only history store (persist-before-commit semantics). */
interface SkillListingStore {
    fun load(sessionId: String): List<SkillListingEntry>
    fun append(sessionId: String, entry: SkillListingEntry): Boolean
}

class InMemorySkillListingStore : SkillListingStore {
    private val lock = Any()
    private val entries = HashMap<String, MutableList<SkillListingEntry>>()

    override fun load(sessionId: String): List<SkillListingEntry> = synchronized(lock) {
        entries[sessionId]?.toList() ?: emptyList()
    }

    override fun append(sessionId: String, entry: SkillListingEntry): Boolean {
        synchronized(lock) {
            entries.getOrPut(sessionId) { ArrayList() }.add(entry)
        }
        return true
    }
}

/**
 * [P-54] One JSONL file per session. A failed append returns false so the
 * collector does not treat the entry as announced.
 */
class FileSkillListingStore(private val directory: File) : SkillListingStore {
    private val lock = Any()

    override fun load(sessionId: String): List<SkillListingEntry> {
        val file = fileFor(sessionId) ?: return emptyList()
        return try {
            file.readLines(Charsets.UTF_8).mapNotNull(SkillListingCodec::decodeEntry)
        } catch (_: IOException) {
            emptyList()
        } catch (_: SecurityException) {
            emptyList()
        }
    }

    override fun append(sessionId: String, entry: SkillListingEntry): Boolean {
        val file = fileFor(sessionId) ?: return false
        val line = SkillListingCodec.encodeEntry(entry)
        var ok = false
        try {
            synchronized(lock) {
                if (directory.exists() || directory.mkdirs()) {
                    file.appendText(line + "\n", Charsets.UTF_8)
                    ok = true
                }
            }
        } catch (_: IOException) {
            ok = false
        } catch (_: SecurityException) {
            ok = false
        }
        return ok
    }

    private fun fileFor(sessionId: String): File? {
        if (!isSafeSessionId(sessionId)) return null
        return File(directory, "$sessionId.jsonl")
    }

    private fun isSafeSessionId(sessionId: String): Boolean =
        sessionId.isNotEmpty() &&
            sessionId.length <= MAX_SESSION_ID_LENGTH &&
            sessionId != "." &&
            sessionId != ".." &&
            !sessionId.contains('/') &&
            !sessionId.contains('\\') &&
            sessionId.none { it.code < MIN_PRINTABLE_CODE || it.code == DELETE_CODE }

    private companion object {
        const val MAX_SESSION_ID_LENGTH = 128
        const val MIN_PRINTABLE_CODE = 0x20
        const val DELETE_CODE = 0x7F
    }
}

/** [P-54] Collects the next delta from stored history, persists it, then returns it. */
class SkillListingCollector(private val store: SkillListingStore) {
    fun collect(
        sessionId: String,
        outcome: SkillLoadOutcome,
        tools: Collection<String> = listOf(SkillCatalogContract.SKILL_TOOL_NAME),
        metadataBudget: Int = SkillCatalogContract.MAX_LISTING_CHARS,
    ): SkillListingEntry? {
        val entries = store.load(sessionId)
        val entry = SkillListing.collect(outcome, entries, tools, metadataBudget) ?: return null
        return if (store.append(sessionId, entry)) entry else null
    }

    fun announcedFingerprints(sessionId: String): Set<String> =
        SkillListing.announcedFingerprints(store.load(sessionId))
}
