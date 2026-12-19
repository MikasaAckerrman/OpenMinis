package com.openminis.app.data.db

import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * [P-33 / ZC-PP-023] Explicit SQLite durability pragmas for every local
 * database (Room `minis.db` / `provider.db` and the MCP `SQLiteOpenHelper`).
 *
 * The old code relied on framework/Room defaults: WAL and the busy timeout
 * were never set explicitly, so a second connection could fail immediately
 * with SQLITE_BUSY and crash paths raced writers. Every database now opens
 * with WAL, a bounded 5-second busy timeout and synchronous=NORMAL (the
 * SQLite-recommended WAL pairing: durable transactions without an fsync per
 * commit). The timeout is deliberately bounded — migrations never wait for
 * an hour on a lock.
 */
object StoragePragmas {

    const val JOURNAL_MODE = "WAL"
    const val BUSY_TIMEOUT_MS = 5_000
    const val SYNCHRONOUS = "NORMAL"

    const val SQL_JOURNAL_MODE = "PRAGMA journal_mode = WAL"
    const val SQL_BUSY_TIMEOUT = "PRAGMA busy_timeout = 5000"
    const val SQL_SYNCHRONOUS = "PRAGMA synchronous = NORMAL"

    /** Apply to a Room / SupportSQLiteDatabase connection. */
    fun apply(db: SupportSQLiteDatabase) {
        // journal_mode returns a row; query() guarantees it is stepped.
        db.query(SQL_JOURNAL_MODE).use { it.moveToFirst() }
        db.query(SQL_BUSY_TIMEOUT).use { it.moveToFirst() }
        db.execSQL(SQL_SYNCHRONOUS)
    }

    /** Apply to a framework SQLiteDatabase (MCP session overrides helper). */
    fun apply(db: SQLiteDatabase) {
        db.rawQuery(SQL_JOURNAL_MODE, null).use { it.moveToFirst() }
        db.rawQuery(SQL_BUSY_TIMEOUT, null).use { it.moveToFirst() }
        db.execSQL(SQL_SYNCHRONOUS)
    }
}
