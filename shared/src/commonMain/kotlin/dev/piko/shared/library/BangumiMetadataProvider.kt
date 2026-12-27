package dev.piko.shared.library

import dev.piko.shared.data.runSuspendCatching
import dev.piko.shared.util.putIfAbsentCompat
import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import io.ktor.utils.io.cancel
import kotlin.time.Clock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * Pure-Kotlin Ktor [MetadataProvider] for Bangumi API v0 (`https://api.bgm.tv`),
 * supporting custom mirror [baseUrl], optional Bearer [accessToken], and custom [userAgent].
 */
class BangumiMetadataProvider(
    private val http: HttpClient,
    baseUrl: String = DEFAULT_BASE_URL,
    accessToken: String = "",
    private val userAgent: String = DEFAULT_USER_AGENT,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val clockMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : MetadataProvider {
    override val providerId: String = PROVIDER_ID

    private val base = baseUrl.trim().trimEnd('/').ifEmpty { DEFAULT_BASE_URL }
    private val cleanToken = normalizeToken(accessToken)

    /**
     * Verifies connectivity (and optional Bearer token validity) against Bangumi API v0.
     */
    suspend fun testConnection(): Result<String> {
        return if (cleanToken.isNotBlank()) {
            get("/v0/me") { body ->
                val user = json.decodeFromString(BgmUserResponse.serializer(), body)
                val label = user.nickname.trim().ifEmpty { user.username.trim() }
                if (label.isNotEmpty()) "Bangumi 连接成功（已认证：$label）" else "Bangumi 连接成功"
            }
        } else {
            get("/v0/subjects/1") {
                "Bangumi 连接成功"
            }
        }
    }

    override suspend fun search(query: MetadataQuery): Result<List<MetadataCandidate>> {
        val keyword = query.title.trim()
        if (keyword.isEmpty()) return Result.success(emptyList())

        val subjectTypes = when (query.kind) {
            WorkKind.ANIME -> listOf(SUBJECT_TYPE_ANIME)
            else -> listOf(SUBJECT_TYPE_ANIME, SUBJECT_TYPE_REAL)
        }

        // For season-specific queries (Season >= 2) where the keyword does not already encode a season,
        // query with "Season N" first and merge with base keyword results so Bangumi returns the target season entry.
        val seasonNum = query.seasonNumber
        val keywords = buildList {
            if (seasonNum != null && seasonNum > 1 && !SEASON_IN_TEXT_REGEX.containsMatchIn(keyword)) {
                add("$keyword Season $seasonNum")
            }
            add(keyword)
        }

        val merged = LinkedHashMap<String, MetadataCandidate>()
        var lastFailure: Result<List<MetadataCandidate>>? = null
        for (kw in keywords) {
            val res = searchV0(kw, subjectTypes)
            if (res.isSuccess) {
                for (cand in res.getOrNull().orEmpty()) {
                    merged.putIfAbsentCompat(cand.canonicalKey, cand)
                }
            } else if (lastFailure == null) {
                lastFailure = res
            }
        }

        if (merged.isNotEmpty()) {
            return Result.success(merged.values.toList())
        }

        // Fallback to legacy GET /search/subject/{keyword} when v0 POST fails or returns empty.
        val legacy = searchLegacy(keyword, query.kind)
        if (legacy.isSuccess && !legacy.getOrNull().isNullOrEmpty()) {
            return legacy
        }
        return lastFailure ?: Result.success(emptyList())
    }

    private suspend fun searchV0(
        keyword: String,
        subjectTypes: List<Int>,
    ): Result<List<MetadataCandidate>> {
        val payload = requestJson.encodeToString(
            BgmSearchRequest.serializer(),
            BgmSearchRequest(
                keyword = keyword,
                filter = BgmSearchFilter(type = subjectTypes),
            ),
        )
        return post("/v0/search/subjects", payload) { body ->
            val response = json.decodeFromString(BgmSearchResponse.serializer(), body)
            response.data.mapNotNull { item ->
                if (item.id <= 0L) return@mapNotNull null
                val displayTitle = item.nameCn.trim().ifEmpty { item.name.trim() }
                if (displayTitle.isEmpty()) return@mapNotNull null
                val originalTitle = item.name.trim().takeIf { it.isNotEmpty() && it != displayTitle }
                val resolvedScore = if (item.score > 0.0) item.score else item.rating?.score ?: 0.0
                val aliases = extractInfoboxValues(item.infobox, ALIAS_INFOBOX_KEYS)
                    .filter { it != displayTitle && it != originalTitle }
                val platform = item.platform.trim()
                val isMovie = platform in MOVIE_PLATFORMS
                val resolvedKind = when {
                    item.type == SUBJECT_TYPE_REAL && isMovie -> WorkKind.MOVIE
                    item.type == SUBJECT_TYPE_REAL -> WorkKind.TV
                    else -> WorkKind.ANIME
                }
                MetadataCandidate(
                    canonicalKey = "bgm:${item.id}",
                    providerId = PROVIDER_ID,
                    externalId = item.id.toString(),
                    title = displayTitle,
                    originalTitle = originalTitle,
                    aliases = aliases,
                    releaseDate = item.date?.trim()?.ifEmpty { null },
                    posterUrl = item.images?.bestPoster(),
                    kind = resolvedKind,
                    isMovieOrTheatrical = isMovie,
                    score = resolvedScore.toFloat(),
                )
            }
        }
    }

    private suspend fun searchLegacy(
        keyword: String,
        kind: WorkKind?,
    ): Result<List<MetadataCandidate>> = get(
        path = "/search/subject/${keyword.encodeURLPathPart()}",
        params = {
            parameter("responseGroup", "small")
            if (kind == WorkKind.ANIME) {
                parameter("type", SUBJECT_TYPE_ANIME)
            }
        },
    ) { body ->
        val root = json.parseToJsonElement(body) as? JsonObject ?: return@get emptyList()
        val list = root["list"] as? JsonArray ?: return@get emptyList()
        list.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = (obj["id"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            if (id <= 0L) return@mapNotNull null
            val type = (obj["type"] as? JsonPrimitive)?.intOrNull ?: SUBJECT_TYPE_ANIME
            if (kind == WorkKind.ANIME && type != SUBJECT_TYPE_ANIME) return@mapNotNull null
            val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val nameCn = (obj["name_cn"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val displayTitle = nameCn.ifEmpty { name }
            if (displayTitle.isEmpty()) return@mapNotNull null
            val originalTitle = name.takeIf { it.isNotEmpty() && it != displayTitle }
            val date = (obj["air_date"] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
            val imagesObj = obj["images"] as? JsonObject
            val poster = imagesObj?.let { imgs ->
                (imgs["common"] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
                    ?: (imgs["large"] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
                    ?: (imgs["medium"] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
            }
            val score = ((obj["rating"] as? JsonObject)?.get("score") as? JsonPrimitive)?.doubleOrNull ?: 0.0
            MetadataCandidate(
                canonicalKey = "bgm:$id",
                providerId = PROVIDER_ID,
                externalId = id.toString(),
                title = displayTitle,
                originalTitle = originalTitle,
                releaseDate = date,
                posterUrl = poster,
                kind = if (type == SUBJECT_TYPE_REAL) WorkKind.TV else WorkKind.ANIME,
                score = score.toFloat(),
            )
        }
    }

    override suspend fun fetchDetail(
        externalId: String,
        kind: WorkKind?,
        language: String,
    ): Result<MetadataFetchResult?> {
        val id = externalId.trim().removePrefix("bgm:")
        if (id.isEmpty()) return Result.success(null)

        val subjectResult = get("/v0/subjects/${id.encodeURLPathPart()}") { body ->
            json.decodeFromString(BgmSubjectDetail.serializer(), body)
        }.recoverCatching { err ->
            if (err is MetadataProviderHttpException && err.status == HttpStatusCode.NotFound) null else throw err
        }

        val subject = subjectResult.getOrElse { return Result.failure(it) } ?: return Result.success(null)
        val canonicalKey = "bgm:${subject.id}"
        val now = clockMillis()

        val displayTitle = subject.nameCn.trim().ifEmpty { subject.name.trim() }
        val originalTitle = subject.name.trim().takeIf { it.isNotEmpty() && it != displayTitle }
        val subjectSeasonNumber = MetadataTitleMatcher.extractSeasonNumber(displayTitle)
            ?: originalTitle?.let { MetadataTitleMatcher.extractSeasonNumber(it) }
            ?: 1

        // Episodes endpoint is best-effort; if it fails we still return the subject metadata.
        val units = fetchSubjectUnits(
            subjectId = subject.id.toString(),
            seasonNumber = subjectSeasonNumber,
        ).getOrDefault(emptyList())

        val studio = extractInfoboxValues(subject.infobox, setOf("动画制作", "制作", "制作会社", "Studio")).firstOrNull()
        val actors = extractInfoboxValues(subject.infobox, setOf("主演", "配音", "声优", "Cast"))
        val tags = subject.tags.map { it.name.trim() }.filter(String::isNotEmpty).distinct().take(MAX_TAGS)
        val isMovie = subject.platform.trim() in MOVIE_PLATFORMS
        val resolvedKind = when {
            subject.type == SUBJECT_TYPE_REAL && isMovie -> WorkKind.MOVIE
            subject.type == SUBJECT_TYPE_REAL -> WorkKind.TV
            else -> WorkKind.ANIME
        }

        val metadata = WorkMetadata(
            canonicalKey = canonicalKey,
            title = displayTitle,
            originalTitle = originalTitle,
            overview = subject.summary.trim().ifEmpty { null },
            releaseDate = subject.date?.trim()?.ifEmpty { null },
            posterUrl = subject.images?.bestPoster(),
            backdropUrl = subject.images?.large?.trim()?.ifEmpty { null },
            actors = actors,
            tags = tags,
            studio = studio,
            series = subject.series.takeIf { it }?.let { displayTitle },
            kind = resolvedKind,
            providerId = PROVIDER_ID,
            updatedAt = now,
        )

        return Result.success(MetadataFetchResult(metadata = metadata, units = units))
    }

    private fun extractInfoboxValues(infobox: List<BgmInfoboxItem>, keys: Set<String>): List<String> {
        val out = mutableListOf<String>()
        for (item in infobox) {
            if (item.key.trim() !in keys) continue
            collectJsonValues(item.value, out)
        }
        return out.map(String::trim).filter(String::isNotEmpty).distinct()
    }

    private fun collectJsonValues(element: JsonElement?, out: MutableList<String>) {
        when (element) {
            is JsonPrimitive -> element.contentOrNull?.let { out.add(it) }
            is JsonArray -> element.forEach { collectJsonValues(it, out) }
            is JsonObject -> element["v"]?.let { collectJsonValues(it, out) }
            null -> Unit
        }
    }

    /** Fetches main-story episodes for a Bangumi subject as [WorkUnit] entries (titles, descriptions, air dates). */
    suspend fun fetchSubjectUnits(
        subjectId: String,
        seasonNumber: Int = 1,
    ): Result<List<WorkUnit>> {
        val cleanId = subjectId.trim().removePrefix("bgm:").removePrefix("bangumi:")
        if (cleanId.isEmpty()) return Result.success(emptyList())
        val canonicalKey = "bgm:$cleanId"
        return get(
            path = "/v0/episodes",
            params = {
                parameter("subject_id", cleanId)
                parameter("type", 0)
                parameter("limit", 100)
            },
        ) { body ->
            val eps = json.decodeFromString(BgmEpisodesResponse.serializer(), body)
            eps.data.map { ep ->
                val epNum = ep.ep?.toInt() ?: ep.sort.toInt()
                WorkUnit(
                    unitKey = WorkUnit.canonicalUnitKey(seasonNumber = seasonNumber, episodeNumber = epNum),
                    workKey = canonicalKey,
                    seasonNumber = seasonNumber,
                    episodeNumber = epNum,
                    title = ep.nameCn.trim().ifEmpty { ep.name.trim() }.ifEmpty { null },
                    overview = ep.desc.trim().ifEmpty { null },
                    airDate = ep.airdate.trim().ifEmpty { null },
                )
            }
        }
    }

    private suspend fun <T> get(
        path: String,
        params: HttpRequestBuilder.() -> Unit = {},
        parse: (String) -> T,
    ): Result<T> = runSuspendCatching {
        val body = withTimeoutOrNull(timeoutMillis) {
            http.prepareGet(base + path) {
                expectSuccess = false
                header(HttpHeaders.Accept, "application/json")
                header(HttpHeaders.UserAgent, userAgent)
                if (cleanToken.isNotBlank()) {
                    header(HttpHeaders.Authorization, "Bearer $cleanToken")
                }
                params()
            }.execute { response ->
                try {
                    val text = response.bodyAsText()
                    if (!response.status.isSuccess()) {
                        throw MetadataProviderHttpException(PROVIDER_ID, response.status, errorMessageOf(text))
                    }
                    text
                } finally {
                    runCatching { response.bodyAsChannel().cancel(null) }
                }
            }
        } ?: throw MetadataProviderTimeoutException(PROVIDER_ID, timeoutMillis)
        parse(body)
    }

    private suspend fun <T> post(
        path: String,
        jsonBody: String,
        parse: (String) -> T,
    ): Result<T> = runSuspendCatching {
        val body = withTimeoutOrNull(timeoutMillis) {
            http.preparePost(base + path) {
                expectSuccess = false
                header(HttpHeaders.Accept, "application/json")
                header(HttpHeaders.UserAgent, userAgent)
                if (cleanToken.isNotBlank()) {
                    header(HttpHeaders.Authorization, "Bearer $cleanToken")
                }
                setBody(TextContent(jsonBody, ContentType.Application.Json))
            }.execute { response ->
                try {
                    val text = response.bodyAsText()
                    if (!response.status.isSuccess()) {
                        throw MetadataProviderHttpException(PROVIDER_ID, response.status, errorMessageOf(text))
                    }
                    text
                } finally {
                    runCatching { response.bodyAsChannel().cancel(null) }
                }
            }
        } ?: throw MetadataProviderTimeoutException(PROVIDER_ID, timeoutMillis)
        parse(body)
    }

    private fun errorMessageOf(body: String): String? = runCatching {
        json.decodeFromString(BgmErrorResponse.serializer(), body).description
    }.getOrNull()

    companion object {
        const val PROVIDER_ID = "bangumi"
        const val DEFAULT_BASE_URL = "https://api.bgm.tv"
        const val DEFAULT_USER_AGENT = "NihilDigit/Piko (https://github.com/NihilDigit/piko)"
        const val DEFAULT_TIMEOUT_MILLIS = 15_000L
        private const val SUBJECT_TYPE_ANIME = 2
        private const val SUBJECT_TYPE_REAL = 6
        private const val MAX_TAGS = 12
        private val ALIAS_INFOBOX_KEYS = setOf("别名", "中文名", "英文名")
        private val MOVIE_PLATFORMS = setOf("剧场版", "电影", "劇場版", "電影")
        private val SEASON_IN_TEXT_REGEX = Regex("""(?i)(?:season\s*[0-9]+|第\s*[0-9一二三四五六七八九十]+\s*季|\b(?:II|III|IV|V|VI)\b)""")
        private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
        private val requestJson = Json { encodeDefaults = true }

        internal fun normalizeToken(raw: String): String {
            val trimmed = raw.trim()
            return if (trimmed.startsWith("Bearer ", ignoreCase = true)) {
                trimmed.substring(7).trim()
            } else {
                trimmed
            }
        }
    }
}

@Serializable
private data class BgmSearchRequest(
    val keyword: String,
    val filter: BgmSearchFilter = BgmSearchFilter(),
)

@Serializable
private data class BgmSearchFilter(
    val type: List<Int> = listOf(2),
)

@Serializable
private data class BgmSearchResponse(
    val data: List<BgmSearchItem> = emptyList(),
)

@Serializable
private data class BgmRating(
    val score: Double = 0.0,
)

@Serializable
private data class BgmSearchItem(
    val id: Long = 0L,
    val type: Int = 2,
    val platform: String = "",
    val name: String = "",
    @SerialName("name_cn") val nameCn: String = "",
    val date: String? = null,
    val score: Double = 0.0,
    val rating: BgmRating? = null,
    val images: BgmImages? = null,
    val infobox: List<BgmInfoboxItem> = emptyList(),
)

@Serializable
private data class BgmUserResponse(
    val username: String = "",
    val nickname: String = "",
)

@Serializable
private data class BgmImages(
    val large: String? = null,
    val common: String? = null,
    val medium: String? = null,
) {
    fun bestPoster(): String? =
        common?.trim()?.ifEmpty { null }
            ?: large?.trim()?.ifEmpty { null }
            ?: medium?.trim()?.ifEmpty { null }
}

@Serializable
private data class BgmTag(
    val name: String = "",
    val count: Int = 0,
)

@Serializable
private data class BgmInfoboxItem(
    val key: String = "",
    val value: JsonElement? = null,
)

@Serializable
private data class BgmSubjectDetail(
    val id: Long = 0L,
    val type: Int = 2,
    val platform: String = "",
    val name: String = "",
    @SerialName("name_cn") val nameCn: String = "",
    val summary: String = "",
    val date: String? = null,
    val series: Boolean = false,
    val images: BgmImages? = null,
    val tags: List<BgmTag> = emptyList(),
    val infobox: List<BgmInfoboxItem> = emptyList(),
)

@Serializable
private data class BgmEpisodesResponse(
    val data: List<BgmEpisodeItem> = emptyList(),
)

@Serializable
private data class BgmEpisodeItem(
    val id: Long = 0L,
    val ep: Double? = null,
    val sort: Double = 0.0,
    val name: String = "",
    @SerialName("name_cn") val nameCn: String = "",
    val airdate: String = "",
    val desc: String = "",
)

@Serializable
private data class BgmErrorResponse(
    val title: String? = null,
    val description: String? = null,
)
