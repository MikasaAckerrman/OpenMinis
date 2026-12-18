package com.openminis.app.sandbox

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [P-26] AskUserGate contract: request-id single-use answers, per-session
 * queues, mandatory TTL/EXPIRED state and explicit terminal outcomes.
 */
class AskUserGateTest {

    @Before
    fun setUp() {
        AskUserGate.resetForTests()
        AskUserGate.clock = System::currentTimeMillis
    }

    @After
    fun tearDown() {
        AskUserGate.resetForTests()
        AskUserGate.clock = System::currentTimeMillis
    }

    @Test
    fun `parallel requests in different sessions stay isolated by request id`() = runBlocking {
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            AskUserGate.ask("sA", "qA", listOf(AskUserGate.Option("Allow")), ttlMs = 5_000)
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            AskUserGate.ask("sB", "qB", listOf(AskUserGate.Option("Deny")), ttlMs = 5_000)
        }
        val reqA = AskUserGate.pendingFor("sA")!!
        val reqB = AskUserGate.pendingFor("sB")!!
        assertEquals(2, AskUserGate.active.value.size)
        assertTrue(reqA.id != reqB.id)
        assertEquals(AskUserGate.RequestState.PENDING, AskUserGate.stateOf(reqA.id))

        assertTrue(AskUserGate.answerOption(reqA.id, "Allow"))
        assertFalse(AskUserGate.answerOption(reqA.id, "Allow"))
        assertEquals("USER ANSWER: Allow", first.await())
        assertFalse(second.isCompleted)
        assertEquals(reqB.id, AskUserGate.pendingFor("sB")?.id)

