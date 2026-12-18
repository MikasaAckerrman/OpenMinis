package com.openminis.app.engine

import java.util.concurrent.ConcurrentHashMap

/**
 * [P-27] Couples the explicit [TurnMachine] with the durable [TurnJournal].
 *
 * Every phase transition persists a snapshot; tool intents/results go through
 * the same journal so [EngineAgentLoop] can write PREPARED before a
 * side-effect call and recovered PREPARED records block a duplicate replay
 * after a process crash.
 */
class DurableTurnRuntime(
    val turnId: String,
    val sessionId: String,
    private val journal: TurnJournal = TurnJournal.NONE,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var machine: TurnMachine = TurnMachine.start(turnId, sessionId)
    // [P-28 follow-up] written by parallel tool coroutines and read by the
    // collector thread; ConcurrentHashMap removes the in-memory data race.
    private val intents = ConcurrentHashMap<String, ToolIntentRecord>()

    val phase: TurnPhase get() = machine.phase

    /**
     * Load an existing journal (cold resume) and restart from its last
     * non-terminal phase. A terminal snapshot starts a fresh machine but
     * keeps journaled intents, so a crashed side-effect call is still known.
     */
    fun start() {
        val recovery = journal.read(turnId)
        intents.clear()
        recovery.intents.forEach { intents[it.callId] = it }
        val snap = recovery.snapshot
        machine = snap?.takeIf { canResume(it) }?.let { TurnMachine.restore(it) }
            ?: TurnMachine.start(turnId, sessionId)
    }

    private fun canResume(snapshot: TurnSnapshot): Boolean = when {
        snapshot.turnId != turnId || snapshot.sessionId != sessionId -> false
        else -> !snapshot.phase.isTerminal
    }

    fun beginRound(round: Int) {
        if (machine.phase != TurnPhase.PREPARING) machine.transition(TurnPhase.PREPARING)
        machine.updateRound(round)
        journal.saveSnapshot(machine.snapshot(clock()))
    }

    fun phase(to: TurnPhase) {
        if (machine.phase == to) return
        machine.transition(to)
        journal.saveSnapshot(machine.snapshot(clock()))
    }

    fun fail() {
        if (!machine.phase.isTerminal) {
            machine.transition(TurnPhase.FAILED)
            journal.saveSnapshot(machine.snapshot(clock()))
        }
    }

    /** Normal terminal state: snapshot first (observability), then clean journal. */
    fun complete() {
        if (!machine.phase.isTerminal) {
            machine.transition(TurnPhase.COMPLETED)
            journal.saveSnapshot(machine.snapshot(clock()))
        }
        journal.clear(turnId)
    }

    fun recordAssistantRound(
        round: Int,
        text: String,
        reasoning: String?,
        calls: List<EngineToolCall>,
    ) {
        journal.recordAssistantRound(
            turnId,
            AssistantRoundRecord(round, text, reasoning, calls),
        )
    }

    fun prior(callId: String): ToolIntentRecord? = intents[callId]

    /** Persist PREPARED BEFORE the executor runs (fsync in FileTurnJournal). */
    fun recordIntent(intent: ToolIntentRecord) {
        journal.recordIntent(turnId, intent)
        intents[intent.callId] = intent
    }

    fun recordResult(record: ToolIntentRecord) {
        journal.recordResult(turnId, record)
        intents[record.callId] = record
    }
}
