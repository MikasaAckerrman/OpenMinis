package com.openminis.app.provider

import com.openminis.app.data.model.LLMError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** [P-23] Per-attempt dynamic auth coordinator: scope/fingerprint + 401 coalescing. */
class DynamicAuthTest {

    @Test
    fun `currentToken validates scope and fingerprint fail closed`() {
        val good = DynamicAuth("scope-a", "fp-a") { _, _ -> AuthToken("tok", "fp-a", "scope-a") }
        assertEquals("tok", runBlocking { good.currentToken().value })

        val badScope = DynamicAuth("scope-a", "fp-a") { _, _ -> AuthToken("tok", "fp-a", "scope-b") }
        assertInvalidApiKey { runBlocking { badScope.currentToken() } }

        val badFingerprint = DynamicAuth("scope-a", "fp-a") { _, _ -> AuthToken("tok", "fp-b", "scope-a") }
        assertInvalidApiKey { runBlocking { badFingerprint.currentToken() } }

        val blank = DynamicAuth("scope-a", "fp-a") { _, _ -> AuthToken("", "fp-a", "scope-a") }
        assertInvalidApiKey { runBlocking { blank.currentToken() } }
    }

    @Test
    fun `currentToken resolves a fresh token on every attempt`() = runBlocking {
        var n = 0
        val dynamic = DynamicAuth("s", "f") { _, _ -> AuthToken("tok-${n++}", "f", "s") }
        assertEquals("tok-0", dynamic.currentToken().value)
        assertEquals("tok-1", dynamic.currentToken().value)
        assertEquals("tok-2", dynamic.currentToken().value)
    }

    @Test
    fun `concurrent 401 refreshes coalesce into one source call`() = runBlocking {
        var current = "old"
        val refreshCalls = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val dynamic = DynamicAuth("s", "f") { forceRefresh, rejected ->
            if (forceRefresh) {
                refreshCalls.incrementAndGet()
                gate.await()
                if (rejected == current) current = "new"
            }
            AuthToken(current, "f", "s")
        }
        assertEquals("old", dynamic.currentToken().value)
        val jobs = List(6) {
            async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                dynamic.refreshAfterUnauthorized("old")?.value
            }
        }
        gate.complete(Unit)
        val values = jobs.awaitAll()
        assertTrue("all attempts receive the refreshed token: $values", values.all { it == "new" })
        assertEquals(1, refreshCalls.get())
        assertEquals(1, dynamic.refreshAttempts())
    }

    @Test
    fun `same rejected token is treated as failure and never retried forever`() = runBlocking {
        val dynamic = DynamicAuth("s", "f") { _, rejected -> AuthToken(rejected ?: "old", "f", "s") }
        assertEquals("old", dynamic.currentToken().value)
        assertNull(dynamic.refreshAfterUnauthorized("old"))
        assertEquals(1, dynamic.refreshAttempts())
        // A second failed refresh is still bounded: one call per 401, never a loop.
        assertNull(dynamic.refreshAfterUnauthorized("old"))
        assertEquals(2, dynamic.refreshAttempts())
    }

    @Test
    fun `late 401 with old rejected token reuses already rotated token`() = runBlocking {
        var current = "old"
        var forceCalls = 0
        val dynamic = DynamicAuth("s", "f") { forceRefresh, rejected ->
            if (forceRefresh) {
                forceCalls++
                if (rejected == current) current = "new"
            }
            AuthToken(current, "f", "s")
        }
        // Attempt A and attempt B both resolved the old token.
        assertEquals("old", dynamic.currentToken().value)
        assertEquals("old", dynamic.currentToken().value)
        // A's 401 rotates once.
        assertEquals("new", dynamic.refreshAfterUnauthorized("old")?.value)
        // B's late 401 reports the token it actually used (old), not the
        // cached replacement: no second refresh, B receives the new token.
        assertEquals("new", dynamic.refreshAfterUnauthorized("old")?.value)
        assertEquals(1, forceCalls)
        assertEquals(1, dynamic.refreshAttempts())
    }

    @Test
    fun `missing source token fails closed`() {
        val dynamic = DynamicAuth("s", "f") { _, _ -> null }
        assertInvalidApiKey { runBlocking { dynamic.currentToken() } }
        assertNull(runBlocking { dynamic.refreshAfterUnauthorized("old") })
    }

    @Test
    fun `scope mismatch on refreshed token fails closed`() = runBlocking {
        var force = false
        val dynamic = DynamicAuth("s", "f") { forceRefresh, _ ->
            force = forceRefresh
            if (forceRefresh) AuthToken("fresh", "f", "wrong-scope") else AuthToken("old", "f", "s")
        }
        assertEquals("old", dynamic.currentToken().value)
        assertInvalidApiKey { runBlocking { dynamic.refreshAfterUnauthorized("old") } }
        assertTrue(force)
    }

    private fun assertInvalidApiKey(block: () -> Unit) {
        val thrown = try {
            block()
            null
        } catch (e: LLMError.InvalidApiKey) {
            e
        }
        assertTrue("expected LLMError.InvalidApiKey", thrown is LLMError.InvalidApiKey)
    }
}
