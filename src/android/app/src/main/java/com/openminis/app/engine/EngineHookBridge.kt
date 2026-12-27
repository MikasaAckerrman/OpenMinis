package com.openminis.app.engine

import com.openminis.app.data.model.ReasoningBlock

/**
 * [P-52] Engine-side bridge for lifecycle hooks:
 *  - SessionStart (once per session per runtime) and UserPromptSubmit run
 *    before the first model request of a turn;
 *  - Stop runs when the model would finish naturally and merges the legacy
 *    STOP rules with executable Stop hooks under the shared 3× cap.
 */

@Suppress("ReturnCount")
internal suspend fun applyEngineTurnStartHooks(
    hooks: HookRuntime,
    input: TurnInput,
    workingHistory: MutableList<EngineMessage>,
    model: String?,
    turnId: String,
): AgentEvent.Error? {
    val context = HookContext(
        sessionId = input.sessionId,
        mode = input.mode,
        turnId = turnId.ifEmpty { null },
        traceId = turnId.ifEmpty { null },
        model = model,
    )
    val source = if (input.history.isEmpty()) "startup" else "resume"
    val start = hooks.sessionStart(context, source = source)
    // [P-52 R5] A blocking SessionStart aborts before UserPromptSubmit runs.
    if (start.blocked) return blockedTurn("SessionStart", start)
    val submit = hooks.userPromptSubmit(context, input.userText)
    val contexts = ArrayList<String>()
    contexts.addAll(start.additionalContext)
    start.systemMessage?.let { contexts.add(it) }
    contexts.addAll(submit.additionalContext)
    submit.systemMessage?.let { contexts.add(it) }
    if (contexts.isNotEmpty()) {
        workingHistory.add(
            EngineMessage(
                role = EngineRole.USER,
                text = "[hook_context] " + contexts.joinToString("\n"),
            ),
        )
    }
    if (submit.blocked) return blockedTurn("UserPromptSubmit", submit)
    return null
}

private fun blockedTurn(event: String, outcome: HookEventOutcome): AgentEvent.Error =
    AgentEvent.Error(
        message = "$event hook blocked this turn: ${outcome.reason ?: "blocked by hook"}",
        recoverable = false,
    )

internal data class StopHookOutcome(
    val continueTurn: Boolean,
    val continuationCount: Int,
    val note: String? = null,
)

@Suppress("TooGenericExceptionCaught", "SwallowedException", "LongParameterList")
internal suspend fun applyEngineStopHooks(
    options: EngineLoopOptions,
    input: TurnInput,
    workingHistory: MutableList<EngineMessage>,
    turnText: String,
    turnReasoning: String,
    turnReasoningBlocks: List<ReasoningBlock>,
    stopContinuationCount: Int,
    /** [P-52 R6] Tool calls executed in the current turn only. */
    toolCallCount: Int,
    turnId: String,
    model: String?,
): StopHookOutcome {
    val legacy = try {
        options.stopHook.evaluate(StopHookPolicy.context(input.sessionId, turnText))
    } catch (e: Exception) {
        null
    }
    val context = HookContext(
        sessionId = input.sessionId,
        mode = input.mode,
        turnId = turnId.ifEmpty { null },
        traceId = turnId.ifEmpty { null },
        model = model,
    )
    val executable = options.executableHooks.stop(
        context = context,
        responseText = turnText,
        stopHookActive = stopContinuationCount > 0,
        toolCallCount = toolCallCount,
    )
    val verdict = mergeStopVerdict(legacy, executable)
    val decision = StopHookPolicy.decide(verdict, stopContinuationCount)
    if (decision.continueTurn) {
        val next = stopContinuationCount + 1
        workingHistory.add(
            EngineMessage(
                role = EngineRole.ASSISTANT,
                text = turnText,
                reasoningContent = turnReasoning.ifEmpty { null },
                reasoningBlocks = turnReasoningBlocks.toList(),
            ),
        )
        workingHistory.add(
            EngineMessage(
                role = EngineRole.USER,
                text = StopHookPolicy.continuationPrompt(
                    decision.feedback ?: "resolve the hook condition",
                    next,
                ),
            ),
        )
        return StopHookOutcome(
            continueTurn = true,
            continuationCount = next,
            note = "continuation=$next/${StopHookPolicy.MAX_STOP_CONTINUATIONS} " +
                "reason=${(decision.feedback ?: "").take(StopHookPolicy.MAX_LOG_REASON_CHARS)}",
        )
    }
    return StopHookOutcome(
        continueTurn = false,
        continuationCount = stopContinuationCount,
        note = decision.note ?: executable.systemMessage,
    )
}

/**
 * [P-52] Append one round's tool results and their hook context. Hook text
 * rides ToolOutcome.hookContexts and becomes its own [hook_context] USER
 * message after the TOOL messages; it is never glued into tool output.
 */
internal fun appendRoundToolResults(
    workingHistory: MutableList<EngineMessage>,
    results: List<Pair<EngineToolCall, EngineAgentLoop.ToolOutcome>>,
) {
    for ((call, outcome) in results) {
        workingHistory.add(
            EngineMessage(
                role = EngineRole.TOOL,
                text = outcome.output,
                toolCallId = call.id,
                toolName = call.name,
                // [P1-context-live-diet] A failed body must never be cleared
                // by the in-turn microcompact.
                toolFailed = !outcome.success,
            ),
        )
    }
    val hookContexts = results.flatMap { it.second.hookContexts }
    if (hookContexts.isNotEmpty()) {
        workingHistory.add(
            EngineMessage(
                role = EngineRole.USER,
                text = "[hook_context] " + hookContexts.joinToString("\n"),
            ),
        )
    }
}

@Suppress("ReturnCount")
private fun mergeStopVerdict(
    legacy: HookEngine.Verdict?,
    executable: HookEventOutcome,
): HookEngine.Verdict? {
    val execFeedback = executable.additionalContext.firstOrNull { it.isNotBlank() }
        ?: executable.reason?.takeIf { it.isNotBlank() }
        ?: executable.systemMessage?.takeIf { it.isNotBlank() }
    if (executable.stopContinue) {
        val feedback = listOfNotNull(
            legacy?.message?.takeIf { legacy.action == HookEngine.Action.BLOCK && it.isNotBlank() },
            execFeedback,
        ).joinToString("\n")
        return HookEngine.Verdict(
            HookEngine.Action.BLOCK,
            feedback.ifBlank { "stop hook requested continuation" },
        )
    }
    if (legacy != null) return legacy
    val note = executable.systemMessage?.takeIf { it.isNotBlank() }
    return note?.let { HookEngine.Verdict(HookEngine.Action.WARN, it) }
}
