package com.openminis.app.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.openminis.app.util.SafeDir
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption

/**
 * [P-33 / ZC-PP-025] Open-time migration safety: a bounded cross-process file
 * lock held for the WHOLE actual database open/migration, a pre-migration
 * database backup (main file + WAL/SHM sidecars with SHA-256 sidecar) and
 * backup retention.
 *
 * The guard must wrap the real `SupportSQLiteOpenHelper` open (see
 * [StorageOpenHelperFactory]), not merely a pre-open check: Room opens lazily
 * and runs `onUpgrade` on first database access, so releasing the lock before
 * that would let another process race the same migration. The lock is bounded
 * to [StorageRetryPolicy.LOCK_TIMEOUT_MS] (5 s) — never the hour-long
 * migration wait rejected by PP-025. Unreadable versions are backed up under
 * the lock instead of being treated as "no migration needed".
 */
private const val NANOS_PER_MILLI = 1_000_000L
private const val MIN_POLL_MS = 1L
private const val SQLITE_HEADER_BYTES = 16
private const val SQLITE_HEADER_MAGIC = "SQLite format 3\u0000"

data class MigrationPreparation(
    val fromVersion: Int?,
    val toVersion: Int,
    val backupPath: String?,
)

/** Held for the complete duration of the delegate database open/migration. */
class MigrationGuard internal constructor(
    val preparation: MigrationPreparation,
    private val lock: MigrationFileLock,
) : Closeable {
    override fun close() {
        lock.release()
    }
}

object StorageMigrationSafety {

    /** How many versioned pre-migration backups are kept per database. */
    const val BACKUP_RETENTION = 2

    /**
     * Run [open] while holding the migration lock and, when the on-disk schema
     * is older than [targetVersion] (or its version cannot be read), after
     * taking a pre-migration backup. Fresh/in-memory/current databases skip
     * the file lock.
     */
    fun <T> withOpenGuard(
        context: Context,
        dbName: String?,
        targetVersion: Int,
        lockTimeoutMs: Long = StorageRetryPolicy.LOCK_TIMEOUT_MS,
        open: () -> T,
    ): T {
        val guard = acquireForOpen(context, dbName, targetVersion, lockTimeoutMs)
        return try {
            open()
        } finally {
            guard?.close()
        }
    }

    /**
     * Acquire the cross-process lock and prepare a pending migration. The
     * returned guard holds the lock until [MigrationGuard.close]; callers must
     * close it only after the actual Room open/upgrade finished. Returns null
     * for an absent, in-memory, or already-current database.
     */
    @Suppress("ReturnCount")
    fun acquireForOpen(
        context: Context,
        dbName: String?,
        targetVersion: Int,
        lockTimeoutMs: Long = StorageRetryPolicy.LOCK_TIMEOUT_MS,
    ): MigrationGuard? {
        if (dbName.isNullOrBlank() || dbName == ":memory:") return null
        val dbFile = context.getDatabasePath(dbName)
        if (!dbFile.exists()) return null
        val lock = MigrationFileLock(File(dbFile.parentFile, "${dbFile.name}.migration.lock"))
        check(lock.acquire(lockTimeoutMs, StorageRetryPolicy.LOCK_POLL_MS)) {
            "migration lock busy for $dbName after ${lockTimeoutMs}ms"
        }
        var keepLock = false
        try {
            val current = readUserVersion(dbFile)
            val pending = current == null || current <= 0 || current < targetVersion
            if (!pending) return null
            val backup = backupDatabase(dbFile, current)
            keepLock = true
            return MigrationGuard(MigrationPreparation(current, targetVersion, backup?.path), lock)
        } finally {
            if (!keepLock) lock.release()
        }
    }

    /** Read `PRAGMA user_version` without triggering Room migrations. */
    fun readUserVersion(dbFile: File): Int? {
        var db: SQLiteDatabase? = null
        return try {
            if (!hasSqliteHeader(dbFile)) {
                android.util.Log.w("StorageMigrationSafety", "database header is unreadable")
                null
            } else {
                db = SQLiteDatabase.openDatabase(
                    dbFile.path,
                    null,
                    SQLiteDatabase.OPEN_READONLY,
                )
                db.version
            }
        } catch (e: SQLiteException) {
            android.util.Log.w("StorageMigrationSafety", "cannot read user_version: ${e.message}")
            null
        } catch (e: IllegalStateException) {
            android.util.Log.w("StorageMigrationSafety", "cannot read user_version: ${e.message}")
            null
        } finally {
            db?.close()
        }
    }

