package com.openminis.app.engine

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import com.openminis.app.data.ContextNative
import com.openminis.app.data.ContextNativeMode
import com.openminis.app.data.ContextWindowBudget
import com.openminis.app.data.LiveDietMode
import com.openminis.app.data.model.LLMFailureCode
import com.openminis.app.data.model.ReasoningBlock
import com.openminis.app.data.model.UsageOutcome
import com.openminis.app.logging.AppLogger
import com.openminis.app.provider.OutputLimitPolicy

/**
 * [T-m7-agent-loop] The engine-side agent loop (M7 slice 4) — the round
 * structure the M1 contract promised: user text in, a cold stream of
 * [AgentEvent] out, tools executed between model rounds until the model
 * stops calling tools or a limit fires.
 *
 * Per round:
 *  1. stream one completion through [ModelGateway] (TextDelta/ToolCall);
 *  2. for the finished tool_calls: preflight ([ToolPreflight] via the
 *     registry's definitions), then execute through [ToolContext.dispatch]
 *     — the [ToolScheduler] plans execution waves (conflict-aware:
 *     disjoint reads parallelize under a maxConcurrent semaphore;
 *     same-resource read/write and write/write serialize in model
 *     order; GLOBAL tools run alone); a blocked preflight becomes a
 *     FAILED tool result carrying the model-facing message (the
 *     one-round self-correction contract);
 *  3. append the assistant round + tool results to the WORKING history
 *     (TurnInput.history stays an immutable snapshot — the loop owns its
 *     working copy) and loop.
 *
 * Termination: no tool calls → TurnFinished("stop"); [LoopLimits.maxRounds]
 * → TurnFinished("round_limit"); gateway Failure → Error(recoverable).
 * Cancellation of the collection is the user's STOP.
 *
 * PURE ENGINE: no UI, no org.json — platform seams M8+ wire into
 * production. [P-27] adds an optional durable journal seam
 * ([EngineLoopOptions.turnJournal]), explicit phases and a unified result
 * budget; the default no-op journal keeps headless callers unchanged.
 */
