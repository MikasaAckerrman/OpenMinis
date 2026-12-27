package com.openminis.app.engine

import com.openminis.app.data.model.AgentToolDefinition
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

// [W1-regex-hoist] The structural-field scan compiled once at file level.
private val PREFLIGHT_FIELD_REGEX = Regex(
    "\"([^\"]+)\"\\s*:\\s*(\"((?:[^\"\\\\]|\\\\.)*)\"|\\[|\\{|(?:true|false)|" +
        "(?:-?\\d+(?:\\.\\d+)?(?:[eE][-+]?\\d+)?)|null)",
)

/**
 * [P-27] Tool-call dispatcher extracted from [EngineAgentLoop].
 *
 * Owns normalization, schema/preflight blocking, the resource-keyed
 * [ToolScheduler] DAG, concurrency gates, durable intent/result journaling
 * and the unified result budget. Streaming pre-execution eligibility comes
 * from [ToolCapabilities.streamingPreExecSafe] (P-25 metadata).
 */
@Suppress("TooManyFunctions", "LongParameterList", "ReturnCount")
internal class EngineToolDispatcher(
    private val schema: List<AgentToolDefinition>,
    private val toolScheduler: ToolScheduler,
    private val runtime: DurableTurnRuntime,
    private val resultBudget: ToolResultBudget,
    private val toolExecutor: suspend (toolName: String, argsJson: String) -> EngineAgentLoop.ToolOutcome,
    /** [P-52] Executable hooks (Pre/Post/PostFailure) and their turn context. */
    private val hooks: HookRuntime = HookRuntime.NONE,
    private val hookContext: HookContext? = null,
    private val settle: suspend (EngineToolCall, EngineAgentLoop.ToolOutcome) -> Unit,
) {
    private val cpuGate = Semaphore(toolScheduler.cap())
    private val ioGate = Semaphore(toolScheduler.ioCap())
    private val dag = toolScheduler.ReactiveDagBuilder()
    private val deferreds = ConcurrentHashMap<String, Deferred<EngineAgentLoop.ToolOutcome>>()
    private val resolved = ConcurrentHashMap<String, EngineAgentLoop.ToolOutcome>()

    /** Calls in model/block order for this round, recovered entries included. */
    val callsInOrder = mutableListOf<EngineToolCall>()

    /** True once any call reached dispatch (blocks network retry). */
    var hasDispatchedTools: Boolean = false
        private set

    /**
     * Record a call in model order and assign its per-round blockIndex. A
     * journaled prior restores its original blockIndex on cold resume.
     */
    fun accept(call: EngineToolCall): EngineToolCall {
        val blockIndex = runtime.prior(call.id)?.blockIndex ?: callsInOrder.size
        val stored = call.copy(blockIndex = blockIndex)
        callsInOrder.add(stored)
        return stored
    }

    /** Metadata-driven streaming pre-exec decision (P-25/P-27). */
    fun isPreExecSafe(call: EngineToolCall): Boolean =
        ToolCapabilitiesCatalog.find(call.name)?.streamingPreExecSafe == true

    /**
     * Dispatch one accepted call: blocked calls settle immediately; journaled
     * prior results are replayed without executing; new calls record PREPARED
     * before the executor, execute under the scheduler gates, persist the
     * result and only then settle the Finished event.
     */
    suspend fun dispatch(scope: CoroutineScope, call: EngineToolCall) {
        hasDispatchedTools = true
        val check = checkCall(call, schema)
        val effective = check.call
        if (effective == null) {
            val outcome = check.outcome
                ?: blockedOutcome("Error: tool did not run.", ToolErrorCode.EXECUTION_FAILED)
            resolved[call.id] = outcome
            settle(call, outcome)
            return
        }
        val priorOutcome = priorOutcome(effective)
        if (priorOutcome != null) {
            resolved[effective.id] = priorOutcome
            settle(effective, priorOutcome)
            return
        }
        val sideEffect = sideEffectOf(effective)
        val node = dag.add(
            ToolScheduler.SchedCall(effective.id, effective.name, effective.argsJson),
        )
        val gate = if (ToolConcurrencyClass.isIo(effective.name)) ioGate else cpuGate
        deferreds[effective.id] = scope.async(Dispatchers.Default) {
            node.dependsOn.forEach { depId -> deferreds.getValue(depId).await() }
            val outcome = gate.withPermit {
                val pre = runPreToolUse(effective)
                if (pre.blockedReason != null) {
                    val blocked = blockedOutcome(pre.blockedReason, pre.errorCode)
                    if (pre.contexts.isEmpty()) blocked else blocked.copy(hookContexts = pre.contexts)
                } else {
                    val hooked = pre.call
                    runtime.recordIntent(preparedIntent(hooked, sideEffect))
                    val raw = runExecutor(toolExecutor, hooked)
                    val budgeted = applyResultBudget(raw, resultBudget)
                    val postContexts = runPostToolUse(hooked, budgeted)
                    val contexts = pre.contexts + postContexts
                    // [P-52] Hook context stays out of outcome.output: it
                    // rides ToolOutcome.hookContexts and becomes its own
                    // [hook_context] history message after the tool results.
                    val decorated = if (contexts.isEmpty()) {
                        budgeted
                    } else {
                        budgeted.copy(hookContexts = contexts)
                    }
                    runtime.recordResult(resultIntent(hooked, sideEffect, decorated))
                    decorated
                }
            }
            settle(effective, outcome)
            outcome
        }
    }

    private data class PreHook(
        val call: EngineToolCall,
        val blockedReason: String? = null,
        val errorCode: ToolErrorCode = ToolErrorCode.POLICY_DENIED,
        val contexts: List<String> = emptyList(),
    )

    private suspend fun runPreToolUse(call: EngineToolCall): PreHook {
        val ctx = hookContext ?: return PreHook(call)
        val outcome = hooks.preToolUse(ctx, call.name, call.id, call.argsJson)
        // [P-52 R4] Hook context is kept on every exit path: deny, ask and
        // invalid updatedInput still surface additionalContext/systemMessage.
        val contexts = ArrayList<String>()
        outcome.systemMessage?.let { contexts.add("[PreToolUse] $it") }
        outcome.additionalContext.forEach { contexts.add("[PreToolUse] $it") }
        if (outcome.denied) {
            return PreHook(
                call,
                blockedReason = outcome.reason ?: "Blocked by PreToolUse hook",
                contexts = contexts,
            )
        }
        if (outcome.permissionDecision == HookPermissionDecision.ASK) {
            // The engine has no approval broker; an ask verdict must not
            // silently execute. Fail closed with APPROVAL_REQUIRED.
            return PreHook(
                call,
                blockedReason = "Approval required by PreToolUse hook: " +
                    (outcome.reason ?: "hook requested approval"),
                errorCode = ToolErrorCode.APPROVAL_REQUIRED,
                contexts = contexts,
            )
        }
        var effective = call
        val updated = outcome.updatedInput
        if (updated != null) {
            val checked = checkCall(call.copy(argsJson = updated), schema)
            val checkedCall = checked.call
            if (checkedCall == null) {
                return PreHook(
                    call,
                    blockedReason = checked.outcome?.output
                        ?: "PreToolUse hook updatedInput is invalid",
                    contexts = contexts,
                )
            }
            effective = checkedCall
        }
        return PreHook(effective, contexts = contexts)
    }

    private suspend fun runPostToolUse(
        call: EngineToolCall,
        outcome: EngineAgentLoop.ToolOutcome,
    ): List<String> {
        val ctx = hookContext ?: return emptyList()
        val hookOutcome = if (outcome.success) {
            hooks.postToolUse(
                ctx,
                call.name,
                call.id,
                call.argsJson,
                outcome.output,
                listOfNotNull(outcome.artifactPath),
            )
        } else {
            hooks.postToolUseFailure(
                ctx,
                call.name,
                call.id,
                call.argsJson,
                outcome.output,
                outcome.errorCode?.name ?: ToolErrorCode.EXECUTION_FAILED.name,
                outcome.errorCode == ToolErrorCode.INTERRUPTED,
            )
        }
        val tag = if (outcome.success) "PostToolUse" else "PostToolUseFailure"
        val notes = ArrayList<String>()
        hookOutcome.additionalContext.forEach { notes.add("[$tag] $it") }
        hookOutcome.systemMessage?.let { notes.add("[$tag] $it") }
        if (hookOutcome.blocked) {
            hookOutcome.reason?.let { notes.add("[$tag] hook blocked: $it") }
        }
        return notes
    }

    /** Drop accepted-but-undispatched calls before a stream retry. */
    fun resetForRetry() {
        callsInOrder.clear()
        resolved.clear()
        deferreds.clear()
    }

    /** Model/block order results; every dispatched deferred has settled. */
    suspend fun resultsInModelOrder(): List<Pair<EngineToolCall, EngineAgentLoop.ToolOutcome>> =
        callsInOrder.map { call ->
            call to (
                resolved[call.id]
                    ?: deferreds[call.id]?.await()
                    ?: blockedOutcome("Error: tool did not run.", ToolErrorCode.EXECUTION_FAILED)
                )
        }

    /** DAG built so far — observability and tests. */
    fun dagSnapshot(): List<ToolScheduler.ReactiveNode> = dag.build()

    private fun priorOutcome(call: EngineToolCall): EngineAgentLoop.ToolOutcome? {
        val prior = runtime.prior(call.id) ?: return null
        return when {
            prior.state == ToolIntentState.COMPLETED ->
                EngineAgentLoop.ToolOutcome(
                    output = prior.output.orEmpty(),
                    success = prior.success ?: true,
                    errorCode = prior.errorCode,
                    artifactPath = prior.artifactPath,
                )
            prior.state == ToolIntentState.INTERRUPTED -> interruptedOutcome(call)
            prior.sideEffect -> {
                val interrupted = interruptedOutcome(call)
                runtime.recordResult(resultIntent(call, sideEffect = true, outcome = interrupted))
                interrupted
            }
            else -> null
        }
    }
}

