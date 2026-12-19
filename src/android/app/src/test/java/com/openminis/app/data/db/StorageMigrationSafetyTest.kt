package com.openminis.app.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.util.SafeDir
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-33 / ZC-PP-025] Pre-open migration safety: backup copy + SHA-256,
 * bounded file lock, and no backup when the version already matches.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class StorageMigrationSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun createVersionedDb(name: String, version: Int): File {
        val file = context.getDatabasePath(name)
        file.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        db.execSQL("CREATE TABLE IF NOT EXISTS marker (id TEXT)")
        db.execSQL("INSERT INTO marker VALUES ('v$version')")
        db.version = version
        db.close()
        return file
    }

    @Test
    fun `backup copies main file and sidecars and records checksum`() {
        val dir = tmp.newFolder("backup")
        val dbFile = File(dir, "minis.db")
        dbFile.writeText("main-pages")
        File(dbFile.path + "-wal").writeText("wal-pages")
        File(dbFile.path + "-shm").writeText("shm-pages")

        val backup = StorageMigrationSafety.backupDatabase(dbFile, 17)
        assertNotNull(backup)
        assertEquals("main-pages", backup!!.readText())
        assertEquals("wal-pages", File(backup.path + "-wal").readText())
        assertEquals("shm-pages", File(backup.path + "-shm").readText())
        val recorded = File(backup.path + ".sha256").readText()
        assertEquals(recorded, StorageChecksum.sha256(backup))

        // Tampering changes the checksum: the ledger catches modification.
        backup.writeText("tampered")
        assertFalse(recorded == StorageChecksum.sha256(backup))
    }

    @Test
    fun `backup retention keeps only the newest two versions`() {
        val dir = tmp.newFolder("retention")
        val dbFile = File(dir, "minis.db")
        dbFile.writeText("payload")
        for (version in listOf(14, 15, 16, 17)) {
            val backup = StorageMigrationSafety.backupDatabase(dbFile, version)!!
            backup.setLastModified(1_000_000L + version * 1_000L)
        }
        val backups = (SafeDir.listFiles(dir) { f -> f.name.endsWith(".bak") } ?: emptyList())
            .map { it.name }
            .sorted()
        assertEquals(listOf("minis.db.v16.bak", "minis.db.v17.bak"), backups)
    }

    @Test
    fun `file lock is bounded and second holder sees busy until release`() {
        val lockFile = File(tmp.newFolder("lock"), "minis.db.migration.lock")
        val first = MigrationFileLock(lockFile)
        val second = MigrationFileLock(lockFile)
        assertTrue(first.acquire(100, 10))
        val started = System.nanoTime()
        assertFalse(second.acquire(60, 10))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue("bounded wait must be short, was ${elapsedMs}ms", elapsedMs < 1_000L)
        first.release()
        assertTrue(second.acquire(200, 10))
        second.release()
    }

    @Test
    fun `beforeOpen snapshots a v17 database before the v18 migration`() {
        val name = "p33-safety-${System.nanoTime()}.db"
        try {
            val file = createVersionedDb(name, 17)
            val prep = StorageMigrationSafety.beforeOpen(context, name, 18, lockTimeoutMs = 100)
            assertNotNull(prep)
            assertEquals(17, prep!!.fromVersion)
            assertEquals(18, prep.toVersion)
            val backup = File(prep.backupPath!!)
            assertTrue(backup.exists())
            assertEquals(StorageChecksum.sha256(backup), File(backup.path + ".sha256").readText())
            assertEquals(17, StorageMigrationSafety.readUserVersion(file))
            // Already-current database: no backup / no preparation.
            assertNull(StorageMigrationSafety.beforeOpen(context, name, 17, lockTimeoutMs = 100))
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun `beforeOpen returns null for a fresh absent database`() {
        val name = "p33-absent-${System.nanoTime()}.db"
        assertNull(StorageMigrationSafety.beforeOpen(context, name, 18, lockTimeoutMs = 50))
    }

    @Test
    fun `beforeOpen fails fast when the migration lock is held`() {
        val name = "p33-locked-${System.nanoTime()}.db"
        val lock = MigrationFileLock(File(context.getDatabasePath(name).parentFile, "$name.migration.lock"))
        try {
            createVersionedDb(name, 17)
            assertTrue(lock.tryAcquire())
            val started = System.nanoTime()
            var failed: IllegalStateException? = null
            try {
                StorageMigrationSafety.beforeOpen(context, name, 18, lockTimeoutMs = 80)
            } catch (e: IllegalStateException) {
                failed = e
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue(failed?.message?.contains("lock busy") == true)
            assertTrue("lock wait must stay bounded, was ${elapsedMs}ms", elapsedMs < 2_000L)
            val backups = SafeDir.listFiles(context.getDatabasePath(name).parentFile!!) { f ->
                f.name.contains(".v17.bak")
            }.orEmpty()
            assertEquals(0, backups.size)
        } finally {
            lock.release()
            context.deleteDatabase(name)
        }
    }
}
