package com.openminis.app.data.repository

import com.openminis.app.data.model.ProviderConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [P-43c] Coalescing persistence contract: a burst of saveConfig snapshots
 * must not produce one full write per snapshot, and the final durable state
 * must be the latest submitted snapshot. Pure JVM.
 */
class ProviderPersistenceQueueTest {

    @Test
    fun `rapid saves coalesce to first in-flight and latest pending`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val gate = CompletableDeferred<Unit>()
            val persisted = Collections.synchronizedList(mutableListOf<Long>())
            val queue = ProviderPersistenceQueue(
                scope = scope,
                persist = { cfg ->
                    persisted += cfg.revision
                    if (persisted.size == 1) gate.await()
                },
                onError = { throw AssertionError(it) },
            )
            queue.submit(ProviderConfig(revision = 1))
            withTimeout(5_000) { while (persisted.isEmpty()) delay(1) }
            for (rev in 2L..200L) queue.submit(ProviderConfig(revision = rev))
            gate.complete(Unit)
            withTimeout(5_000) { queue.awaitIdle() }
            assertEquals(listOf(1L, 200L), persisted.toList())
            assertEquals(2L, queue.writeCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a failed write is reported and later saves still persist`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val errors = Collections.synchronizedList(mutableListOf<Throwable>())
            val persisted = Collections.synchronizedList(mutableListOf<Long>())
            val failNext = AtomicBoolean(true)
            val queue = ProviderPersistenceQueue(
                scope = scope,
                persist = { cfg ->
                    if (failNext.compareAndSet(true, false)) error("boom")
                    persisted += cfg.revision
                },
                onError = { errors += it },
            )
            queue.submit(ProviderConfig(revision = 1))
            withTimeout(5_000) { queue.awaitIdle() }
            assertEquals(1, errors.size)
            assertTrue(persisted.isEmpty())

            queue.submit(ProviderConfig(revision = 2))
            withTimeout(5_000) { queue.awaitIdle() }
            assertEquals(listOf(2L), persisted.toList())
            assertEquals(1L, queue.writeCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `awaitIdle returns immediately when nothing was submitted`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val queue = ProviderPersistenceQueue(scope, persist = {}, onError = {})
            withTimeout(1_000) { queue.awaitIdle() }
            assertEquals(0L, queue.writeCount)
        } finally {
            scope.cancel()
        }
    }
}
