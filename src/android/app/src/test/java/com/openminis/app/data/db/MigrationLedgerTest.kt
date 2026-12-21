package com.openminis.app.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P-33 / ZC-PP-025] Immutable migration checksums.
 *
 * Every adjacent migration is executed against a recording proxy that accepts
 * `execSQL` calls (all Room migrations use only that method), its executed SQL
 * is normalized and SHA-256 hashed, and the digest is compared with the
 * pinned ledger in [MigrationLedger]. Editing a historical migration changes
 * its digest and fails this test; a tampered migration is rejected.
 */
class MigrationLedgerTest {

    private fun capture(migration: Migration): List<String> {
        val executed = ArrayList<String>()
        val db = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "execSQL" -> {
                    val sql = args[0] as String
                    @Suppress("UNCHECKED_CAST")
                    val bind = args.getOrNull(1) as? Array<Any?>
                    if (bind != null && bind.isNotEmpty()) {
                        executed.add(sql + " | " + bind.joinToString(","))
                    } else {
                        executed.add(sql)
                    }
                    null
                }
                "toString" -> "RecordingSupportSQLiteDatabase"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            }
        } as SupportSQLiteDatabase
        migration.migrate(db)
        return executed
    }

    private val appMigrations: List<Migration> = listOf(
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

    private val providerMigrations: List<Migration> = listOf(
        ProviderDatabase.MIGRATION_1_2,
        ProviderDatabase.MIGRATION_2_3,
        ProviderDatabase.MIGRATION_3_4,
        ProviderDatabase.MIGRATION_4_5,
        ProviderDatabase.MIGRATION_5_6,
        ProviderDatabase.MIGRATION_6_7,
    )

    private fun actualMap(migrations: List<Migration>): Map<Int, List<String>> =
        migrations.associate { it.startVersion to capture(it) }

    @Test
    fun `migration checksum ledger matches current migration SQL`() {
        val app = MigrationLedger.verify(MigrationLedger.APP_DATABASE, actualMap(appMigrations))
        val provider =
            MigrationLedger.verify(MigrationLedger.PROVIDER_DATABASE, actualMap(providerMigrations))
        assertTrue(
            "ledger mismatches: ${(app.mismatches + provider.mismatches).joinToString("; ")}",
            app.ok && provider.ok,
        )
    }

    @Test
    fun `changed historical migration SQL is detected by checksum`() {
        val actual = actualMap(appMigrations).toMutableMap()
        actual[1] = listOf("ALTER TABLE sessions ADD COLUMN tampered TEXT")
        val verification = MigrationLedger.verify(MigrationLedger.APP_DATABASE, actual)
        assertFalse(verification.ok)
        assertTrue(
            "expected 1->2 mismatch in ${verification.mismatches}",
            verification.mismatches.any { it.contains("AppDatabase 1->2") },
        )
    }

    @Test
    fun `missing and unexpected migrations are rejected`() {
        val actual = actualMap(appMigrations).toMutableMap()
        actual.remove(16)
        actual[99] = listOf("CREATE TABLE bogus (id TEXT)")
        val verification = MigrationLedger.verify(MigrationLedger.APP_DATABASE, actual)
        assertFalse(verification.ok)
        assertTrue(verification.mismatches.any { it.contains("16->17: missing") })
        assertTrue(verification.mismatches.any { it.contains("unexpected migration from v99") })
    }

    @Test
    fun `normalization collapses whitespace but keeps SQL tokens`() {
        val a = MigrationLedger.digest(listOf("CREATE TABLE t (id TEXT)", "ALTER TABLE t ADD COLUMN x TEXT"))
        val b = MigrationLedger.digest(listOf("  CREATE   TABLE\n t (id TEXT)  ", "\tALTER TABLE t\nADD COLUMN x TEXT"))
        val c = MigrationLedger.digest(listOf("CREATE TABLE t (id INTEGER)", "ALTER TABLE t ADD COLUMN x TEXT"))
        assertEquals(a, b)
        assertFalse(a == c)
    }

    @Test
    fun `provider ledger has all six migrations`() {
        assertEquals(6, MigrationLedger.entries(MigrationLedger.PROVIDER_DATABASE).size)
        assertEquals(18, MigrationLedger.entries(MigrationLedger.APP_DATABASE).size)
    }
}
