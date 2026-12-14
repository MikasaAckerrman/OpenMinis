package com.openminis.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Transaction
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

/**
 * Row projection for `ChatRepository.querySessionsMeta` (T188 — backing
 * the `minis-sessions-cli list` offload command). The SELECT shape is
 * dynamic (built from optional keyword/date/IN-list conditions), so we
 * use [RawQuery] + this POJO instead of a static `@Query`. Column names
 * here must exactly match the aliases the dynamic SQL emits — Room
 * binds by column name, not by ordinal.
 */
data class SessionMetaRow(
    val id: String,
    val title: String?,
    @ColumnInfo(name = "first_user_msg") val firstUserMsg: String?,
    val source: String?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "msg_count") val msgCount: Int,
)

/**
 * Row projection for `ChatRepository.searchMessages` (T188 — backing
 * the `minis-sessions-cli search` offload command). Same RawQuery
 * pattern as [SessionMetaRow] — keyword count varies per call, so the
 * WHERE clause is built dynamically and bound with positional args.
 */
/**
 * [W1-debug-day] Row projection for the `chat.sessions.usage` RPC: the
 * token_usage JSON column only — no parts_json blob deserialization.
 */
data class UsageRow(
    val id: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "token_usage") val tokenUsage: String?,
)

data class MessageSearchRow(
    @ColumnInfo(name = "session_id") val sessionId: String,
    val id: String,
    val role: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "parts_json") val partsJson: String,
)

/**
 * Row projection for [ChatDao.lastMessageTailPerSession] (T-android-session-
 * paused-badge-hardkill). One row = the last message of a session (by
 * sort_order), carrying just the fields needed to decide whether the agent loop
 * was left interrupted, without loading the full history.
 */
data class SessionTailRow(
    @ColumnInfo(name = "session_id") val sessionId: String,
    val role: String,
    @ColumnInfo(name = "parts_json") val partsJson: String,
)

@Dao
interface ChatDao {
    // Sessions
    //
    // [T-agent-graph-showcase] The two list queries hide multi-agent WORKER
    // sessions: a run creates one session per agent role, and surfacing all of
    // them would bury the user's own chats. The run's showcase session carries
    // the same agent_run_id but is_agent_showcase = 1, so it stays visible and
    // stands in for the whole run. Keeping the run id on BOTH means deleting the
    // showcase can find and remove its workers.
    @Query(
        "SELECT * FROM sessions WHERE agent_run_id IS NULL " +
            "ORDER BY updated_at DESC"
    )
    fun observeSessions(): Flow<List<ChatSessionEntity>>

    @Query(
        "SELECT * FROM sessions WHERE agent_run_id IS NULL " +
            "ORDER BY updated_at DESC"
    )
    suspend fun listSessions(): List<ChatSessionEntity>

    /** Every session, including agent workers. For diagnostics and cleanup. */
    @Query("SELECT * FROM sessions ORDER BY updated_at DESC")
    suspend fun listAllSessionsIncludingAgents(): List<ChatSessionEntity>

    /** Worker sessions of one run (excludes the showcase), oldest first. */
    @Query(
        "SELECT * FROM sessions WHERE agent_run_id = :runId AND is_agent_showcase = 0 " +
            "ORDER BY created_at ASC"
    )
    suspend fun listAgentRunSessions(runId: String): List<ChatSessionEntity>

    /**
     * Tag a session as belonging to an agent run. Called right after the session
     * is created, before the first prompt, so it never appears in the main list.
     */
    @Query(
        "UPDATE sessions SET agent_run_id = :runId, agent_role = :role WHERE id = :id"
    )
    suspend fun markAsAgentWorker(id: String, runId: String, role: String)

    /**
     * [T-subagent-nesting] The agent role of a worker session (null for the
     * main chat / showcase sessions) — the second half of the structural
     * depth cap: the delegation matrix needs BOTH "is the spawner a worker"
     * and "WHICH role is it" (see SubagentExecutor.mayDelegate).
     */
    @Query("SELECT agent_role FROM sessions WHERE id = :id AND agent_run_id IS NOT NULL AND is_agent_showcase = 0")
    suspend fun agentWorkerRole(id: String): String?

    /**
     * Mark a session as the readable face of [runId]. It keeps the run id (so the
     * workers are findable on delete) but stays visible in the list.
     */
    @Query(
        "UPDATE sessions SET agent_run_id = :runId, is_agent_showcase = 1 WHERE id = :id"
    )
    suspend fun markAsAgentShowcase(id: String, runId: String)

