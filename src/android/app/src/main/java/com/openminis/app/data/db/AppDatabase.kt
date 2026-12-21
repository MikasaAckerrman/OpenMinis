package com.openminis.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

private const val APP_DB_VERSION = 19

@Database(
    entities = [
        ChatSessionEntity::class,
        MessageEntity::class,
        CompactMarkerEntity::class,
        WebAppShortcutEntity::class,
        DeletedMessageEntity::class,
        UsageAttemptEntity::class,
    ],
    version = APP_DB_VERSION,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun chatDao(): ChatDao
    abstract fun webAppShortcutDao(): WebAppShortcutDao
    abstract fun usageAttemptDao(): UsageAttemptDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN last_message TEXT")
                db.execSQL("ALTER TABLE sessions ADD COLUMN model_binding TEXT")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN reasoning_content TEXT")
            }
        }

        /**
         * compact_markers: add Phase-A id-first boundary columns. The legacy
         * sort_order columns stay for backfill; when both are present the
         * id-first fields win on lookup (see ChatDao.latestCompactMarker).
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE compact_markers ADD COLUMN first_kept_message_id TEXT")
                db.execSQL("ALTER TABLE compact_markers ADD COLUMN last_compacted_message_id TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_compact_markers_first_kept_message_id ON compact_markers(first_kept_message_id)")
            }
        }

        /**
         * T239: per-session thinking-mode override. Nullable so existing
         * sessions transparently keep "unset" semantics; only sessions where
         * the user explicitly chooses a level start storing a non-null value.
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN thinking_override TEXT")
            }
        }

        /**
         * T-pwa-1: pwa_shortcuts table backs the home-screen PWA pinning
         * flow. Pure additive migration — no existing entity is modified
         * and no data is rewritten.
         *
         * Superseded by MIGRATION_8_9 below (Pwa → WebApp rename); kept
         * here so users who already migrated from <=6 land on a
         * consistent state before the rename runs.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS pwa_shortcuts (
                        id TEXT NOT NULL PRIMARY KEY,
                        html_path TEXT NOT NULL,
                        path_scope TEXT NOT NULL,
                        scope_context TEXT,
                        title TEXT NOT NULL,
                        icon_ref TEXT NOT NULL,
                        icon_cache_path TEXT,
                        created_at INTEGER NOT NULL,
                        source_session_id TEXT
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * compact_markers: add `version` column for marker schema versioning.
         * Mirrors iOS Phase v2 — version=1 = legacy multi-field model,
         * version=2 = simplified id-only anchor model. Existing rows default
         * to 1 so legacy resolution code keeps running for them.
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE compact_markers ADD COLUMN version INTEGER NOT NULL DEFAULT 1")
            }
        }

        /**
         * Pwa → WebApp rename: copy every row from `pwa_shortcuts` into a
         * new `webapp_shortcuts` table with identical schema, then drop
         * the old table. Row contents (UUIDs, html paths, icon refs) are
         * preserved verbatim — only the table name changes — so existing
         * in-app shortcut lists keep showing the same entries.
         *
         * Note: pinned launcher icons created before this rename still
         * carry the old `ACTION_OPEN_PWA` intent action and will be dead
         * after the upgrade (manifest no longer registers it). The user
         * has to re-pin from inside the app. Per
         * `feedback_no_destructive_git` we do NOT silently delete data —
         * the DB row stays, only the launcher-side icon dies.
         */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS webapp_shortcuts (
                        id TEXT NOT NULL PRIMARY KEY,
                        html_path TEXT NOT NULL,
                        path_scope TEXT NOT NULL,
                        scope_context TEXT,
                        title TEXT NOT NULL,
                        icon_ref TEXT NOT NULL,
                        icon_cache_path TEXT,
                        created_at INTEGER NOT NULL,
                        source_session_id TEXT
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO webapp_shortcuts (
                        id, html_path, path_scope, scope_context, title,
                        icon_ref, icon_cache_path, created_at, source_session_id
                    )
                    SELECT
                        id, html_path, path_scope, scope_context, title,
                        icon_ref, icon_cache_path, created_at, source_session_id
                    FROM pwa_shortcuts
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE IF EXISTS pwa_shortcuts")
            }
        }

        /**
         * [T-error-persist-android] messages.error_info — persist the terminal
         * error sticker on an assistant turn so the inline error survives a
         * session reload (mirrors iOS messages.error_info). Pure additive,
         * nullable column; existing rows read back NULL (= no error). No data
         * rewrite.
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN error_info TEXT")
            }
        }

        /**
         * [T-agent-graph-showcase] Group multi-agent worker sessions under a
         * single showcase session so a 8-node run adds ONE row to the chat list
         * instead of eight.
         *
         * Additive nullable columns plus one INTEGER DEFAULT 0: existing rows
         * read as "not part of any agent run", which is correct for every chat
         * that existed before this feature.
         */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN agent_run_id TEXT")
                db.execSQL("ALTER TABLE sessions ADD COLUMN agent_role TEXT")
                db.execSQL("ALTER TABLE sessions ADD COLUMN is_agent_showcase INTEGER NOT NULL DEFAULT 0")
                // The chat list filters on agent_run_id on every render, and the
                // child list looks up by it — worth an index even at small N.
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_sessions_agent_run ON sessions(agent_run_id)")
            }
        }

        /**
         * [T-no-destructive-retry] `deleted_messages` archive table. Retry/
         * edit/rerun now copy the tail they truncate into this table before
         * deleting from `messages`, so the earlier turns stay recoverable —
         * the fix for the HUD-session data loss where a retry anchored on an
         * old message wiped a week of work. Pure additive: no existing table
         * is touched, no row is rewritten.
         */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // [T-scoped-agent-toggles] Auto Mode / Subagents become
                // per-session columns. NULL = unset (legacy global fallback),
                // 1 = explicitly on for this session, 0 = explicitly off.
                db.execSQL("ALTER TABLE sessions ADD COLUMN auto_mode_enabled INTEGER")
                db.execSQL("ALTER TABLE sessions ADD COLUMN subagents_enabled INTEGER")
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // [T-auto-mode-resume] Wishlist №10: the ARMED state of an
                // auto-mode run becomes durable so a process death (OS kill,
                // crash, battery) no longer silently ends an autonomous run.
                // The discriminator is deliberate: a USER Stop disarms and
                // persists BEFORE the process can die, so
                // armed=true at next open can only mean the run was killed
                // out from under the user — exactly the case that deserves
                // an automatic resume. Non-armed (interactive) sessions keep
                // the manual Resume banner; autonomy is opt-in.
                // [T-migration-13-14-schema] CORRECTED after the vc70 crash
                // (logs 2026-09-29_13-20-43): the original SQL dropped
                // NOT NULL, and the entity lacked defaultValue="0" — Room's
                // post-migration validation found auto_mode_armed nullable
                // with a default the entity never declared and crashed the
                // very first open. Fresh 13→14 paths now produce exactly
                // what the entity expects: NOT NULL + DEFAULT 0.
                db.execSQL("ALTER TABLE sessions ADD COLUMN auto_mode_armed INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE sessions ADD COLUMN auto_mode_state TEXT")
            }
        }

        /**
         * [T-migration-14-15-repair] Repair pass for databases that ran the
         * BROKEN 13→14 (vc70 first build): SQLite added auto_mode_armed as
         * NULLABLE-with-default, which Room's schema validation rejects —
         * every open crashed (logs 2026-09-29_13-20-43). Nullability cannot
         * be ALTERed in place, so the sessions table is recreated with the
         * entity-exact schema and copied column-for-column. All rows are
         * preserved; auto_mode_armed coerces NULL→0 (it is volatile state
         * — losing it only means no auto-resume, never data loss).
         */
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS sessions_repair (" +
                        "id TEXT NOT NULL PRIMARY KEY, " +
                        "title TEXT, " +
                        "model_id TEXT NOT NULL, " +
                        "created_at INTEGER NOT NULL, " +
                        "updated_at INTEGER NOT NULL, " +
                        "category TEXT, " +
                        "last_message TEXT, " +
                        "model_binding TEXT, " +
                        "source TEXT, " +
                        "memory_enabled INTEGER NOT NULL, " +
                        "pinned_at INTEGER, " +
                        "edit_count INTEGER NOT NULL, " +
                        "thinking_override TEXT, " +
                        "agent_run_id TEXT, " +
                        "agent_role TEXT, " +
                        "is_agent_showcase INTEGER NOT NULL, " +
                        "auto_mode_enabled INTEGER, " +
                        "subagents_enabled INTEGER, " +
                        "auto_mode_armed INTEGER NOT NULL DEFAULT 0, " +
                        "auto_mode_state TEXT)",
                )
                db.execSQL(
                    "INSERT INTO sessions_repair (id, title, model_id, created_at, updated_at, category, " +
                        "last_message, model_binding, source, memory_enabled, pinned_at, edit_count, " +
                        "thinking_override, agent_run_id, agent_role, is_agent_showcase, auto_mode_enabled, " +
                        "subagents_enabled, auto_mode_armed, auto_mode_state) " +
                        "SELECT id, title, model_id, created_at, updated_at, category, last_message, " +
                        "model_binding, source, memory_enabled, pinned_at, edit_count, thinking_override, " +
                        "agent_run_id, agent_role, is_agent_showcase, auto_mode_enabled, subagents_enabled, " +
                        "COALESCE(auto_mode_armed, 0), auto_mode_state FROM sessions",
                )
                db.execSQL("DROP TABLE sessions")
                db.execSQL("ALTER TABLE sessions_repair RENAME TO sessions")
            }
        }

        /**
         * [W1-sessions-indices] Master-plan item 50: the session list re-emits
         * on every message write and sorts/filters unindexed; message usage
         * scans walked the whole table. Index names follow Room's generated
         * convention so the post-migration schema validation passes exactly.
         */
        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_sessions_updated_at` ON sessions (`updated_at`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_sessions_agent_run_id` ON sessions (`agent_run_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_role_created_at` ON messages (`role`, `created_at`)")
            }
        }

        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // [B-dedup-acceptor] Per-row acceptance marker: the promptIds
                // of queue entries drained into this message row, as a JSON
                // array. Nullable, no DEFAULT — mirrors the entity field
                // (String? = null) so Room's post-migration schema validation
                // passes, same shape as MIGRATION_2_3 (reasoning_content).
                // Existing rows were not built from the queue → stay NULL.
                db.execSQL("ALTER TABLE messages ADD COLUMN source_prompt_ids TEXT")
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS deleted_messages (
                        archive_id TEXT NOT NULL PRIMARY KEY,
                        message_id TEXT NOT NULL,
                        session_id TEXT NOT NULL,
                        role TEXT NOT NULL,
                        parts_json TEXT NOT NULL,
                        created_at INTEGER NOT NULL,
                        token_usage TEXT,
                        sort_order INTEGER NOT NULL,
                        reasoning_content TEXT,
                        stream_interrupt_count INTEGER NOT NULL DEFAULT 0,
                        updated_at INTEGER,
                        error_info TEXT,
                        deleted_at INTEGER NOT NULL,
                        archive_reason TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_deleted_messages_session_id_sort_order ON deleted_messages(session_id, sort_order)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_deleted_messages_message_id ON deleted_messages(message_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_deleted_messages_deleted_at ON deleted_messages(deleted_at)")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {            override fun migrate(db: SupportSQLiteDatabase) {
                // sessions: add iOS-parity columns
                db.execSQL("ALTER TABLE sessions ADD COLUMN source TEXT")
                db.execSQL("ALTER TABLE sessions ADD COLUMN memory_enabled INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE sessions ADD COLUMN pinned_at INTEGER")
                db.execSQL("ALTER TABLE sessions ADD COLUMN edit_count INTEGER NOT NULL DEFAULT 0")

                // messages: add iOS-parity columns
                db.execSQL("ALTER TABLE messages ADD COLUMN stream_interrupt_count INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN updated_at INTEGER")

                // compact_markers: new table mirroring iOS
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS compact_markers (
                        id TEXT NOT NULL PRIMARY KEY,
                        session_id TEXT NOT NULL,
                        summary TEXT NOT NULL,
                        first_kept_sort_order INTEGER NOT NULL,
                        compacted_count INTEGER NOT NULL,
                        created_at INTEGER NOT NULL,
                        ui_boundary_sort_order INTEGER,
                        boundary_message_id TEXT,
                        FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_compact_markers_session_id ON compact_markers(session_id)")
            }
        }

        /**
         * [P-33 / ZC-PP-024] Additive covering index for the contentProfile
         * "index" list reads (metadata columns ordered by sort_order). Pure
         * CREATE INDEX; existing rows/data untouched and ratchet-additive.
         */
        @Suppress("MagicNumber")
        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_messages_content_profile` " +
                        "ON `messages` (`session_id`, `sort_order`, `id`, `role`, " +
                        "`created_at`, `updated_at`)",
                )
            }
        }

        /**
         * [P-22 / ZC-PP-013] Append-only per-attempt usage/error ledger. Pure
         * additive table + indices; existing assistant rows keep their single
         * token_usage JSON untouched.
         */
        @Suppress("MagicNumber")
        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `usage_attempts` (" +
                        "`id` TEXT NOT NULL, " +
                        "`session_id` TEXT NOT NULL, " +
                        "`turn_id` TEXT, " +
                        "`message_id` TEXT, " +
                        "`provider_instance_id` TEXT, " +
                        "`model_id` TEXT NOT NULL, " +
                        "`kind` TEXT NOT NULL, " +
                        "`attempt` INTEGER NOT NULL, " +
                        "`outcome` TEXT NOT NULL, " +
                        "`input_tokens` INTEGER NOT NULL, " +
                        "`output_tokens` INTEGER NOT NULL, " +
                        "`cache_read_tokens` INTEGER NOT NULL, " +
                        "`cache_write_tokens` INTEGER NOT NULL, " +
                        "`reasoning_tokens` INTEGER, " +
                        "`latest_context_tokens` INTEGER NOT NULL, " +
                        "`ttft_ms` INTEGER, " +
                        "`duration_ms` INTEGER, " +
                        "`retry_reason` TEXT, " +
                        "`error_code` TEXT, " +
                        "`error_message` TEXT, " +
                        "`raw_flags` TEXT, " +
                        "`source` TEXT NOT NULL, " +
                        "`created_at` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`), " +
                        "FOREIGN KEY(`session_id`) REFERENCES `sessions`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_usage_attempts_session_created` " +
                        "ON `usage_attempts` (`session_id`, `created_at`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_usage_attempts_message_id` " +
                        "ON `usage_attempts` (`message_id`)",
                )
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: run {
                    Room.databaseBuilder(
                        context.applicationContext,
                        AppDatabase::class.java,
                        "minis.db"
                    )
                        .openHelperFactory(StorageOpenHelperFactory())
                        .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19)
                        .build()
                        .also { INSTANCE = it }
                }
            }
        }
    }
}
