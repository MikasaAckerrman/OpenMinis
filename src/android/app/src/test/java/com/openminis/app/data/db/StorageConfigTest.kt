package com.openminis.app.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-33 / ZC-PP-023] Explicit WAL / busy_timeout / synchronous pragmas and
 * bounded retry behavior.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class StorageConfigTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun queryString(db: SupportSQLiteDatabase, pragma: String): String =
        db.query(pragma).use { c ->
            assertTrue("$pragma returned no row", c.moveToFirst())
            c.getString(0)
        }

    private fun queryInt(db: SupportSQLiteDatabase, pragma: String): Int =
        db.query(pragma).use { c ->
            assertTrue("$pragma returned no row", c.moveToFirst())
            c.getInt(0)
        }

    @Test
    fun `Room database opens with explicit WAL busy_timeout and synchronous`() {
        val name = "p33-pragmas-${System.nanoTime()}.db"
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .openHelperFactory(StorageOpenHelperFactory())
            .allowMainThreadQueries()
            .build()
        try {
            val support = db.openHelper.writableDatabase
            assertEquals("wal", queryString(support, "PRAGMA journal_mode").lowercase())
            assertEquals(StoragePragmas.BUSY_TIMEOUT_MS, queryInt(support, "PRAGMA busy_timeout"))
            // synchronous=NORMAL is integer 1.
            assertEquals(1, queryInt(support, "PRAGMA synchronous"))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun `framework SQLite database (MCP helper path) gets the same pragmas`() {
        val file = File(context.cacheDir, "p33-mcp-${System.nanoTime()}.db")
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            StoragePragmas.apply(db)
            db.rawQuery("PRAGMA journal_mode", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("wal", c.getString(0).lowercase())
            }
            db.rawQuery("PRAGMA busy_timeout", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(StoragePragmas.BUSY_TIMEOUT_MS, c.getInt(0))
            }
            db.rawQuery("PRAGMA synchronous", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun `MCP SQLiteOpenHelper applies WAL busy_timeout and synchronous`() {
        context.deleteDatabase("mcp.db")
        val clazz = Class.forName("com.openminis.app.data.repository.MCPRepository\$McpDbHelper")
        val ctor = clazz.getDeclaredConstructor(Context::class.java)
        ctor.isAccessible = true
        val helper = ctor.newInstance(context) as SQLiteOpenHelper
        try {
            val db = helper.writableDatabase
            db.rawQuery("PRAGMA journal_mode", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("wal", c.getString(0).lowercase())
            }
            db.rawQuery("PRAGMA busy_timeout", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(StoragePragmas.BUSY_TIMEOUT_MS, c.getInt(0))
            }
            db.rawQuery("PRAGMA synchronous", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
        } finally {
            helper.close()
            context.deleteDatabase("mcp.db")
        }
    }

    @Test
    fun `retry policy is bounded far below an hour`() {
        assertEquals(25L, StorageRetryPolicy.backoffMs(1))
        assertEquals(50L, StorageRetryPolicy.backoffMs(2))
        assertEquals(100L, StorageRetryPolicy.backoffMs(3))
        assertEquals(200L, StorageRetryPolicy.backoffMs(4))
        assertEquals(200L, StorageRetryPolicy.backoffMs(7))
        assertTrue(StorageRetryPolicy.maxTotalBackoffMs() < 1_000L)
        assertTrue(StorageRetryPolicy.LOCK_TIMEOUT_MS in 1..10_000L)
    }

    @Test
    fun `locked failures are retried with backoff and then succeed`() {
        val sleeps = ArrayList<Long>()
        var attempts = 0
        val result = StorageRetryPolicy.run(
            sleep = { sleeps.add(it) },
            onRetry = { _, _ -> },
            block = {
                attempts++
                if (attempts <= 2) error("database is locked")
                "ok"
            },
        )
        assertEquals("ok", result)
        assertEquals(3, attempts)
        assertEquals(listOf(25L, 50L), sleeps)
    }

    @Test
    fun `non-lock failures are not retried`() {
        var attempts = 0
        var caught: Throwable? = null
        try {
            StorageRetryPolicy.run(
                sleep = { },
                block = {
                    attempts++
                    error("syntax error in SQL")
                },
            )
        } catch (e: IllegalStateException) {
            caught = e
        }
        assertEquals(1, attempts)
        assertTrue(caught?.message?.contains("syntax error") == true)
    }

    @Test
    fun `retry stops after the bounded number of attempts`() {
        val sleeps = ArrayList<Long>()
        var attempts = 0
        var caught: Throwable? = null
        try {
            StorageRetryPolicy.run(
                sleep = { sleeps.add(it) },
                block = {
                    attempts++
                    error("SQLITE_BUSY: database is busy")
                },
            )
        } catch (e: IllegalStateException) {
            caught = e
        }
        assertEquals(StorageRetryPolicy.MAX_ATTEMPTS, attempts)
        assertEquals(StorageRetryPolicy.MAX_ATTEMPTS - 1, sleeps.size)
        assertTrue(sleeps.sum() < 1_000L)
        assertTrue(caught?.message?.contains("SQLITE_BUSY") == true)
    }

    @Test
    fun `retryable detection walks the cause chain`() {
        val wrapped = IllegalStateException("outer", IllegalStateException("database is locked"))
        assertTrue(StorageRetryPolicy.isRetryable(wrapped))
        assertFalse(StorageRetryPolicy.isRetryable(IllegalArgumentException("bad input")))
    }

    @Test
    fun `open helper factory recreates the delegate on a locked attempt`() {
        var created = 0
        var opened = 0
        val dbProxy = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "isOpen" -> true
                "toString" -> "FakeSupportSqliteDatabase"
                "hashCode" -> 1
                else -> null
            }
        } as SupportSQLiteDatabase
        val fakeFactory = object : SupportSQLiteOpenHelper.Factory {
            override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
                object : SupportSQLiteOpenHelper {
                    override val databaseName: String = configuration.name ?: ""
                    private var wal = false
                    override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
                        wal = enabled
                    }
                    override val writableDatabase: SupportSQLiteDatabase
                        get() {
                            opened++
                            if (opened <= 2) error("database is locked")
                            return dbProxy
                        }
                    override val readableDatabase: SupportSQLiteDatabase
                        get() = writableDatabase
                    override fun close() { /* fake */ }
                }.also { created++ }
        }
        val callback = object : SupportSQLiteOpenHelper.Callback(1) {
            override fun onCreate(db: SupportSQLiteDatabase) { /* fake */ }
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) { /* fake */ }
        }
        val config = SupportSQLiteOpenHelper.Configuration(
            context,
            "fake.db",
            callback,
            false,
            false,
        )
        val helper = StorageOpenHelperFactory(fakeFactory).create(config)
        assertSame(dbProxy, helper.writableDatabase)
        assertEquals(3, opened)
        assertEquals(3, created)
        helper.close()
    }

    private fun proxyDatabase(): SupportSQLiteDatabase =
        Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "isOpen" -> true
                "toString" -> "FakeSupportSqliteDatabase"
                "hashCode" -> 1
                else -> null
            }
        } as SupportSQLiteDatabase

    @Test
    fun `parallel opens serialize retry loops and create one delegate sequence`() {
        val created = AtomicInteger(0)
        val opened = AtomicInteger(0)
        val dbProxy = proxyDatabase()
        val fakeFactory = object : SupportSQLiteOpenHelper.Factory {
            override fun create(
                configuration: SupportSQLiteOpenHelper.Configuration,
            ): SupportSQLiteOpenHelper = object : SupportSQLiteOpenHelper {
                override val databaseName: String = configuration.name ?: ""
                override fun setWriteAheadLoggingEnabled(enabled: Boolean) { /* fake */ }
                override val writableDatabase: SupportSQLiteDatabase
                    get() {
                        val call = opened.incrementAndGet()
                        Thread.sleep(5)
                        if (call <= 2) error("database is locked")
                        return dbProxy
                    }
                override val readableDatabase: SupportSQLiteDatabase
                    get() = writableDatabase
                override fun close() { /* fake */ }
            }.also { created.incrementAndGet() }
        }
        val callback = object : SupportSQLiteOpenHelper.Callback(1) {
            override fun onCreate(db: SupportSQLiteDatabase) { /* fake */ }
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) { /* fake */ }
        }
        val config = SupportSQLiteOpenHelper.Configuration(
            context,
            "p33-parallel-${System.nanoTime()}.db",
            callback,
            false,
            false,
        )
        val helper = StorageOpenHelperFactory(fakeFactory).create(config)
        val threads = 8
        val start = CountDownLatch(1)
        val results = arrayOfNulls<SupportSQLiteDatabase>(threads)
        val failures = CopyOnWriteArrayList<Throwable>()
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) { index ->
                pool.submit {
                    try {
                        start.await()
                        results[index] = helper.writableDatabase
                    } catch (t: Throwable) {
                        failures.add(t)
                    }
                }
            }
            start.countDown()
            pool.shutdown()
            assertTrue("parallel opens must finish", pool.awaitTermination(10, TimeUnit.SECONDS))
            assertTrue("parallel opens failed: $failures", failures.isEmpty())
            assertTrue(results.all { it === dbProxy })
            assertEquals("one serialized delegate/retry sequence", 3, created.get())
        } finally {
            pool.shutdownNow()
            helper.close()
        }
    }

    @Test
    fun `second concurrent open waits for in-flight open and shares the delegate`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val created = AtomicInteger(0)
        val calls = AtomicInteger(0)
        val dbProxy = proxyDatabase()
        val fakeFactory = object : SupportSQLiteOpenHelper.Factory {
            override fun create(
                configuration: SupportSQLiteOpenHelper.Configuration,
            ): SupportSQLiteOpenHelper = object : SupportSQLiteOpenHelper {
                override val databaseName: String = configuration.name ?: ""
                override fun setWriteAheadLoggingEnabled(enabled: Boolean) { /* fake */ }
                override val writableDatabase: SupportSQLiteDatabase
                    get() {
                        if (calls.incrementAndGet() == 1) {
                            entered.countDown()
                            assertTrue(release.await(3, TimeUnit.SECONDS))
                        }
                        return dbProxy
                    }
                override val readableDatabase: SupportSQLiteDatabase
                    get() = writableDatabase
                override fun close() { /* fake */ }
            }.also { created.incrementAndGet() }
        }
        val callback = object : SupportSQLiteOpenHelper.Callback(1) {
            override fun onCreate(db: SupportSQLiteDatabase) { /* fake */ }
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) { /* fake */ }
        }
        val config = SupportSQLiteOpenHelper.Configuration(
            context,
            "p33-wait-${System.nanoTime()}.db",
            callback,
            false,
            false,
        )
        val helper = StorageOpenHelperFactory(fakeFactory).create(config)
        val firstDone = AtomicBoolean(false)
        val secondDone = CountDownLatch(1)
        val first = Thread {
            try { helper.writableDatabase } finally { firstDone.set(true) }
        }.also { it.start() }
        assertTrue("first open must enter", entered.await(3, TimeUnit.SECONDS))
        val second = Thread {
            try { helper.writableDatabase } finally { secondDone.countDown() }
        }.also { it.start() }
        try {
            assertFalse(
                "second open must wait for the in-flight open",
                secondDone.await(120, TimeUnit.MILLISECONDS),
            )
            release.countDown()
            first.join(3_000)
            second.join(3_000)
            assertTrue(firstDone.get())
            assertTrue(secondDone.await(1, TimeUnit.SECONDS))
            assertEquals("one delegate created", 1, created.get())
            assertEquals("both opens share the delegate", 2, calls.get())
        } finally {
            release.countDown()
            first.join(1_000)
            second.join(1_000)
            helper.close()
        }
    }
}
