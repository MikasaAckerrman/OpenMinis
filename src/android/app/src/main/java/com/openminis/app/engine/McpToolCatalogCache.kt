package com.openminis.app.engine

/**
 * [P-31][ZC-PP-035] Sanitized descriptor metadata cached with the raw
 * tools/list snapshot. Names are safe identifiers, descriptions/hints are
 * bounded plain text, and tool timeouts are clamped to [MAX_TIMEOUT_MS].
 */
data class McpSanitizedDescriptor(
    val originalName: String,
    val safeName: String,
    val description: String,
    val classification: McpToolClassification,
    val timeoutMs: Long?,
    val visibility: String?,
    val alwaysLoad: Boolean,
    val searchHint: String?,
    /** [P-57] Nullable safety annotations + derived concurrency decision. */
    val readOnlyHint: Boolean? = null,
    val destructiveHint: Boolean? = null,
    val idempotentHint: Boolean? = null,
    val catalogOnly: Boolean = false,
    val concurrentSafe: Boolean = false,
)

data class McpCachedCatalog(
    val snapshot: McpToolsSnapshot,
    val sanitized: Map<String, McpSanitizedDescriptor>,
    val rawOutput: String,
    val storedAtMs: Long,
    val bytes: Int,
)

object McpDescriptorSanitizer {
    const val MAX_NAME_CHARS = 64
    const val MAX_DESCRIPTION_CHARS = 1024
    const val MAX_SEARCH_HINT_CHARS = 200
    const val MAX_VISIBILITY_CHARS = 32
    const val MAX_TIMEOUT_MS = 30 * 60 * 1000L

    private val VISIBILITIES = setOf("always", "search", "hidden")

    fun sanitize(snapshot: McpToolsSnapshot): Map<String, McpSanitizedDescriptor> =
        snapshot.tools.mapValues { (_, descriptor) -> sanitize(descriptor) }

    fun sanitize(descriptor: McpToolDescriptor): McpSanitizedDescriptor {
        val readOnly = !descriptor.catalogOnly && (
            descriptor.readOnlyHint == true ||
                descriptor.classification == McpToolClassification.READ_ONLY
            )
        return McpSanitizedDescriptor(
            originalName = descriptor.name,
            safeName = sanitizeName(descriptor.name),
            description = cleanText(descriptor.description, MAX_DESCRIPTION_CHARS),
            classification = if (descriptor.catalogOnly) {
                McpToolClassification.DESTRUCTIVE
            } else {
                descriptor.classification
            },
            timeoutMs = descriptor.timeoutMs?.let { clampTimeout(it) },
            visibility = sanitizeVisibility(descriptor.visibility),
            alwaysLoad = descriptor.alwaysLoad,
            searchHint = descriptor.searchHint?.let { cleanText(it, MAX_SEARCH_HINT_CHARS) },
            readOnlyHint = descriptor.readOnlyHint,
            destructiveHint = descriptor.destructiveHint,
            idempotentHint = descriptor.idempotentHint,
            catalogOnly = descriptor.catalogOnly,
            concurrentSafe = !descriptor.catalogOnly &&
                (readOnly || descriptor.idempotentHint == true),
        )
    }

    fun sanitizeName(name: String): String {
        val mapped = name.trim()
            .map { ch -> if (ch.isLetterOrDigit() || ch in "_.-") ch else '_' }
            .joinToString("")
            .take(MAX_NAME_CHARS)
        return mapped.ifEmpty { "tool" }
    }

    fun clampTimeout(timeoutMs: Long): Long? =
        if (timeoutMs <= 0L) null else timeoutMs.coerceAtMost(MAX_TIMEOUT_MS)

    private fun sanitizeVisibility(raw: String?): String? {
        val cleaned = raw?.trim()?.lowercase()?.take(MAX_VISIBILITY_CHARS).orEmpty()
        return cleaned.takeIf { it in VISIBILITIES }
    }

    private fun cleanText(raw: String, maxChars: Int): String {
        val cleaned = raw.map { ch ->
            if (ch == '\n' || ch == '\t' || !ch.isISOControl()) ch else ' '
        }.joinToString("").trim()
        return if (cleaned.length <= maxChars) cleaned else cleaned.take(maxChars)
    }
}

/**
 * [P-31][ZC-PP-035] Bounded per-(session, workspace, server) cache of the
 * last `tools/list` snapshot and its sanitized descriptors. TTL + LRU +
 * entry/byte limits are enforced; `refresh`/invalidation drops one entry.
 */
