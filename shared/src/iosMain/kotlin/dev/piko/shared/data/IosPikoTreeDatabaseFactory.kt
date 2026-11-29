@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.piko.shared.data

import dev.piko.shared.storage.ensureIosDirectory
import dev.piko.shared.sync.PortableDigest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import platform.Foundation.NSCondition

/**
 * iOS 端统一经 `commonMain` 的 [PikoSqlitePool] 与 `androidx.sqlite:sqlite-bundled`
 * 访问内置 SQLite WAL 引擎，保留路径级排他租约与 1 写 + 2 读并发池。
 */
class IosPikoTreeDatabaseFactory(private val directory: String) : PikoTreeDatabaseFactory {
    override fun open(account: String): PikoTreeDatabase {
        ensureIosDirectory(directory)
        val prefix = account.map { if (it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9') it else '_' }
            .joinToString("").take(24).ifEmpty { "account" }
        val hash = PortableDigest.sha256(account.encodeToByteArray()).take(8)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        val file = Path(SystemFileSystem.resolve(Path(directory)), "drive-tree-$prefix-$hash.db").toString()
        val release = IosTreeDatabaseLeases.acquire(file)
        return PikoSqlitePool.open(
            path = file,
            config = PikoSqlitePoolConfig.Ios,
            releaseLease = release,
        )
    }
}

/** A connection may close on another thread, so a thread-owned mutex cannot represent its lease. */
private object IosTreeDatabaseLeases {
    private val condition = NSCondition()
    private val paths = mutableSetOf<String>()

    fun acquire(path: String): () -> Unit {
        condition.lock()
        try {
            while (path in paths) condition.wait()
            paths.add(path)
        } finally {
            condition.unlock()
        }
        return {
            condition.lock()
            try {
                paths.remove(path)
                condition.broadcast()
            } finally {
                condition.unlock()
            }
        }
    }
}
