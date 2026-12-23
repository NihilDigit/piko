package dev.piko.shared.library

import dev.piko.shared.data.runSuspendCatching
import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import io.ktor.utils.io.cancel
import kotlin.time.Clock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Pure-Kotlin Ktor [MetadataProvider] for the public, zero-key TVMaze API (`https://api.tvmaze.com`).
 *
 * Provides series-level multi-season TV & drama metadata (such as Western, Korean, and Japanese TV series
 * with full per-season episode lists) when TMDB is not configured.
 */
class TvMazeMetadataProvider(
    private val http: HttpClient,
    baseUrl: String = DEFAULT_BASE_URL,
    private val userAgent: String = DEFAULT_USER_AGENT,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val clockMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : MetadataProvider {
    override val providerId: String = PROVIDER_ID

    private val base = baseUrl.trim().trimEnd('/').ifEmpty { DEFAULT_BASE_URL }

    override suspend fun search(query: MetadataQuery): Result<List<MetadataCandidate>> {
        val keyword = query.title.trim()
        if (keyword.isEmpty()) return Result.success(emptyList())
        if (query.kind == WorkKind.MOVIE || query.kind == WorkKind.AV) {
            return Result.success(emptyList())
        }

        return get(
            path = "/search/shows",
            params = { parameter("q", keyword) },
        ) { body ->
            val items = json.decodeFromString(ListSerializer(TvMazeSearchItem.serializer()), body)
            items.mapNotNull { item ->
                val show = item.show ?: return@mapNotNull null
                if (show.id <= 0L) return@mapNotNull null
                val title = show.name.trim()
                if (title.isEmpty()) return@mapNotNull null
                val resolvedKind = if (
                    show.type.equals("Animation", ignoreCase = true) &&
                    show.language.equals("Japanese", ignoreCase = true)
                ) {
                    WorkKind.ANIME
                } else {
                    WorkKind.TV
                }
                MetadataCandidate(
                    canonicalKey = "tvmaze:${show.id}",
                    providerId = PROVIDER_ID,
                    externalId = show.id.toString(),
                    title = title,
                    releaseDate = show.premiered?.trim()?.ifEmpty { null },
                    posterUrl = show.image?.bestPoster(),
                    kind = resolvedKind,
                    isMovieOrTheatrical = false,
                    score = (item.score * 100.0).toFloat(),
                )
            }
        }
    }

    override suspend fun fetchDetail(
        externalId: String,
        kind: WorkKind?,
        language: String,
    ): Result<MetadataFetchResult?> {
        val id = externalId.trim().removePrefix("tvmaze:")
        if (id.isEmpty()) return Result.success(null)

        return get(
            path = "/shows/${id.encodeURLPathPart()}",
            params = { parameter("embed", "episodes") },
        ) { body ->
            val show = json.decodeFromString(TvMazeShowDetail.serializer(), body)
            if (show.id <= 0L) return@get null
            val canonicalKey = "tvmaze:${show.id}"
            val now = clockMillis()
            val resolvedKind = if (
                show.type.equals("Animation", ignoreCase = true) &&
                show.language.equals("Japanese", ignoreCase = true)
            ) {
                WorkKind.ANIME
            } else {
                WorkKind.TV
            }
            val studio = (show.network?.name ?: show.webChannel?.name)?.trim()?.ifEmpty { null }
            val metadata = WorkMetadata(
                canonicalKey = canonicalKey,
                title = show.name.trim(),
                overview = stripHtml(show.summary),
                releaseDate = show.premiered?.trim()?.ifEmpty { null },
                posterUrl = show.image?.bestPoster(),
                backdropUrl = show.image?.original?.trim()?.ifEmpty { null },
                tags = show.genres.map(String::trim).filter(String::isNotEmpty).distinct().take(MAX_TAGS),
                studio = studio,
                kind = resolvedKind,
                providerId = PROVIDER_ID,
                updatedAt = now,
            )
            val units = show.embedded?.episodes.orEmpty().mapNotNull { ep ->
                val season = ep.season?.takeIf { it > 0 } ?: return@mapNotNull null
                val number = ep.number?.takeIf { it > 0 } ?: return@mapNotNull null
                WorkUnit(
                    unitKey = WorkUnit.canonicalUnitKey(seasonNumber = season, episodeNumber = number),
                    workKey = canonicalKey,
                    seasonNumber = season,
                    episodeNumber = number,
                    title = ep.name?.trim()?.ifEmpty { null },
                    overview = stripHtml(ep.summary),
                    airDate = ep.airdate?.trim()?.ifEmpty { null },
                    stillUrl = ep.image?.bestPoster(),
                )
            }
            val aliases = listOfNotNull(
                show.externals?.imdb?.trim()?.takeIf { it.isNotEmpty() }?.let { imdb ->
                    WorkKeyAlias(
                        aliasKey = "imdb:$imdb",
                        canonicalKey = canonicalKey,
                        providerId = "imdb",
                        createdAt = now,
                    )
                },
            )
            MetadataFetchResult(metadata = metadata, units = units, aliases = aliases)
        }.recoverCatching { err ->
            if (err is MetadataProviderHttpException && err.status == HttpStatusCode.NotFound) null else throw err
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
                params()
            }.execute { response ->
                try {
                    val text = response.bodyAsText()
                    if (!response.status.isSuccess()) {
                        throw MetadataProviderHttpException(PROVIDER_ID, response.status)
                    }
                    text
                } finally {
                    runCatching { response.bodyAsChannel().cancel(null) }
                }
            }
        } ?: throw MetadataProviderTimeoutException(PROVIDER_ID, timeoutMillis)
        parse(body)
    }

    companion object {
        const val PROVIDER_ID = "tvmaze"
        const val DEFAULT_BASE_URL = "https://api.tvmaze.com"
        const val DEFAULT_USER_AGENT = "NihilDigit/Piko (https://github.com/NihilDigit/piko)"
        const val DEFAULT_TIMEOUT_MILLIS = 15_000L
        private const val MAX_TAGS = 12
        private val HTML_BLOCK_TAG_REGEX = Regex("""(?i)</?(?:p|br|div|li|tr)[^>]*>""")
        private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
        private val MULTI_SPACE_REGEX = Regex("""\s+""")
        private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

        internal fun stripHtml(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            return raw
                .replace(HTML_BLOCK_TAG_REGEX, " ")
                .replace(HTML_TAG_REGEX, "")
                .replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
                .takeIf { it.isNotEmpty() }
        }
    }
}