private data class DispatchCheck(
    val call: EngineToolCall?,
    val outcome: EngineAgentLoop.ToolOutcome?,
)

private fun blockedOutcome(reason: String, code: ToolErrorCode): EngineAgentLoop.ToolOutcome =
    EngineAgentLoop.ToolOutcome(reason, success = false, errorCode = code)

private fun interruptedOutcome(call: EngineToolCall): EngineAgentLoop.ToolOutcome =
    blockedOutcome(
        "Error: tool '${call.name}' started before an interruption; its outcome is " +
            "unknown and it was not executed again.",
        ToolErrorCode.INTERRUPTED,
    )

private fun checkCall(
    call: EngineToolCall,
    schema: List<AgentToolDefinition>,
): DispatchCheck {
    val normalized = ToolArgsNormalizer.normalize(call.name, call.argsJson)
    return if (!normalized.valid) {
        DispatchCheck(
            null,
            blockedOutcome(
                "Tool '${call.name}' arguments are invalid: ${normalized.error ?: "malformed JSON"}",
                ToolErrorCode.INVALID_ARGUMENTS,
            ),
        )
    } else {
        val effective = call.copy(name = normalized.toolName, argsJson = normalized.argsJson)
        val toolDef = schema.firstOrNull { it.name == effective.name }
        when {
            toolDef == null -> DispatchCheck(
                null,
                blockedOutcome(
                    "Tool not available in this session: ${effective.name}",
                    ToolErrorCode.UNKNOWN_TOOL,
                ),
            )
            else -> {
                val reason = preflightArgs(effective, toolDef)
                if (reason == null) {
                    DispatchCheck(effective, null)
                } else {
                    DispatchCheck(null, blockedOutcome(reason, ToolErrorCode.SCHEMA_MISMATCH))
                }
            }
        }
    }
}

