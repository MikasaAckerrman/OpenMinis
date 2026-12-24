package com.openminis.app.engine

import com.openminis.app.data.TransientRetryBudget
import com.openminis.app.data.model.LLMFailureCode

/**
 * [P-48] Per-round bridge from engine retry decisions to the app-side
 * NetworkJournal. Kept out of [EngineAgentLoop] to hold its line budget and
 * to make the journal state testable through the injected sink.
 */
internal class RoundNetworkJournal(
    options: EngineLoopOptions,
    private val sessionId: String,
    private val host: String?,
) {
    private val diagnostics = options.networkDiagnostics
    private val fallbackAvailable = options.fallbackAvailable
    private var retriesScheduled = 0
    private var lastKind: String? = null

    data class RetryRecord(val kind: String, val attempt: Int)

    fun onFailure(
        failure: StreamEvent.Failure,
        code: LLMFailureCode,
        decision: TurnFailureDecision,
        modelId: String,
    ): RetryRecord? {
        val journalable = failure.transient || code.retryable
        val kind = TransientRetryBudget.classify(failure.message).name
        if (journalable) lastKind = kind
        val retry = decision.action == TurnFailureAction.RETRY
        if (retry) {
            if (journalable) {
                retriesScheduled++
                diagnostics.recordFailure(
                    sessionId, host, kind, decision.retryAttempt, decision.maxRetries, failure.message,
                )
            }
        } else {
            if (journalable && retriesScheduled > 0) {
                diagnostics.recordGiveUp(sessionId, host, kind, retriesScheduled, failure.message)
            }
            if (decision.fallbackSuggested && fallbackAvailable) {
                diagnostics.recordFallback(
                    sessionId = sessionId,
                    fromHost = host,
                    toHost = null,
                    modelId = modelId,
                    sameModel = false,
                    reason = "handover suggested: ${failure.message}",
                )
            }
        }
        return if (retry && journalable) RetryRecord(kind, decision.retryAttempt) else null
    }

    suspend fun afterRetryWait(record: RetryRecord?, message: String, wait: suspend () -> Unit) {
        val startedMs = System.currentTimeMillis()
        wait()
        if (record == null) return
        diagnostics.recordRetry(
            sessionId,
            host,
            record.kind,
            record.attempt,
            (System.currentTimeMillis() - startedMs).coerceAtLeast(0L),
            com.openminis.app.data.StaleConnectionPolicy.shouldEvictBeforeRetry(message),
        )
    }

    fun onSuccess() {
        if (retriesScheduled == 0) return
        diagnostics.recordRecovery(sessionId, host, lastKind ?: "GENERIC", retriesScheduled)
    }
}
