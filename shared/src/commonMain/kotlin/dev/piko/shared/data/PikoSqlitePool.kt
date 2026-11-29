package dev.piko.shared.data

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_CREATE
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READWRITE
import dev.piko.shared.util.PikoConditionLock
import dev.piko.shared.util.PikoLock
import dev.piko.shared.util.PikoThreadLocal
import dev.piko.shared.util.withConditionLock
import dev.piko.shared.util.withPikoLock

internal data class PikoSqlitePoolConfig(
    val readerCount: Int,
    val writerCacheSizeKb: Int,
    val readerCacheSizeKb: Int = 4096,
    val tempStore: String,
    val busyTimeoutMs: Int = 5000,
    val walAutoCheckpointPages: Int = 4000,
    val statementCacheSize: Int = 64,
) {
    companion object {
        val Desktop = PikoSqlitePoolConfig(
            readerCount = 4,
            writerCacheSizeKb = 16384,
            tempStore = "MEMORY",
        )
        val Android = PikoSqlitePoolConfig(
            readerCount = 2,
            writerCacheSizeKb = 8192,
            tempStore = "DEFAULT",
        )
        val Ios = PikoSqlitePoolConfig(
            readerCount = 2,
            writerCacheSizeKb = 8192,
            tempStore = "MEMORY",
        )
    }
}

internal object SharedBundledSqliteDriver {
    val instance: BundledSQLiteDriver by lazy { BundledSQLiteDriver() }
}

/**
 * 统一跨平台 WAL `1 Writer + N Readers` 连接池，构建在 `androidx.sqlite:sqlite-bundled` 之上。
 *
 * 并发与安全契约：
 * - 唯一写连接先完成打开、WAL 模式确认与启动配置后，才允许读槽位懒创建接入。
 * - 每个 [ReaderSlot] 按完整 `read {}` / `readTransaction {}` 作用域或独立游标生命周期独占租借；
 *   槽位内的准备语句缓存通过活跃引用计数钉住，正在步进的语句绝不会被 LRU 淘汰。
 * - 显式线程局部会话状态维护单向锁序：活跃写事务内嵌套 `read`/`query` 复用写连接，
 *   活跃读槽位内嵌套 `read`/`query` 复用同一读槽位，读会话内发起写操作或事务内关闭库立即抛错。
 * - 全部 `wal_checkpoint` 操作严格在唯一写连接的 `writerLock` 内串行执行，并始终保持
 *   `wal_autocheckpoint` 开启；长读快照仍会阻止 WAL 回收，调用方应及时结束读取。
 */
