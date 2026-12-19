package com.openminis.app.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.openminis.app.util.SafeDir
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption

/**
 * [P-33 / ZC-PP-025] Pre-open migration safety: a bounded cross-process file
 * lock, a pre-migration database backup (main file + WAL/SHM sidecars with
 * SHA-256 sidecar) and backup retention.
 *
 * Called before Room builds a database when its on-disk `PRAGMA user_version`
 * is older than [targetVersion]. Fresh installs and same-version opens do no
 * I/O beyond checking the file/version. The lock is bounded to
 * [StorageRetryPolicy.LOCK_TIMEOUT_MS] (5 s) — never the hour-long migration
 * wait rejected by PP-025.
 */
private const val NANOS_PER_MILLI = 1_000_000L
private const val MIN_POLL_MS = 1L

data class MigrationPreparation(
    val fromVersion: Int,
    val toVersion: Int,
    val backupPath: String?,
)

object StorageMigrationSafety {

    /** How many versioned pre-migration backups are kept per database. */
    const val BACKUP_RETENTION = 2

    /**
     * Prepare a pending migration: acquire the lock (bounded wait), re-check
     * the version inside the lock, and snapshot the database files first.
     * Returns null when no migration is needed.
     */
    @Suppress("ReturnCount")
    fun beforeOpen(
        context: Context,
        dbName: String,
        targetVersion: Int,
        lockTimeoutMs: Long = StorageRetryPolicy.LOCK_TIMEOUT_MS,
    ): MigrationPreparation? {
        val dbFile = context.getDatabasePath(dbName)
        if (!dbFile.exists()) return null
        val initial = readUserVersion(dbFile) ?: return null
        if (initial <= 0 || initial >= targetVersion) return null

        val lock = MigrationFileLock(File(dbFile.parentFile, "$dbName.migration.lock"))
        check(lock.acquire(lockTimeoutMs, StorageRetryPolicy.LOCK_POLL_MS)) {
            "migration lock busy for $dbName after ${lockTimeoutMs}ms"
        }
        try {
            val current = readUserVersion(dbFile) ?: initial
            if (current <= 0 || current >= targetVersion) return null
            val backup = backupDatabase(dbFile, current)
            return MigrationPreparation(current, targetVersion, backup?.path)
        } finally {
            lock.release()
        }
    }

    /** Read `PRAGMA user_version` without triggering Room migrations. */
    fun readUserVersion(dbFile: File): Int? {
        var db: SQLiteDatabase? = null
        return try {
            db = SQLiteDatabase.openDatabase(
                dbFile.path,
                null,
                SQLiteDatabase.OPEN_READONLY,
            )
            db.version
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

    /**
     * Copy the database and its WAL/SHM sidecars to a versioned backup,
     * record its SHA-256 and prune old backups beyond [BACKUP_RETENTION].
     */
    fun backupDatabase(dbFile: File, fromVersion: Int): File? {
        val parent = dbFile.parentFile ?: return null
        val backup = File(parent, "${dbFile.name}.v$fromVersion.bak")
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