    /**
     * [T-board-panel] The showcase session of a run - the one chat that
     * holds the run's messages and is therefore the thing a panel entry
     * opens.
     *
     * A run tags its sessions with the run id; the worker sessions of the
     * same run carry that id too but are hidden from the list, and the
     * showcase flag is what tells them apart. So the query has to ask for
     * the showcase explicitly - asking for the run id alone would return a
     * hidden worker session.
     *
     * Newest first, so that a run that somehow has more than one showcase
     * resolves to the same one every time instead of an arbitrary one.
     *
     * Null is a normal answer: a run that produced no messages never got a
     * showcase session, and the panel then shows the task's own result
     * instead of a link that opens nothing.
     */
    @Query(SQL_SHOWCASE_FOR_RUN)
    suspend fun showcaseSessionForRun(runId: String): String?

    /**
     * [T-board-panel] The showcase sessions of several runs at once.
     *
     * The panel shows up to twenty finished tasks, and asking for the
     * session of each one separately would be twenty queries for one
     * screen. One query with the list of run ids answers all of them.
     *
     * Newest first per run, so that a run with more than one showcase
     * resolves to the same one every time.
     */
    @Query(SQL_SHOWCASE_FOR_RUNS)
    suspend fun showcaseSessionsForRuns(runIds: List<String>): List<ShowcaseSessionRow>

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun getSession(id: String): ChatSessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSession(session: ChatSessionEntity)