        assertTrue(AskUserGate.answerText(reqB.id, "later"))
        assertEquals("USER TEXT: later", second.await())
        assertEquals(AskUserGate.RequestState.APPROVED, AskUserGate.outcome(reqA.id)?.state)
        assertEquals(AskUserGate.RequestState.APPROVED, AskUserGate.outcome(reqB.id)?.state)
        assertTrue(AskUserGate.active.value.isEmpty())
    }

    @Test
    fun `same-session requests queue and queued request cannot be answered early`() = runBlocking {
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            AskUserGate.ask("s1", "first", listOf(AskUserGate.Option("A")), ttlMs = 5_000)
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            AskUserGate.ask("s1", "second", listOf(AskUserGate.Option("B")), ttlMs = 5_000)
        }
        val queued = AskUserGate.queuedFor("s1")
        assertEquals(2, queued.size)
        val firstId = queued[0].id
        val secondId = queued[1].id
        assertEquals(firstId, AskUserGate.pendingFor("s1")?.id)
        assertFalse(AskUserGate.answerOption(secondId, "early"))

        assertTrue(AskUserGate.answerText(firstId, "one"))
        assertEquals("USER TEXT: one", first.await())
        assertEquals(secondId, AskUserGate.pendingFor("s1")?.id)
        assertTrue(AskUserGate.answerOption(secondId, "B"))
        assertEquals("USER ANSWER: B", second.await())
        assertTrue(AskUserGate.active.value.isEmpty())
    }

    @Test
    fun `stale answers with an old request id cannot resolve a new request`() = runBlocking {
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            AskUserGate.ask("s", "q1", listOf(AskUserGate.Option("Allow")), ttlMs = 5_000)
        }
        val firstId = AskUserGate.pendingFor("s")!!.id
        assertTrue(AskUserGate.skip(firstId))
        assertTrue(first.await().startsWith("SKIPPED"))

        val second = async(start = CoroutineStart.UNDISPATCHED) {
            AskUserGate.ask("s", "q2", listOf(AskUserGate.Option("Allow")), ttlMs = 5_000)
        }
        val secondId = AskUserGate.pendingFor("s")!!.id
        assertFalse(AskUserGate.answerOption(firstId, "Allow"))
        assertFalse(AskUserGate.answerText(firstId, "late"))
        assertFalse(AskUserGate.skip(firstId))
        assertEquals(secondId, AskUserGate.pendingFor("s")?.id)

        assertTrue(AskUserGate.answerOption(secondId, "Allow"))
        assertEquals("USER ANSWER: Allow", second.await())
        assertEquals(AskUserGate.RequestState.DENIED, AskUserGate.outcome(firstId)?.state)
    }

    @Test
    fun `ttl expires a pending request and rejects late answers`() = runBlocking {
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            AskUserGate.ask("ttl", "q", listOf(AskUserGate.Option("A")), ttlMs = 60)
        }
        val id = AskUserGate.pendingFor("ttl")!!.id
        val answer = waiting.await()
        assertTrue(answer.startsWith("TIMEOUT: the user did not answer within"))
        assertEquals(AskUserGate.RequestState.EXPIRED, AskUserGate.stateOf(id))
        assertEquals(AskUserGate.RequestState.EXPIRED, AskUserGate.outcome(id)?.state)
        assertFalse(AskUserGate.answerOption(id, "A"))
        assertNull(AskUserGate.pendingFor("ttl"))
    }

    @Test
    fun `non-positive ttl falls back to the mandatory default`() = runBlocking {
        AskUserGate.clock = { 1_000L }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            AskUserGate.ask("fallback", "q", listOf(AskUserGate.Option("A")), ttlMs = 0)
        }
        val request = AskUserGate.pendingFor("fallback")!!
        assertEquals(AskUserGate.DEFAULT_TTL_MS, request.expiresAtMs - request.createdAtMs)
        AskUserGate.cancelSession("fallback")
        assertTrue(waiting.await().startsWith("CANCELLED"))
        assertEquals(AskUserGate.RequestState.DENIED, AskUserGate.outcome(request.id)?.state)
    }

    @Test
    fun `approve deny skip and cancel expose explicit terminal states`() = runBlocking {
        val approve = async(start = CoroutineStart.UNDISPATCHED) {
            AskUserGate.ask("a", "q", listOf(AskUserGate.Option("Approve")), ttlMs = 5_000)
        }
        val deny = async(start = CoroutineStart.UNDISPATCHED) {
            AskUserGate.ask("d", "q", listOf(AskUserGate.Option("Cancel")), ttlMs = 5_000)
        }
        val approveId = AskUserGate.pendingFor("a")!!.id
        val denyId = AskUserGate.pendingFor("d")!!.id
        assertTrue(AskUserGate.answerOption(approveId, "Approve"))
        assertEquals("USER ANSWER: Approve", approve.await())
        assertEquals(AskUserGate.RequestState.APPROVED, AskUserGate.outcome(approveId)?.state)

        assertTrue(AskUserGate.answerOption(denyId, "Cancel"))
        assertEquals("USER ANSWER: Cancel", deny.await())
        assertEquals(AskUserGate.RequestState.DENIED, AskUserGate.outcome(denyId)?.state)

        val explicit = async(start = CoroutineStart.UNDISPATCHED) {
            AskUserGate.ask("x", "q", emptyList(), ttlMs = 5_000)
        }
        val explicitId = AskUserGate.pendingFor("x")!!.id
        assertTrue(AskUserGate.deny(explicitId, "policy"))
        assertEquals("DENIED: policy", explicit.await())
        assertEquals(AskUserGate.RequestState.DENIED, AskUserGate.outcome(explicitId)?.state)
    }

    @Test
    fun `cancelAll unblocks every active and queued request`() = runBlocking {
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            AskUserGate.ask("c", "q1", listOf(AskUserGate.Option("A")), ttlMs = 5_000)
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            AskUserGate.ask("c", "q2", listOf(AskUserGate.Option("B")), ttlMs = 5_000)
        }
        val other = async(start = CoroutineStart.UNDISPATCHED) {
            AskUserGate.ask("o", "q3", listOf(AskUserGate.Option("C")), ttlMs = 5_000)
        }
        val queued = AskUserGate.queuedFor("c")
        assertEquals(2, queued.size)
        val firstId = queued[0].id
        val secondId = queued[1].id
        val otherId = AskUserGate.pendingFor("o")!!.id
        assertEquals(2, AskUserGate.active.value.size)
        AskUserGate.cancelAll()
        assertTrue(first.await().startsWith("CANCELLED"))
        assertTrue(second.await().startsWith("CANCELLED"))
        assertTrue(other.await().startsWith("CANCELLED"))
        assertTrue(AskUserGate.active.value.isEmpty())
        for (id in listOf(firstId, secondId, otherId)) {
            assertEquals(AskUserGate.RequestState.DENIED, AskUserGate.outcome(id)?.state)
        }
    }
}