@Serializable
private data class TvMazeSearchItem(
    val score: Double = 0.0,
    val show: TvMazeShowSummary? = null,
)

@Serializable
private data class TvMazeShowSummary(
    val id: Long = 0L,
    val name: String = "",
    val type: String? = null,
    val language: String? = null,
    val premiered: String? = null,
    val image: TvMazeImage? = null,
)

@Serializable
private data class TvMazeShowDetail(
    val id: Long = 0L,
    val name: String = "",
    val type: String? = null,
    val language: String? = null,
    val premiered: String? = null,
    val genres: List<String> = emptyList(),
    val summary: String? = null,
    val image: TvMazeImage? = null,
    val network: TvMazeNamed? = null,
    val webChannel: TvMazeNamed? = null,
    val externals: TvMazeExternals? = null,
    @SerialName("_embedded") val embedded: TvMazeEmbedded? = null,
)

@Serializable
private data class TvMazeImage(
    val medium: String? = null,
    val original: String? = null,
) {
    fun bestPoster(): String? =
        original?.trim()?.ifEmpty { null } ?: medium?.trim()?.ifEmpty { null }
}

@Serializable
private data class TvMazeNamed(
    val name: String = "",
)

@Serializable
private data class TvMazeExternals(
    val imdb: String? = null,
)

@Serializable
private data class TvMazeEmbedded(
    val episodes: List<TvMazeEpisode> = emptyList(),
)

@Serializable
private data class TvMazeEpisode(
    val id: Long = 0L,
    val name: String? = null,
    val season: Int? = null,
    val number: Int? = null,
    val airdate: String? = null,
    val summary: String? = null,
    val image: TvMazeImage? = null,
)
