/*
 * fork:Telegram 频道挂载 —— 网关 HTTP 客户端。
 * 只做「配置读写 + 契约调用」，目录与播放的语义留在上层，方便用假实现测试。
 */
package dev.piko.fork.telegram

import android.content.Context
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import java.net.URLEncoder
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 网关连接配置；地址为空时视为未配置。 */
data class TelegramGatewayConfig(
    val baseUrl: String = "",
    val token: String = "",
) {
    val isConfigured: Boolean get() = baseUrl.isNotBlank()
}

/** 配置的持久化；与 Piko 的账户数据无关，卸载应用即清除。 */
class TelegramGatewaySettings(context: Context) {

    private val preferences = context.getSharedPreferences("piko_fork_telegram", Context.MODE_PRIVATE)

    /** 读取上次保存的连接信息；从未配置时两项都为空。 */
    fun load(): TelegramGatewayConfig = TelegramGatewayConfig(
        baseUrl = preferences.getString(KEY_BASE_URL, "").orEmpty(),
        token = preferences.getString(KEY_TOKEN, "").orEmpty(),
    )

    /** 保存连接信息，下次请求立即生效。 */
    fun save(config: TelegramGatewayConfig) {
        preferences.edit()
            .putString(KEY_BASE_URL, config.baseUrl.trim())
            .putString(KEY_TOKEN, config.token.trim())
            .apply()
    }

    private companion object {
        const val KEY_BASE_URL = "gateway_base_url"
        const val KEY_TOKEN = "gateway_token"
    }
}

/** 新建挂载时网关的返回：频道 id 与可读名字。 */
data class TelegramMountInfo(
    val channelId: String,
    val title: String,
)

/**
 * 按文档 06 的契约访问 Gateway。
 *
 * 每次请求都从 [TelegramGatewaySettings] 读配置，用户改地址或令牌后无需重启应用。
 * 网络异常统一转成 [TelegramGatewayException]，由界面按普通错误展示。
 */
class TelegramGatewayClient(
    private val settings: TelegramGatewaySettings,
    private val http: HttpClient = defaultHttpClient(),
) : TelegramGateway, AutoCloseable {

    /** 列出目录节点的直接子项；根节点就是频道 id。 */
    override suspend fun children(nodeId: String): List<TelegramEntry> {
        val config = requireConfig()
        return call("读取 Telegram 目录失败") {
            val body = http.get("${config.baseUrl}/api/v1/fs/${encode(nodeId)}/children") {
                token(config)
            }.bodyAsText()
            json.decodeFromString<ChildrenResponse>(body).items.map { it.toEntry() }
        }
    }

    /** 媒资直链；播放器跟随 302 并自行协商 Range。 */
    override fun contentUrl(mediaId: String): String {
        val config = requireConfig()
        return "${config.baseUrl}/api/v1/media/${encode(mediaId)}/content?token=${encode(config.token)}"
    }

    /** 在网关上登记一个频道，返回其频道 id 与标题。 */
    suspend fun addMount(channel: String): TelegramMountInfo {
        val config = requireConfig()
        return call("登记 Telegram 频道失败") {
            val payload = json.encodeToString(
                MountRequest.serializer(),
                MountRequest(channel = channel.trim()),
            )
            val body = http.post("${config.baseUrl}/api/v1/mounts") {
                token(config)
                contentType(ContentType.Application.Json)
                setBody(payload)
            }.bodyAsText()
            json.decodeFromString<MountResponse>(body).let { TelegramMountInfo(it.channelId, it.title) }
        }
    }

    /** 保存用户在对话框里填写的连接信息，后续请求立即生效。 */
    fun saveConfig(config: TelegramGatewayConfig) {
        settings.save(config)
    }

    /** 释放 HTTP 连接池；界面销毁时调用。 */
    override fun close() {
        http.close()
    }

    private fun requireConfig(): TelegramGatewayConfig {
        val config = settings.load()
        if (!config.isConfigured) throw TelegramGatewayException("尚未配置 Telegram 网关地址")
        return config
    }

    private fun io.ktor.client.request.HttpRequestBuilder.token(config: TelegramGatewayConfig) {
        if (config.token.isNotBlank()) parameter("token", config.token)
    }

    private suspend fun <T> call(message: String, block: suspend () -> T): T =
        try {
            block()
        } catch (cancel: kotlin.coroutines.cancellation.CancellationException) {
            throw cancel
        } catch (error: Exception) {
            throw TelegramGatewayException(message, error)
        }

    private fun encode(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        private fun defaultHttpClient(): HttpClient = HttpClient(OkHttp) {
            expectSuccess = true
            install(HttpTimeout) {
                requestTimeoutMillis = 15_000
                connectTimeoutMillis = 10_000
            }
        }
    }
}

/** 网关访问失败；[message] 面向用户，[cause] 保留原始异常便于日志排查。 */
class TelegramGatewayException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

@Serializable
private data class ChildrenResponse(
    @SerialName("items") val items: List<EntryDto> = emptyList(),
)

@Serializable
private data class EntryDto(
    @SerialName("id") val id: String,
    @SerialName("name") val name: String,
    @SerialName("kind") val kind: String = "file",
    @SerialName("size") val size: Long? = null,
    @SerialName("mimeType") val mimeType: String? = null,
) {
    internal fun toEntry(): TelegramEntry = TelegramEntry(
        id = id,
        name = name,
        directory = kind == "folder",
        size = size,
        mimeType = mimeType,
    )
}

@Serializable
private data class MountRequest(
    @SerialName("channel") val channel: String,
)

@Serializable
private data class MountResponse(
    @SerialName("channelId") val channelId: String,
    @SerialName("title") val title: String,
)
