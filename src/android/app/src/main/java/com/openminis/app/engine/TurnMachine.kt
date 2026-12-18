package com.openminis.app.engine

/**
 * [P-27] Simplified explicit phases of one agent turn.
 *
 * ZCode's TurnMachine has ten phases because it also owns a separate
 * permission layer and a streaming-tool coordinator. Minis keeps the load
 * bearing subset: request preparation, model stream, tool scheduling /
 * execution, result aggregation and explicit terminal states. Illegal jumps
 * fail fast instead of leaving a half-state behind.
 */
enum class TurnPhase {
    IDLE,
    PREPARING,
    AWAITING_MODEL,
    SCHEDULING_TOOLS,
    EXECUTING_TOOLS,
    AGGREGATING,
    COMPLETED,
    FAILED,
    CANCELLED;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED
}

/** Serializable point-in-time state persisted by the durable turn journal. */
data class TurnSnapshot(
    val turnId: String,
    val sessionId: String,
    val phase: TurnPhase,
    val round: Int,
    val updatedAtMs: Long,
)

/** Thrown when a turn attempts a phase transition its state machine forbids. */
class IllegalTurnTransitionException(
    val from: TurnPhase,
    val to: TurnPhase,
) : IllegalStateException("Illegal turn transition $from -> $to")

/**
 * [P-27] Explicit phase bookkeeping for one turn with allowed transitions and
 * cold-resume restore from a persisted [TurnSnapshot].
 */
class TurnMachine private constructor(
    val turnId: String,
    val sessionId: String,
    initialPhase: TurnPhase,
    initialRound: Int,
) {
    var phase: TurnPhase = initialPhase
        private set
    var round: Int = initialRound
        private set

    /** Move to [to] or throw [IllegalTurnTransitionException]. */
    fun transition(to: TurnPhase): TurnPhase {
        val allowed = ALLOWED[phase] ?: emptySet()
        if (to !in allowed) throw IllegalTurnTransitionException(phase, to)
        phase = to
        return phase
    }

    /** Record the 1-based model round currently being prepared. */
    fun updateRound(value: Int) {
        require(value >= 0) { "round must not be negative" }
        round = value
    }

    fun snapshot(nowMs: Long): TurnSnapshot = TurnSnapshot(
        turnId = turnId,
        sessionId = sessionId,
        phase = phase,
        round = round,
        updatedAtMs = nowMs,
    )

    companion object {
        /** Allowed transitions; terminal phases have none. */
        private val ALLOWED: Map<TurnPhase, Set<TurnPhase>> = mapOf(
            TurnPhase.IDLE to setOf(
                TurnPhase.PREPARING,
                TurnPhase.COMPLETED,
                TurnPhase.FAILED,
                TurnPhase.CANCELLED,
            ),
            TurnPhase.PREPARING to setOf(
                TurnPhase.AWAITING_MODEL,
                TurnPhase.COMPLETED,
                TurnPhase.FAILED,
                TurnPhase.CANCELLED,
            ),
            TurnPhase.AWAITING_MODEL to setOf(
                TurnPhase.PREPARING,
                TurnPhase.SCHEDULING_TOOLS,
                TurnPhase.AGGREGATING,
                TurnPhase.COMPLETED,
                TurnPhase.FAILED,
                TurnPhase.CANCELLED,
            ),
            TurnPhase.SCHEDULING_TOOLS to setOf(
                TurnPhase.PREPARING,
                TurnPhase.EXECUTING_TOOLS,
                TurnPhase.AGGREGATING,
                TurnPhase.COMPLETED,
                TurnPhase.FAILED,
                TurnPhase.CANCELLED,
            ),
            TurnPhase.EXECUTING_TOOLS to setOf(
                TurnPhase.PREPARING,
                TurnPhase.AGGREGATING,
                TurnPhase.COMPLETED,
                TurnPhase.FAILED,
                TurnPhase.CANCELLED,
            ),
            TurnPhase.AGGREGATING to setOf(
                TurnPhase.PREPARING,
                TurnPhase.COMPLETED,
                TurnPhase.FAILED,
                TurnPhase.CANCELLED,
            ),
            TurnPhase.COMPLETED to emptySet(),
            TurnPhase.FAILED to emptySet(),
            TurnPhase.CANCELLED to emptySet(),
        )

        fun allowedFrom(phase: TurnPhase): Set<TurnPhase> = ALLOWED[phase].orEmpty()

        fun start(turnId: String, sessionId: String): TurnMachine =
            TurnMachine(turnId, sessionId, TurnPhase.IDLE, 0)

        /** Cold-resume: rebuild a machine in the snapshot's phase. */
        fun restore(snapshot: TurnSnapshot): TurnMachine {
            require(snapshot.round >= 0) { "snapshot round must not be negative" }
            return TurnMachine(
                turnId = snapshot.turnId,
                sessionId = snapshot.sessionId,
                initialPhase = snapshot.phase,
                initialRound = snapshot.round,
            )
        }
    }
}
