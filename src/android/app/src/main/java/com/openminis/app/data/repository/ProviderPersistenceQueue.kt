package com.openminis.app.data.repository

import com.openminis.app.data.model.ProviderConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * [P-43c] Coalescing persistence queue for [ProviderRepository.saveConfig].
 *
 * Each save used to launch its own full JSON serialize + Room `replaceAll` +
 * prefs `commit()` on the single-threaded persist scope. N model refreshes
 * therefore caused N full rewrites of the whole provider config. This queue
 * keeps only the latest submitted snapshot: while a persist is in flight any
 * newer saves overwrite the pending slot, and after the write finishes the
 * worker persists the newest state once. Submission order is the caller's
 * [ProviderRepository.configLock] order, so the final durable state always
 * reflects the last published revision.
 *
 * The queue deliberately does not hold a Java monitor across suspension: the
 * mutex is a coroutine [Mutex] and [persist] runs on the admitted IO scope.
 */
internal class ProviderPersistenceQueue(
    private val scope: CoroutineScope,
    private val persist: suspend (ProviderConfig) -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    private val mutex = Mutex()
    private val latest = AtomicReference<ProviderConfig?>(null)
    private val requested = AtomicLong(0)
    private val completed = AtomicLong(0)

    /** Number of actual persistence writes performed (diagnostics/tests). */
    @Volatile
    var writeCount: Long = 0L
        private set

    fun submit(config: ProviderConfig) {
        latest.set(config)
        requested.incrementAndGet()
        scope.launch { drain() }
    }

    // Persistence failures span Room/SQLite, JSON and prefs IO; one bad
    // snapshot must not kill the worker for later saves.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun drain() {
        mutex.withLock {
            while (true) {
                val target = requested.get()
                if (completed.get() >= target) return
                val cfg = latest.get() ?: return
                try {
                    persist(cfg)
                    writeCount += 1
                } catch (e: Exception) {
                    onError(e)
                }
                completed.set(target)
            }
        }
    }

    /** Wait until every submitted snapshot has been processed/coalesced. */
    suspend fun awaitIdle() {
        while (completed.get() < requested.get()) {
            mutex.withLock { }
            if (completed.get() < requested.get()) delay(1)
        }
    }
}
