package dev.piko.shared.media

import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 基于 `java.io.RandomAccessFile` 的本机视频随机访问数据源，供单窗 VAD 在本机播放场景解码音频。
 */
class LocalFileRandomAccessSource(
    path: String,
) : RandomAccessMediaSource {
    private val raf = RandomAccessFile(path, "r")
    private val lock = Mutex()
    override val size: Long = raf.length()

    override suspend fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int =
        withContext(Dispatchers.IO) {
            lock.withLock {
                if (position >= size) return@withLock -1
                raf.seek(position)
                raf.read(buffer, offset, length)
            }
        }

    override fun close() {
        runCatching { raf.close() }
    }
}
