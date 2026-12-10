package dev.piko.fork.telegram

/**
 * Telegram 挂载的最小网关契约（fork 自有代码，避免把网络细节渗进挂载管道）。
 *
 * 抽成接口而不是直接依赖 HTTP 客户端，是为了让 [TelegramFileAccess] 能用假实现做单元测试，
 * 也让网关地址、鉴权等实现细节只存在于 [TelegramGatewayClient] 一处。
 */
interface TelegramGateway {

    /** 列出某个目录节点下的直接子项；根节点即频道 id。 */
    suspend fun children(nodeId: String): List<TelegramEntry>

    /** 媒资 id 对应的可播放直链；播放器自行协商 Range。 */
    fun contentUrl(mediaId: String): String
}

/** 网关返回的一个目录项，字段与文档 06 的 JSON 契约一一对应。 */
data class TelegramEntry(
    val id: String,
    val name: String,
    val directory: Boolean,
    val size: Long? = null,
    val mimeType: String? = null,
)

/**
 * 挂载根 `tg://telegram/<channelId>` 的解析与组装。
 *
 * 根路径是本地挂载的稳定标识：频道 id 决定看到哪些内容，网关地址换了也不影响已有关联。
 */
object TelegramMountKey {

    private const val PREFIX = "tg://telegram/"

    /** 由频道 id 组装挂载根。 */
    fun rootOf(channelId: String): String {
        require(channelId.isNotBlank()) { "频道 id 不能为空" }
        return PREFIX + channelId
    }

    /** 该挂载根是否属于 Telegram 频道。 */
    fun isTelegram(root: String): Boolean = root.startsWith(PREFIX)

    /** 取回频道 id；不是 Telegram 挂载根时返回 null。 */
    fun channelIdOf(root: String): String? {
        if (!isTelegram(root)) return null
        return root.removePrefix(PREFIX).takeIf { it.isNotBlank() }
    }
}

/**
 * 播放器的「本地挂载」链路默认把播放路径当本机文件（转成 content:// 或直接开文件）。
 * Telegram 挂载给出的是网关 http(s) 直链，这两个上游接线点用本对象区分，避免被当成本机文件解析。
 */
object TelegramStreamUrl {

    /** [path] 是否是网关给的 http(s) 直链（含播放器可能拼上的本地路径前缀之外的情况）。 */
    fun isStreamUrl(path: String?): Boolean =
        path != null && (path.startsWith("http://") || path.startsWith("https://"))
}