private fun sideEffectOf(call: EngineToolCall): Boolean {
    val cap = ToolCapabilitiesCatalog.find(call.name)
    return cap == null || !cap.readOnly || cap.destructive
}

private fun preparedIntent(call: EngineToolCall, sideEffect: Boolean): ToolIntentRecord =
    ToolIntentRecord(
        callId = call.id,
        toolName = call.name,
        argsJson = call.argsJson,
        blockIndex = call.blockIndex,
        sideEffect = sideEffect,
        state = ToolIntentState.PREPARED,
    )

private fun resultIntent(
    call: EngineToolCall,
    sideEffect: Boolean,
    outcome: EngineAgentLoop.ToolOutcome,
): ToolIntentRecord =
    preparedIntent(call, sideEffect).copy(
        state = if (outcome.errorCode == ToolErrorCode.INTERRUPTED) {
            ToolIntentState.INTERRUPTED
        } else {
            ToolIntentState.COMPLETED
        },
        success = outcome.success,
        output = outcome.output,
        errorCode = outcome.errorCode,
        artifactPath = outcome.artifactPath,
    )

@Suppress("TooGenericExceptionCaught", "InstanceOfCheckForException")
private suspend fun runExecutor(
    toolExecutor: suspend (String, String) -> EngineAgentLoop.ToolOutcome,
    call: EngineToolCall,
): EngineAgentLoop.ToolOutcome =
    try {
        val outcome = toolExecutor(call.name, call.argsJson)
        if (!outcome.success && outcome.errorCode == null) {
            outcome.copy(errorCode = ToolErrorCode.EXECUTION_FAILED)
        } else {
            outcome
        }
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        blockedOutcome(
            "Error: tool execution failed: ${e.message ?: e.javaClass.simpleName}",
            ToolErrorCode.EXECUTION_FAILED,
        )
    }

