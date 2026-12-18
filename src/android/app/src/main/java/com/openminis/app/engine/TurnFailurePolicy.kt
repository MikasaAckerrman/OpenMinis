package com.openminis.app.engine

import com.openminis.app.data.FallbackDecision
import com.openminis.app.data.model.LLMFailureCode
import java.util.Random

/** [P-28] Single retry/fallback decision for a failed stream attempt. */
enum class TurnFailureAction { RETRY, FAIL }

/**
 * Result of [TurnFailurePolicy.decide]. [retryAttempt] is 1-based and only
 * meaningful for [TurnFailureAction.RETRY]; [fallbackSuggested] asks the
 * caller (P-29 UI) to hand over to another group provider. [discardPartialOutput]
 * marks retries that deliberately discard streamed text (repetition loop).
 */
data class TurnFailureDecision(
    val action: TurnFailureAction,
    val waitMs: Long,
    val retryAttempt: Int,
    val maxRetries: Int,
    val fallbackSuggested: Boolean,
    val recoverable: Boolean,
    val usageFailed: Boolean,
    val discardPartialOutput: Boolean,
)

/** Inputs of one [TurnFailurePolicy.decide] call (keeps signatures small). */
data class TurnFailureContext(
    val attempt: Int = 0,
    val emptyAttempt: Int = 0,
    val toolsDispatched: Boolean = false,
    val visibleOutput: Boolean = false,
    val fallbackAvailable: Boolean = false,
    val strategyAlways: Boolean = false,
    val jitterFraction: Double = NetworkRetryPolicy.JITTER_FRACTION,
    val random: Random = Random(),
)

/**
 * [P-28] One owner for the engine's failure policy. It combines
 * [NetworkRetryPolicy] (backoff/Retry-After/boundary), [FallbackDecision]
 * (handover by closed [LLMFailureCode]) and the separate empty-stream retry
 * budget. Legacy UI retry code stays untouched until P-29/P-30.
 */
object TurnFailurePolicy {

    fun effectiveCode(failure: StreamEvent.Failure): LLMFailureCode =
        if (failure.code == LLMFailureCode.UNKNOWN && failure.transient) {
            LLMFailureCode.TRANSIENT
        } else {
            failure.code
        }

    fun decide(
        failure: StreamEvent.Failure,
        context: TurnFailureContext = TurnFailureContext(),
    ): TurnFailureDecision {
        val code = effectiveCode(failure)
        return when (code) {
            LLMFailureCode.EMPTY_RESPONSE -> emptyResponse(failure, context)
            LLMFailureCode.MODEL_REPETITION_LOOP -> repetitionLoop(failure, context)
            else -> general(failure, code, context)
        }
    }

    private fun emptyResponse(
        failure: StreamEvent.Failure,
        context: TurnFailureContext,
    ): TurnFailureDecision {
        val canRetry = context.emptyAttempt < NetworkRetryPolicy.EMPTY_MAX_RETRIES &&
            failure.recoverable &&
            !context.toolsDispatched &&
            !context.visibleOutput
        if (canRetry) {
            return TurnFailureDecision(
                action = TurnFailureAction.RETRY,
                waitMs = NetworkRetryPolicy.EMPTY_RETRY_WAIT_MS,
                retryAttempt = context.emptyAttempt + 1,
                maxRetries = NetworkRetryPolicy.EMPTY_MAX_RETRIES,
                fallbackSuggested = false,
                recoverable = true,
                usageFailed = true,
                discardPartialOutput = false,
            )
        }
        return TurnFailureDecision(
            action = TurnFailureAction.FAIL,
            waitMs = 0L,
            retryAttempt = 0,
            maxRetries = 0,
            fallbackSuggested = FallbackDecision.shouldFallback(
                code = LLMFailureCode.EMPTY_RESPONSE,
            ),
            recoverable = failure.recoverable,
            usageFailed = true,
            discardPartialOutput = false,
        )
    }

    private fun repetitionLoop(
        failure: StreamEvent.Failure,
        context: TurnFailureContext,
    ): TurnFailureDecision {
        val canRetry = failure.recoverable &&
            !context.toolsDispatched &&
            context.attempt < NetworkRetryPolicy.MAX_RETRIES
        if (canRetry) {
            val nextAttempt = context.attempt + 1
            val waitMs = NetworkRetryPolicy.waitMsForAttempt(
                attempt = nextAttempt,
                jitterFraction = context.jitterFraction,
                random = context.random,
            )
            return TurnFailureDecision(
                action = TurnFailureAction.RETRY,
                waitMs = waitMs,
                retryAttempt = nextAttempt,
                maxRetries = NetworkRetryPolicy.MAX_RETRIES,
                fallbackSuggested = false,
                recoverable = true,
                usageFailed = false,
                discardPartialOutput = true,
            )
        }
        return TurnFailureDecision(
            action = TurnFailureAction.FAIL,
            waitMs = 0L,
            retryAttempt = 0,
            maxRetries = 0,
            fallbackSuggested = false,
            recoverable = false,
            usageFailed = false,
            discardPartialOutput = false,
        )
    }

    private fun general(
        failure: StreamEvent.Failure,
        code: LLMFailureCode,
        context: TurnFailureContext,
    ): TurnFailureDecision {
        val retryable = failure.transient || code.retryable
        val budgetSpent = FallbackDecision.transientBudgetSpent(
            retryable,
            context.attempt,
            NetworkRetryPolicy.MAX_RETRIES,
        )
        val fallbackNow = FallbackDecision.shouldFallback(
            code = code,
            transientRetriesExhausted = budgetSpent,
            strategyIsAlways = context.strategyAlways,
        )
        val handOverRateLimit = code == LLMFailureCode.RATE_LIMITED && context.fallbackAvailable
        val canRetry = failure.recoverable &&
            retryable &&
            !context.toolsDispatched &&
            !context.visibleOutput &&
            context.attempt < NetworkRetryPolicy.MAX_RETRIES &&
            !handOverRateLimit
        if (canRetry) {
            val nextAttempt = context.attempt + 1
            val waitMs = NetworkRetryPolicy.waitMsForAttempt(
                attempt = nextAttempt,
                retryAfterMs = failure.retryAfterMs,
                rateLimited = code == LLMFailureCode.RATE_LIMITED,
                jitterFraction = context.jitterFraction,
                random = context.random,
            )
            return TurnFailureDecision(
                action = TurnFailureAction.RETRY,
                waitMs = waitMs,
                retryAttempt = nextAttempt,
                maxRetries = NetworkRetryPolicy.MAX_RETRIES,
                fallbackSuggested = false,
                recoverable = true,
                usageFailed = false,
                discardPartialOutput = false,
            )
        }
        return TurnFailureDecision(
            action = TurnFailureAction.FAIL,
            waitMs = 0L,
            retryAttempt = 0,
            maxRetries = 0,
            fallbackSuggested = fallbackNow,
            recoverable = failure.recoverable,
            usageFailed = false,
            discardPartialOutput = false,
        )
    }
}
