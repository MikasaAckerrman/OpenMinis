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

    /**
     * The network journal is about transport/provider failures, not local
     * degeneration or empty-stream recovery: `MODEL_REPETITION_LOOP` is
     * constructed with `transient = true` and `EMPTY_RESPONSE` is
     * `retryable = true`, but neither is a network failure. Only transport
     * codes, and an explicit transient provider/unknown error, qualify.
     */
    private fun isNetworkJournalable(
        failure: StreamEvent.Failure,
        code: LLMFailureCode,
    ): Boolean = when (code) {
        LLMFailureCode.NETWORK,
        LLMFailureCode.TRANSIENT,
        LLMFailureCode.TIMEOUT,
        LLMFailureCode.STREAM_IDLE_TIMEOUT,
        LLMFailureCode.STREAM_TRUNCATED,
        LLMFailureCode.RATE_LIMITED -> true
        LLMFailureCode.PROVIDER_ERROR,
        LLMFailureCode.UNKNOWN -> failure.transient
        else -> false
    }

    fun onFailure(
        failure: StreamEvent.Failure,
        code: LLMFailureCode,
        decision: TurnFailureDecision,
        modelId: String,
    ): RetryRecord? {
        val journalable = isNetworkJournalable(failure, code)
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
            if (journalable) {
                if (retriesScheduled == 0) {
                    // Terminal transient failure with no retry pending (for
                    // example visible partial output or dispatched tools
                    // blocked the retry, or a rate-limit handover was
                    // suggested). The failure itself still belongs in the
                    // journal with its context; then the terminal outcome.
                    diagnostics.recordFailure(
                        sessionId, host, kind, attempt = 1, maxAttempts = 1, message = failure.message,
                    )
                    diagnostics.recordGiveUp(sessionId, host, kind, attempts = 1, message = failure.message)
                } else {
                    diagnostics.recordGiveUp(
                        sessionId, host, kind, attempts = retriesScheduled, message = failure.message,
                    )
                }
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