    /** Avoid opening a corrupt file with SQLite (which may remove it before backup). */
    private fun hasSqliteHeader(dbFile: File): Boolean {
        if (dbFile.length() < SQLITE_HEADER_BYTES) return false
        return try {
            dbFile.inputStream().use { input ->
                val header = ByteArray(SQLITE_HEADER_BYTES)
                input.read(header) == SQLITE_HEADER_BYTES &&
                    header.toString(Charsets.US_ASCII) == SQLITE_HEADER_MAGIC
            }
        } catch (e: IOException) {
            android.util.Log.w("StorageMigrationSafety", "cannot inspect header: ${e.message}")
            false
        }
    }

    /**
     * Copy the database and its WAL/SHM sidecars to a versioned backup,
     * record its SHA-256 and prune old backups beyond [BACKUP_RETENTION].
     * A null version (unreadable database version) still produces a backup,
     * labelled `vunknown`, rather than silently skipping protection.
     */
    fun backupDatabase(dbFile: File, fromVersion: Int?): File? {
        val parent = dbFile.parentFile ?: return null
        val label = fromVersion?.let { "v$it" } ?: "vunknown"
        val backup = File(parent, "${dbFile.name}.$label.bak")
        dbFile.copyTo(backup, overwrite = true)
        copySidecar(dbFile, backup, "-wal")
        copySidecar(dbFile, backup, "-shm")
        File(backup.path + ".sha256").writeText(StorageChecksum.sha256(backup))
        pruneBackups(parent, dbFile.name)
        return backup
    }

    private fun copySidecar(source: File, backup: File, suffix: String) {
        val sidecar = File(source.path + suffix)
        val target = File(backup.path + suffix)
        if (sidecar.exists()) {
            sidecar.copyTo(target, overwrite = true)
        } else if (target.exists()) {
            target.delete()
        }
    }

    private fun pruneBackups(dir: File, dbName: String) {
        val prefix = "$dbName.v"
        val backups = SafeDir.listFiles(dir) { f ->
            f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".bak")
        } ?: return
        val obsolete = backups.sortedByDescending { it.lastModified() }.drop(BACKUP_RETENTION)
        for (old in obsolete) {
            old.delete()
            File(old.path + "-wal").delete()
            File(old.path + "-shm").delete()
            File(old.path + ".sha256").delete()
        }
    }
}

/**
 * [P-33] Cross-process advisory lock around a pending migration. Uses
 * `FileChannel.tryLock()` polled until a bounded deadline; a second process
 * (or a second connection) either observes the lock busy and fails with a
 * clear message after the deadline, or proceeds once released.
 */
class MigrationFileLock(private val lockFile: File) {

    private var channel: FileChannel? = null
    private var lock: FileLock? = null

    fun tryAcquire(): Boolean {
        if (lock?.isValid == true) return true
        return try {
            lockFile.parentFile?.mkdirs()
            val opened = FileChannel.open(
                lockFile.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
            )
            val acquired = try {
                opened.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (acquired == null) {
                opened.close()
                false
            } else {
                channel = opened
                lock = acquired
                true
            }
        } catch (e: IOException) {
            android.util.Log.w("MigrationFileLock", "lock open failed: ${e.message}")
            false
        }
    }

    @Suppress("ReturnCount")
    fun acquire(timeoutMs: Long, pollMs: Long = StorageRetryPolicy.LOCK_POLL_MS): Boolean {
        val budgetNanos = timeoutMs.coerceAtLeast(0L) * NANOS_PER_MILLI
        val deadline = System.nanoTime() + budgetNanos
        while (true) {
            if (tryAcquire()) return true
            if (System.nanoTime() >= deadline) return false
            try {
                Thread.sleep(pollMs.coerceAtLeast(MIN_POLL_MS))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    fun release() {
        val held = lock
        lock = null
        if (held != null) {
            try {
                held.release()
            } catch (e: IOException) {
                android.util.Log.w("MigrationFileLock", "lock release failed: ${e.message}")
            }
        }
        val ch = channel
        channel = null
        if (ch != null) {
            try {
                ch.close()
            } catch (e: IOException) {
                android.util.Log.w("MigrationFileLock", "lock close failed: ${e.message}")
            }
        }
    }
}
