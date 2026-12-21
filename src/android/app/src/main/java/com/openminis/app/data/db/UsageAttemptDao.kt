package com.openminis.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/** [P-22] Append-only access to the per-attempt usage ledger. */
@Dao
interface UsageAttemptDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(attempt: UsageAttemptEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAll(attempts: List<UsageAttemptEntity>)

    @Query(
        "SELECT * FROM usage_attempts WHERE session_id = :sessionId " +
            "ORDER BY created_at ASC, attempt ASC, id ASC",
    )
    suspend fun attemptsForSession(sessionId: String): List<UsageAttemptEntity>

    @Query(
        "SELECT * FROM usage_attempts WHERE message_id = :messageId " +
            "ORDER BY created_at ASC, attempt ASC, id ASC",
    )
    suspend fun attemptsForMessage(messageId: String): List<UsageAttemptEntity>

    @Query("SELECT COUNT(*) FROM usage_attempts WHERE session_id = :sessionId")
    suspend fun countForSession(sessionId: String): Int

    @Query("DELETE FROM usage_attempts WHERE session_id = :sessionId")
    suspend fun deleteForSession(sessionId: String)
}
