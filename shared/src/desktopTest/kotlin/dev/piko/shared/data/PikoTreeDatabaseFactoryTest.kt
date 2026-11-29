package dev.piko.shared.data

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PikoTreeDatabaseFactoryTest {
    @Test
    fun allPinnedStatementsCanTemporarilyExceedCacheCapacity() {
        val directory = Files.createTempDirectory("piko-all-pinned").toFile()
        try {
            PikoSqlitePool.open(
                directory.resolve("test.db").path,
                PikoSqlitePoolConfig(1, 8192, tempStore = "MEMORY", statementCacheSize = 1),
                releaseLease = {},
            ).use { db ->
                db.read {
                    db.query("SELECT 1").use { first ->
                        db.query("SELECT 2").use { second ->
                            assertTrue(first.next())
                            assertEquals(1L, first.long(0))
                            assertTrue(second.next())
                            assertEquals(2L, second.long(0))
                        }
                    }
                    assertEquals("3", db.scalarString("SELECT 3"))
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun cursorOwnerCanJoinConcurrentCloseWithoutDeadlock() = withFactory { factory ->
        val db = factory.open("concurrent-close")
        val executor = Executors.newFixedThreadPool(2)
        val cursorReady = CountDownLatch(1)
        val allowOwnerClose = CountDownLatch(1)
        try {
            val owner = executor.submit {
                db.query("SELECT 1").use {
                    cursorReady.countDown()
                    check(allowOwnerClose.await(5, TimeUnit.SECONDS))
                    db.close()
                    assertFalse(it.next())
                }
            }
            assertTrue(cursorReady.await(5, TimeUnit.SECONDS))
            val closer = executor.submit { db.close() }
            assertFailsWith<TimeoutException> { closer.get(100, TimeUnit.MILLISECONDS) }
            allowOwnerClose.countDown()
            owner.get(5, TimeUnit.SECONDS)
            closer.get(5, TimeUnit.SECONDS)
        } finally {
            allowOwnerClose.countDown()
            executor.shutdownNow()
            db.close()
        }
    }

    private fun withFactory(block: (DesktopPikoTreeDatabaseFactory) -> Unit) {
        val directory = Files.createTempDirectory("piko-tree-test").toFile()
        try { block(DesktopPikoTreeDatabaseFactory(directory)) } finally { directory.deleteRecursively() }
    }

    @Test
    fun failedPhysicalCloseSealsAccessAndReleasesLeaseExactlyOnce() {
        val directory = Files.createTempDirectory("piko-close-failure").toFile()
        val executor = Executors.newSingleThreadExecutor()
        var releases = 0
        val release = TreeDatabaseLeases.acquire(treeDatabaseFile(directory, "account"))
        val database = object : ManagedPikoTreeDatabase({ releases++; release() }) {
            override fun executeRaw(sql: String, parameters: List<Any?>) = error("Unexpected access")
            override fun queryRaw(sql: String, parameters: List<Any?>): PikoTreeCursor = error("Unexpected access")
            override fun closeRaw(): Unit = error("Injected close failure")
        }
        try {
            assertFailsWith<IllegalStateException> { database.close() }
            database.close()
            database.execute("late write")
            database.query("late read").use { assertFalse(it.next()) }
            assertEquals(1, releases)
            executor.submit { DesktopPikoTreeDatabaseFactory(directory).open("account").close() }.get(5, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
            directory.deleteRecursively()
        }
    }

    @Test
    fun failedInitializationAndCleanupStillReleaseFactoryLease() {
        val directory = Files.createTempDirectory("piko-init-failure").toFile()
        val executor = Executors.newSingleThreadExecutor()
        val failingConnection = object : SQLiteConnection {
            override fun inTransaction(): Boolean = false
            override fun prepare(sql: String): SQLiteStatement = error("Injected initialization failure")
            override fun close(): Unit = error("Injected cleanup failure")
        }
        try {
            val failure = assertFailsWith<IllegalStateException> {
                DesktopPikoTreeDatabaseFactory(directory) { _, _ -> failingConnection }.open("account")
            }
            assertEquals("Injected cleanup failure", failure.suppressed.single().message)
            executor.submit { DesktopPikoTreeDatabaseFactory(directory).open("account").close() }.get(5, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
            directory.deleteRecursively()
        }
    }

    @Test
    fun accountNamesWithSameReadablePrefixHaveSeparateDatabases() = withFactory { factory ->
        val first = "a+b@example.com"
        val second = "a_b@example.com"
        assertNotEquals(treeDatabaseFile(java.io.File("."), first).name, treeDatabaseFile(java.io.File("."), second).name)
        assertTrue(treeDatabaseFile(java.io.File("."), first).name.matches(Regex("drive-tree-[A-Za-z0-9_]{1,24}-[0-9a-f]{16}\\.db")))
        factory.open(first).use { database ->
            database.execute("CREATE TABLE test(value TEXT)")
            database.execute("INSERT INTO test VALUES (?)", listOf("first"))
        }
        factory.open(second).use { database ->
            database.execute("CREATE TABLE test(value TEXT)")
            database.execute("INSERT INTO test VALUES (?)", listOf("second"))
        }
        factory.open(first).use { database ->
            database.query("SELECT value FROM test").use {
                assertTrue(it.next())
                assertEquals("first", it.string(0))
                assertFalse(it.next())
            }
        }
    }

    @Test
    fun separateFactoryInstancesShareTheSamePathLease() {
        val directory = Files.createTempDirectory("piko-tree-lease-test").toFile()
        val firstFactory = DesktopPikoTreeDatabaseFactory(directory)
        val secondFactory = DesktopPikoTreeDatabaseFactory(directory)
        val executor = Executors.newSingleThreadExecutor()
        val first = firstFactory.open("same-account")
        try {
            val attempted = CountDownLatch(1)
            val pending = executor.submit<PikoTreeDatabase> {
                attempted.countDown()
                secondFactory.open("same-account")
            }
            assertTrue(attempted.await(5, TimeUnit.SECONDS))
            assertFailsWith<TimeoutException> { pending.get(100, TimeUnit.MILLISECONDS) }
            first.close()
            pending.get(5, TimeUnit.SECONDS).close()
        } finally {
            first.close()
            executor.shutdownNow()
            directory.deleteRecursively()
        }
    }

    @Test
    fun bindingNullsNumbersBlobsAndRollback() = withFactory { factory ->
        factory.open("bindings").use { database ->
            database.execute("CREATE TABLE test(label TEXT, number INTEGER, missing TEXT, blob BLOB)")
            assertFailsWith<IllegalStateException> {
                database.transaction {
                    database.execute("INSERT INTO test VALUES ('outer rollback', 0, NULL, NULL)")
                    error("rollback")
                }
            }
            database.transaction {
                database.execute("INSERT INTO test VALUES (?, ?, ?, ?)", listOf("quote' ? 中文", 42L, null, byteArrayOf(0, 1, 2)))
                assertFailsWith<IllegalStateException> {
                    database.transaction {
                        database.execute("INSERT INTO test VALUES ('rollback', 0, NULL, NULL)")
                        error("rollback")
                    }
                }
            }
            database.query("SELECT label, number, missing, hex(blob) FROM test WHERE number = ? AND missing IS ?", listOf(42, null)).use {
                assertTrue(it.next())
                assertEquals("quote' ? 中文", it.string(0))
                assertEquals(42L, it.long(1))
                assertNull(it.string(2))
                assertNull(it.long(2))
                assertEquals("000102", it.string(3))
                assertFalse(it.next())
            }
            database.query("PRAGMA journal_mode").use { assertTrue(it.next()); assertEquals("wal", it.string(0)) }
            database.query("PRAGMA synchronous").use { assertTrue(it.next()); assertEquals(1L, it.long(0)) }
            database.query("PRAGMA temp_store").use { assertTrue(it.next()); assertEquals(2L, it.long(0)) }
            database.query("PRAGMA busy_timeout").use { assertTrue(it.next()); assertEquals(5000L, it.long(0)) }
            database.query("PRAGMA cache_size").use { assertTrue(it.next()); assertEquals(-16384L, it.long(0)) }
            database.query("PRAGMA wal_autocheckpoint").use { assertTrue(it.next()); assertEquals(4000L, it.long(0)) }
        }
    }

    @Test
    fun rapidABAWaitsForFirstGenerationAndDropsLateWrites() = withFactory { factory ->
        val first = factory.open("A")
        val other = factory.open("B")
        val executor = Executors.newSingleThreadExecutor()
        try {
            first.execute("CREATE TABLE test(value INTEGER)")
            first.execute("INSERT INTO test VALUES (1)")
            other.execute("CREATE TABLE test(value INTEGER)")
            val attempted = CountDownLatch(1)
            val reopened = executor.submit<PikoTreeDatabase> {
                attempted.countDown()
                factory.open("A")
            }
            assertTrue(attempted.await(5, TimeUnit.SECONDS))
            assertFailsWith<TimeoutException> { reopened.get(100, TimeUnit.MILLISECONDS) }
            first.close()
            reopened.get(5, TimeUnit.SECONDS).use { next ->
                first.execute("INSERT INTO test VALUES (2)")
                first.transaction { first.execute("INSERT INTO test VALUES (3)") }
                first.query("SELECT * FROM test").use { assertFalse(it.next()); assertNull(it.long(0)) }
                next.query("SELECT count(*) FROM test").use { assertTrue(it.next()); assertEquals(1L, it.long(0)) }
            }
        } finally {
            first.close()
            other.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun closeWaitsForTransactionAndInvalidatesOutstandingCursors() = withFactory { factory ->
        val database = factory.open("transaction")
        database.execute("CREATE TABLE test(value INTEGER)")
        val executor = Executors.newFixedThreadPool(2)
        val inside = CountDownLatch(1)
        val finish = CountDownLatch(1)
        try {
            val writing = executor.submit {
                database.transaction {
                    database.execute("INSERT INTO test VALUES (1)")
                    inside.countDown()
                    check(finish.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(inside.await(5, TimeUnit.SECONDS))
            val closing = executor.submit { database.close() }
            assertFailsWith<TimeoutException> { closing.get(100, TimeUnit.MILLISECONDS) }
            finish.countDown()
            writing.get(5, TimeUnit.SECONDS)
            closing.get(5, TimeUnit.SECONDS)
            factory.open("transaction").use { next ->
                val cursor = next.query("SELECT value FROM test")
                assertTrue(cursor.next())
                next.close()
                assertFalse(cursor.next())
                assertNull(cursor.long(0))
                cursor.close()
            }
        } finally {
            finish.countDown()
            database.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun readersExecuteConcurrentlyWhileWriteTransactionHoldsWriterLock() = withFactory { factory ->
        val database = factory.open("wal-concurrency")
        database.execute("CREATE TABLE test(value INTEGER)")
        database.execute("INSERT INTO test VALUES (1)")
        val executor = Executors.newFixedThreadPool(2)
        val writerHolding = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        try {
            val writer = executor.submit<String?> {
                database.transaction {
                    database.execute("INSERT INTO test VALUES (2)")
                    // Active write session reuses writer connection and sees uncommitted writes.
                    val insideWriteRead = database.read { database.scalarString("SELECT count(*) FROM test") }
                    writerHolding.countDown()
                    check(releaseWriter.await(5, TimeUnit.SECONDS))
                    insideWriteRead
                }
            }
            assertTrue(writerHolding.await(5, TimeUnit.SECONDS))

            // Concurrent reader slot runs immediately against WAL snapshot without blocking on writerLock.
            val readerFuture = executor.submit<Triple<String?, String?, String?>> {
                database.readTransaction {
                    val count = database.scalarString("SELECT count(*) FROM test")
                    val queryOnly = database.scalarString("PRAGMA query_only")
                    val cacheSize = database.scalarString("PRAGMA cache_size")
                    Triple(count, queryOnly, cacheSize)
                }
            }
            val (visibleToReader, queryOnly, readerCache) = readerFuture.get(5, TimeUnit.SECONDS)
            assertEquals("1", visibleToReader)
            assertEquals("1", queryOnly)
            assertEquals("-4096", readerCache)

            releaseWriter.countDown()
            assertEquals("2", writer.get(5, TimeUnit.SECONDS))
            assertEquals("2", database.read { database.scalarString("SELECT count(*) FROM test") })
        } finally {
            releaseWriter.countDown()
            database.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun nestedReadReusesSingleLeasedSlotAndForbidsWriteUpgradeOrClose() {
        val directory = Files.createTempDirectory("piko-single-reader").toFile()
        val file = treeDatabaseFile(directory, "single-reader")
        val release = TreeDatabaseLeases.acquire(file)
        val pool = PikoSqlitePool.open(
            path = file.absolutePath,
            config = PikoSqlitePoolConfig(readerCount = 1, writerCacheSizeKb = 8192, tempStore = "MEMORY"),
            releaseLease = release,
        )
        try {
            pool.execute("CREATE TABLE test(v INTEGER)")
            pool.execute("INSERT INTO test VALUES (7)")

            val nestedValue = pool.read {
                assertFailsWith<IllegalStateException> { pool.execute("INSERT INTO test VALUES (8)") }
                assertFailsWith<IllegalStateException> { pool.transaction { pool.execute("INSERT INTO test VALUES (9)") } }
                assertFailsWith<IllegalStateException> { pool.checkpoint(SqliteCheckpointMode.PASSIVE) }
                assertFailsWith<IllegalStateException> { pool.query("PRAGMA wal_checkpoint(PASSIVE)") }
                assertFailsWith<IllegalStateException> { pool.close() }
                // Re-entrant read and readTransaction must reuse the same single ReaderSlot without deadlocking.
                pool.read {
                    pool.readTransaction {
                        pool.scalarString("SELECT v FROM test")
                    }
                }
            }
            assertEquals("7", nestedValue)

            pool.transaction {
                assertFailsWith<IllegalStateException> { pool.close() }
            }
        } finally {
            pool.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun closeWaitsForActiveReaderOnOtherThreadAndTruncatesWal() = withFactory { factory ->
        val database = factory.open("reader-drain")
        database.execute("CREATE TABLE test(value TEXT)")
        database.execute("INSERT INTO test VALUES (?)", listOf("x".repeat(8192)))
        val executor = Executors.newFixedThreadPool(2)
        val readerInside = CountDownLatch(1)
        val releaseReader = CountDownLatch(1)
        try {
            val reader = executor.submit<String?> {
                database.read {
                    val value = database.scalarString("SELECT length(value) FROM test")
                    readerInside.countDown()
                    check(releaseReader.await(5, TimeUnit.SECONDS))
                    value
                }
            }
            assertTrue(readerInside.await(5, TimeUnit.SECONDS))
            val closing = executor.submit { database.close() }
            assertFailsWith<TimeoutException> { closing.get(100, TimeUnit.MILLISECONDS) }
            releaseReader.countDown()
            assertEquals("8192", reader.get(5, TimeUnit.SECONDS))
            closing.get(5, TimeUnit.SECONDS)

            // Subsequent open succeeds immediately proving lease was released cleanly.
            factory.open("reader-drain").use { reopened ->
                assertEquals("8192", reopened.scalarString("SELECT length(value) FROM test"))
            }
        } finally {
            releaseReader.countDown()
            database.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun pinnedPreparedStatementSurvivesLruEvictionWhileCursorIsStepping() {
        val directory = Files.createTempDirectory("piko-stmt-pin").toFile()
        val file = treeDatabaseFile(directory, "stmt-pin")
        val release = TreeDatabaseLeases.acquire(file)
        val pool = PikoSqlitePool.open(
            path = file.absolutePath,
            config = PikoSqlitePoolConfig(readerCount = 1, writerCacheSizeKb = 8192, tempStore = "MEMORY", statementCacheSize = 2),
            releaseLease = release,
        )
        try {
            pool.execute("CREATE TABLE items(id INTEGER PRIMARY KEY, tag TEXT)")
            pool.transaction {
                for (i in 1..5) {
                    pool.execute("INSERT INTO items VALUES (?, ?)", listOf(i, "row-$i"))
                }
            }
            pool.read {
                pool.query("SELECT id, tag FROM items ORDER BY id").use { pinned ->
                    assertTrue(pinned.next())
                    assertEquals(1L, pinned.long(0))
                    // Exceed statementCacheSize = 2 with distinct SQL strings to trigger LRU eviction.
                    for (k in 1..6) {
                        assertEquals("row-1", pool.scalarString("SELECT tag FROM items WHERE id = 1 AND $k = $k"))
                    }
                    // Also open a re-entrant cursor on the exact same SQL as the pinned cursor.
                    pool.query("SELECT id, tag FROM items ORDER BY id").use { duplicate ->
                        assertTrue(duplicate.next())
                        assertEquals(1L, duplicate.long(0))
                    }
                    // Pinned cursor must continue stepping cleanly through all remaining rows.
                    val remaining = mutableListOf<Long>()
                    while (pinned.next()) {
                        remaining += pinned.long(0)!!
                    }
                    assertEquals(listOf(2L, 3L, 4L, 5L), remaining)
                }
            }
        } finally {
            pool.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun checkpointRunsSerializedAndKeepsWalAutoCheckpointEnabled() = withFactory { factory ->
        factory.open("checkpoint").use { database ->
            database.execute("CREATE TABLE payload(value TEXT)")
            database.transaction {
                repeat(16) {
                    database.execute("INSERT INTO payload VALUES (?)", listOf("a".repeat(2048)))
                }
            }
            val result = database.checkpoint(SqliteCheckpointMode.PASSIVE)
            assertEquals(0, result.busy)
            assertTrue(result.checkpointedFrames <= result.logFrames)
            assertEquals("4000", database.scalarString("PRAGMA wal_autocheckpoint"))
        }
    }
}