class EngineAgentLoop(
    private val gateway: ModelGateway,
    private val registry: ToolRegistry,
    /**
     * [T-tool-scheduler] Resource-keyed wave planner. The DEFAULT is the
     * conservative no-declaration mode (undeclared -> GLOBAL lock, every
     * batch serializes) — the production wiring injects the real key
     * extractor so disjoint reads/writes actually parallelize while
     * same-resource writes serialize. Replaces the all-or-nothing
     * batchPlanner gate (which also ran on empty keys in this loop: two
     * file_edit calls on the SAME file could run concurrently — the P2C
     * write race, engine edition).
     */
    private val toolScheduler: ToolScheduler = ToolScheduler(),
    /**
     * JVM-pure seam for engine observability: the app injects an AppLogger
     * adapter, tests inject STDERR/NONE. The [Scheduler] wave plan rides it.
     */
    private val onEngineEvent: (message: String) -> Unit = {},
    /** [P-27] Durable journal, streaming gate, result budget and clock. */
    private val options: EngineLoopOptions = EngineLoopOptions(),
    /** Tool execution seam: name + args → output/success. Default: refuse. */
    private val toolExecutor: suspend (toolName: String, argsJson: String) -> ToolOutcome =
        { name, _ ->
            throw IllegalStateException("no executor wired for tool '$name'")
        },
) : AgentLoop {

    /** The engine view of one tool outcome (output text + success + P-27 codes). */
    data class ToolOutcome(
        val output: String,
        val success: Boolean,
        val errorCode: ToolErrorCode? = null,
        val artifactPath: String? = null,
        val truncated: Boolean = false,
        val originalChars: Int = output.length,
    )

    override fun runTurn(input: TurnInput): Flow<AgentEvent> = channelFlow {
        // [T-m10-user-turn-seed] The input's userText is THIS turn's
        // prompt: the prior conversation arrives in history, the new
        // message must lead the request — round 1 without it would send
        // the model a history that never contains what the user asked
        // (caught by the reasoning-echo oracle test).
        val workingHistory = input.history.toMutableList()
        if (input.userText.isNotEmpty()) {
            workingHistory.add(EngineMessage(EngineRole.USER, text = input.userText))
        }
        val schema = registry.schemaFor(
            DefaultPermissionGate(
                mode = input.mode,
                writePolicy = ReadOnlyShellPolicy,
            ),
        )
        // [P-27] Explicit phases + durable journal keyed by turnId. The
        // default turnId is per session: a crashed turn leaves its journal
        // behind and the next run recovers PREPARED intents instead of
        // replaying side effects; production (P-30) passes a unique turnId.
        val turnId = input.turnId.ifEmpty { DEFAULT_TURN_ID_PREFIX + input.sessionId }
        val runtime = DurableTurnRuntime(
            turnId = turnId,
            sessionId = input.sessionId,
            journal = options.turnJournal,
            clock = options.clock,
        )
        runtime.start()
        var round = 0
        // [P-28] Output-limit continuations spent on this turn (max 3).
        var outputExtensionCount = 0
        // [P-32] Stop-hook continuations spent on this turn (max 3).
        var stopContinuationCount = 0
        // [Pressure] Context fullness per round: the provider's last measured
        // input tokens + an estimate of what the turn appended since. Log-only
        // (TurnPressure), nothing here reads it.
        val pressureWindow = gateway.contextWindowTokens
        var pressureUsage: Int? = null
        var pressureUsageEstimate = 0
        // [P-14] Cache split of the anchor request travels with the pressure
        // API so P-22 can feed honest usage and the UI can display it.
        var pressureCacheReadTokens = 0
        var pressureCacheWriteTokens = 0
        // [F1-context-wire] The turn-start line describes the OUTBOUND list:
        // with the diet armed, the first request is the dieted view, not the
        // raw working history.
        val initialDietMode = ContextLiveDiet.mode
        val initialDiet = if (initialDietMode == LiveDietMode.OFF &&
            ContextNative.mode != ContextNativeMode.SHADOW
        ) {
            null
        } else {
            // [P5-context-native] shadow compares Kotlin vs Rust bytes even
            // with the diet flag off; ON uses the Rust view when available.
            ContextNative.liveDietView(workingHistory) ?: ContextLiveDiet.view(workingHistory)
        }
        val initialOutbound = if (initialDietMode == LiveDietMode.ON && initialDiet != null) {
            initialDiet.messages
        } else {
            workingHistory
        }
        onEngineEvent(
            "[Pressure] round=0 " +
                TurnPressure.ofTokens(
                    TurnPressure.estimateTokens(initialOutbound),
                    null,
                    0,
                    pressureWindow,
                    gateway.contextMaxOutputTokens,
                ).describe(),
        )
        while (true) {
            round++
            // [T-m12-cancel-semantics] Cooperative cancellation at the round
            // boundary: a STOP tapped during tool execution must not start
            // another model round. CancellationException propagates out of
            // runTurn to the driver's cleanup path.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (round > input.limits.maxRounds) {
                runtime.complete()
                send(AgentEvent.TurnFinished("round_limit"))
                return@channelFlow
            }
            runtime.beginRound(round)
            val turnText = StringBuilder()
            // [T-m10-reasoning-echo] Reasoning deltas accumulate per round;
            // the assistant history message carries them as
            // reasoningContent (the DeepSeek thinking-history invariant).
            val turnReasoning = StringBuilder()
            // [P-23] Signed/redacted/opaque reasoning blocks captured from the
            // stream, carried on the assistant message for exact replay.
            val turnReasoningBlocks = mutableListOf<ReasoningBlock>()
            // [T-reasoning-degeneracy] Set once per round when the model's
            // thinking turned into a token loop. After that the reasoning
            // is not accumulated and not shown: it must not reach the
            // stored reasoning_content, and it must not go back to the
            // provider as part of the history.
            var reasoningDegenerate = false
            // [T-reasoning-degeneracy] The detector needs the recent text
            // only, and copying the whole buffer on every delta would be
            // quadratic: a long reasoning would copy itself over and over
            // while it streams. This keeps the tail and nothing else.
            val reasoningTail = StringBuilder()
            // [T-reasoning-degeneracy] The watch keeps the evidence of the whole
            // stream, so a loop in the middle of the reasoning is still provable
            // after the tail moved on. [B42-network-retry] var: a round retry
            // starts a FRESH stream — evidence from the failed attempt must
            // not taint the loop detection of the retried one.
            var reasoningWatch = ReasoningLoopWatch()
            // [PARALLEL_TOOL_ENGINE_SPEC Опора 1] Streaming pre-execution:
            // a call whose args JSON has CLOSED launches while the model is
            // still generating ONLY when P-25 metadata marks it read-only,
            // non-destructive, no-approval and Effect.READ. Once an unsafe
            // call appears, later calls wait for end-of-stream so model order
            // and the resource DAG stay identical to the batch path.
            // [B43-per-tool-streaming] The settle seam sends straight into
            // the channel: a Finished event leaves the moment its tool lands.
            val dispatcher = EngineToolDispatcher(
                schema = schema,
                toolScheduler = toolScheduler,
                runtime = runtime,
                resultBudget = options.resultBudget,
                toolExecutor = toolExecutor,
            ) { call, outcome ->
                send(
                    AgentEvent.ToolCallFinished(
                        callId = call.id,
                        toolName = call.name,
                        success = outcome.success,
                        summary = outcome.output.take(200),
                        blockIndex = call.blockIndex,
                        errorCode = outcome.errorCode,
                        artifactPath = outcome.artifactPath,
                    ),
                )
            }
            val pendingCalls = dispatcher.callsInOrder
            val deferredCalls = mutableListOf<EngineToolCall>()
            var deferredStarted = false
            var failure: AgentEvent.Error? = null

            // [B42-network-retry] The attempt loop: a transient transport
            // failure re-opens the gateway stream after the policy backoff
            // INSTEAD of tearing the turn down to the manual-Resume path.
            // The gate ([NetworkRetryPolicy.shouldRetry]) refuses when any
            // tool was dispatched in this round — a retried request may
            // re-emit those calls and speculative dispatch would execute
            // them twice — and after MAX_RETRIES the failure surfaces
            // exactly as it did before this loop existed. A retry is
            // INVISIBLE to the round counter: it does not burn a round of
            // maxRounds, and the driver learns of it only through the
            // RoundRetrying event (revert + transient status).
            var streamFailure: StreamEvent.Failure? = null
            var attempt = 0
            // [P-28] Per-round attempt state: visible-output retry boundary,
            // text repetition guard, finish reason and empty-stream budget.
            var hasVisibleOutput = false
            var textGuard = TextRepetitionGuard()
            var repetitionFinding: TextRepetitionFinding? = null
            var finishReason: String? = null
            var emptyRetryUsed = 0
            val netJournal = RoundNetworkJournal(options, input.sessionId, gateway.diagnosticHost)
            // [F1-context-wire] Build the diet view ONCE per round and measure
            // exactly the list that will ride. [Context], [Wire] and
            // [Pressure] share ONE TurnWireStats pass over the OUTBOUND list.
            // Before this fix the three lines measured workingHistory while
            // the gateway sent the dieted view in ON — [Context] over-reported
            // the request by >2x and could cross T while the wire was far
            // below it.
            val dietMode = ContextLiveDiet.mode
            val dietView = if (dietMode == LiveDietMode.OFF &&
                ContextNative.mode != ContextNativeMode.SHADOW
            ) {
                null
            } else {
                // [P5-context-native] native implementation behind the
                // context_native gate; null → Kotlin reference fallback.
                ContextNative.liveDietView(workingHistory) ?: ContextLiveDiet.view(workingHistory)
            }
            if (dietView != null) ContextLiveDiet.report(dietView, dietMode)
            val outboundHistory =
                if (dietMode == LiveDietMode.ON && dietView != null) dietView.messages else workingHistory
            val wireStats = TurnWireStats.measure(outboundHistory)
            val wireTokens = TurnPressure.estimateTokens(wireStats)
            // [P2-context-budget] The budget frame for this request: the whole
            // request estimate (outbound history + system prompt + tool
            // schemas), the model's answer reserve and the zcode-parity
            // threshold T = W − reserve − 13K. Log-only: nothing here
            // compacts (auto-mode is a separate product gate).
            // [P-14] One breakdown pass attributes the same estimate to
            // system/tools/history/memory/skills/MCP/runtime/attachments and
            // makes the real system prompt visible to [Wire]/[Context]/UI.
            val breakdown = gateway.contextBreakdown(schema, wireStats.totalChars)
            val overheadTokens = breakdown.overheadTokens
            val contextEstimate = breakdown.totalTokens
            val contextMaxOutput = gateway.contextMaxOutputTokens
            val nativeBudget = ContextNative.budget(pressureWindow, contextMaxOutput)
            val reserveTokens = nativeBudget?.reserve
                ?: ContextWindowBudget.reserveTokens(pressureWindow, contextMaxOutput)
            val thresholdTokens = nativeBudget?.threshold
                ?: ContextWindowBudget.threshold(pressureWindow, contextMaxOutput)
            onEngineEvent(
                "[Context] est=$contextEstimate overhead=$overheadTokens " +
                    "window=$pressureWindow reserve=$reserveTokens T=$thresholdTokens " +
                    "breakdown=${breakdown.describe()}",
            )
            // [T-wire-stats] What this round puts on the wire, measured before
            // the request leaves; the outbound list is fixed across the
            // attempts below, so once per round.
            onEngineEvent(
                "[Wire] round=$round ${wireStats.describe(breakdown.promptChars)}",
            )
            // [Pressure] Before the request leaves: measured usage of the last
            // round + estimated additions on the OUTBOUND list, or a
            // whole-outbound estimate until the first usage arrives.
            onEngineEvent(
                "[Pressure] round=$round " +
                    TurnPressure.ofTokens(
                        wireTokens,
                        pressureUsage,
                        pressureUsageEstimate,
                        pressureWindow,
                        contextMaxOutput,
                    ).withCache(
                        TurnPressure.CacheSplit(
                            pressureCacheReadTokens,
                            pressureCacheWriteTokens,
                        ),
                    ).describe(),
            )
            val attemptUsage = AttemptUsageRecorder()
            attemptLoop@ while (true) {
                streamFailure = null
                finishReason = null
                repetitionFinding = null
                hasVisibleOutput = false
                textGuard = TextRepetitionGuard()
                runtime.phase(TurnPhase.AWAITING_MODEL)
                attemptUsage.start()
                // [T-engine-maxtokens-parity] production budget from the driver
                // (default 8192 for headless callers) — see TurnInput.maxTokens.
                // coroutineScope joins the speculative coroutines on exit: a
                // failed stream drains its in-flight tools before the error is
                // surfaced (await-and-discard — a mid-write cancel would risk
                // a torn file), and a user STOP cancels them through the same
                // structured scope ([T-m12-cancel-semantics] preserved).
                coroutineScope {
                    val scope = this
                    val collector = launch {
                        try {
                            gateway.stream(outboundHistory.toList(), schema, maxTokens = input.maxTokens)
                                .collect { event ->
                                    when (event) {
                                        is StreamEvent.TextDelta -> {
                                            if (streamFailure == null) {
                                                attemptUsage.markFirstToken()
                                                // [T-output-arrows] Collapse the arrow-run degeneration
                                                // before it reaches the user and the saved message.
                                                val clean = OutputSanitizer.sanitizeArrows(event.text)
                                                val finding = textGuard.accept(clean)
                                                if (finding != null) {
                                                    throw RepetitionLoopAbort(finding)
                                                }
                                                turnText.append(clean)
                                                if (clean.isNotBlank()) hasVisibleOutput = true
                                                send(AgentEvent.TextDelta(clean))
                                            }
                                        }
                            // Progressive surfaces pass straight through: the
                            // consumer renders reasoning/arg-echo UI exactly as
                            // the ViewModel loop does today — the engine never
                            // drops a production feature silently.
                            is StreamEvent.ReasoningDelta -> {
                                if (streamFailure == null) {
                                    attemptUsage.markFirstToken()
                                    // [T-reasoning-degeneracy] The text is
                                    // checked before it is accumulated and
                                    // before it reaches the screen. A loop is
                                    // dropped here, so it is stored nowhere and
                                    // the provider never sees it again.
                                    reasoningTail.append(event.text)
                                    if (reasoningTail.length > ReasoningDegeneracy.TAIL_CHARS) {
                                        reasoningTail.delete(
                                            0,
                                            reasoningTail.length - ReasoningDegeneracy.TAIL_CHARS,
                                        )
                                    }
                                    val loop = reasoningWatch.accept(event.text)
                                    if (loop == null) {
                                        turnReasoning.append(event.text)
                                        if (event.text.isNotBlank()) hasVisibleOutput = true
                                        send(AgentEvent.ThinkingDelta(event.text))
                                    } else if (!reasoningDegenerate) {
                                        reasoningDegenerate = true
                                        AppLogger.warning(
                                            "Reasoning",
                                            "degenerate reasoning dropped: fragment=" +
                                                "'${loop.fragment}' x${loop.occurrences} " +
                                                "coverage=${loop.coverage} at ${turnReasoning.length} chars",
                                        )
                                        // The UI is told first, so it can say why
                                        // the turn stops instead of showing an
                                        // empty answer.
                                        // The repeated piece is the proof; for a
                                        // sign flood the proof is the sign
                                        // itself, which would tell the user
                                        // nothing. The excerpt is the text
                                        // itself, so the warning can show what
                                        // the model actually wrote.
                                        send(
                                            AgentEvent.ThinkingDegenerate(
                                                reasoningTail.toString()
                                                    .takeLast(ReasoningDegeneracy.EXCERPT_CHARS),
                                            ),
                                        )
                                        // Stop the generation. CancellationException
                                        // is the project's own cancellation
                                        // mechanism: it propagates out of runTurn
                                        // to the driver's cleanup path, the
                                        // provider stream is unwound (the OkHttp
                                        // call is cancelled), and the driver
                                        // rethrows it - a cancelled turn, not a
                                        // failed one.
                                        //
                                        // The reasoning that was good and already
                                        // streamed stays visible in the live
                                        // block; this round's message is not
                                        // written, exactly like a turn the user
                                        // stopped by hand.
                                        throw kotlinx.coroutines.CancellationException(
                                            "degenerate reasoning: '${loop.fragment}'",
                                        )
                                    }
                                }
                            }
                            is StreamEvent.ReasoningBlockComplete -> {
                                if (streamFailure == null) {
                                    turnReasoningBlocks.add(event.block)
                                }
                            }
                            is StreamEvent.ToolUseStarted ->
                                if (streamFailure == null) {
                                    attemptUsage.markFirstToken()
                                    send(AgentEvent.ToolUseStarted(event.callId, event.toolName))
                                }
                            is StreamEvent.ToolInputDelta ->
                                if (streamFailure == null) send(AgentEvent.ToolInputDelta(event.callId, event.fragment))
                            is StreamEvent.ToolCall -> if (streamFailure == null) {
                                attemptUsage.markFirstToken()
                                // [P-27] Assign blockIndex and decide early vs
                                // deferred dispatch from P-25 capabilities.
                                val accepted = dispatcher.accept(event.call)
                                val preExecSafe = dispatcher.isPreExecSafe(accepted)
                                send(
                                    AgentEvent.ToolCallStarted(
                                        callId = accepted.id,
                                        toolName = accepted.name,
                                        title = accepted.name,
                                        blockIndex = accepted.blockIndex,
                                    ),
                                )
                                if (options.streamingPreExec && !deferredStarted && preExecSafe) {
                                    dispatcher.dispatch(scope, accepted)
                                } else {
                                    if (!preExecSafe) deferredStarted = true
                                    deferredCalls += accepted
                                }
                            }
                            is StreamEvent.Usage -> {
                                attemptUsage.recordUsage(event)
                                // [B29-engine-usage] "Accounting is the caller's
                                // seam" — but the raw StreamEvents END here, so
                                // the seam went nowhere and engine turns persisted
                                // token_usage = NULL. Bridge it out instead.
                                // [T-wire-stats] The usage lands next to the
                                // round's sizes: how much of the input was a
                                // cache read, per attempt.
                                // [Pressure] The request's exact input size and
                                // the history it was measured on: every later
                                // round adds the delta between that estimate and
                                // the history at request time.
                                // [review-F3] A provider may emit Usage more than
                                // once per stream: Anthropic sends message_start
                                // (input_tokens) and then message_delta (output
                                // only — input parsed as 0). Overwriting with that
                                // zero erased the measured input and made the next
                                // line read `usage=0 tokens=<delta>`. Only a
                                // NON-ZERO input is a measurement.
                                val measuredInput = event.inputTokens > 0
                                if (measuredInput) {
                                    pressureUsage = event.inputTokens
                                    // [F1-context-wire] The request that produced
                                    // this usage is the OUTBOUND list, not the
                                    // working history behind the diet view.
                                    pressureUsageEstimate = wireTokens
                                }
                                if (measuredInput ||
                                    event.cacheReadTokens > 0 ||
                                    event.cacheWriteTokens > 0
                                ) {
                                    // [P-14] Keep the provider's cache split on
                                    // the same anchor as usage; a zero-input
                                    // follow-up event must not erase it.
                                    pressureCacheReadTokens = event.cacheReadTokens
                                    pressureCacheWriteTokens = event.cacheWriteTokens
                                }
                                onEngineEvent(
                                    "[Wire] round=$round usage attempt=$attempt " +
                                        "in=${event.inputTokens} out=${event.outputTokens} " +
                                        "cacheRead=${event.cacheReadTokens} cacheWrite=${event.cacheWriteTokens}",
                                )
                                send(
                                    AgentEvent.Usage(
                                        event.inputTokens, event.outputTokens,
                                        event.cacheReadTokens, event.cacheWriteTokens,
                                        reasoningTokens = event.reasoningTokens,
                                        latestContextTokens = event.latestContextTokens,
                                    ),
                                )
                            }
                            is StreamEvent.Failure ->
                                // [B42-network-retry] The gateway completes the
                                // flow right after this event, so the collect
                                // ends here; the retry decision runs below on
                                // the post-scope state.
                                streamFailure = event
                            StreamEvent.Done -> Unit
                            is StreamEvent.FinishReason -> {
                                if (streamFailure == null) finishReason = event.reason
                            }
                                    }
                                }
                        } catch (e: RepetitionLoopAbort) {
                            repetitionFinding = e.finding
                        }
                    }
                    collector.join()
                }
                val repetition = repetitionFinding
                if (repetition != null && streamFailure == null) {
                    // [P-28] A degenerate repeatable tail is discarded and the
                    // request re-issued (ZCode repetition-loop contract).
                    val message = "model output degenerated into a repetition loop in text " +
                        "(compression=${repetition.compressionRatio}): " +
                        repetition.preview.replace('\n', ' ')
                    AppLogger.warning("Engine", message)
                    streamFailure = StreamEvent.Failure(
                        message = message,
                        recoverable = true,
                        transient = true,
                        code = LLMFailureCode.MODEL_REPETITION_LOOP,
                    )
                }
                val sf = streamFailure
                if (sf == null) {
                    val now = options.clock()
                    options.onAttemptUsage(
                        attemptUsage.finish(UsageOutcome.SUCCESS, attempt + 1, createdAt = now),
                    )
                    netJournal.onSuccess()
                    break@attemptLoop
                }
                val failureCode = TurnFailurePolicy.effectiveCode(sf)
                val decision = TurnFailurePolicy.decide(
                    failure = sf,
                    context = TurnFailureContext(
                        attempt = attempt,
                        emptyAttempt = emptyRetryUsed,
                        toolsDispatched = dispatcher.hasDispatchedTools,
                        visibleOutput = hasVisibleOutput,
                        fallbackAvailable = options.fallbackAvailable,
                        strategyAlways = options.fallbackStrategyAlways,
                        jitterFraction = options.retryJitterFraction,
                        random = options.retryRandom,
                    ),
                )
                val journalRecord = netJournal.onFailure(sf, failureCode, decision, gateway.diagnosticModelId)
                if (decision.action == TurnFailureAction.RETRY) {
                    // [W2-39] A retry after a connection-level failure must
                    // not reuse the dead pooled socket; the gateway decides
                    // (production evicts the shared pool, fakes no-op).
                    gateway.onTransientRetry(sf.message)
                    if (decision.usageFailed) {
                        send(AgentEvent.Usage(0, 0, failed = true))
                    }
                    val code = failureCode
                    options.onAttemptUsage(
                        attemptUsage.finish(
                            UsageOutcome.RETRY, attempt + 1, createdAt = options.clock(),
                            failure = AttemptFailure(code.reason, code.name, sf.message),
                            failedUsage = decision.usageFailed,
                        ),
                    )
                    if (code == LLMFailureCode.EMPTY_RESPONSE) {
                        emptyRetryUsed = decision.retryAttempt
                    } else {
                        attempt = decision.retryAttempt
                    }
                    onEngineEvent(
                        "[Retry] ${code.reason} (round=$round, attempt=${decision.retryAttempt}/" +
                            "${decision.maxRetries}, wait=${decision.waitMs}ms): " +
                            sf.message.take(160),
                    )
                    send(
                        AgentEvent.RoundRetrying(
                            attempt = decision.retryAttempt,
                            maxRetries = decision.maxRetries,
                            waitMs = decision.waitMs,
                            cause = sf.message,
                            code = code,
                        ),
                    )
                    // Void the failed attempt's accumulators — the retried
                    // stream re-produces them from an empty round. The UI
                    // side mirrors this through the reducer's round baseline.
                    turnText.setLength(0)
                    turnReasoning.setLength(0)
                    turnReasoningBlocks.clear()
                    reasoningTail.setLength(0)
                    reasoningDegenerate = false
                    reasoningWatch = ReasoningLoopWatch()
                    // [P-27] A retry is only allowed when nothing was
                    // dispatched; drop calls that were only accepted/deferred.
                    deferredCalls.clear()
                    deferredStarted = false
                    dispatcher.resetForRetry()
                    netJournal.afterRetryWait(journalRecord, sf.message) {
                        if (decision.waitMs > 0L) kotlinx.coroutines.delay(decision.waitMs)
                    }
                    continue@attemptLoop
                }
                if (decision.usageFailed) {
                    send(AgentEvent.Usage(0, 0, failed = true))
                }
                options.onAttemptUsage(
                    attemptUsage.finish(
                        UsageOutcome.ERROR, attempt + 1, createdAt = options.clock(),
                        failure = AttemptFailure(errorCode = failureCode.name, errorMessage = sf.message),
                        failedUsage = decision.usageFailed,
                    ),
                )
                failure = AgentEvent.Error(
                    message = sf.message,
                    recoverable = decision.recoverable,
                    code = failureCode,
                    fallbackSuggested = decision.fallbackSuggested,
                )
                break@attemptLoop
            }
            failure?.let {
                runtime.fail()
                send(it)
                return@channelFlow
            }

            val reachedOutputLimit = OutputLimitPolicy.reachedLimit(finishReason)
            if (pendingCalls.isEmpty()) {
                if (reachedOutputLimit) {
                    val nextExtension = outputExtensionCount + 1
                    if (nextExtension <= OutputLimitPolicy.MAX_AUTO_EXTENSIONS) {
                        // [P-28] Continue the same turn with an explicit
                        // user continuation prompt; no tool is dispatched for
                        // the truncated round and the 4th limit ends the turn.
                        outputExtensionCount = nextExtension
                        workingHistory.add(
                            EngineMessage(
                                role = EngineRole.ASSISTANT,
                                text = turnText.toString(),
                                reasoningContent = turnReasoning.toString().ifEmpty { null },
                                reasoningBlocks = turnReasoningBlocks.toList(),
                            ),
                        )
                        workingHistory.add(
                            EngineMessage(
                                role = EngineRole.USER,
                                text = OutputLimitPolicy.continuationPrompt(nextExtension),
                            ),
                        )
                        onEngineEvent(
                            "[Continuation] round=$round extension=$nextExtension/" +
                                "${OutputLimitPolicy.MAX_AUTO_EXTENSIONS} finish_reason=length",
                        )
                        continue
                    }
                    runtime.complete()
                    send(AgentEvent.TurnFinished("length"))
                    return@channelFlow
                }
                // [P-32 / ZC-RT-029] Stop hook: a blocking verdict refuses
                // the natural stop and feeds the message back as a USER
                // continuation inside the SAME turn, capped at 3 so a broken
                // or hostile ruleset can never loop forever.
                val stopVerdict = runCatching {
                    options.stopHook.evaluate(
                        StopHookPolicy.context(input.sessionId, turnText.toString()),
                    )
                }.getOrNull()
                val stopDecision = StopHookPolicy.decide(stopVerdict, stopContinuationCount)
                if (stopDecision.continueTurn) {
                    stopContinuationCount++
                    workingHistory.add(
                        EngineMessage(
                            role = EngineRole.ASSISTANT,
                            text = turnText.toString(),
                            reasoningContent = turnReasoning.toString().ifEmpty { null },
                            reasoningBlocks = turnReasoningBlocks.toList(),
                        ),
                    )
                    workingHistory.add(
                        EngineMessage(
                            role = EngineRole.USER,
                            text = StopHookPolicy.continuationPrompt(
                                stopDecision.feedback ?: "resolve the hook condition",
                                stopContinuationCount,
                            ),
                        ),
                    )
                    onEngineEvent(
                        "[StopHook] continuation=$stopContinuationCount/" +
                            "${StopHookPolicy.MAX_STOP_CONTINUATIONS} " +
                            "reason=${(stopDecision.feedback ?: "").take(StopHookPolicy.MAX_LOG_REASON_CHARS)}",
                    )
                    continue
                }
                stopDecision.note?.let { onEngineEvent("[StopHook] $it") }
                runtime.complete()
                send(AgentEvent.TurnFinished("stop"))
                return@channelFlow
            }

            // [P-27] Persist the assistant round (text + calls with
            // blockIndex) BEFORE any deferred side-effect call starts, then
            // dispatch the remaining calls in model order. Streamed
            // read-only calls already settled into `send` as they finished.
            runtime.phase(TurnPhase.SCHEDULING_TOOLS)
            runtime.recordAssistantRound(
                round = round,
                text = turnText.toString(),
                reasoning = turnReasoning.toString().ifEmpty { null },
                calls = pendingCalls.toList(),
            )
            val results = coroutineScope {
                for (call in deferredCalls) dispatcher.dispatch(this, call)
                runtime.phase(TurnPhase.EXECUTING_TOOLS)
                dispatcher.resultsInModelOrder()
            }
            runtime.phase(TurnPhase.AGGREGATING)

            // [Scheduler] observability rides the same seam as before —
            // the numbers describe the ONLINE build: "immediate" means
            // launched while the model was still generating.
            val planned = dispatcher.dagSnapshot()
            val immediate = planned.count { it.dependsOn.isEmpty() }
            onEngineEvent(
                "[Scheduler] ${pendingCalls.size} call(s) reactive (streamed): " +
                    "$immediate immediate, ${planned.size - immediate} chained on resource deps",
            )
            // Canonical tool-protocol order: the assistant round first,
            // its tool results after — appended together at the tail.
            workingHistory.add(
                EngineMessage(
                    role = EngineRole.ASSISTANT,
                    text = turnText.toString(),
                    toolCalls = pendingCalls,
                    reasoningContent = turnReasoning.toString().ifEmpty { null },
                    reasoningBlocks = turnReasoningBlocks.toList(),
                ),
            )
            for ((call, outcome) in results) {
                workingHistory.add(
                    EngineMessage(
                        role = EngineRole.TOOL,
                        text = outcome.output,
                        toolCallId = call.id,
                        toolName = call.name,
                        // [P1-context-live-diet] A failed body must never be
                        // cleared by the in-turn microcompact.
                        toolFailed = !outcome.success,
                    ),
                )
            }
            // [T-engine-queue-interrupt] iOS d14174d3 parity — the engine
            // edition. User report (vc114/115): on the legacy path a queued
            // message starts working the MOMENT a tool closes (the loop
            // injects it at the post-tool boundary), while the engine path
            // ran its whole plan to convergence and only then drained the
            // queue — "ты их видишь но игнорируешь" (they see it but ignore
            // it). Semantics here: at this same boundary (tool results
            // appended, next model round not yet requested) poll the
            // driver; if the user queued a message, append it to the
            // working history so the NEXT model call sees it and responds
            // to it — same stream slot, no new turn ceremony. The assistant
            // round above closes the tool protocol, so appending a USER
            // message here is canonical order (no consecutive-user fold:
            // the tail is TOOL, not USER).
            input.onPendingUserMessage?.let { poll ->
                val queuedText = poll()
                if (queuedText != null && queuedText.isNotEmpty()) {
                    workingHistory.add(EngineMessage(EngineRole.USER, text = queuedText))
                    onEngineEvent("[QueueInterrupt] round=$round user message injected mid-turn (${queuedText.length}ch)")
                }
            }
        }
    }

    private companion object {
        const val DEFAULT_TURN_ID_PREFIX = "session-turn:"
    }
}

/** Internal control flow: stop the current provider stream on repetition. */
private class RepetitionLoopAbort(
    val finding: TextRepetitionFinding,
) : RuntimeException("model repetition loop")
