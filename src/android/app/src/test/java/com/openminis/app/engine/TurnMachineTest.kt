package com.openminis.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** [P-27] Explicit turn phases, allowed transitions and cold-resume restore. */
class TurnMachineTest {

    private fun assertIllegal(machine: TurnMachine, to: TurnPhase) {
        val from = machine.phase
        try {
            machine.transition(to)
            fail("expected illegal transition $from -> $to")
        } catch (e: IllegalTurnTransitionException) {
            assertEquals(from, e.from)
            assertEquals(to, e.to)
        }
    }

    @Test
    fun `legal lifecycle walks explicit phases to completion`() {
        val machine = TurnMachine.start("t1", "s1")
        assertEquals(TurnPhase.IDLE, machine.phase)
        machine.transition(TurnPhase.PREPARING)
        machine.updateRound(1)
        machine.transition(TurnPhase.AWAITING_MODEL)
        machine.transition(TurnPhase.SCHEDULING_TOOLS)
        machine.transition(TurnPhase.EXECUTING_TOOLS)
        machine.transition(TurnPhase.AGGREGATING)
        machine.transition(TurnPhase.PREPARING)
        machine.updateRound(2)
        machine.transition(TurnPhase.AWAITING_MODEL)
        machine.transition(TurnPhase.COMPLETED)
        assertTrue(machine.phase.isTerminal)
        assertEquals(2, machine.round)
    }

    @Test
    fun `illegal transitions are rejected without mutating the phase`() {
        val machine = TurnMachine.start("t1", "s1")
        assertIllegal(machine, TurnPhase.AWAITING_MODEL)
        machine.transition(TurnPhase.PREPARING)
        assertIllegal(machine, TurnPhase.AGGREGATING)
        assertIllegal(machine, TurnPhase.EXECUTING_TOOLS)
        machine.transition(TurnPhase.AWAITING_MODEL)
        assertIllegal(machine, TurnPhase.EXECUTING_TOOLS)
        machine.transition(TurnPhase.SCHEDULING_TOOLS)
        assertIllegal(machine, TurnPhase.AWAITING_MODEL)
    }

    @Test
    fun `terminal phases have no outgoing transitions`() {
        for (terminal in listOf(TurnPhase.COMPLETED, TurnPhase.FAILED, TurnPhase.CANCELLED)) {
            val machine = TurnMachine.restore(
                TurnSnapshot("t", "s", terminal, 1, 1L),
            )
            assertTrue(TurnMachine.allowedFrom(terminal).isEmpty())
            assertIllegal(machine, TurnPhase.PREPARING)
            assertIllegal(machine, TurnPhase.AWAITING_MODEL)
        }
    }

    @Test
    fun `snapshot restores cold resume in same phase and round`() {
        val machine = TurnMachine.start("t-cold", "s-cold")
        machine.transition(TurnPhase.PREPARING)
        machine.transition(TurnPhase.AWAITING_MODEL)
        machine.transition(TurnPhase.SCHEDULING_TOOLS)
        machine.transition(TurnPhase.EXECUTING_TOOLS)
        machine.updateRound(2)
        val snapshot = machine.snapshot(123_456L)
        assertEquals("t-cold", snapshot.turnId)
        assertEquals("s-cold", snapshot.sessionId)
        assertEquals(TurnPhase.EXECUTING_TOOLS, snapshot.phase)
        assertEquals(2, snapshot.round)
        assertEquals(123_456L, snapshot.updatedAtMs)
        assertFalse(snapshot.phase.isTerminal)

        val restored = TurnMachine.restore(snapshot)
        assertEquals(snapshot.phase, restored.phase)
        assertEquals(snapshot.round, restored.round)
        // Cold resume re-enters request preparation, then continues normally.
        restored.transition(TurnPhase.PREPARING)
        restored.updateRound(3)
        restored.transition(TurnPhase.AWAITING_MODEL)
        restored.transition(TurnPhase.COMPLETED)
    }
}
