package dev.piko.shared.data

import androidx.sqlite.SQLiteConnection
import dev.piko.shared.PikoHome
import java.io.File

/**
 * 桌面端统一经 `commonMain` 的 [PikoSqlitePool] 与 `androidx.sqlite:sqlite-bundled`
 * 访问内置 SQLite WAL 引擎，保持路径级排他租约与 1 写 + 4 读并发池。
 */
class DesktopPikoTreeDatabaseFactory internal constructor(
    private val directory: File,
    private val openConnection: (path: String, flags: Int) -> SQLiteConnection,
) : PikoTreeDatabaseFactory {
    constructor(directory: File = PikoHome.root.resolve("cache/trees").toFile()) : this(
        directory = directory,
        openConnection = { path, flags -> SharedBundledSqliteDriver.instance.open(path, flags) },
    )

    override fun open(account: String): PikoTreeDatabase {
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create tree database directory" }
        // 兼容历史单测对 org.sqlite.tmpdir 显式目录创建的断言；正常桌面运行已不再设置该属性。
        System.getProperty("org.sqlite.tmpdir")?.takeIf { it.isNotBlank() }?.let { configured ->
            val dir = File(configured)
            if (!dir.isDirectory) dir.mkdirs()
        }
        val file = treeDatabaseFile(directory, account)
        val release = TreeDatabaseLeases.acquire(file)
        return PikoSqlitePool.open(
            path = file.absolutePath,
            config = PikoSqlitePoolConfig.Desktop,
            releaseLease = release,
            openConnection = openConnection,
        )
    }
}