internal class PikoSqlitePool private constructor(
    private val path: String,
    private val config: PikoSqlitePoolConfig,
    private val openConnection: (path: String, flags: Int) -> SQLiteConnection,
    private val writerSlot: SqliteConnectionSlot,
    private val releaseLease: () -> Unit,
) : PikoTreeDatabase {

    private class ThreadSession {
        var writeDepth: Int = 0
        var writeTxDepth: Int = 0
        var readSlot: ReaderSlot? = null
        var readDepth: Int = 0
        var readTxDepth: Int = 0
        val standaloneCursors = mutableListOf<StandaloneReaderCursor>()

        fun isEmpty(): Boolean =
            writeDepth == 0 && writeTxDepth == 0 && readSlot == null && readDepth == 0 &&
                readTxDepth == 0 && standaloneCursors.isEmpty()
    }

    private class ReaderSlot(
        val slot: SqliteConnectionSlot,
    )

    private val writerLock = PikoLock()
    private val poolLock = PikoConditionLock()
    private val threadSession = PikoThreadLocal<ThreadSession>()

    private val allReaders = mutableListOf<ReaderSlot>()
    private val idleReaders = ArrayDeque<ReaderSlot>()
    private var createdReaders = 0
    private var openingReaders = 0
    private var activeReaderLeases = 0
    private var closing = false
    private var closed = false
    private var leaseReleased = false

    private fun currentSessionOrNull(): ThreadSession? = threadSession.get()

    private fun currentSession(): ThreadSession =
        threadSession.get() ?: ThreadSession().also { threadSession.set(it) }

    private fun cleanupSessionIfEmpty(session: ThreadSession) {
        if (currentSessionOrNull() === session && withConditionLock(poolLock) { session.isEmpty() }) threadSession.set(null)
    }

    private fun isClosingOrClosed(): Boolean = withConditionLock(poolLock) { closing || closed }

    private fun releaseLeaseOnce() {
        val shouldRelease = withConditionLock(poolLock) {
            if (leaseReleased) false
            else {
                leaseReleased = true
                true
            }
        }
        if (shouldRelease) releaseLease()
    }

    override fun execute(sql: String, parameters: List<Any?>) {
        val existing = currentSessionOrNull()
        if (existing != null && (existing.readSlot != null || existing.readDepth > 0)) {
            throw IllegalStateException("Cannot execute write SQL inside an active read session")
        }
        writerLock.lock()
        val session = existing ?: currentSession()
        val nested = session.writeDepth > 0
        session.writeDepth++
        try {
            if (closed || (!nested && isClosingOrClosed())) return
            writerSlot.executeRaw(sql, parameters)
        } finally {
            session.writeDepth--
            cleanupSessionIfEmpty(session)
            writerLock.unlock()
        }
    }

    override fun <T> transaction(block: () -> T): T {
        val existing = currentSessionOrNull()
        if (existing != null && (existing.readSlot != null || existing.readDepth > 0)) {
            throw IllegalStateException("Cannot start a write transaction inside an active read session")
        }
        writerLock.lock()
        val session = existing ?: currentSession()
        val nested = session.writeDepth > 0
        if (closed || (!nested && isClosingOrClosed())) {
            cleanupSessionIfEmpty(session)
            writerLock.unlock()
            return block()
        }
        val depth = session.writeTxDepth
        val savepoint = "piko_tree_$depth"
        session.writeDepth++
        session.writeTxDepth++
        var begun = false
        try {
            if (depth == 0) {
                writerSlot.executeRaw("BEGIN IMMEDIATE", emptyList())
            } else {
                writerSlot.executeRaw("SAVEPOINT $savepoint", emptyList())
            }
            begun = true
            val result = block()
            if (depth == 0) {
                writerSlot.executeRaw("COMMIT", emptyList())
            } else {
                writerSlot.executeRaw("RELEASE SAVEPOINT $savepoint", emptyList())
            }
            return result
        } catch (error: Throwable) {
            if (begun) {
                try {
                    if (depth == 0) {
                        writerSlot.executeRaw("ROLLBACK", emptyList())
                    } else {
                        writerSlot.executeRaw("/*sp*/ ROLLBACK TO SAVEPOINT $savepoint", emptyList())
                        writerSlot.executeRaw("RELEASE SAVEPOINT $savepoint", emptyList())
                    }
                } catch (rollback: Throwable) {
                    error.addSuppressed(rollback)
                }
            }
            throw error
        } finally {
            session.writeTxDepth--
            session.writeDepth--
            cleanupSessionIfEmpty(session)
            writerLock.unlock()
        }
    }

    override fun <T> read(block: () -> T): T {
        val existing = currentSessionOrNull()
        if (existing != null && existing.writeDepth > 0) {
            return block()
        }
        if (existing != null && existing.readSlot != null) {
            existing.readDepth++
            return try {
                block()
            } finally {
                existing.readDepth--
                cleanupSessionIfEmpty(existing)
            }
        }
        val leased = acquireReaderSlot() ?: return block()
        val session = existing ?: currentSession()
        session.readSlot = leased
        session.readDepth = 1
        return try {
            block()
        } finally {
            try {
                leased.slot.closeLeakedCursors()
            } finally {
                session.readDepth = 0
                session.readSlot = null
                cleanupSessionIfEmpty(session)
                releaseReaderSlot(leased)
            }
        }
    }

    override fun <T> readTransaction(block: () -> T): T {
        val existing = currentSessionOrNull()
        if (existing != null && existing.writeDepth > 0) {
            return block()
        }
        return read {
            val session = currentSessionOrNull()
            val leased = session?.readSlot ?: return@read block()
            val outerReadTx = session.readTxDepth == 0
            session.readTxDepth++
            var begun = false
            try {
                if (outerReadTx) {
                    leased.slot.executeRaw("BEGIN DEFERRED", emptyList())
                    begun = true
                }
                val result = block()
                if (begun) {
                    leased.slot.executeRaw("COMMIT", emptyList())
                }
                result
            } catch (error: Throwable) {
                if (begun) {
                    try {
                        leased.slot.executeRaw("ROLLBACK", emptyList())
                    } catch (rollback: Throwable) {
                        error.addSuppressed(rollback)
                    }
                }
                throw error
            } finally {
                session.readTxDepth--
            }
        }
    }

    override fun checkpoint(mode: SqliteCheckpointMode): SqliteCheckpointResult {
        val existing = currentSessionOrNull()
        if (existing != null && (existing.readSlot != null || existing.readDepth > 0)) {
            throw IllegalStateException("Cannot run WAL checkpoint inside an active read session")
        }
        writerLock.lock()
        val session = existing ?: currentSession()
        val nested = session.writeDepth > 0
        session.writeDepth++
        try {
            if (closed || (!nested && isClosingOrClosed())) {
                return SqliteCheckpointResult(0, 0, 0)
            }
            return writerSlot.runCheckpoint(mode)
        } finally {
            session.writeDepth--
            cleanupSessionIfEmpty(session)
            writerLock.unlock()
        }
    }

    override fun query(sql: String, parameters: List<Any?>): PikoTreeCursor {
        val trimmed = sql.trimStart()
        val isPragma = trimmed.startsWith("PRAGMA", ignoreCase = true)
        val isCheckpointPragma = isPragma && trimmed.contains("wal_checkpoint", ignoreCase = true)
        val session = currentSessionOrNull()

        if (isCheckpointPragma && session != null && (session.readSlot != null || session.readDepth > 0)) {
            throw IllegalStateException("Cannot run WAL checkpoint inside an active read session")
        }

        // Active write session: run directly on the writer connection so uncommitted writes are visible.
        if (session != null && session.writeDepth > 0) {
            if (closed) return EmptyTreeCursor
            return writerSlot.queryRaw(sql, parameters)
        }

        // Active read session: reuse the exclusively leased reader slot without borrowing a second slot.
        if (session != null && session.readSlot != null) {
            if (closed) return EmptyTreeCursor
            return session.readSlot!!.slot.queryRaw(sql, parameters)
        }

        // Standalone PRAGMA queries (e.g. wal_checkpoint, journal_mode, cache_size) run serialized on the writer
        // connection and return a small materialized cursor so writerLock is never held across caller iteration.
        if (isPragma) {
            return queryPragmaOnWriter(sql, parameters)
        }

        // Standalone query outside read{}/transaction{}: lease a ReaderSlot exclusively until cursor.close().
        val leased = acquireReaderSlot() ?: return EmptyTreeCursor
        val rawCursor = try {
            leased.slot.queryRaw(sql, parameters)
        } catch (error: Throwable) {
            releaseReaderSlot(leased)
            throw error
        }
        val activeSession = session ?: currentSession()
        val wrapped = StandaloneReaderCursor(leased, rawCursor, activeSession)
        withConditionLock(poolLock) { activeSession.standaloneCursors.add(wrapped) }
        return wrapped
    }

    override fun scalarString(sql: String, parameters: List<Any?>): String? {
        val trimmed = sql.trimStart()
        val isPragma = trimmed.startsWith("PRAGMA", ignoreCase = true)
        val isCheckpointPragma = isPragma && trimmed.contains("wal_checkpoint", ignoreCase = true)
        val session = currentSessionOrNull()

        if (isCheckpointPragma && session != null && (session.readSlot != null || session.readDepth > 0)) {
            throw IllegalStateException("Cannot run WAL checkpoint inside an active read session")
        }
        if (session != null && session.writeDepth > 0) {
            return if (closed) null else writerSlot.scalarStringRaw(sql, parameters)
        }
        if (session != null && session.readSlot != null) {
            return if (closed) null else session.readSlot!!.slot.scalarStringRaw(sql, parameters)
        }
        if (isPragma) {
            writerLock.lock()
            val activeSession = session ?: currentSession()
            activeSession.writeDepth++
            return try {
                if (closed || isClosingOrClosed()) null else writerSlot.scalarStringRaw(sql, parameters)
            } finally {
                activeSession.writeDepth--
                cleanupSessionIfEmpty(activeSession)
                writerLock.unlock()
            }
        }
        return read {
            val leased = currentSessionOrNull()?.readSlot ?: return@read null
            leased.slot.scalarStringRaw(sql, parameters)
        }
    }

    private fun queryPragmaOnWriter(sql: String, parameters: List<Any?>): PikoTreeCursor {
        writerLock.lock()
        val session = currentSession()
        session.writeDepth++
        return try {
            if (closed || isClosingOrClosed()) EmptyTreeCursor
            else writerSlot.materializeQuery(sql, parameters)
        } finally {
            session.writeDepth--
            cleanupSessionIfEmpty(session)
            writerLock.unlock()
        }
    }

    private fun acquireReaderSlot(): ReaderSlot? {
        var needCreate = false
        withConditionLock(poolLock) {
            while (true) {
                if (closing || closed) return null
                if (idleReaders.isNotEmpty()) {
                    val slot = idleReaders.removeFirst()
                    activeReaderLeases++
                    return slot
                }
                if (createdReaders + openingReaders < config.readerCount) {
                    openingReaders++
                    needCreate = true
                    break
                }
                poolLock.await()
            }
        }
        if (!needCreate) return null

        val opened = try {
            openReaderSlot()
        } catch (error: Throwable) {
            withConditionLock(poolLock) {
                openingReaders--
                poolLock.signalAll()
            }
            throw error
        }

        var shouldCloseOpened = false
        val leased = withConditionLock(poolLock) {
            if (closing || closed) {
                shouldCloseOpened = true
                null
            } else {
                openingReaders--
                createdReaders++
                allReaders.add(opened)
                activeReaderLeases++
                opened
            }
        }
        if (shouldCloseOpened) {
            try {
                opened.slot.closeAll()
            } finally {
                withConditionLock(poolLock) {
                    openingReaders--
                    poolLock.signalAll()
                }
            }
        }
        return leased
    }

    private fun releaseReaderSlot(slot: ReaderSlot) {
        withConditionLock(poolLock) {
            activeReaderLeases--
            if (!closed) {
                idleReaders.addLast(slot)
            }
            poolLock.signalAll()
        }
    }

    private fun openReaderSlot(): ReaderSlot {
        val connection = openConnection(path, SQLITE_OPEN_READONLY)
        val slot = SqliteConnectionSlot(connection, config.statementCacheSize)
        try {
            slot.executeRaw("PRAGMA busy_timeout=${config.busyTimeoutMs}", emptyList())
            slot.executeRaw("PRAGMA query_only=ON", emptyList())
            slot.executeRaw("PRAGMA temp_store=${config.tempStore}", emptyList())
            slot.executeRaw("PRAGMA cache_size=-${config.readerCacheSizeKb}", emptyList())
            return ReaderSlot(slot)
        } catch (error: Throwable) {
            try {
                slot.closeAll()
            } catch (cleanup: Throwable) {
                error.addSuppressed(cleanup)
            }
            throw error
        }
    }

    override fun close() {
        val session = currentSessionOrNull()
        if (session != null) {
            check(session.writeTxDepth == 0) { "Cannot close a tree database from inside its transaction" }
            check(session.readDepth == 0) { "Cannot close a tree database from inside an active read session" }
        }

        // 先归还本线程游标，再等待其他关闭者，避免关闭者等待我们持有的租约。
        withConditionLock(poolLock) { session?.standaloneCursors?.toList().orEmpty() }.forEach { it.close() }

        val becameCloser = withConditionLock(poolLock) {
            if (closed) return
            if (closing) {
                while (!closed) poolLock.await()
                return
            }
            closing = true
            poolLock.signalAll()
            true
        }
        if (!becameCloser) return

        var failure: Throwable? = null
        fun record(error: Throwable) {
            val prev = failure
            if (prev == null) failure = error else prev.addSuppressed(error)
        }

        try {
            val readersToClose = withConditionLock(poolLock) {
                while (activeReaderLeases > 0 || openingReaders > 0) {
                    poolLock.await()
                }
                val snapshot = allReaders.toList()
                allReaders.clear()
                idleReaders.clear()
                snapshot
            }

            for (reader in readersToClose) {
                try {
                    reader.slot.closeAll()
                } catch (error: Throwable) {
                    record(error)
                }
            }

            writerLock.lock()
            try {
                try {
                    writerSlot.closeLeakedCursors()
                } catch (error: Throwable) {
                    record(error)
                }
                runCatching { writerSlot.runCheckpoint(SqliteCheckpointMode.TRUNCATE) }
                try {
                    writerSlot.closeAll()
                } catch (error: Throwable) {
                    record(error)
                }
            } finally {
                writerLock.unlock()
            }
        } finally {
            try {
                releaseLeaseOnce()
            } catch (error: Throwable) {
                record(error)
            } finally {
                withConditionLock(poolLock) {
                    closed = true
                    poolLock.signalAll()
                }
            }
        }

        failure?.let { throw it }
    }

    private inner class StandaloneReaderCursor(
        private val leased: ReaderSlot,
        private val delegate: PikoTreeCursor,
        private val ownerSession: ThreadSession,
    ) : PikoTreeCursor {
        private val cursorLock = PikoLock()
        private var cursorClosed = false

        override fun next(): Boolean = withPikoLock(cursorLock) { if (cursorClosed) false else delegate.next() }

        override fun string(index: Int): String? = withPikoLock(cursorLock) { if (cursorClosed) null else delegate.string(index) }

        override fun long(index: Int): Long? = withPikoLock(cursorLock) { if (cursorClosed) null else delegate.long(index) }

        override fun close(): Unit = withPikoLock(cursorLock) {
            if (cursorClosed) return
            cursorClosed = true
            withConditionLock(poolLock) { ownerSession.standaloneCursors.remove(this) }
            cleanupSessionIfEmpty(ownerSession)
            try {
                delegate.close()
            } finally {
                releaseReaderSlot(leased)
            }
        }
    }

    companion object {
        fun open(
            path: String,
            config: PikoSqlitePoolConfig,
            releaseLease: () -> Unit,
            openConnection: (path: String, flags: Int) -> SQLiteConnection = { dbPath, flags ->
                SharedBundledSqliteDriver.instance.open(dbPath, flags)
            },
        ): PikoSqlitePool {
            var writerSlot: SqliteConnectionSlot? = null
            try {
                val connection = openConnection(path, SQLITE_OPEN_READWRITE or SQLITE_OPEN_CREATE)
                val slot = SqliteConnectionSlot(connection, config.statementCacheSize)
                writerSlot = slot
                slot.executeRaw("PRAGMA busy_timeout=${config.busyTimeoutMs}", emptyList())
                val journalMode = slot.scalarStringRaw("PRAGMA journal_mode=WAL", emptyList())?.lowercase()
                check(journalMode == "wal") { "Cannot enable SQLite WAL (got: $journalMode)" }
                slot.executeRaw("PRAGMA synchronous=NORMAL", emptyList())
                slot.executeRaw("PRAGMA temp_store=${config.tempStore}", emptyList())
                slot.executeRaw("PRAGMA cache_size=-${config.writerCacheSizeKb}", emptyList())
                slot.executeRaw("PRAGMA wal_autocheckpoint=${config.walAutoCheckpointPages}", emptyList())
                return PikoSqlitePool(path, config, openConnection, slot, releaseLease)
            } catch (error: Throwable) {
                try {
                    try {
                        writerSlot?.closeAll()
                    } finally {
                        releaseLease()
                    }
                } catch (cleanup: Throwable) {
                    error.addSuppressed(cleanup)
                }
                throw error
            }
        }
    }
}

