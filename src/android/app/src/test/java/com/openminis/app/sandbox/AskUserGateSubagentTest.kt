package com.openminis.app.sandbox

import com.openminis.app.engine.PermissionMode
import com.openminis.app.tools.SubagentPermissionPolicy
import com.openminis.app.tools.SubagentPermissionStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** [P-32 / ZC-RT-018] AskUserGate never hangs for a headless child session. */
class AskUserGateSubagentTest {

    @Before
    fun setUp() {
        AskUserGate.resetForTests()
        SubagentPermissionStore.resetForTests()
    }

    @After
    fun tearDown() {
        AskUserGate.resetForTests()
        SubagentPermissionStore.resetForTests()
    }

    @Test
    fun `child session ask is denied immediately with no pending request`() = runBlocking {
        SubagentPermissionStore.register(
            SubagentPermissionPolicy.ChildPermissionSnapshot(
                sessionId = "child-ask",
                parentSessionId = "parent",
                mode = PermissionMode.EDIT,
                allowedTools = listOf("file_read"),
            ),
        )
        val answer = AskUserGate.ask(
            sessionId = "child-ask",
            question = "allow?",
            options = listOf(AskUserGate.Option("Allow"), AskUserGate.Option("Deny")),
            ttlMs = 300_000,
        )
        assertTrue(answer.startsWith("DENIED:"))
        assertTrue(answer.contains("headless"))
        assertTrue(AskUserGate.active.value.isEmpty())
        assertTrue(AskUserGate.queuedFor("child-ask").isEmpty())
    }
}
