package com.openminis.app.data.db

import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory

/**
 * [P-33 / ZC-PP-023] SupportSQLiteOpenHelper factory that applies
 * [StoragePragmas] before any table creation / migration and on every open,
 * and retries a transient SQLite lock/busy failure with bounded backoff.
 *
 * `onConfigure` runs before Room's `onCreate` / `onUpgrade` callback, so
 * `busy_timeout` and WAL are already in effect while historical migrations
 * execute. A failed open helper is closed and recreated on retry, ensuring a
 * rolled-back migration is re-run cleanly rather than retried half-way
 * inside the same transaction.
 */
class StorageOpenHelperFactory(
    private val delegate: SupportSQLiteOpenHelper.Factory = FrameworkSQLiteOpenHelperFactory(),
) : SupportSQLiteOpenHelper.Factory {

    override fun create(
        configuration: SupportSQLiteOpenHelper.Configuration,
    ): SupportSQLiteOpenHelper {
        val wrapped = SupportSQLiteOpenHelper.Configuration(
            configuration.context,
            configuration.name,
            StorageOpenHelperCallback(configuration.callback),
            configuration.useNoBackupDirectory,
            configuration.allowDataLossOnRecovery,
        )
        return RetryingOpenHelper(delegate, wrapped)
    }
}

/** Applies storage pragmas before and after the delegate's lifecycle hooks. */
private class StorageOpenHelperCallback(
    private val delegate: SupportSQLiteOpenHelper.Callback,
) : SupportSQLiteOpenHelper.Callback(delegate.version) {

    override fun onConfigure(db: SupportSQLiteDatabase) {
        StoragePragmas.apply(db)
        delegate.onConfigure(db)
    }

    override fun onCreate(db: SupportSQLiteDatabase) = delegate.onCreate(db)

    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        delegate.onUpgrade(db, oldVersion, newVersion)

    override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
        delegate.onDowngrade(db, oldVersion, newVersion)

    override fun onOpen(db: SupportSQLiteDatabase) {
        delegate.onOpen(db)
        StoragePragmas.apply(db)
    }

    override fun onCorruption(db: SupportSQLiteDatabase) = delegate.onCorruption(db)
}

/** Recreates the underlying helper on retry so Room rolls back and retries. */
private class RetryingOpenHelper(
    private val factory: SupportSQLiteOpenHelper.Factory,
    private val configuration: SupportSQLiteOpenHelper.Configuration,
) : SupportSQLiteOpenHelper {

    private var delegate: SupportSQLiteOpenHelper? = null
    private var walPreference: Boolean? = null

    override val databaseName: String
        get() = configuration.name ?: ""

    @Synchronized
    override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
        walPreference = enabled
        delegate?.setWriteAheadLoggingEnabled(enabled)
    }

    // The migration guard wraps the WHOLE retry sequence: the cross-process
    // lock is held from before the delegate opens until SQLiteOpenHelper's
    // onUpgrade/onOpen completes (or fails), never released between pre-check
    // and Room's lazy open. @Synchronized also serializes delegate/reset/close.
    @get:Synchronized
    override val writableDatabase: SupportSQLiteDatabase
        get() = StorageMigrationSafety.withOpenGuard(
            context = configuration.context,
            dbName = configuration.name,
            targetVersion = configuration.callback.version,
        ) {
            StorageRetryPolicy.run(
                onRetry = { _, _ -> resetDelegateLocked() },
                block = { ensureDelegateLocked().writableDatabase },
            )
        }

    @get:Synchronized
    override val readableDatabase: SupportSQLiteDatabase
        get() = StorageMigrationSafety.withOpenGuard(
            context = configuration.context,
            dbName = configuration.name,
            targetVersion = configuration.callback.version,
        ) {
            StorageRetryPolicy.run(
                onRetry = { _, _ -> resetDelegateLocked() },
                block = { ensureDelegateLocked().readableDatabase },
            )
        }

    @Synchronized
    override fun close() {
        val current = delegate
        delegate = null
        if (current != null) closeQuietly(current)
    }

    private fun ensureDelegateLocked(): SupportSQLiteOpenHelper {
        val current = delegate
        if (current != null) return current
        val created = factory.create(configuration)
        walPreference?.let { created.setWriteAheadLoggingEnabled(it) }
        delegate = created
        return created
    }

    private fun resetDelegateLocked() {
        val current = delegate
        delegate = null
        if (current != null) closeQuietly(current)
    }

    private fun closeQuietly(helper: SupportSQLiteOpenHelper) {
        try {
            helper.close()
        } catch (e: IllegalStateException) {
            android.util.Log.w("StorageOpenHelperFactory", "close failed: ${e.message}")
        } catch (e: SQLiteException) {
            android.util.Log.w("StorageOpenHelperFactory", "close failed: ${e.message}")
        }
    }
}
