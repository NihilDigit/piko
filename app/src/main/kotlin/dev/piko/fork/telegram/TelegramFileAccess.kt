/*
 * fork:Telegram 挂载的 LocalFileAccess 实现 —— 把挂载根下的路径翻译成网关节点。
 * 用「名字 → 节点 id」缓存避免每次列目录都重复请求上层节点。
 */
package dev.piko.fork.telegram

import dev.piko.shared.data.LocalFileAccess
import dev.piko.shared.data.LocalLocation
import dev.piko.shared.data.LocalMount
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import java.util.concurrent.ConcurrentHashMap

class TelegramFileAccess(
    private val gateway: TelegramGateway,
) : LocalFileAccess {

    /** 每个频道缓存「真实名字路径 → 节点 id」，子项 id 在挂载生命周期内稳定，可以安全复用。 */
    private val nodeIds = ConcurrentHashMap<String, MutableMap<List<String>, String>>()

    /** 列出挂载根或某个子目录；根节点就是频道 id。 */
    override suspend fun list(mount: LocalMount, location: LocalLocation): List<FileStat> {
        val channelId = channelOf(mount)
        val segments = location.segments.map(TelegramPath::decode)
        val entries = gateway.children(nodeIdOf(channelId, segments))
        return entries.map { it.toStat(mount, segments) }
    }

    /** 播放路径直接把媒资换成网关直链，交给播放器跟随 302 并自行协商 Range。 */
    override suspend fun playbackPath(mount: LocalMount, location: LocalLocation): String {
        check(!location.directory) { "Telegram 目录不支持播放：${location.segments.joinToString("/")}" }
        val channelId = channelOf(mount)
        return gateway.contentUrl(nodeIdOf(channelId, location.segments.map(TelegramPath::decode)))
    }

    /** 探测单个节点是否存在；Telegram 没有原生的 stat 接口，按父目录列项匹配。 */
    override suspend fun probe(mount: LocalMount, location: LocalLocation): FileStat? {
        if (location.segments.isEmpty()) return null
        val parent = LocalLocation(
            mountId = mount.mountId,
            segments = location.segments.dropLast(1),
            directory = true,
        )
        return list(mount, parent).firstOrNull { it.name == TelegramPath.decode(location.segments.last()) }
    }

    private fun channelOf(mount: LocalMount): String =
        TelegramMountKey.channelIdOf(mount.localRootUriOrPath)
            ?: error("不是 Telegram 挂载：${mount.localRootUriOrPath}")

    private suspend fun nodeIdOf(channelId: String, segments: List<String>): String {
        val cache = nodeIds.getOrPut(channelId) { mutableMapOf(emptyList<String>() to channelId) }
        var nodeId = channelId
        for (index in segments.indices) {
            val prefix = segments.subList(0, index + 1).toList()
            nodeId = cache[prefix] ?: findChild(cache, nodeId, prefix, segments[index])
        }
        return nodeId
    }

    private suspend fun findChild(
        cache: MutableMap<List<String>, String>,
        parentNodeId: String,
        prefix: List<String>,
        name: String,
    ): String {
        val child = gateway.children(parentNodeId).firstOrNull { it.name == name }
            ?: throw TelegramGatewayException("Telegram 目录不存在：${prefix.joinToString("/")}")
        cache[prefix] = child.id
        return child.id
    }

    private fun TelegramEntry.toStat(mount: LocalMount, parentSegments: List<String>): FileStat {
        val segments = parentSegments + name
        return FileStat(
            kind = if (directory) FileKind.FOLDER else FileKind.FILE,
            id = LocalLocation(
                mountId = mount.mountId,
                segments = segments.map(TelegramPath::encode),
                directory = directory,
            ).id,
            name = name,
            size = size?.toString().orEmpty(),
            mimeType = mimeType.orEmpty(),
        )
    }
}

/**
 * Telegram 文件名允许出现 `:`、`/`、`\`，而 [LocalLocation] 的路径段禁止这些字符。
 * 进 id 前转义、出 id 后还原，保证文件名原样展示，同时 id 始终能通过校验。
 */
internal object TelegramPath {

    private val ESCAPE_PATTERN = Regex("%(2F|3A|5C)")

    /** 转义路径段；先处理 `%` 本身，避免与后续的百分号编码冲突。 */
    fun encode(segment: String): String = segment
        .replace("%", "%25")
        .replace("/", "%2F")
        .replace(":", "%3A")
        .replace("\\", "%5C")

    /** 还原路径段：先解百分号编码，再把转义后的 `%25` 还原成 `%`。 */
    fun decode(segment: String): String = ESCAPE_PATTERN.replace(segment) { match ->
        when (match.groupValues[1]) {
            "2F" -> "/"
            "3A" -> ":"
            "5C" -> "\\"
            else -> match.value
        }
    }.replace("%25", "%")
}
