package com.openminis.app.engine

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** [P-54] Event source for catalog changes (Android FileObserver adapter in tools). */
fun interface SkillCatalogWatcher {
    fun start(onChange: () -> Unit): AutoCloseable

    companion object {
        val NONE = SkillCatalogWatcher { AutoCloseable { } }
    }
}

/**
 * [P-54] Live skill catalog source: one in-memory snapshot, tail-debounced
 * rescans (300 ms by default, matching ZCode), immediate flush for misses, and
 * a single-flight refresh mutex so concurrent reads never see torn state.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class LiveSkillCatalog(
    private val roots: List<SkillRoot>,
    private val disabledPaths: Set<String> = emptySet(),
    private val debounceMs: Long = SkillCatalogContract.WATCH_DEBOUNCE_MS,
    private val watcher: SkillCatalogWatcher = SkillCatalogWatcher.NONE,
    private val scanner: (List<SkillRoot>, Set<String>) -> SkillLoadOutcome =
        { selectedRoots, disabled -> SkillCatalogScanner.discover(selectedRoots, disabled) },
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SkillCatalogPort, AutoCloseable {
    private val closeJob = SupervisorJob(scope.coroutineContext[Job])
    private val catalogScope = CoroutineScope(scope.coroutineContext + closeJob)
    private val lock = Any()
    private val refreshMutex = Mutex()
    private val scans = AtomicInteger(0)

    @Volatile
    private var snapshot: SkillLoadOutcome = SkillLoadOutcome(emptyList(), emptyList(), 0)

    @Volatile
    private var closed = false

    private var pendingTimer: Job? = null
    private var generation = 0L
    private var watcherHandle: AutoCloseable? = null
    private var scanSequence = 0L
    private var publishedSequence = 0L

    /** Number of completed scans (initial scan + refreshes); observability/tests. */
    val scanCount: Int get() = scans.get()

    init {
        val initialTicket = synchronized(lock) { ++scanSequence }
        val handle = watcher.start { notifyChanged() }
        synchronized(lock) { watcherHandle = handle }
        if (closed) {
            handle.close()
        } else {
            loadInitial(initialTicket)
        }
    }

    override fun currentCatalog(): SkillLoadOutcome = snapshot

    /** Queue a tail-debounced refresh; a burst of events collapses to one scan. */
    fun notifyChanged() {
        val job = synchronized(lock) {
            if (closed) return
            generation++
            val expected = generation
            pendingTimer?.cancel()
            catalogScope.launch {
                delay(debounceMs)
                if (isCurrentGeneration(expected)) refreshNow()
            }.also { pendingTimer = it }
        }
        if (closed) job.cancel()
    }

    /** Skip debounce and refresh immediately; safe to call concurrently. */
    override suspend fun flush(): SkillLoadOutcome {
        synchronized(lock) {
            generation++
            pendingTimer?.cancel()
            pendingTimer = null
        }
        return refreshNow()
    }

    override suspend fun loadSkill(name: String, maxBytes: Int): SkillContent {
        currentCoroutineContext().ensureActive()
        val first = SkillCatalogMatcher.find(snapshot.skills, name)
        if (first != null) {
            readContent(first, maxBytes)?.let { return it }
        }
        currentCoroutineContext().ensureActive()
        val refreshed = flush()
        currentCoroutineContext().ensureActive()
        val second = SkillCatalogMatcher.find(refreshed.skills, name)
        val content = second?.let { readContent(it, maxBytes) }
        if (content == null) throw SkillNotFoundError(name)
        return content
    }

    override fun close() {
        val handle: AutoCloseable?
        synchronized(lock) {
            if (closed) return
            closed = true
            generation++
            pendingTimer?.cancel()
            pendingTimer = null
            handle = watcherHandle
            watcherHandle = null
        }
        handle?.close()
        closeJob.cancel()
    }

    @Suppress("TooGenericExceptionCaught")
    private fun loadInitial(ticket: Long) {
        val loaded = try {
            scanner(roots, disabledPaths)
        } catch (_: Exception) {
            null
        }
        if (loaded != null) {
            publish(ticket, loaded)
        }
    }

    private fun publish(ticket: Long, loaded: SkillLoadOutcome) {
        synchronized(lock) {
            if (closed || ticket < publishedSequence) return
            snapshot = loaded
            publishedSequence = ticket
            scans.incrementAndGet()
        }
    }

    /**
     * Runs the scan in a child of [catalogScope], never in the caller's
     * coroutine: cancelling/timing out the caller returns immediately while
     * the scan still finishes and publishes the refreshed snapshot.
     */
    private suspend fun refreshNow(): SkillLoadOutcome {
        val job = catalogScope.async(ioDispatcher) { runRefresh() }
        return job.await()
    }

    @Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException")
    private suspend fun runRefresh(): SkillLoadOutcome = refreshMutex.withLock {
        if (closed) return@withLock snapshot
        val ticket = synchronized(lock) { ++scanSequence }
        val loaded = try {
            scanner(roots, disabledPaths)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            null
        }
        if (loaded != null) publish(ticket, loaded)
        snapshot
    }

    @Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException")
    private suspend fun readContent(metadata: SkillMetadata, maxBytes: Int): SkillContent? =
        try {
            withContext(ioDispatcher) { SkillCatalogParser.readContent(metadata, maxBytes) }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            null
        }

    private fun isCurrentGeneration(expected: Long): Boolean = synchronized(lock) {
        !closed && generation == expected
    }
}