@Suppress("TooManyFunctions")
class McpToolCatalogCache(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxBytes: Int = MAX_BYTES,
    private val ttlMs: Long = TTL_MS,
) {
    private data class Key(val sessionId: String, val pool: String, val server: String)

    private class Entry(
        val key: Key,
        val catalog: McpCachedCatalog,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<Key, Entry>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private var totalBytes = 0

    fun get(poolKey: McpPoolKey, server: String, nowMs: Long = clock()): McpCachedCatalog? =
        synchronized(lock) {
            val key = Key(poolKey.sessionId, poolKey.wireKey(), server.trim().lowercase())
            val entry = entries[key] ?: return@synchronized null
            if (nowMs - entry.catalog.storedAtMs > ttlMs) {
                removeEntry(key)
                return@synchronized null
            }
            // Touch the access-order map so LRU eviction keeps this entry.
            entries[key] = entry
            cloneCatalog(entry.catalog)
        }

    fun put(
        poolKey: McpPoolKey,
        server: String,
        snapshot: McpToolsSnapshot,
        rawOutput: String,
        nowMs: Long = clock(),
    ) {
        val copy = McpToolsSnapshot(LinkedHashMap(snapshot.tools), snapshot.digest)
        val sanitized = McpDescriptorSanitizer.sanitize(copy)
        val catalog = McpCachedCatalog(
            snapshot = copy,
            sanitized = sanitized,
            rawOutput = rawOutput,
            storedAtMs = nowMs,
            bytes = estimateCatalogBytes(rawOutput, sanitized),
        )
        if (catalog.bytes > maxBytes) return
        synchronized(lock) {
            val key = Key(poolKey.sessionId, poolKey.wireKey(), server.trim().lowercase())
            removeEntry(key)
            entries[key] = Entry(key, catalog)
            totalBytes += catalog.bytes
            trimToLimits()
        }
    }

    fun invalidate(poolKey: McpPoolKey, server: String) {
        synchronized(lock) {
            removeEntry(Key(poolKey.sessionId, poolKey.wireKey(), server.trim().lowercase()))
        }
    }

    fun invalidateServer(server: String) {
        val normalized = server.trim().lowercase()
        synchronized(lock) {
            entries.keys.filter { it.server == normalized }.forEach { removeEntry(it) }
        }
    }

    /** [P-57] Snapshot of every cached server for one session/workspace pool. */
    fun entriesFor(poolKey: McpPoolKey): Map<String, McpCachedCatalog> = synchronized(lock) {
        entries.entries
            .filter { it.key.sessionId == poolKey.sessionId && it.key.pool == poolKey.wireKey() }
            .associate { it.key.server to cloneCatalog(it.value.catalog) }
    }

    /**
     * [P-57] Catalog staleness check independent of eviction: an entry older
     * than [maxAgeMs] is stale even before its TTL expires. Missing = stale.
     */
    fun isStale(
        poolKey: McpPoolKey,
        server: String,
        nowMs: Long = clock(),
        maxAgeMs: Long = ttlMs,
    ): Boolean {
        val entry = synchronized(lock) {
            entries[Key(poolKey.sessionId, poolKey.wireKey(), server.trim().lowercase())]
        } ?: return true
        return nowMs - entry.catalog.storedAtMs > maxAgeMs
    }

    fun staleServers(
        poolKey: McpPoolKey,
        nowMs: Long = clock(),
        maxAgeMs: Long = ttlMs,
    ): Set<String> = synchronized(lock) {
        entries.entries
            .filter {
                it.key.sessionId == poolKey.sessionId && it.key.pool == poolKey.wireKey() &&
                    nowMs - it.value.catalog.storedAtMs > maxAgeMs
            }
            .mapTo(LinkedHashSet()) { it.key.server }
    }

    fun clearSession(sessionId: String) {
        synchronized(lock) {
            entries.keys.filter { it.sessionId == sessionId }.forEach { removeEntry(it) }
        }
    }

    fun clearAllForTests() {
        synchronized(lock) {
            entries.clear()
            totalBytes = 0
        }
    }

    fun size(): Int = synchronized(lock) { entries.size }

    fun totalBytes(): Int = synchronized(lock) { totalBytes }

    private fun removeEntry(key: Key) {
        val removed = entries.remove(key)
        if (removed != null) totalBytes -= removed.catalog.bytes
    }

    private fun trimToLimits() {
        val it = entries.entries.iterator()
        while ((entries.size > maxEntries || totalBytes > maxBytes) && it.hasNext()) {
            val eldest = it.next()
            totalBytes -= eldest.value.catalog.bytes
            it.remove()
        }
    }

    companion object {
        const val MAX_ENTRIES = 32
        const val MAX_BYTES = 2 * 1024 * 1024
        const val TTL_MS = 30 * 60 * 1000L
        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f

        /** Process-wide cache used by McpCallTool. */
        val DEFAULT = McpToolCatalogCache()

        fun clearAllForTests() = DEFAULT.clearAllForTests()
    }
}

private fun cloneCatalog(catalog: McpCachedCatalog): McpCachedCatalog =
    McpCachedCatalog(
        snapshot = McpToolsSnapshot(LinkedHashMap(catalog.snapshot.tools), catalog.snapshot.digest),
        sanitized = LinkedHashMap(catalog.sanitized),
        rawOutput = catalog.rawOutput,
        storedAtMs = catalog.storedAtMs,
        bytes = catalog.bytes,
    )

private fun estimateCatalogBytes(
    rawOutput: String,
    sanitized: Map<String, McpSanitizedDescriptor>,
): Int {
    var bytes = rawOutput.toByteArray(Charsets.UTF_8).size
    for (d in sanitized.values) {
        bytes += d.safeName.length + d.description.length + (d.searchHint?.length ?: 0)
    }
    return bytes
}
