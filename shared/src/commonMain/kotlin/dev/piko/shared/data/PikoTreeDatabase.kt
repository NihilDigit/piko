package dev.piko.shared.data

interface PikoTreeDatabaseFactory {
    fun open(account: String): PikoTreeDatabase
}

enum class SqliteCheckpointMode(val sqlKeyword: String) {
    PASSIVE("PASSIVE"),
    FULL("FULL"),
    RESTART("RESTART"),
    TRUNCATE("TRUNCATE"),
}

data class SqliteCheckpointResult(
    val busy: Int,
    val logFrames: Int,
    val checkpointedFrames: Int,
)

/** Synchronous SQLite access. Column indices are zero-based; callers must close cursors. */
interface PikoTreeDatabase : AutoCloseable {
    fun execute(sql: String, parameters: List<Any?> = emptyList())
    fun <T> transaction(block: () -> T): T
    fun <T> read(block: () -> T): T = block()
    fun <T> readTransaction(block: () -> T): T = read(block)
    fun checkpoint(mode: SqliteCheckpointMode = SqliteCheckpointMode.PASSIVE): SqliteCheckpointResult {
        query("PRAGMA wal_checkpoint(${mode.sqlKeyword})").use { cursor ->
            if (!cursor.next()) return SqliteCheckpointResult(0, 0, 0)
            return SqliteCheckpointResult(
                busy = (cursor.long(0) ?: 0L).toInt(),
                logFrames = (cursor.long(1) ?: 0L).toInt(),
                checkpointedFrames = (cursor.long(2) ?: 0L).toInt(),
            )
        }
    }
    fun query(sql: String, parameters: List<Any?> = emptyList()): PikoTreeCursor
    fun scalarString(sql: String, parameters: List<Any?> = emptyList()): String? {
        val cursor = query(sql, parameters)
        return try {
            if (cursor.next()) cursor.string(0) else null
        } finally {
            cursor.close()
        }
    }
    override fun close()
}

interface PikoTreeCursor : AutoCloseable {
    fun next(): Boolean
    fun string(index: Int): String?
    fun long(index: Int): Long?
    override fun close()
}

internal object EmptyTreeCursor : PikoTreeCursor {
    override fun next() = false
    override fun string(index: Int): String? = null
    override fun long(index: Int): Long? = null
    override fun close() = Unit
}
