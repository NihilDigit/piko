package dev.piko.shared.data

import androidx.sqlite.SQLiteConnection
import java.io.File

/**
 * Android 端统一经 `commonMain` 的 [PikoSqlitePool] 与 `androidx.sqlite:sqlite-bundled`
 * 访问内置 SQLite WAL 引擎，保持路径级排他租约与 1 写 + 2 读并发池。
 */
class AndroidPikoTreeDatabaseFactory internal constructor(
    private val directory: File,
    private val openConnection: (path: String, flags: Int) -> SQLiteConnection,
) : PikoTreeDatabaseFactory {
    constructor(directory: File) : this(
        directory = directory,
        openConnection = { path, flags -> SharedBundledSqliteDriver.instance.open(path, flags) },
    )

    override fun open(account: String): PikoTreeDatabase {
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create tree database directory" }
        val file = treeDatabaseFile(directory, account)
        val release = TreeDatabaseLeases.acquire(file)
        return PikoSqlitePool.open(
            path = file.absolutePath,
            config = PikoSqlitePoolConfig.Android,
            releaseLease = release,
            openConnection = openConnection,
        )
    }
}
