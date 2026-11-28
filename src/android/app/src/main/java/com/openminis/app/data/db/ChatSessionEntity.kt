package com.openminis.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// [W1-sessions-indices] The session list re-queries on EVERY message write
// (InvalidationTracker) and sorts by updated_at; agent-mode screens filter
// on agent_run_id. Both were unindexed full scans — see master-plan item 50.
@Entity(
    tableName = "sessions",
    indices = [
        Index(value = ["updated_at"]),
        Index(value = ["agent_run_id"]),
    ],
)
data class ChatSessionEntity(
    @PrimaryKey val id: String,
    val title: String? = null,
    @ColumnInfo(name = "model_id") val modelId: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,        // milliseconds
    @ColumnInfo(name = "updated_at") val updatedAt: Long,        // milliseconds
    val category: String? = null,
    @ColumnInfo(name = "last_message") val lastMessage: String? = null,
    @ColumnInfo(name = "model_binding") val modelBinding: String? = null,
    // iOS parity fields:
    @ColumnInfo(name = "source") val source: String? = null,             // e.g. "shortcut", "share"
    @ColumnInfo(name = "memory_enabled") val memoryEnabled: Int = 1,     // 1=on, 0=off
    @ColumnInfo(name = "pinned_at") val pinnedAt: Long? = null,          // milliseconds, null=not pinned
    @ColumnInfo(name = "edit_count") val editCount: Int = 0,             // message edit counter
    // T239: per-session thinking-mode override. null = unset (use the
    // current model/group default — i.e. existing pre-T239 behaviour, which
    // is OFF on Android today). Non-null is one of ThinkingLevel.name
    // ("OFF"/"LOW"/"MEDIUM"/"HIGH"/"MAX") and represents an explicit user
    // choice that survives cold-start.
    @ColumnInfo(name = "thinking_override") val thinkingOverride: String? = null,

    /**
     * [T-scoped-agent-toggles] Per-session Auto Mode / Subagents overrides
     * (user request 24.09: "авто режим и мини агенты не работали во всех
     * сессиях при включении, а только в определенной сессии"). null = unset
     * → fall back to the legacy app-level AutoModePrefs/SubagentPrefs value
     * (pre-scoping behaviour, so existing installs change nothing until the
     * user toggles inside a session). 1 = explicitly ON for THIS session,
     * 0 = explicitly OFF — both distinct from unset and survive cold-start.
     */
    @ColumnInfo(name = "auto_mode_enabled") val autoModeEnabled: Int? = null,

    /**
     * [T-auto-mode-resume] Wishlist №10 — durable ARMED state. 1 = an
     * autonomous run was armed when the process last wrote this row; the
     * only path that leaves 1 behind at a session open is a process death
     * (a user Stop disarms first). Restored on load; auto-resume fires
     * only when the tail also looks interrupted.
     *
     * [T-migration-13-14-schema] defaultValue="0" is REQUIRED: the column
     * is added by ALTER TABLE ... NOT NULL DEFAULT 0 on live databases
     * (SQLite mandates a default for NOT NULL adds), and Room validates
     * the DB-side default against this annotation — missing it was the
     * "Migration didn't properly handle" crash of the first vc70 build.
     */
    @ColumnInfo(name = "auto_mode_armed", defaultValue = "0") val autoModeArmed: Int = 0,

    /** Counters snapshot JSON of the armed run: turns/tokens/failRetries. */
    @ColumnInfo(name = "auto_mode_state") val autoModeState: String? = null,
    @ColumnInfo(name = "subagents_enabled") val subagentsEnabled: Int? = null,

    /**
     * [T-agent-graph-showcase] Non-null when this session belongs to a
     * multi-agent run: the value is the run's taskId. The main chat list hides
     * these; the showcase session for that taskId links to them.
     *
     * Why a column and not a naming convention on `source`: `source` already
     * carries provenance ("shortcut", "share", "debug") and overloading it
     * would make "which run did this belong to" unanswerable in SQL.
     */
    @ColumnInfo(name = "agent_run_id") val agentRunId: String? = null,

    /**
     * The agent role that owns this session, e.g. "SENIOR_IMPLEMENTER". Lets the
     * child list show WHO each session is instead of a row of untitled chats.
     */
    @ColumnInfo(name = "agent_role") val agentRole: String? = null,

    /**
     * True (1) for the single showcase session of a run — the one the user reads.
     * It aggregates progress from the worker sessions and IS visible in the main
     * list, standing in for the whole run.
     */
    @ColumnInfo(name = "is_agent_showcase") val isAgentShowcase: Int = 0,
)
