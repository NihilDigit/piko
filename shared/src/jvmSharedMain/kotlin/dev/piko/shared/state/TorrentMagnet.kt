package dev.piko.shared.state

import dev.piko.shared.log.PikoLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/**
 * 把 .torrent 文件换成磁力链接。离线任务只吃磁力 URL，SDK 也没有上传种子的接口，但 infohash
 * 就是 info 字典原始字节的 SHA-1，本地算出来即可，PikPak 按 hash 解析文件列表。
 *
 * 必须对文件里原样的字节求哈希：解码再编码回去，键序或整数写法稍有不同 hash 就对不上，
 * 所以这里只扫描出 info 值的字节区间，不构建对象。
 */
object TorrentMagnet {
    private const val TAG = "TorrentMagnet"
    const val MAX_TORRENT_BYTES: Int = TorrentMagnetParser.MAX_TORRENT_BYTES

    fun fromFile(file: File): String? {
        if (!file.isFile) return null
        val fileLength = file.length()
        if (fileLength <= 0L || fileLength > MAX_TORRENT_BYTES) {
            PikoLog.w(TAG, "Rejected torrent file outside size limit ($fileLength bytes)")
            return null
        }
        val bytes = runCatching {
            file.inputStream().use { readBoundedBytes(it, MAX_TORRENT_BYTES) }
        }.onFailure {
            PikoLog.w(TAG, "Failed to read torrent file (${it::class.simpleName})", it)
        }.getOrNull()
        if (bytes == null) {
            PikoLog.w(TAG, "Rejected torrent file exceeding $MAX_TORRENT_BYTES bytes while reading")
            return null
        }
        return fromBytes(bytes)
    }

    /** 从流中有界读取最多 [maxBytes] 字节；若输入超出上限则立即中止并返回 null。 */
    fun readBoundedBytes(input: InputStream, maxBytes: Int = MAX_TORRENT_BYTES): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            if (read > maxBytes - total) return null
            out.write(buffer, 0, read)
            total += read
        }
        return out.toByteArray()
    }

    /**
     * 解析 bencode 种子字节并返回 BitTorrent v1 `urn:btih` 磁力链接；非种子、内容截断或不含 v1 `info` 块时返回 null：
     * - [Scanner] 校验边界、长度整数与最大嵌套深度 [MAX_BENCODE_DEPTH]，畸形数据抛出的异常由外层 `runCatching` 捕获并转为 null；
     * - 仅对 `info` 原始字节求 SHA-1（v1 协议），纯 v2 种子无传统 `info` 块时返回 null（v1+v2 混合种子按其 v1 `info` 计算）。
     */
    fun fromBytes(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        if (bytes.size > MAX_TORRENT_BYTES) {
            PikoLog.d(TAG, "Rejected oversized torrent payload (${bytes.size} bytes)")
            return null
        }
        return TorrentMagnetParser.fromBytes(bytes)
            .also { if (it == null) PikoLog.d(TAG, "Torrent did not yield a valid v1 infohash (${bytes.size} bytes)") }
    }
}
