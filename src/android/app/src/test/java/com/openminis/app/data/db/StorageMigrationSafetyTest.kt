package com.openminis.app.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.util.SafeDir
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-33 / ZC-PP-025] Open-time migration safety: backup copy + SHA-256,
 * bounded file lock held through the actual Room open/onUpgrade, unreadable
 * version still backed up, and no backup when the version already matches.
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

    private fun cleanup(name: String) {
        context.deleteDatabase(name)
        val parent = context.getDatabasePath(name).parentFile ?: return
        SafeDir.listFiles(parent) { it.name.startsWith("$name.") || it.name == "$name.migration.lock" }
            ?.forEach { it.delete() }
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
    fun `acquireForOpen snapshots v17 under lock and holds it until close`() {
        val name = "p33-safety-${System.nanoTime()}.db"
        try {
            val file = createVersionedDb(name, 17)
            val guard = StorageMigrationSafety.acquireForOpen(context, name, 18, lockTimeoutMs = 100)
            assertNotNull(guard)
            val preparation = guard!!.preparation
            assertEquals(17, preparation.fromVersion)
            assertEquals(18, preparation.toVersion)
            val backup = File(preparation.backupPath!!)
            assertTrue(backup.exists())
            assertEquals(StorageChecksum.sha256(backup), File(backup.path + ".sha256").readText())
            // The lock stays held while the caller performs the actual open.
            val secondLock = MigrationFileLock(File(file.parentFile, "$name.migration.lock"))
            assertFalse("lock must remain held after acquireForOpen", secondLock.tryAcquire())
            guard.close()
            assertTrue("lock released on close", secondLock.tryAcquire())
            secondLock.release()
            assertEquals(17, StorageMigrationSafety.readUserVersion(file))
            // Already-current database: no guard / no backup.
            assertNull(StorageMigrationSafety.acquireForOpen(context, name, 17, lockTimeoutMs = 100))
        } finally {
            cleanup(name)
        }
    }

    @Test
    fun `unreadable version is still backed up under lock instead of skipped`() {
        val name = "p33-unreadable-${System.nanoTime()}.db"
        var locked: SQLiteDatabase? = null
        try {
            val file = createVersionedDb(name, 17)
            // An exclusive writer makes PRAGMA user_version unreadable, the
            // same failure shape as a WAL/recovery or busy database.
            locked = SQLiteDatabase.openDatabase(
                file.path,
                null,
                SQLiteDatabase.OPEN_READWRITE,
            )
            locked.beginTransaction()
            assertNull(
                "precondition: version must be unreadable while locked",
                StorageMigrationSafety.readUserVersion(file),
            )
            val guard = StorageMigrationSafety.acquireForOpen(context, name, 18, lockTimeoutMs = 100)
            assertNotNull("unreadable version must still guard the open", guard)
            val preparation = guard!!.preparation
            assertNull(preparation.fromVersion)
            val backup = File(preparation.backupPath!!)
            assertTrue(backup.name.endsWith(".vunknown.bak"))
            assertTrue(backup.exists())
            assertEquals(StorageChecksum.sha256(backup), File(backup.path + ".sha256").readText())
            val secondLock = MigrationFileLock(File(file.parentFile, "$name.migration.lock"))
            assertFalse("guard must hold the lock for an unreadable database", secondLock.tryAcquire())
            guard.close()
            assertTrue(secondLock.tryAcquire())
            secondLock.release()
        } finally {
            if (locked != null) {
                locked.endTransaction()
                locked.close()
            }
            cleanup(name)
        }
    }

    private fun runAsync(block: () -> Unit): Thread = Thread(block).also { it.start() }

    private fun proxyDatabase(): SupportSQLiteDatabase =
        Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "isOpen" -> true
                "toString" -> "FakeUpgradeDb"
                "hashCode" -> 1
                else -> null
            }
        } as SupportSQLiteDatabase

    private fun blockingUpgradeFactory(
        entered: CountDownLatch,
        dbProxy: SupportSQLiteDatabase,
    ): SupportSQLiteOpenHelper.Factory = object : SupportSQLiteOpenHelper.Factory {
        override fun create(
            configuration: SupportSQLiteOpenHelper.Configuration,
        ): SupportSQLiteOpenHelper = object : SupportSQLiteOpenHelper {
            override val databaseName: String = configuration.name ?: ""
            private var upgraded = false
            override fun setWriteAheadLoggingEnabled(enabled: Boolean) { /* fake */ }
            override val writableDatabase: SupportSQLiteDatabase
                get() {
                    if (!upgraded) {
                        upgraded = true
                        entered.countDown()
                        configuration.callback.onUpgrade(dbProxy, 1, 2)
                    }
                    return dbProxy
                }
            override val readableDatabase: SupportSQLiteDatabase
                get() = writableDatabase
            override fun close() { /* fake */ }
        }
    }

    @Test
    fun `corrupt database header is still backed up under lock instead of skipped`() {
        val name = "p33-corrupt-${System.nanoTime()}.db"
        try {
            val file = context.getDatabasePath(name)
            file.parentFile?.mkdirs()
            file.writeText("not a sqlite database")
            assertNull(StorageMigrationSafety.readUserVersion(file))
            assertTrue("header check must not remove the file", file.exists())
            val guard = StorageMigrationSafety.acquireForOpen(context, name, 18, lockTimeoutMs = 100)
            assertNotNull(guard)
            val preparation = guard!!.preparation
            assertNull(preparation.fromVersion)
            val backup = File(preparation.backupPath!!)
            assertTrue(backup.name.endsWith(".vunknown.bak"))
            assertEquals("not a sqlite database", backup.readText())
            assertEquals(StorageChecksum.sha256(backup), File(backup.path + ".sha256").readText())
            val secondLock = MigrationFileLock(File(file.parentFile, "$name.migration.lock"))
            assertFalse(secondLock.tryAcquire())
            guard.close()
            assertTrue(secondLock.tryAcquire())
            secondLock.release()
        } finally {
            cleanup(name)
        }
    }

    @Test
    fun `lock is held through onUpgrade and a second opener waits for it`() {
        val name = "p33-upgrade-lock-${System.nanoTime()}.db"
        val upgradeEntered = CountDownLatch(1)
        val releaseUpgrade = CountDownLatch(1)
        val secondDone = CountDownLatch(1)
        val secondError = AtomicReference<Throwable?>(null)
        val openResult = AtomicReference<SupportSQLiteDatabase?>(null)
        val openFailure = AtomicReference<Throwable?>(null)
        val dbProxy = proxyDatabase()
        var opener: Thread? = null
        var second: Thread? = null
        var helper: SupportSQLiteOpenHelper? = null
        try {
            createVersionedDb(name, 1)
            val callback = object : SupportSQLiteOpenHelper.Callback(2) {
                override fun onCreate(db: SupportSQLiteDatabase) { /* fake */ }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                    upgradeEntered.countDown()
                    assertTrue(releaseUpgrade.await(3, TimeUnit.SECONDS))
                }
            }
            helper = StorageOpenHelperFactory(
                blockingUpgradeFactory(upgradeEntered, dbProxy),
            ).create(
                SupportSQLiteOpenHelper.Configuration(context, name, callback, false, false),
            )
            opener = runAsync {
                try { openResult.set(helper!!.writableDatabase) } catch (t: Throwable) { openFailure.set(t) }
            }
            assertTrue("onUpgrade must start", upgradeEntered.await(3, TimeUnit.SECONDS))
            val backup = File(context.getDatabasePath(name).parentFile, "$name.v1.bak")
            assertTrue("backup must exist while onUpgrade runs", backup.exists())
            second = runAsync {
                try {
                    StorageMigrationSafety.acquireForOpen(
                        context, name, 2, lockTimeoutMs = 2_000,
                    )?.close()
                } catch (t: Throwable) {
                    secondError.set(t)
                } finally {
                    secondDone.countDown()
                }
            }
            assertFalse(
                "second opener must wait while onUpgrade runs",
                secondDone.await(150, TimeUnit.MILLISECONDS),
            )
            releaseUpgrade.countDown()
            opener.join(3_000)
            second.join(4_000)
            assertNull(openFailure.get())
            assertSame(dbProxy, openResult.get())
            assertNull(secondError.get())
            assertTrue("second opener resumes after lock release", secondDone.await(1, TimeUnit.SECONDS))
        } finally {
            releaseUpgrade.countDown()
            opener?.join(1_000)
            second?.join(1_000)
            helper?.close()
            cleanup(name)
        }
    }

    @Test
    fun `acquireForOpen returns null for a fresh absent database`() {
        val name = "p33-absent-${System.nanoTime()}.db"
        assertNull(StorageMigrationSafety.acquireForOpen(context, name, 18, lockTimeoutMs = 50))
    }

    @Test
    fun `acquireForOpen fails fast when the migration lock is held`() {
        val name = "p33-locked-${System.nanoTime()}.db"
        val lock = MigrationFileLock(File(context.getDatabasePath(name).parentFile, "$name.migration.lock"))
        try {
            createVersionedDb(name, 17)
            assertTrue(lock.tryAcquire())
            val started = System.nanoTime()
            var failed: IllegalStateException? = null
            try {
                StorageMigrationSafety.acquireForOpen(context, name, 18, lockTimeoutMs = 80)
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
            cleanup(name)
        }
    }
}
