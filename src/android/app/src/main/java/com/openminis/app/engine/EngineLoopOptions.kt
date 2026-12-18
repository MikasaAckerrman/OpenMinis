package com.openminis.app.engine

/** [P-27] Optional engine-loop seams kept in one object (constructor stays small). */
data class EngineLoopOptions(
    /** Durable journal for persist-before-effect + cold resume. */
    val turnJournal: TurnJournal = TurnJournal.NONE,
    /**
     * When true (production), read-only/no-approval tools may start while the
     * model stream is still generating. When false, every tool waits for
     * end-of-stream (equivalence test seam / conservative fallback).
     */
    val streamingPreExec: Boolean = true,
    /** Unified result budget/preview/artifact applied to executor output. */
    val resultBudget: ToolResultBudget = ToolResultBudget.UNLIMITED,
    val clock: () -> Long = System::currentTimeMillis,
)