private fun applyResultBudget(
    outcome: EngineAgentLoop.ToolOutcome,
    budget: ToolResultBudget,
): EngineAgentLoop.ToolOutcome {
    if (budget.maxChars <= 0) return outcome
    val envelope = ToolResultContract.envelope(
        fullOutput = outcome.output,
        success = outcome.success,
        errorCode = outcome.errorCode,
        budget = budget,
    )
    // [P-28 follow-up] Merge with a per-tool cap that already truncated the
    // outcome instead of overwriting its full-length metadata.
    return outcome.copy(
        output = envelope.output,
        artifactPath = envelope.artifactPath ?: outcome.artifactPath,
        truncated = outcome.truncated || envelope.truncated,
        originalChars = maxOf(outcome.originalChars, envelope.originalChars),
    )
}

/**
 * Preflight with engine-normalized values. Args are the model's JSON:
 * normalization here is a minimal structural parse (field presence,
 * string/number/boolean/array/object/null) — the full schema check runs
 * platform-side; headless it keeps the contract.
 */
private fun preflightArgs(
    call: EngineToolCall,
    def: AgentToolDefinition,
): String? {
    val normalized = mutableMapOf<String, PreflightValue>()
    val trimmed = call.argsJson.trim()
    if (!trimmed.startsWith("{")) return null // not an object — platform parse will reject
    val regex = PREFLIGHT_FIELD_REGEX
    for (m in regex.findAll(trimmed)) {
        val key = m.groupValues[PREFLIGHT_GROUP_KEY]
        // FIRST match wins: the outer level is the schema-relevant one.
        if (key in normalized) continue
        normalized[key] = preflightValue(
            raw = m.groupValues[PREFLIGHT_GROUP_VALUE],
            quoted = m.groupValues[PREFLIGHT_GROUP_QUOTED],
        )
    }
    return ToolPreflight.validate(call.name, normalized, def)
}

private const val PREFLIGHT_GROUP_KEY = 1
private const val PREFLIGHT_GROUP_VALUE = 2
private const val PREFLIGHT_GROUP_QUOTED = 3

private fun preflightValue(raw: String, quoted: String): PreflightValue = when {
    raw.startsWith("\"") -> PreflightValue.Text(quoted)
    raw == "true" || raw == "false" -> PreflightValue.Bool(raw == "true")
    raw == "null" -> PreflightValue.Null
    raw == "[" -> PreflightValue.Array
    raw == "{" -> PreflightValue.Object
    raw.contains(".") || raw.contains("e") || raw.contains("E") -> {
        val d = raw.toDouble()
        if (d.isFinite() && d == Math.floor(d)) {
            PreflightValue.IntNum(d.toLong())
        } else {
            PreflightValue.RealNum(d)
        }
    }
    else -> PreflightValue.IntNum(raw.toLong())
}