/**
 * 单连接准备语句缓存与游标生命周期管理器，原生调用由槽位锁串行化。
 * 活跃中的语句通过 [CachedStatement.pinCount] 钉住，LRU 淘汰仅回收空闲语句，绝不释放步进中的游标语句。
 */
internal class SqliteConnectionSlot(
    private val connection: SQLiteConnection,
    private val maxCachedStatements: Int,
) {
    private class CachedStatement(
        val sql: String,
        val stmt: SQLiteStatement,
        var pinCount: Int = 0,
        var retired: Boolean = false,
    )

    private val accessLock = PikoLock()

    private val writeCache = LinkedHashMap<String, CachedStatement>()
    private val queryCache = LinkedHashMap<String, CachedStatement>()
    private val openCursors = mutableSetOf<SlotCursor>()
    private var connectionClosed = false

    private fun isSchemaChanging(sql: String): Boolean {
        val upper = sql.trimStart()
        return upper.startsWith("DROP ", ignoreCase = true) ||
            upper.startsWith("ALTER ", ignoreCase = true) ||
            upper.startsWith("CREATE ", ignoreCase = true) ||
            upper.startsWith("VACUUM", ignoreCase = true) ||
            upper.startsWith("ATTACH ", ignoreCase = true) ||
            upper.startsWith("DETACH ", ignoreCase = true)
    }

    private fun isCacheableWrite(sql: String): Boolean {
        if (sql.length > 1024) return false
        val trimmed = sql.trimStart()
        return trimmed.startsWith("INSERT", ignoreCase = true) ||
            trimmed.startsWith("UPDATE", ignoreCase = true) ||
            trimmed.startsWith("DELETE", ignoreCase = true)
    }

    private fun isCacheableQuery(sql: String): Boolean {
        if (sql.length > 2048) return false
        val trimmed = sql.trimStart()
        return !trimmed.startsWith("PRAGMA", ignoreCase = true) &&
            !trimmed.startsWith("EXPLAIN", ignoreCase = true)
    }

    private fun invalidateCaches() {
        retireAll(writeCache)
        retireAll(queryCache)
    }

    private fun retireAll(cache: LinkedHashMap<String, CachedStatement>) {
        val entries = cache.values.toList()
        cache.clear()
        for (entry in entries) {
            entry.retired = true
            if (entry.pinCount == 0) {
                runCatching { entry.stmt.close() }
            }
        }
    }

    private fun evictIfNeeded(cache: LinkedHashMap<String, CachedStatement>) {
        if (cache.size <= maxCachedStatements) return
        val iter = cache.entries.iterator()
        while (cache.size > maxCachedStatements && iter.hasNext()) {
            val candidate = iter.next().value
            if (candidate.pinCount == 0) {
                iter.remove()
                runCatching { candidate.stmt.close() }
            }
        }
    }

    fun executeRaw(sql: String, parameters: List<Any?>) {
        accessLock.lock()
        try {
        if (connectionClosed) return
        if (isSchemaChanging(sql)) {
            invalidateCaches()
        }
        if (!isCacheableWrite(sql)) {
            val stmt = connection.prepare(sql)
            try {
                stmt.bindParameters(parameters)
                while (stmt.step()) Unit
            } finally {
                stmt.close()
            }
            return
        }
        val existing = writeCache[sql]
        if (existing != null && existing.pinCount > 0) {
            val temp = connection.prepare(sql)
            try {
                temp.bindParameters(parameters)
                while (temp.step()) Unit
            } finally {
                temp.close()
            }
            return
        }
        val entry = if (existing != null) {
            writeCache.remove(sql)
            writeCache[sql] = existing
            existing
        } else {
            val created = CachedStatement(sql, connection.prepare(sql))
            writeCache[sql] = created
            created
        }
        entry.pinCount++
        evictIfNeeded(writeCache)
        var healthy = false
        try {
            entry.stmt.reset()
            entry.stmt.clearBindings()
            entry.stmt.bindParameters(parameters)
            while (entry.stmt.step()) Unit
            entry.stmt.reset()
            entry.stmt.clearBindings()
            healthy = true
        } finally {
            entry.pinCount--
            if (!healthy || entry.retired) {
                if (writeCache[sql] === entry) writeCache.remove(sql)
                runCatching { entry.stmt.close() }
            }
        }
    
        } finally {
            accessLock.unlock()
        }
    }

    fun queryRaw(sql: String, parameters: List<Any?>): PikoTreeCursor {
        accessLock.lock()
        try {
        if (connectionClosed) return EmptyTreeCursor
        if (!isCacheableQuery(sql)) {
            return openUncachedCursor(sql, parameters)
        }
        val existing = queryCache[sql]
        if (existing != null && existing.pinCount > 0) {
            return openUncachedCursor(sql, parameters)
        }
        val entry = if (existing != null) {
            queryCache.remove(sql)
            queryCache[sql] = existing
            existing
        } else {
            val created = CachedStatement(sql, connection.prepare(sql))
            queryCache[sql] = created
            created
        }
        entry.pinCount++
        evictIfNeeded(queryCache)
        try {
            entry.stmt.reset()
            entry.stmt.clearBindings()
            entry.stmt.bindParameters(parameters)
        } catch (error: Throwable) {
            entry.pinCount--
            entry.retired = true
            if (queryCache[sql] === entry) queryCache.remove(sql)
            runCatching { entry.stmt.close() }
            throw error
        }
        val cursor = SlotCursor(entry.stmt, cachedEntry = entry)
        openCursors.add(cursor)
        return cursor
    
        } finally {
            accessLock.unlock()
        }
    }

    private fun openUncachedCursor(sql: String, parameters: List<Any?>): PikoTreeCursor {
        val stmt = connection.prepare(sql)
        try {
            stmt.bindParameters(parameters)
        } catch (error: Throwable) {
            runCatching { stmt.close() }
            throw error
        }
        val cursor = SlotCursor(stmt, cachedEntry = null)
        openCursors.add(cursor)
        return cursor
    }

    fun scalarStringRaw(sql: String, parameters: List<Any?>): String? {
        accessLock.lock()
        try {
        if (connectionClosed) return null
        queryRaw(sql, parameters).use { cursor ->
            return if (cursor.next()) cursor.string(0) else null
        }
    
        } finally {
            accessLock.unlock()
        }
    }

    fun runCheckpoint(mode: SqliteCheckpointMode): SqliteCheckpointResult {
        accessLock.lock()
        try {
        if (connectionClosed) return SqliteCheckpointResult(0, 0, 0)
        val stmt = connection.prepare("PRAGMA wal_checkpoint(${mode.sqlKeyword})")
        return try {
            if (!stmt.step()) {
                SqliteCheckpointResult(0, 0, 0)
            } else {
                SqliteCheckpointResult(
                    busy = if (stmt.isNull(0)) 0 else stmt.getLong(0).toInt(),
                    logFrames = if (stmt.isNull(1)) 0 else stmt.getLong(1).toInt(),
                    checkpointedFrames = if (stmt.isNull(2)) 0 else stmt.getLong(2).toInt(),
                )
            }
        } finally {
            stmt.close()
        }
    
        } finally {
            accessLock.unlock()
        }
    }

    fun materializeQuery(sql: String, parameters: List<Any?>): PikoTreeCursor {
        accessLock.lock()
        try {
        if (connectionClosed) return EmptyTreeCursor
        val stmt = connection.prepare(sql)
        return try {
            stmt.bindParameters(parameters)
            val rows = mutableListOf<Array<CellValue>>()
            val columnCount = stmt.getColumnCount()
            while (stmt.step()) {
                val row = Array(columnCount) { index ->
                    if (stmt.isNull(index)) {
                        CellValue(string = null, long = null)
                    } else {
                        CellValue(
                            string = stmt.getText(index),
                            long = runCatching { stmt.getLong(index) }.getOrNull(),
                        )
                    }
                }
                rows.add(row)
            }
            MaterializedCursor(rows)
        } finally {
            stmt.close()
        }
    
        } finally {
            accessLock.unlock()
        }
    }

    fun closeLeakedCursors() {
        accessLock.lock()
        try {
        if (openCursors.isEmpty()) return
        val snapshot = openCursors.toList()
        for (cursor in snapshot) {
            runCatching { cursor.close() }
        }
    
        } finally {
            accessLock.unlock()
        }
    }

    fun closeAll() {
        accessLock.lock()
        try {
        if (connectionClosed) return
        connectionClosed = true
        var failure: Throwable? = null
        fun record(error: Throwable) {
            val prev = failure
            if (prev == null) failure = error else prev.addSuppressed(error)
        }
        val snapshot = openCursors.toList()
        openCursors.clear()
        for (cursor in snapshot) {
            try {
                cursor.close()
            } catch (error: Throwable) {
                record(error)
            }
        }
        val writes = writeCache.values.toList()
        writeCache.clear()
        for (entry in writes) {
            entry.retired = true
            runCatching { entry.stmt.close() }
        }
        val queries = queryCache.values.toList()
        queryCache.clear()
        for (entry in queries) {
            entry.retired = true
            runCatching { entry.stmt.close() }
        }
        try {
            connection.close()
        } catch (error: Throwable) {
            record(error)
        }
        failure?.let { throw it }
    
        } finally {
            accessLock.unlock()
        }
    }

    private inner class SlotCursor(
        private val stmt: SQLiteStatement,
        private val cachedEntry: CachedStatement?,
    ) : PikoTreeCursor {
        private var closed = false
        private var exhausted = false

        override fun next(): Boolean = withPikoLock(accessLock) {
            if (closed || exhausted || connectionClosed) return false
            val hasRow = stmt.step()
            if (!hasRow) exhausted = true
            return hasRow
        }

        override fun string(index: Int): String? =
            withPikoLock(accessLock) { if (closed || connectionClosed || stmt.isNull(index)) null else stmt.getText(index) }

        override fun long(index: Int): Long? =
            withPikoLock(accessLock) { if (closed || connectionClosed || stmt.isNull(index)) null else stmt.getLong(index) }

        override fun close(): Unit = withPikoLock(accessLock) {
            if (closed) return
            closed = true
            openCursors.remove(this)
            if (cachedEntry != null) {
                cachedEntry.pinCount--
                val resetOk = if (connectionClosed || cachedEntry.retired) {
                    false
                } else {
                    runCatching {
                        stmt.reset()
                        stmt.clearBindings()
                    }.isSuccess
                }
                if (!resetOk) {
                    cachedEntry.retired = true
                    if (queryCache[cachedEntry.sql] === cachedEntry) queryCache.remove(cachedEntry.sql)
                    runCatching { stmt.close() }
                }
                evictIfNeeded(queryCache)
            } else {
                runCatching { stmt.close() }
            }
        }
    }

    private class CellValue(
        val string: String?,
        val long: Long?,
    )

    private class MaterializedCursor(
        private val rows: List<Array<CellValue>>,
    ) : PikoTreeCursor {
        private var cursorIndex = -1
        private var closed = false

        override fun next(): Boolean {
            if (closed) return false
            val nextIndex = cursorIndex + 1
            if (nextIndex >= rows.size) {
                cursorIndex = rows.size
                return false
            }
            cursorIndex = nextIndex
            return true
        }

        override fun string(index: Int): String? {
            if (closed || cursorIndex !in rows.indices) return null
            val row = rows[cursorIndex]
            return if (index in row.indices) row[index].string else null
        }

        override fun long(index: Int): Long? {
            if (closed || cursorIndex !in rows.indices) return null
            val row = rows[cursorIndex]
            return if (index in row.indices) row[index].long else null
        }

        override fun close() {
            closed = true
        }
    }
}

private fun SQLiteStatement.bindParameters(parameters: List<Any?>) {
    parameters.forEachIndexed { index, value ->
        val slot = index + 1
        when (value) {
            null -> bindNull(slot)
            is ByteArray -> bindBlob(slot, value)
            is Boolean -> bindLong(slot, if (value) 1L else 0L)
            is Byte, is Short, is Int, is Long -> bindLong(slot, (value as Number).toLong())
            is Float, is Double -> bindDouble(slot, (value as Number).toDouble())
            is String -> bindText(slot, value)
            else -> error("Unsupported SQLite parameter type: ${value::class}")
        }
    }
}