    @Query("UPDATE sessions SET title = :title, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateSessionTitle(id: String, title: String, updatedAt: Long)

    @Query("UPDATE sessions SET title = :title, category = COALESCE(:category, category), updated_at = :updatedAt WHERE id = :id")
    suspend fun updateSessionTitleAndCategory(id: String, title: String, category: String?, updatedAt: Long)

    @Query("UPDATE sessions SET updated_at = :updatedAt WHERE id = :id")
    suspend fun touchSession(id: String, updatedAt: Long)

    @Query("UPDATE sessions SET last_message = :preview, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateLastMessage(id: String, preview: String?, updatedAt: Long)

    @Query("UPDATE sessions SET model_id = :modelId, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateSessionModel(id: String, modelId: String, updatedAt: Long = System.currentTimeMillis())

    @Query("UPDATE sessions SET model_binding = :binding, model_id = :modelId, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateSessionBinding(id: String, binding: String, modelId: String, updatedAt: Long = System.currentTimeMillis())

    @Query("DELETE FROM sessions WHERE id = :id")
    suspend fun deleteSession(id: String)

    /**
     * [B30-stage2] Session delete takes its `deleted_messages` archive rows
     * with it, in ONE transaction. The archive previously outlived the
     * session forever ([T-archive-every-delete]'s "recoverable accidental
     * delete") — with no DELETE from that table anywhere, the semantic
     * inflated minis.db to 408 MB, and once the session row is gone no
     * restore path can reach the copies anyway. Message ROWS die with the
     * session via FK CASCADE; this also purges the archive copy.
     */
    @Transaction
    suspend fun deleteSessionWithArchive(sessionId: String) {
        deleteSessionArchive(sessionId)
        deleteSession(sessionId)
    }

    // Full-text search across session titles and message content.
    // [W2-47] EXISTS instead of DISTINCT-over-LEFT-JOIN: the join produced one
    // row per message (deduped over every session column, parts_json blobs
    // included) just to answer "does ANY message match"; EXISTS short-circuits
    // at the first hit and cannot duplicate the session.
    @Query(SQL_SEARCH_SESSIONS)
    suspend fun searchSessions(pattern: String): List<ChatSessionEntity>

    // Messages
    @Query("SELECT * FROM messages WHERE session_id = :sessionId ORDER BY sort_order ASC")
    suspend fun loadMessages(sessionId: String): List<MessageEntity>

    /**
     * [T-proactive-memory-perf] The last [limit] messages, oldest first.
     * The post-turn distiller only ever reads the final turn, so loading the
     * whole session history after every substantial turn was pure I/O burn
     * on long-lived sessions — the exact jank the user reports on big chats.
     */
    @Query(
        "SELECT * FROM messages WHERE session_id = :sessionId ORDER BY sort_order DESC LIMIT :limit",
    )
    suspend fun loadLastMessages(sessionId: String, limit: Int): List<MessageEntity>

    // [T-rewrite-verify] Read a single message row back by primary key.
    // Powers the post-write verification in rewriteMessageText: the DAO
    // UPDATE reports success even when a SQLite layer problem silently
    // dropped the write (transaction rollback, blob overflow) — the only
    // proof the edit landed is reading the row and comparing text.
    @Query("SELECT * FROM messages WHERE id = :id LIMIT 1")
    suspend fun getMessageById(id: String): MessageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: MessageEntity)

    /**
     * [W1-data-tx] One transaction for the append pair: the row lands and
     * its preview stamps the session atomically. appendMessage previously
     * paid three implicit transactions per message (nextSortOrder + INSERT
     * + preview — several per round), and a crash between INSERT and
     * preview left the session row stale ("bitая строка сессии").
     */
    @Transaction
    suspend fun appendWithPreview(message: MessageEntity, preview: String?, updatedAt: Long) {
        insertMessage(message)
        updateLastMessage(message.sessionId, preview, updatedAt)
    }

    /**
     * [T-deleted-archive-rpc] Bulk insert used by archive restore. IGNORE (not
     * REPLACE) on conflict: a live row with the same id is newer than any
     * archive copy of it and must win, so restoring an old batch can never
     * clobber current history.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessages(messages: List<MessageEntity>)

    /**
     * [B-dedup-acceptor] Raw `source_prompt_ids` JSON arrays for one session.
     * Only queue-built rows carry the column (NULL otherwise), so the result
     * is small — the ids-only discipline from [messageIdsForSession] applies
     * here too: no parts_json blobs cross the CursorWindow.
     */
    @Query(
        "SELECT source_prompt_ids FROM messages " +
            "WHERE session_id = :sessionId AND source_prompt_ids IS NOT NULL",
    )
    suspend fun sourcePromptIdJsons(sessionId: String): List<String>

    /**
     * Ids only — no parts_json. Used by the archive-restore path to decide which
     * archived rows are already live. `loadMessages` would pull every blob into
     * the CursorWindow just to read the id column, which is precisely the query
     * shape that throws SQLiteBlobTooBigException on the sessions most likely to
     * need a restore.
     */
    @Query("SELECT id FROM messages WHERE session_id = :sessionId")
    suspend fun messageIdsForSession(sessionId: String): List<String>

    /**
     * [T-android-voice-correction] User messages newer than [since] (epoch ms),
     * across every session, for typed-vocabulary mining.
     *
     * Filtering in SQL rather than loading all sessions and discarding in
     * Kotlin (which is what iOS does) keeps an incremental build proportional
     * to what is actually new. [limit] bounds a first run over a long history.
     */
    @Query(
        "SELECT * FROM messages WHERE role = 'user' AND created_at > :since " +
            "ORDER BY created_at ASC LIMIT :limit",
    )
    suspend fun loadUserMessagesSince(since: Long, limit: Int): List<MessageEntity>

    @Query("SELECT COALESCE(MAX(sort_order), -1) + 1 FROM messages WHERE session_id = :sessionId")
    suspend fun nextSortOrder(sessionId: String): Int

    /**
     * [T-session-history-cache] Structural fingerprint half for the
     * parsed-history cache: monotonic append detector. Cheap indexed
     * aggregate — never loads a row body.
     */
    @Query("SELECT COALESCE(MAX(created_at), -1) FROM messages WHERE session_id = :sessionId")
    suspend fun maxCreatedAt(sessionId: String): Long

    /**
     * [T-retry-instant] Id+sortOrder projection WITHOUT the partsJson body.
     * The retry path needs exactly these two columns to resolve its cutoff;
     * loading full rows meant pulling MEGABYTES of JSON for a heavy session
     * on every retry tap (measured: multi-second delay before the stream
     * started — user report "повторить с задержкой").
     */
    @Query("SELECT id, sort_order FROM messages WHERE session_id = :sessionId")
    suspend fun rowIdsAndSortOrders(sessionId: String): List<com.openminis.app.data.db.MessageIdSort>

    @Query("DELETE FROM messages WHERE session_id = :sessionId")
    suspend fun deleteMessages(sessionId: String)

    @Query("DELETE FROM messages WHERE session_id = :sessionId AND sort_order >= :keepCount")
    suspend fun deleteMessagesAfter(sessionId: String, keepCount: Int)

    // ─── [T-no-destructive-retry] archive-then-delete ─────────────────────
    //
    // Retry / edit / rerun used to call deleteMessagesAfter directly and the
    // truncated tail was gone forever — that is what wiped the HUD session's
    // 17–22 Aug work when a retry anchored on a 16 Aug message. These three
    // members turn that destructive primitive into a recoverable one WITHOUT
    // changing what the live session sees: the rows still leave `messages`
    // (so all 30 loadMessages readers behave exactly as before), but a
    // verbatim copy lands in `deleted_messages` first, in the SAME
    // transaction, so a crash between copy and delete can't lose or
    // half-delete anything.

    /** Rows that [deleteMessagesAfter] would remove — read them before the delete. */
    @Query("SELECT * FROM messages WHERE session_id = :sessionId AND sort_order >= :keepCount ORDER BY sort_order ASC")
    suspend fun selectMessagesAtOrAfter(sessionId: String, keepCount: Int): List<MessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDeletedMessages(rows: List<DeletedMessageEntity>)

    /**
     * Paged variant of [selectMessagesAtOrAfter]. Used by the archive path so a
     * session holding an oversized tool_result cannot blow the CursorWindow
     * mid-archive — see [archiveAndDeleteAllMessages] for the same reasoning.
     */
    @Query(
        "SELECT * FROM messages WHERE session_id = :sessionId AND sort_order >= :keepCount " +
            "ORDER BY sort_order ASC LIMIT :limit OFFSET :offset",
    )
    suspend fun selectMessagesAtOrAfterPage(
        sessionId: String,
        keepCount: Int,
        offset: Int,
        limit: Int,
    ): List<MessageEntity>

    /**
     * Archive-then-truncate: copy every row at/after [keepCount] into
     * `deleted_messages`, then delete them from `messages`. One transaction —
     * either both happen or neither. [reason] records which caller triggered
     * it ("retry" | "edit" | "rerun" | "retryLast") for later restore UI.
     *
     * Default method (not @Query) so the two statements share a transaction;
     * Room supports @Transaction on interface default methods.
     */
    @Transaction
    suspend fun archiveAndDeleteMessagesAfter(
        sessionId: String,
        keepCount: Int,
        deletedAt: Long,
        reason: String,
    ) {
        // Paged for the same reason as archiveAndDeleteAllMessages: a single
        // SELECT * over a tool-heavy tail can exceed the 2 MB CursorWindow and
        // throw, and a throw here means the truncation silently does nothing.
        var offset = 0
        val page = 200
        while (true) {
            val batch = selectMessagesAtOrAfterPage(sessionId, keepCount, offset, page)
            if (batch.isEmpty()) break
            insertDeletedMessages(
                batch.map { m -> DeletedMessageEntity.fromMessage(m, deletedAt, reason) }
            )
            offset += batch.size
            if (batch.size < page) break
        }
        deleteMessagesAfter(sessionId, keepCount)
    }

    /**
     * [T-archive-every-delete] Archive-then-wipe for the WHOLE session.
     *
     * The audit that followed the 2c7ae861 loss found three delete paths with
     * no archive at all: clearChat, deleteSession, and single-row surgery. All
     * three are user-confirmed, so they are legitimate — but "the user
     * confirmed a dialog" is not the same as "the user understood that eleven
     * days of work would become unrecoverable", and a mis-tap or a confirm on
     * the wrong session is exactly as final as the bug was.
     *
     * So every row removal now leaves a recoverable copy. The archive is not a
     * foreign-key child of `sessions`. [B30-stage2] policy note: the copy is
     * now BOUNDED (30-day retention, ≤100 newest per session, orphans and
     * session-delete purged — see [deleteSessionWithArchive] and
     * ChatRepository.runDeletedArchiveMaintenance); the recovery window for
     * retry/edit is what this table exists for, and it no longer grows
     * forever.
     */
    @Transaction
    suspend fun archiveAndDeleteAllMessages(
        sessionId: String,
        deletedAt: Long,
        reason: String,
    ) {
        // Paged, NOT `loadMessages(sessionId)`. That raw SELECT * is exactly the
        // query that trips SQLiteBlobTooBigException / CursorWindow on a session
        // holding a large tool_result — the reason ChatRepository has a paginated
        // loader at all. Inside a transaction that throw would roll the whole
        // thing back (rows survive, which is the safe direction) but the wipe
        // would then fail silently. Paging keeps each read small enough to
        // succeed, so the archive is actually written.
        var offset = 0
        val page = 200
        while (true) {
            val batch = loadMessagesPage(sessionId, offset, page)
            if (batch.isEmpty()) break
            insertDeletedMessages(
                batch.map { m -> DeletedMessageEntity.fromMessage(m, deletedAt, reason) }
            )
            offset += batch.size
            if (batch.size < page) break
        }
        deleteMessages(sessionId)
    }

    /**
     * [T-archive-every-delete] Archive-then-delete ONE row (message surgery).
     *
     * Returns rows removed, mirroring [deleteMessageById]. The copy is written
     * first inside the same transaction, so a crash between the two statements
     * cannot lose the row.
     */
    @Transaction
    suspend fun archiveAndDeleteMessageById(
        sessionId: String,
        messageId: String,
        deletedAt: Long,
        reason: String,
    ): Int {
        val row = messageByIdInSession(sessionId, messageId)
        if (row != null) {
            insertDeletedMessages(listOf(DeletedMessageEntity.fromMessage(row, deletedAt, reason)))
        }
        return deleteMessageById(sessionId, messageId)
    }

    /** Single row lookup used by [archiveAndDeleteMessageById]. */
    @Query("SELECT * FROM messages WHERE session_id = :sessionId AND id = :messageId LIMIT 1")
    suspend fun messageByIdInSession(sessionId: String, messageId: String): MessageEntity?

    /** Archived rows for a session, newest deletion first — backs restore UI. */
    @Query("SELECT * FROM deleted_messages WHERE session_id = :sessionId ORDER BY deleted_at DESC, sort_order ASC")
    suspend fun loadDeletedMessages(sessionId: String): List<DeletedMessageEntity>

    /** How many archived rows a session has (cheap badge/count for restore UI). */
    @Query("SELECT COUNT(*) FROM deleted_messages WHERE session_id = :sessionId")
    suspend fun deletedMessageCount(sessionId: String): Int

    // ─── [B30-stage2] bounded-archive maintenance ──────────────────────────
    // The archive table had NO delete anywhere in the codebase — every
    // retry/edit/rerun row (multi-MB parts_json each) and every deleted
    // session's FULL transcript lived forever. The no-destructive-retry
    // guarantee is unchanged (archive-then-truncate still runs first on the
    // retry/edit paths); these sweeps bound the table instead. All three
    // are idempotent and safe to re-run from any background context.

    /** Session is being deleted: its archive rows go in the same transaction. */
    @Query("DELETE FROM deleted_messages WHERE session_id = :sessionId")
    suspend fun deleteSessionArchive(sessionId: String)

    /** Rows whose session row no longer exists are unreachable for restore. */
    @Query("DELETE FROM deleted_messages WHERE session_id NOT IN (SELECT id FROM sessions)")
    suspend fun purgeOrphanDeletedMessages(): Int

    /** [B49-orphan-sweep] Every live session id — the orphan sweep's allowlist. */
    @Query("SELECT id FROM sessions")
    suspend fun allSessionIds(): List<String>

    /** Retention ceiling: rows archived before [cutoffMs] are gone. */
    @Query("DELETE FROM deleted_messages WHERE deleted_at < :cutoffMs")
    suspend fun purgeDeletedMessagesOlderThan(cutoffMs: Long): Int

    /**
     * Per-session ceiling: keep the newest [maxPerSession] rows per session
     * (deleted_at DESC, archive_id tiebreak), drop the rest. Correlated COUNT —
     * deliberately no window functions, runs on any bundled SQLite.
     */
    @Query(
        "DELETE FROM deleted_messages WHERE archive_id IN (" +
            "SELECT d.archive_id FROM deleted_messages d " +
            "WHERE (SELECT COUNT(*) FROM deleted_messages d2 " +
            "WHERE d2.session_id = d.session_id " +
            "AND (d2.deleted_at > d.deleted_at " +
            "OR (d2.deleted_at = d.deleted_at AND d2.archive_id >= d.archive_id))) " +
            "> :maxPerSession)",
    )
    suspend fun capDeletedMessagesPerSession(maxPerSession: Int): Int

    /**
     * [T-message-surgery] Delete ONE message row, leaving everything after it
     * in place. Distinct from [deleteMessagesAfter], which is the retry/edit
     * "truncate the tail" primitive — here the user is removing a single turn
     * from the middle of a session they want to keep going.
     *
     * Returns the number of rows removed (0 = id not in this session), so the
     * caller can tell a real deletion from a stale id instead of guessing.
     */
    @Query("DELETE FROM messages WHERE session_id = :sessionId AND id = :messageId")
    suspend fun deleteMessageById(sessionId: String, messageId: String): Int

    // ─── [W1-debug-day] projections for the DebugRPC chat.* family ──────
    //
    // The reviewer polls these constantly; every method used to load FULL
    // rows (parts_json blobs) where a projection answers.

    /** sessions.list includeEmpty gate: one indexed scan instead of a
     *  lastMessageParts() query PER session (N+1 at limit=50 → 51 queries). */
    @Query("SELECT DISTINCT session_id FROM messages")
    suspend fun sessionsWithMessages(): List<String>

    /** sessions.get messageCount: one integer instead of the whole history. */
    @Query("SELECT COUNT(*) FROM messages WHERE session_id = :sessionId")
    suspend fun countMessages(sessionId: String): Int

    /** messages.list paged, no role filter. */
    @Query(
        "SELECT * FROM messages WHERE session_id = :sessionId " +
            "ORDER BY sort_order ASC LIMIT :limit OFFSET :offset",
    )
    suspend fun pageMessages(sessionId: String, limit: Int, offset: Int): List<MessageEntity>

    /** messages.list paged with a role filter. */
    @Query(
        "SELECT * FROM messages WHERE session_id = :sessionId AND role IN (:roles) " +
            "ORDER BY sort_order ASC LIMIT :limit OFFSET :offset",
    )
    suspend fun pageMessagesRoles(sessionId: String, roles: List<String>, limit: Int, offset: Int): List<MessageEntity>

    @Query("SELECT COUNT(*) FROM messages WHERE session_id = :sessionId")
    suspend fun countMessagesAll(sessionId: String): Int

    @Query(
        "SELECT COUNT(*) FROM messages WHERE session_id = :sessionId AND role IN (:roles)",
    )
    suspend fun countMessagesRoles(sessionId: String, roles: List<String>): Int

    /**
     * sessions.usage rows: only (id, created_at, token_usage) of assistant
     * rows — parts_json (the multi-KB blob) never leaves SQLite.
     */
    @Query(
        "SELECT id, created_at, token_usage FROM messages " +
            "WHERE session_id = :sessionId AND role = 'assistant' AND token_usage IS NOT NULL " +
            "ORDER BY sort_order ASC",
    )
    suspend fun usageRows(sessionId: String): List<UsageRow>

    @Query("SELECT COUNT(*) FROM messages")
    suspend fun totalMessageCount(): Int

    @Query("SELECT token_usage FROM messages WHERE session_id = :sessionId AND token_usage IS NOT NULL")
    suspend fun tokenUsages(sessionId: String): List<String>

    /** Fetch all token usage records joined with session model_id for aggregation. */
    @Query("""
        SELECT s.model_id AS modelId, m.token_usage AS tokenUsage, m.created_at AS createdAt, m.session_id AS sessionId
        FROM messages m JOIN sessions s ON m.session_id = s.id
        WHERE m.token_usage IS NOT NULL
    """)
    suspend fun allUsageRecords(): List<UsageRecord>

    // Last message preview for session list
    @Query("""
        SELECT parts_json FROM messages
        WHERE session_id = :sessionId
        ORDER BY sort_order DESC LIMIT 1
    """)
    suspend fun lastMessageParts(sessionId: String): String?

    /**
     * [T-android-session-paused-badge-hardkill] The last message (role +
     * parts_json) of every session, in one query — used at launch to derive
     * which sessions were left interrupted, so the PAUSED badge survives a hard
     * process death (where the lifecycle-callback push never runs). Picks the row
     * with the max sort_order per session via a correlated subquery, mirroring
     * iOS ChatStore.interruptedSessionIds().
     */
    @Query("""
        SELECT m.session_id AS session_id, m.role AS role, m.parts_json AS parts_json
        FROM messages m
        WHERE m.sort_order = (
            SELECT MAX(m2.sort_order) FROM messages m2 WHERE m2.session_id = m.session_id
        )
    """)
    suspend fun lastMessageTailPerSession(): List<SessionTailRow>

    // Session: memory_enabled
    @Query("UPDATE sessions SET memory_enabled = :enabled, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateMemoryEnabled(id: String, enabled: Int, updatedAt: Long = System.currentTimeMillis())

    // Session: thinking_override (T239) — null clears the explicit choice and
    // falls back to the current model/group default; non-null is a
    // ThinkingLevel.name string ("OFF"/"LOW"/"MEDIUM"/"HIGH"/"MAX").
    @Query("UPDATE sessions SET thinking_override = :value, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateThinkingOverride(id: String, value: String?, updatedAt: Long = System.currentTimeMillis())

    // [T-scoped-agent-toggles] Per-session Auto Mode / Subagents overrides.
    // 1 = on for THIS session, 0 = off, null = unset (legacy global fallback).
    @Query("UPDATE sessions SET auto_mode_enabled = :value, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateAutoModeEnabled(id: String, value: Int?, updatedAt: Long = System.currentTimeMillis())

    // [T-auto-mode-resume] Durable armed state + counters (wishlist №10):
    // written at arm/disarm/turn boundaries; read at session open.
    @Query("UPDATE sessions SET auto_mode_armed = :armed, auto_mode_state = :state, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateAutoModeRun(id: String, armed: Int, state: String?, updatedAt: Long = System.currentTimeMillis())

    @Query("UPDATE sessions SET subagents_enabled = :value, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateSubagentsEnabled(id: String, value: Int?, updatedAt: Long = System.currentTimeMillis())

    // Session: pinned_at
    @Query("UPDATE sessions SET pinned_at = :pinnedAt, updated_at = :updatedAt WHERE id = :id")
    suspend fun updatePinnedAt(id: String, pinnedAt: Long?, updatedAt: Long = System.currentTimeMillis())

    // Session: source
    @Query("UPDATE sessions SET source = :source WHERE id = :id")
    suspend fun updateSource(id: String, source: String?)

    // Messages: increment stream_interrupt_count
    @Query("UPDATE messages SET stream_interrupt_count = stream_interrupt_count + 1, updated_at = :updatedAt WHERE id = :id")
    suspend fun incrementStreamInterruptCount(id: String, updatedAt: Long = System.currentTimeMillis())

    // Messages: rewrite a single row's parts_json in place. Mirrors iOS
    // ChatStore.updateMessageParts. Used by rerunFromToolBlock's block-
    // boundary cut: deleteMessagesAfter drops whole rows after the boundary,
    // but the kept assistant row itself needs its parts trimmed to before the
    // target tool_use — that's an UPDATE of an existing row, not a delete.
    @Query("UPDATE messages SET parts_json = :partsJson, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateMessageParts(id: String, partsJson: String, updatedAt: Long = System.currentTimeMillis())

    // [B29-engine-usage] The engine's incremental row is born before usage
    // exists; the turn end writes the accounting onto it directly (that row
    // bypasses persistAssistantTurn, which is where legacy rows get theirs).
    @Query("UPDATE messages SET token_usage = :tokenUsage, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateMessageTokenUsage(
        id: String,
        tokenUsage: String?,
        updatedAt: Long = System.currentTimeMillis(),
    )

    // [T-edit-keeps-date] Rewrite parts_json WITHOUT touching updated_at.
    // The chat UI renders an assistant row's finish time from updated_at
    // (see toChatMessages' finishedAtMs), so the legacy single update that
    // stamped `now` moved the message's displayed date on every EDIT —
    // the user edits text, the bubble's clock jumps to edit-time. Edit
    // paths rewrite history CONTENT, not history TIME: keep the original
    // finish stamp. Durability is unaffected: the row id and updated_at
    // semantics for durability backfills stay as-is.
    @Query("UPDATE messages SET parts_json = :partsJson WHERE id = :id")
    suspend fun updateMessagePartsPreserveStamp(id: String, partsJson: String)

    // [T-error-persist-android] Write/clear the terminal error sticker on a
    // specific message row by id. Used when the persisted DB id is known
    // (clear-on-retry via sourceDbIds).
    @Query("UPDATE messages SET error_info = :errorInfo WHERE id = :messageId")
    suspend fun updateMessageErrorInfo(messageId: String, errorInfo: String?)

    /**
     * [T-error-persist-android] Stamp the error sticker onto the LAST assistant
     * row of a session (max sort_order among role='assistant'). The agent loop
     * persists each turn with a fresh random row id while the in-memory UI
     * bubble keeps its own id, so setInlineError() can't address the row by the
     * in-memory ChatMessage id. Targeting "last assistant row" matches both iOS
     * (which attaches the error to `messages.last(where role==.assistant)`) and
     * the load-side merge that folds consecutive assistant rows keeping the last
     * row's identity. No-op when the session has no assistant row yet (e.g. a
     * first-turn failure before any turn persisted).
     */
    @Query("""
        UPDATE messages SET error_info = :errorInfo
        WHERE id = (
            SELECT id FROM messages
            WHERE session_id = :sessionId AND role = 'assistant'
            ORDER BY sort_order DESC LIMIT 1
        )
    """)
    suspend fun updateLastAssistantError(sessionId: String, errorInfo: String?)

    // Pinned sessions first, then by updated_at.
    // [T-agent-graph-showcase-hide] Worker AND showcase sessions are hidden: a
    // run now surfaces as a live card inside the chat that started it (see
    // AgentRunProgressCard), so a separate showcase chat in the list is just
    // noise the user did not create. The showcase session still exists (kept for
    // its transcript, reachable via the card), it is only excluded from the list.
    @Query(
        "SELECT * FROM sessions WHERE agent_run_id IS NULL " +
            "ORDER BY CASE WHEN pinned_at IS NOT NULL THEN 0 ELSE 1 END, pinned_at DESC, updated_at DESC"
    )
    fun observeSessionsSorted(): Flow<List<ChatSessionEntity>>

    // Compact markers — session-scoped archival summaries. "Append-only": rows
    // are never updated, only inserted and (on session delete) cascade-removed.
    // Lookups prefer id-first columns over the legacy sort-order columns.

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCompactMarker(marker: CompactMarkerEntity)

    /**
     * Replace a marker by id. Used by Phase 2.5 self-heal: when the
     * createdAt fallback resolves an anchor for an orphaned marker, we
     * rewrite that marker in place — same id/summary/createdAt, swapped
     * lcmId + version=2 + cleared legacy fields. Mirrors iOS
     * `ChatStore.updateCompactMarker` (used by `rewriteMarkerForHeal`).
     */
    @androidx.room.Update
    suspend fun updateCompactMarker(marker: CompactMarkerEntity)

    @Query("SELECT * FROM compact_markers WHERE session_id = :sessionId ORDER BY created_at DESC LIMIT 1")
    suspend fun latestCompactMarker(sessionId: String): CompactMarkerEntity?

    @Query("SELECT * FROM compact_markers WHERE session_id = :sessionId ORDER BY created_at ASC")
    suspend fun listCompactMarkers(sessionId: String): List<CompactMarkerEntity>

    @Query("DELETE FROM compact_markers WHERE session_id = :sessionId")
    suspend fun deleteCompactMarkers(sessionId: String)

    /** Delete a single compact marker by id (for revert-compact). */
    @Query("DELETE FROM compact_markers WHERE id = :id")
    suspend fun deleteCompactMarker(id: String): Int

    // ─── T188: minis-sessions-cli backing queries ─────────────────────────────

    /**
     * Run a fully-built sessions meta query. The caller (ChatRepository.
     * querySessionsMeta) composes the WHERE/IN/keyword fragments because
     * @Query templates can't express variable-length IN lists or N-keyword
     * ANDs over `parts_json LIKE`. SELECT shape must produce columns matching
     * [SessionMetaRow].
     */
    @RawQuery
    suspend fun runSessionsMetaQuery(query: SupportSQLiteQuery): List<SessionMetaRow>

    /**
     * Same dynamic-SQL pattern as [runSessionsMetaQuery] but for the messages
     * table. Backs `minis-sessions-cli search`. SELECT must produce columns
     * matching [MessageSearchRow].
     */
    @RawQuery
    suspend fun runMessageSearchQuery(query: SupportSQLiteQuery): List<MessageSearchRow>

    /**
     * Paginated message page for `minis-sessions-cli messages --offset --limit`.
     * Sorted by `sort_order ASC` (stable insertion order) with `created_at ASC`
     * as a tie-breaker for messages inserted in the same millisecond.
     */
    @Query("""
        SELECT * FROM messages
        WHERE session_id = :sessionId
        ORDER BY sort_order ASC, created_at ASC
        LIMIT :limit OFFSET :offset
    """)
    suspend fun loadMessagesPage(sessionId: String, offset: Int, limit: Int): List<MessageEntity>

    /** Used by `minis-sessions-cli messages` to surface the total count
     *  alongside the paginated slice so callers can compute `hasMore`. */
    @Query("SELECT COUNT(*) FROM messages WHERE session_id = :sessionId")
    suspend fun messageCountForSession(sessionId: String): Int

    companion object {
        /**
         * [T-board-panel] A constant rather than a string inside the
         * annotation, so the test can run the very query the app runs
         * instead of a copy that can drift away from the real thing.
         */
        const val SQL_SHOWCASE_FOR_RUNS =
            "SELECT agent_run_id AS runId, id AS sessionId FROM sessions " +
                "WHERE agent_run_id IN (:runIds) AND is_agent_showcase = 1 " +
                "ORDER BY created_at DESC"
        const val SQL_SHOWCASE_FOR_RUN =
            "SELECT id FROM sessions WHERE agent_run_id = :runId " +
                "AND is_agent_showcase = 1 ORDER BY created_at DESC LIMIT 1"

        /**
         * [W2-47] Session search: title hit OR any message hit. EXISTS keeps
         * the result set identical to the old DISTINCT/LEFT JOIN while
         * avoiding one joined row per message and the DISTINCT sort over
         * session columns (parts_json can be 500 KB per row).
         */
        const val SQL_SEARCH_SESSIONS =
            "SELECT s.* FROM sessions s " +
                "WHERE s.title LIKE :pattern OR EXISTS (" +
                "SELECT 1 FROM messages m WHERE m.session_id = s.id " +
                "AND m.parts_json LIKE :pattern) " +
                "ORDER BY s.updated_at DESC"
    }
}

/**
 * [T-board-panel] One showcase session and the run it belongs to.
 *
 * The run id is nullable because a session may have none, and the panel
 * only reads the rows whose run id it asked for.
 */
data class ShowcaseSessionRow(
    val runId: String?,
    val sessionId: String,
)
