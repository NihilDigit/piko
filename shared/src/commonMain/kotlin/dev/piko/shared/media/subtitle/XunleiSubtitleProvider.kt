package dev.piko.shared.media.subtitle

import dev.piko.shared.data.runSuspendCatching
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

class XunleiSubtitleProvider(
    private val http: HttpClient,
    private val endpoint: String = DEFAULT_ENDPOINT,
) : OnlineSubtitleProvider {
    override val source: OnlineSubtitleSource = OnlineSubtitleSource.XUNLEI

    override suspend fun search(
        query: OnlineSubtitleQuery,
        config: OnlineSubtitlePrefs,
    ): Result<List<OnlineSubtitleCandidate>> = runSuspendCatching {
        val gcid = query.gcid.orEmpty().trim()
        val cid = query.cid.orEmpty().trim()
        val keyword = query.keyword.trim()
        if (keyword.isEmpty() && gcid.isEmpty() && cid.isEmpty()) {
            return@runSuspendCatching emptyList()
        }
        val body = withTimeoutOrNull(config.requestTimeoutMillis) {
            val response = http.get(endpoint) {
                parameter("gcid", gcid)
                parameter("cid", cid)
                parameter("name", keyword)
                header(HttpHeaders.Accept, "application/json")
            }
            if (!response.status.isSuccess()) {
                throw IllegalStateException("HTTP ${response.status.value}")
            }
            response.bodyAsText()
        } ?: throw IllegalStateException("Xunlei request timed out")

        parseResponse(body, query)
    }

    override suspend fun download(
        candidate: OnlineSubtitleCandidate,
        config: OnlineSubtitlePrefs,
    ): Result<ByteArray> = fetchBoundedBytes(
        http = http,
        url = candidate.downloadUrl,
        timeoutMillis = config.requestTimeoutMillis,
    )

    internal fun parseResponse(
        body: String,
        query: OnlineSubtitleQuery,
    ): List<OnlineSubtitleCandidate> {
        if (body.isBlank()) return emptyList()
        val root = json.parseToJsonElement(body).jsonObject
        val items = root["data"] as? JsonArray ?: return emptyList()
        val queryGcid = query.gcid?.trim()?.takeIf { it.isNotEmpty() }
        val out = ArrayList<OnlineSubtitleCandidate>(items.size)
        for ((index, element) in items.withIndex()) {
            val obj = element as? JsonObject ?: continue
            val url = obj.string("url")?.ifBlank { null }
                ?: obj.string("surl")?.ifBlank { null }
                ?: continue
            if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
                continue
            }
            val rawName = obj.string("s_name")
                ?: obj.string("name")
                ?: obj.string("title")
                ?: ""
            val ext = (obj.string("ext") ?: rawName.substringAfterLast('.', ""))
                .trim()
                .lowercase()
                .ifEmpty { url.substringBefore('?').substringAfterLast('.', "").lowercase() }
            if (ext !in SUPPORTED_ONLINE_SUBTITLE_FORMATS) continue

            val title = rawName.trim().ifEmpty {
                val base = query.extractedCode ?: query.keyword.ifBlank { "subtitle" }
                "$base.$ext"
            }
            val durationMillis = obj.longValue("duration")?.takeIf { it > 0L }
            val sizeBytes = obj.longValue("size")?.takeIf { it > 0L }
                ?: obj.longValue("file_size")?.takeIf { it > 0L }
            val itemGcid = obj.string("gcid")?.trim().orEmpty()
            val matchedByGcid = queryGcid != null && itemGcid.equals(queryGcid, ignoreCase = true)
            val languageTag = extractLanguageTag(obj, title)
            val svote = obj.intValue("svote") ?: obj.intValue("rate")

            out += OnlineSubtitleCandidate(
                id = "xunlei:${obj.string("scid") ?: obj.string("cid") ?: index}:$index",
                source = OnlineSubtitleSource.XUNLEI,
                title = title,
                downloadUrl = url,
                format = ext,
                languageTag = languageTag,
                isMachineTranslated = false,
                durationMillis = durationMillis,
                sizeBytes = sizeBytes,
                matchedByGcid = matchedByGcid,
                downloadCount = svote,
            )
        }
        return out
    }

    private fun extractLanguageTag(obj: JsonObject, title: String): String? {
        val langsElement = obj["languages"]
        if (langsElement is JsonArray) {
            val joined = langsElement.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString(" ")
            normalizeLanguageTag(joined)?.let { return it }
        }
        obj.string("language")?.let(::normalizeLanguageTag)?.let { return it }
        return inferLanguageTagFromText(title)
    }

    private fun normalizeLanguageTag(raw: String): String? {
        val lower = raw.trim().lowercase()
        if (lower.isEmpty()) return null
        return when {
            "chs" in lower || "zh-cn" in lower || "zh_cn" in lower || "hans" in lower || "简体" in lower || "简中" in lower -> "zh-CN"
            "cht" in lower || "zh-tw" in lower || "zh_tw" in lower || "zh-hk" in lower || "hant" in lower || "繁体" in lower || "繁體" in lower -> "zh-TW"
            "zh" in lower || "chi" in lower || "中" in lower -> "zh"
            "ja" in lower || "jpn" in lower || "日" in lower -> "ja"
            "en" in lower || "eng" in lower || "英" in lower -> "en"
            else -> null
        }
    }

    private fun inferLanguageTagFromText(title: String): String? {
        val lower = title.lowercase()
        return when {
            "简体" in lower || "简中" in lower || ".chs" in lower || "_chs" in lower || "zh-cn" in lower -> "zh-CN"
            "繁体" in lower || "繁體" in lower || "繁中" in lower || ".cht" in lower || "_cht" in lower || "zh-tw" in lower -> "zh-TW"
            "中文" in lower || "中字" in lower -> "zh"
            "eng" in lower || ".en." in lower -> "en"
            "jpn" in lower || ".ja." in lower -> "ja"
            else -> null
        }
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.longValue(key: String): Long? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return primitive.longOrNull ?: primitive.contentOrNull?.trim()?.toLongOrNull()
    }

    private fun JsonObject.intValue(key: String): Int? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return primitive.intOrNull ?: primitive.contentOrNull?.trim()?.toIntOrNull()
    }

    companion object {
        const val DEFAULT_ENDPOINT = "https://api-shoulei-ssl.xunlei.com/oracle/subtitle"
        private val json = Json { ignoreUnknownKeys = true }
    }
}
