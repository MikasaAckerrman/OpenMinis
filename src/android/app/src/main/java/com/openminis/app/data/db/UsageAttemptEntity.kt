package com.openminis.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.openminis.app.data.model.LLMUsage
import com.openminis.app.data.model.UsageAttempt
import com.openminis.app.data.model.UsageKind
import com.openminis.app.data.model.UsageOutcome
import com.openminis.app.data.model.UsageSource

/**
 * [P-22 / ZC-PP-013] Append-only per-attempt usage ledger. Retries insert a
 * new row instead of overwriting an assistant row's single `token_usage`
 * JSON. Rows cascade with their session; `message_id` stays nullable because
 * an attempt can be recorded before the assistant row is finalized.
 */
@Entity(
    tableName = "usage_attempts",
    foreignKeys = [
        ForeignKey(
            entity = ChatSessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["session_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(
            value = ["session_id", "created_at"],
            name = "index_usage_attempts_session_created",
        ),
        Index(
            value = ["message_id"],
            name = "index_usage_attempts_message_id",
        ),
    ],
)
data class UsageAttemptEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "turn_id") val turnId: String? = null,
    @ColumnInfo(name = "message_id") val messageId: String? = null,
    @ColumnInfo(name = "provider_instance_id") val providerInstanceId: String? = null,
    @ColumnInfo(name = "model_id") val modelId: String,
    @ColumnInfo(name = "kind") val kind: String = UsageKind.MAIN.wireName,
    @ColumnInfo(name = "attempt") val attempt: Int = 1,
    @ColumnInfo(name = "outcome") val outcome: String = UsageOutcome.SUCCESS.wireName,
    @ColumnInfo(name = "input_tokens") val inputTokens: Int = 0,
    @ColumnInfo(name = "output_tokens") val outputTokens: Int = 0,
    @ColumnInfo(name = "cache_read_tokens") val cacheReadTokens: Int = 0,
    @ColumnInfo(name = "cache_write_tokens") val cacheWriteTokens: Int = 0,
    @ColumnInfo(name = "reasoning_tokens") val reasoningTokens: Int? = null,
    @ColumnInfo(name = "latest_context_tokens") val latestContextTokens: Int = 0,
    @ColumnInfo(name = "ttft_ms") val ttftMs: Long? = null,
    @ColumnInfo(name = "duration_ms") val durationMs: Long? = null,
    @ColumnInfo(name = "retry_reason") val retryReason: String? = null,
    @ColumnInfo(name = "error_code") val errorCode: String? = null,
    @ColumnInfo(name = "error_message") val errorMessage: String? = null,
    @ColumnInfo(name = "raw_flags") val rawFlags: String? = null,
    @ColumnInfo(name = "source") val source: String = UsageSource.PROVIDER.wireName,
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

/** [P-22] Domain model -> append-only Room row. */
fun UsageAttempt.toEntity(): UsageAttemptEntity = UsageAttemptEntity(
    id = id,
    sessionId = sessionId,
    turnId = turnId,
    messageId = messageId,
    providerInstanceId = providerInstanceId,
    modelId = modelId,
    kind = kind.wireName,
    attempt = attempt,
    outcome = outcome.wireName,
    inputTokens = inputTokens,
    outputTokens = outputTokens,
    cacheReadTokens = cacheReadTokens,
    cacheWriteTokens = cacheWriteTokens,
    reasoningTokens = reasoningTokens.takeIf { it > 0 },
    latestContextTokens = latestContextTokens,
    ttftMs = ttftMs,
    durationMs = durationMs,
    retryReason = retryReason,
    errorCode = errorCode,
    errorMessage = errorMessage,
    rawFlags = rawFlags.takeIf { it.isNotEmpty() }?.joinToString(FLAG_SEPARATOR),
    source = (usage?.source ?: UsageSource.UNKNOWN).wireName,
    createdAt = createdAt,
)

/** [P-22] Room row -> domain model (round-trips every metadata field). */
fun UsageAttemptEntity.toModel(): UsageAttempt {
    val hasUsage = inputTokens > 0 || outputTokens > 0 || cacheReadTokens > 0 ||
        cacheWriteTokens > 0 || (reasoningTokens ?: 0) > 0 || latestContextTokens > 0
    val domainUsage = if (hasUsage) {
        LLMUsage(
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            cacheCreationInputTokens = cacheWriteTokens.takeIf { it > 0 },
            cacheReadInputTokens = cacheReadTokens.takeIf { it > 0 },
            latestContextTokens = latestContextTokens,
            reasoningTokens = reasoningTokens?.takeIf { it > 0 },
            source = UsageSource.fromWire(source),
        )
    } else {
        null
    }
    return UsageAttempt(
        id = id,
        sessionId = sessionId,
        modelId = modelId,
        turnId = turnId,
        messageId = messageId,
        providerInstanceId = providerInstanceId,
        kind = UsageKind.fromWire(kind),
        attempt = attempt,
        outcome = UsageOutcome.fromWire(outcome),
        usage = domainUsage,
        ttftMs = ttftMs,
        durationMs = durationMs,
        retryReason = retryReason,
        errorCode = errorCode,
        errorMessage = errorMessage,
        rawFlags = rawFlags?.split(FLAG_SEPARATOR)?.map { it.trim() }?.filter { it.isNotEmpty() }
            .orEmpty(),
        createdAt = createdAt,
    )
}

private const val FLAG_SEPARATOR = ","
