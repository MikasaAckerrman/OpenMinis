package com.openminis.app.engine

import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred

/**
 * [B20-followup] A permit gate whose ceiling is RE-EVALUATED on every
 * acquisition — unlike kotlinx Semaphore, whose capacity is fixed at
 * construction. DeviceGuard shrinks the ceiling at runtime (thermal / low
 * RAM); this gate stops admitting NEW work immediately while NEVER cancelling
 * or interrupting work that already holds a permit (the invariant from the
 * reviewer: снижение потолка зажимает только новые запуски).
 *
 * Mechanics: an AtomicInteger active counter + a wait registry. A caller
 * increments optimistically; over the ceiling it registers a deferred and
 * suspends. [release] and a ceiling change ([notifyCeilingChanged], or
 * [notifyAllCeilingChanged] from DeviceGuard) wake every waiter, which
 * re-checks the ceiling. The check and the registration share one lock, so a
 * release or ceiling increase cannot fall between them (no lost wakeup).
 * There is no timer and no polling loop.
 */
class DynamicGate(
    /** Current ceiling, re-evaluated on every acquire attempt. */
    private val ceiling: () -> Int,
) {
    private val lock = Any()
    private val active = AtomicInteger(0)

    /** Waiters parked because the ceiling was full. Guarded by [lock]. */
    private val waiters = mutableSetOf<CompletableDeferred<Unit>>()

    init {
        synchronized(registryLock) { registry.add(this) }
    }

    /** Non-suspending probe for refuse-style call sites. */
    fun tryAcquire(): Boolean {
        // [P-44] The thermal/RAM clamp must be applied before the first
        // worker is admitted; the initial read runs off-main, so wait here
        // (no-op when DeviceGuard.start has not scheduled a read).
        DeviceGuard.awaitInitialized()
        return synchronized(lock) { tryAcquireLocked() }
    }

    /**
     * Suspend until a permit is available, then take it. Wake on [release]
     * and on a ceiling change; cancellation removes the waiter without
     * touching the active count.
     */
    suspend fun acquire() {
        DeviceGuard.awaitInitialized()
        while (true) {
            val waiter = synchronized(lock) {
                if (tryAcquireLocked()) return
                CompletableDeferred<Unit>().also { waiters.add(it) }
            }
            try {
                waiter.await()
            } finally {
                synchronized(lock) { waiters.remove(waiter) }
            }
        }
    }

    /** Release a permit taken by [tryAcquire] or [acquire]. */
    fun release() {
        val wake = synchronized(lock) {
            active.decrementAndGet()
            takeWaitersLocked()
        }
        wake.forEach { it.complete(Unit) }
    }

    /**
     * Wake waiters so they re-read the ceiling. DeviceGuard calls this (via
     * [notifyAllCeilingChanged]) whenever thermal/low-RAM state changes.
     */
    fun notifyCeilingChanged() {
        val wake = synchronized(lock) { takeWaitersLocked() }
        wake.forEach { it.complete(Unit) }
    }

    suspend fun <T> withPermit(block: suspend () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    /** Current number of permit holders (diagnostics/tests). */
    fun activeCount(): Int = active.get()

    /** Caller must hold [lock]. */
    private fun tryAcquireLocked(): Boolean {
        val now = active.incrementAndGet()
        if (now <= ceiling().coerceAtLeast(1)) return true
        active.decrementAndGet()
        return false
    }

    /** Caller must hold [lock]. */
    private fun takeWaitersLocked(): List<CompletableDeferred<Unit>> =
        waiters.toList().also { waiters.clear() }

    companion object {
        /**
         * Gate instances are long-lived (SubagentExecutor/PRootGate) and
         * tests create short-lived ones; weak keys keep the notification
         * registry from retaining test gates or re-created executors.
         */
        private val registry = Collections.newSetFromMap(WeakHashMap<DynamicGate, Boolean>())
        private val registryLock = Any()

        /** Wake every live gate after DeviceGuard changes the ceiling inputs. */
        fun notifyAllCeilingChanged() {
            val gates = synchronized(registryLock) { registry.toList() }
            gates.forEach { it.notifyCeilingChanged() }
        }

        internal fun clearRegistryForTest() {
            synchronized(registryLock) { registry.clear() }
        }
    }
}