/** [P-54] Reference-counted view over a shared live catalog (one per input key). */
class SkillCatalogView internal constructor(
    private val catalog: LiveSkillCatalog,
    private val release: () -> Unit,
) : SkillCatalogPort, AutoCloseable {
    private val closed = AtomicBoolean(false)

    override fun currentCatalog(): SkillLoadOutcome = catalog.currentCatalog()

    override suspend fun flush(): SkillLoadOutcome =
        if (closed.get()) catalog.currentCatalog() else catalog.flush()

    override suspend fun loadSkill(name: String, maxBytes: Int): SkillContent {
        check(!closed.get()) { "Skill catalog view is closed" }
        return catalog.loadSkill(name, maxBytes)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) release()
    }
}

/**
 * [P-54] Process-level registry: identical root/disabled inputs share one
 * snapshot and one watcher; the last released view closes the shared entry.
 */
@Suppress("LongParameterList")
class SkillCatalogRegistry(
    private val scanner: (List<SkillRoot>, Set<String>) -> SkillLoadOutcome =
        { roots, disabled -> SkillCatalogScanner.discover(roots, disabled) },
    private val watcherFactory: (List<SkillRoot>) -> SkillCatalogWatcher =
        { SkillCatalogWatcher.NONE },
    private val debounceMs: Long = SkillCatalogContract.WATCH_DEBOUNCE_MS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AutoCloseable {
    private data class Slot(val catalog: LiveSkillCatalog, var refs: Int)

    private val lock = Any()
    private val slots = HashMap<String, Slot>()

    @Volatile
    private var closed = false

    @Suppress("TooGenericExceptionCaught", "ThrowsCount")
    suspend fun acquire(
        roots: List<SkillRoot>,
        disabledPaths: Set<String> = emptySet(),
    ): SkillCatalogView {
        val key = key(roots, disabledPaths)
        val existing: LiveSkillCatalog?
        val catalog: LiveSkillCatalog
        synchronized(lock) {
            check(!closed) { "Skill catalog registry is closed" }
            val slot = slots[key]
            if (slot != null) {
                slot.refs++
                existing = slot.catalog
                catalog = slot.catalog
            } else {
                existing = null
                catalog = LiveSkillCatalog(
                    roots = roots,
                    disabledPaths = disabledPaths,
                    debounceMs = debounceMs,
                    watcher = watcherFactory(roots),
                    scanner = scanner,
                    scope = scope,
                    ioDispatcher = ioDispatcher,
                )
                slots[key] = Slot(catalog, 1)
            }
        }
        try {
            if (existing != null) existing.flush()
        } catch (error: Exception) {
            release(key, catalog)
            if (closed) throw closedError()
            throw error
        }
        val view = synchronized(lock) {
            if (closed) null else SkillCatalogView(catalog) { release(key, catalog) }
        }
        if (view == null) {
            release(key, catalog)
            throw closedError()
        }
        return view
    }

    private fun closedError(): IllegalStateException =
        IllegalStateException("Skill catalog registry is closed")

    override fun close() {
        val toClose: List<LiveSkillCatalog>
        synchronized(lock) {
            if (closed) return
            closed = true
            toClose = slots.values.map { it.catalog }
            slots.clear()
        }
        toClose.forEach { it.close() }
    }

    private fun release(key: String, catalog: LiveSkillCatalog) {
        val toClose: LiveSkillCatalog?
        synchronized(lock) {
            val slot = slots[key]
            if (slot == null || slot.catalog !== catalog) return
            slot.refs--
            if (slot.refs > 0) return
            slots.remove(key)
            toClose = slot.catalog
        }
        toClose?.close()
    }

    private fun key(roots: List<SkillRoot>, disabledPaths: Set<String>): String {
        val rootsKey = roots.sortedWith(
            compareBy<SkillRoot> { it.priority }.thenBy { it.path },
        ).joinToString("|") { root ->
            listOf(
                root.priority.toString(),
                root.scope.wire,
                root.source.wire,
                normalizePath(root.path),
                root.guestPath.orEmpty(),
                root.boundaryPath?.let(::normalizePath).orEmpty(),
                root.namespace.orEmpty(),
            ).joinToString(":")
        }
        val disabledKey = disabledPaths.map(::normalizePath).sorted().joinToString("|")
        return "$rootsKey||$disabledKey"
    }

    private fun normalizePath(path: String): String =
        File(path).toPath().toAbsolutePath().normalize().toString()
}
