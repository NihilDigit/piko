/*
 * fork:Telegram 挂载分流 —— 按挂载根把请求分给设备或网关。
 * 上游只注册一个 LocalFileAccess，这里保持上游零改动，新增来源都在本文件内分派。
 */
package dev.piko.fork.telegram

import dev.piko.shared.data.LocalFileAccess
import dev.piko.shared.data.LocalLocation
import dev.piko.shared.data.LocalMount
import io.github.nihildigit.pikpak.FileStat

class TelegramMountAccess(
    private val device: LocalFileAccess,
    private val telegram: LocalFileAccess,
) : LocalFileAccess {

    /** 列出目录：Telegram 挂载走网关，其余（设备文件、已有云盘）原样交给上游实现。 */
    override suspend fun list(mount: LocalMount, location: LocalLocation): List<FileStat> =
        delegate(mount).list(mount, location)

    /** 播放路径同样按挂载根分流。 */
    override suspend fun playbackPath(mount: LocalMount, location: LocalLocation): String =
        delegate(mount).playbackPath(mount, location)

    /** 字幕路径同样按挂载根分流。 */
    override suspend fun subtitlePath(mount: LocalMount, location: LocalLocation): String =
        delegate(mount).subtitlePath(mount, location)

    /** 探测同样按挂载根分流。 */
    override suspend fun probe(mount: LocalMount, location: LocalLocation): FileStat? =
        delegate(mount).probe(mount, location)

    /** 读取字节同样按挂载根分流。 */
    override suspend fun readBytes(mount: LocalMount, location: LocalLocation, maxBytes: Int): Pair<ByteArray, Long>? =
        delegate(mount).readBytes(mount, location, maxBytes)

    /** 封面同样按挂载根分流。 */
    override fun folderCover(mount: LocalMount, location: LocalLocation): String =
        delegate(mount).folderCover(mount, location)

    /** 上游在切换挂载时取消旧请求；两条链路都要收尾，否则设备侧缓存不会释放。 */
    override fun cancelPending() {
        telegram.cancelPending()
        device.cancelPending()
    }

    private fun delegate(mount: LocalMount): LocalFileAccess =
        if (TelegramMountKey.isTelegram(mount.localRootUriOrPath)) telegram else device
}
