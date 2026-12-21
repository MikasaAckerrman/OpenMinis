package com.openminis.app.data.db

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import com.openminis.app.util.SafeDir
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-04] Room migration tests against the exported + historical schema JSON.
 *
 * Runs on the JVM through Robolectric (no device, no APK). Every adjacent
 * migration is validated together with the full 1->19 and 1->7 chains, and the
 * full-chain tests pin row preservation across the upgrade.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class DatabaseMigrationTest {

    @get:Rule
    val appHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @get:Rule
    val providerHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        ProviderDatabase::class.java,
    )

    private companion object {
        const val APP_VERSION = 19
        const val PROVIDER_VERSION = 7
        val LEGACY_NO_INDEX_VERSIONS = listOf(4, 5)
    }

    private val appMigrations = arrayOf(
        AppDatabase.MIGRATION_1_2,
        AppDatabase.MIGRATION_2_3,
        AppDatabase.MIGRATION_3_4,
        AppDatabase.MIGRATION_4_5,
        AppDatabase.MIGRATION_5_6,
        AppDatabase.MIGRATION_6_7,
        AppDatabase.MIGRATION_7_8,
        AppDatabase.MIGRATION_8_9,
        AppDatabase.MIGRATION_9_10,
        AppDatabase.MIGRATION_10_11,
        AppDatabase.MIGRATION_11_12,
        AppDatabase.MIGRATION_12_13,
        AppDatabase.MIGRATION_13_14,
        AppDatabase.MIGRATION_14_15,
        AppDatabase.MIGRATION_15_16,
        AppDatabase.MIGRATION_16_17,
        AppDatabase.MIGRATION_17_18,
        AppDatabase.MIGRATION_18_19,
    )

    private val providerMigrations = arrayOf(
        ProviderDatabase.MIGRATION_1_2,
        ProviderDatabase.MIGRATION_2_3,
        ProviderDatabase.MIGRATION_3_4,
        ProviderDatabase.MIGRATION_4_5,
        ProviderDatabase.MIGRATION_5_6,
        ProviderDatabase.MIGRATION_6_7,
    )

    @Test
    fun `app database migrates every adjacent version`() {
        for (version in 1 until APP_VERSION) {
            val name = "app-step-$version-${version + 1}.db"
            val migration = appMigrations.single { it.startVersion == version }
            assertEquals(version + 1, migration.endVersion)
            appHelper.createDatabase(name, version).close()
            val migrated = appHelper.runMigrationsAndValidate(
                name,
                version + 1,
                true,
                migration,
            )
            migrated.close()
        }
    }

    @Test
    fun `app database migrates 1 to 19 and preserves rows`() {
        val name = "app-full-1-19.db"
        appHelper.createDatabase(name, 1).apply {
            execSQL(
                "INSERT INTO sessions (id, title, model_id, created_at, updated_at, category) " +
                    "VALUES ('s1', 'title', 'model', 10, 20, 'cat')",
            )
            execSQL(
                "INSERT INTO messages (id, session_id, role, parts_json, created_at, " +
                    "token_usage, sort_order) VALUES ('m1', 's1', 'user', '[]', 30, '{}', 0)",
            )
            close()
        }

        val migrated = appHelper.runMigrationsAndValidate(
            name,
            APP_VERSION,
            true,
            *appMigrations,
        )
        migrated.query("SELECT title, model_id, memory_enabled, edit_count FROM sessions " +
            "WHERE id = 's1'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("title", cursor.getString(0))
            assertEquals("model", cursor.getString(1))
            assertEquals(1, cursor.getInt(2))
            assertEquals(0, cursor.getInt(3))
        }
        migrated.query("SELECT role, parts_json, stream_interrupt_count, error_info " +
            "FROM messages WHERE id = 'm1'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("user", cursor.getString(0))
            assertEquals("[]", cursor.getString(1))
            assertEquals(0, cursor.getInt(2))
            assertTrue(cursor.isNull(3))
        }
        migrated.close()
    }

    @Test
    fun `app migration 17 to 18 adds content profile index and preserves rows`() {
        val name = "app-17-18.db"
        appHelper.createDatabase(name, 17).apply {
            execSQL(
                "INSERT INTO sessions (id, title, model_id, created_at, updated_at, category, " +
                    "memory_enabled, edit_count, is_agent_showcase) " +
                    "VALUES ('s-profile', 'title', 'model', 10, 20, 'cat', 1, 0, 0)",
            )
            execSQL(
                "INSERT INTO messages (id, session_id, role, parts_json, created_at, " +
                    "token_usage, sort_order, reasoning_content, stream_interrupt_count) VALUES " +
                    "('m-profile', 's-profile', 'assistant', '[{\"type\":\"text\",\"value\":\"hi\"}]', " +
                    "30, '{}', 0, 'think', 0)",
            )
            close()
        }

        val migrated = appHelper.runMigrationsAndValidate(
            name,
            18,
            true,
            AppDatabase.MIGRATION_17_18,
        )
        migrated.query(
            "SELECT name FROM sqlite_master WHERE type = 'index' " +
                "AND tbl_name = 'messages' AND name = 'index_messages_content_profile'",
        ).use { cursor ->
            assertTrue("content profile index must exist", cursor.moveToFirst())
        }
        migrated.query("SELECT role, parts_json, reasoning_content FROM messages WHERE id = 'm-profile'")
            .use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("assistant", cursor.getString(0))
                assertTrue(cursor.getString(1).contains("hi"))
                assertEquals("think", cursor.getString(2))
            }
        migrated.close()
    }

    @Test
    fun `app migration 18 to 19 adds usage attempts table and preserves rows`() {
        val name = "app-18-19.db"
        appHelper.createDatabase(name, 18).apply {
            execSQL(
                "INSERT INTO sessions (id, title, model_id, created_at, updated_at, category, " +
                    "memory_enabled, edit_count, is_agent_showcase, auto_mode_armed) " +
                    "VALUES ('s-attempt', 'title', 'model', 10, 20, 'cat', 1, 0, 0, 0)",
            )
            execSQL(
                "INSERT INTO messages (id, session_id, role, parts_json, created_at, " +
                    "token_usage, sort_order, reasoning_content, stream_interrupt_count) VALUES " +
                    "('m-attempt', 's-attempt', 'assistant', '[{\"type\":\"text\",\"value\":\"hi\"}]', " +
                    "30, '{}', 0, 'think', 0)",
            )
            close()
        }
        val migrated = appHelper.runMigrationsAndValidate(
            name,
            APP_VERSION,
            true,
            AppDatabase.MIGRATION_18_19,
        )
        migrated.execSQL(
            "INSERT INTO usage_attempts (id, session_id, turn_id, message_id, " +
                "provider_instance_id, model_id, kind, attempt, outcome, input_tokens, " +
                "output_tokens, cache_read_tokens, cache_write_tokens, reasoning_tokens, " +
                "latest_context_tokens, ttft_ms, duration_ms, retry_reason, error_code, " +
                "error_message, raw_flags, source, created_at) VALUES " +
                "('u1', 's-attempt', 't1', 'm-attempt', 'inst', 'model', 'main', 1, 'success', " +
                "60, 10, 40, 5, 7, 105, 120, 500, NULL, NULL, NULL, 'usage-reported', " +
                "'provider', 100)",
        )
        migrated.query(
            "SELECT input_tokens, cache_read_tokens, reasoning_tokens, latest_context_tokens " +
                "FROM usage_attempts WHERE id = 'u1'",
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(60, cursor.getInt(0))
            assertEquals(40, cursor.getInt(1))
            assertEquals(7, cursor.getInt(2))
            assertEquals(105, cursor.getInt(3))
        }
        migrated.query("SELECT role, token_usage FROM messages WHERE id = 'm-attempt'")
            .use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("assistant", cursor.getString(0))
                assertEquals("{}", cursor.getString(1))
            }
        migrated.close()
    }

    @Test
    fun `Room open with storage helper snapshots v17 and migrates under guard`() {
        val name = "app-storage-open-${System.nanoTime()}.db"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            appHelper.createDatabase(name, 17).close()
            val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
                .openHelperFactory(StorageOpenHelperFactory())
                .addMigrations(*appMigrations)
                .allowMainThreadQueries()
                .build()
            try {
                val support = db.openHelper.writableDatabase
                support.query("PRAGMA user_version").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals(APP_VERSION, c.getInt(0))
                }
                support.query(
                    "SELECT name FROM sqlite_master WHERE type='index' " +
                        "AND name='index_messages_content_profile'",
                ).use { c -> assertTrue(c.moveToFirst()) }
            } finally {
                db.close()
            }
            val file = context.getDatabasePath(name)
            val backup = File(file.parentFile, "$name.v17.bak")
            assertTrue("pre-migration backup must exist", backup.exists())
            assertEquals(StorageChecksum.sha256(backup), File(backup.path + ".sha256").readText())
            val backupDb = SQLiteDatabase.openDatabase(backup.path, null, SQLiteDatabase.OPEN_READONLY)
            try {
                assertEquals(17, backupDb.version)
            } finally {
                backupDb.close()
            }
            val lock = MigrationFileLock(File(file.parentFile, "${file.name}.migration.lock"))
            assertTrue("migration lock must be released after open", lock.tryAcquire())
            lock.release()
        } finally {
            context.deleteDatabase(name)
            val parent = context.getDatabasePath(name).parentFile
            if (parent != null) {
                SafeDir.listFiles(parent) { it.name.startsWith("$name") }?.forEach { it.delete() }
            }
        }
    }

    @Test
    fun `provider database migrates every adjacent version`() {
        for (version in 1 until PROVIDER_VERSION) {
            val name = "provider-step-$version-${version + 1}.db"
            val migration = providerMigrations.single { it.startVersion == version }
            assertEquals(version + 1, migration.endVersion)
            providerHelper.createDatabase(name, version).close()
            val migrated: SupportSQLiteDatabase = providerHelper.runMigrationsAndValidate(
                name,
                version + 1,
                true,
                migration,
            )
            migrated.close()
        }
    }

    @Test
    fun `provider database migrates 1 to 7 and preserves rows`() {
        val name = "provider-full-1-7.db"
        providerHelper.createDatabase(name, 1).apply {
            execSQL(
                "INSERT INTO provider_instances (id, label, provider_type, credential_type, " +
                    "custom_base_url, append_v1_suffix, use_responses_api, custom_user_agent, " +
                    "is_enabled, sort_order, created_at) VALUES " +
                    "('p1', 'Label', 'openai', 'apiKey', NULL, 1, 0, NULL, 1, 0, 40)",
            )
            close()
        }

        val migrated = providerHelper.runMigrationsAndValidate(
            name,
            PROVIDER_VERSION,
            true,
            *providerMigrations,
        )
        migrated.query("SELECT label, azure_mode, image_endpoint_mode, folder " +
            "FROM provider_instances WHERE id = 'p1'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("Label", cursor.getString(0))
            assertEquals(0, cursor.getInt(1))
            assertTrue(cursor.isNull(2))
            assertTrue(cursor.isNull(3))
        }
        migrated.close()
    }

    private fun dropAgentGraphIndices(name: String) {
        val dbPath = InstrumentationRegistry.getInstrumentation()
            .targetContext.getDatabasePath(name).path
        val raw = SQLiteDatabase.openDatabase(
            dbPath,
            null,
            SQLiteDatabase.OPEN_READWRITE,
        )
        raw.execSQL("DROP INDEX IF EXISTS `idx_agent_graphs_name`")
        raw.execSQL("DROP INDEX IF EXISTS `idx_agent_graphs_updated`")
        raw.close()
    }

    private fun assertAgentGraphIndices(migrated: SupportSQLiteDatabase) {
        migrated.query(
            "SELECT name FROM sqlite_master WHERE type = 'index' " +
                "AND tbl_name = 'agent_graphs' AND name NOT LIKE 'sqlite_%' ORDER BY name",
        ).use { cursor ->
            val names = buildList {
                while (cursor.moveToNext()) {
                    add(cursor.getString(0))
                }
            }
            assertEquals(
                listOf("idx_agent_graphs_name", "idx_agent_graphs_updated"),
                names,
            )
        }
    }

    @Test
    fun `provider migration 6 to 7 repairs legacy fresh v6 without indices`() {
        val name = "provider-legacy-v6.db"
        providerHelper.createDatabase(name, 6).close()
        dropAgentGraphIndices(name)

        val migrated = providerHelper.runMigrationsAndValidate(
            name,
            PROVIDER_VERSION,
            true,
            ProviderDatabase.MIGRATION_6_7,
        )
        assertAgentGraphIndices(migrated)
        migrated.close()
    }

    @Test
    fun `provider legacy fresh v4 and v5 without indices migrate to 7`() {
        for (version in LEGACY_NO_INDEX_VERSIONS) {
            val name = "provider-legacy-v$version.db"
            providerHelper.createDatabase(name, version).close()
            dropAgentGraphIndices(name)
            val migrations = providerMigrations
                .filter { it.startVersion >= version }
                .toTypedArray()
            assertEquals(PROVIDER_VERSION - version, migrations.size)

            val migrated = providerHelper.runMigrationsAndValidate(
                name,
                PROVIDER_VERSION,
                true,
                *migrations,
            )
            assertAgentGraphIndices(migrated)
            migrated.close()
        }
    }
}
