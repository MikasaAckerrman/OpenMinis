package com.openminis.app.engine

import com.openminis.app.data.model.UsageOutcome

/**
 * [P-22 / ZC-PP-013] Per-attempt usage/error fact emitted through
 * [EngineLoopOptions.onAttemptUsage] once per provider attempt (including
 * failed/retried ones). Kept out of the [AgentEvent] sealed hierarchy so
 * existing exhaustive consumers stay source-compatible; the UI/P-24 wires the
 * callback to the append-only `usage_attempts` ledger.
 */
data class AttemptUsage(
    val attempt: Int,
    val outcome: UsageOutcome,
    val inputTokens: Int,
    val outputTokens: Int,
    val cacheReadTokens: Int = 0,
    val cacheWriteTokens: Int = 0,
    val reasoningTokens: Int? = null,
    val latestContextTokens: Int = 0,
    val ttftMs: Long? = null,
    val durationMs: Long? = null,
    val retryReason: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val failedUsage: Boolean = false,
    val rawFlags: List<String> = emptyList(),
    val createdAt: Long = 0L,
)
