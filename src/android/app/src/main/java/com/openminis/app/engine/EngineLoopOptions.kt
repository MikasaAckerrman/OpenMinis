package com.openminis.app.engine

import java.util.Random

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
    /** [P-28] Random spread around the retry ladder; 0.0 keeps waits exact. */
    val retryJitterFraction: Double = NetworkRetryPolicy.JITTER_FRACTION,
    /** [P-28] Jitter source; tests inject a seeded generator. */
    val retryRandom: Random = Random(),
    /** [P-28] True when the caller has another group provider to hand over to. */
    val fallbackAvailable: Boolean = false,
    /** [P-28] Group fallback strategy `always`. */
    val fallbackStrategyAlways: Boolean = false,
    /**
     * [P-32 / ZC-RT-029] Stop hook seam. Production reads hooks.json through
     * the shared ToolHooks engine + trust pinning; tests inject a fixed
     * evaluator. A null verdict means "no hook".
     */
    val stopHook: StopHookEvaluator = StopHookEvaluator { ctx ->
        com.openminis.app.tools.ToolHooks.evaluateStop(ctx)
    },
    /**
     * [P-52] Executable hook runtime for all seven events. Production wires
     * the shared ToolHooks engine (same hooks.json + digest trust); tests
     * inject a runtime with a temp config and fake process runner.
     */
    val executableHooks: HookRuntime = com.openminis.app.tools.ToolHooks.hookRuntime(),
    /** [P-22] Per-attempt usage/error fact sink (append-only; null = ignore). */
    val onAttemptUsage: (AttemptUsage) -> Unit = {},
    /**
     * [P-48] Network diagnostics sink for FAIL/RETRY/OK/GIVEUP/FALLBACK
     * records. Production defaults to the app-side NetworkJournal recorder;
     * headless tests inject a recording fake or [NetworkDiagnostics.NONE].
     */
    val networkDiagnostics: com.openminis.app.data.NetworkDiagnostics =
        com.openminis.app.diagnostics.NetworkDiagnosticsRecorder,
)
