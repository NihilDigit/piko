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
import kotlinx.serialization.json.Json

/**
 * Pure-Kotlin Ktor [MetadataProvider] for TMDB API v3/v4, supporting custom mirror [baseUrl],
 * custom [imageBaseUrl], and either v3 `api_key` or v4 Bearer read-access token.
 */
class TmdbMetadataProvider(
    private val http: HttpClient,
    private val apiKey: String,
    baseUrl: String = DEFAULT_BASE_URL,
    imageBaseUrl: String = DEFAULT_IMAGE_BASE_URL,
    private val useBearerAuth: Boolean = apiKey.trim().count { it == '.' } == 2,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val clockMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : MetadataProvider {
    override val providerId: String = PROVIDER_ID

    private val base = baseUrl.trim().trimEnd('/')
    private val imageBase = imageBaseUrl.trim().trimEnd('/')

    override suspend fun search(query: MetadataQuery): Result<List<MetadataCandidate>> {
        val trimmedTitle = query.title.trim()
        if (trimmedTitle.isEmpty() || apiKey.isBlank()) return Result.success(emptyList())

        val endpoint = when (query.kind) {
            WorkKind.MOVIE -> "/search/movie"
            WorkKind.TV, WorkKind.ANIME -> "/search/tv"
            else -> "/search/multi"
        }

        return get(
            path = endpoint,
            params = {
                parameter("query", trimmedTitle)
                parameter("language", query.language)
                parameter("include_adult", "false")
                if (query.year != null) {
                    when (query.kind) {
                        WorkKind.MOVIE -> parameter("year", query.year)
                        WorkKind.TV, WorkKind.ANIME -> parameter("first_air_date_year", query.year)
                        else -> Unit
                    }
                }
            },
        ) { body ->
            val response = json.decodeFromString(TmdbSearchResponse.serializer(), body)
            response.results.mapNotNull { item ->
                val resolvedKind = when (item.mediaType) {
                    "movie" -> WorkKind.MOVIE
                    "tv" -> WorkKind.TV
                    else -> when (query.kind) {
                        WorkKind.MOVIE -> WorkKind.MOVIE
                        WorkKind.TV, WorkKind.ANIME -> WorkKind.TV
                        else -> return@mapNotNull null
                    }
                }
                val title = (item.title ?: item.name)?.trim().orEmpty()
                if (title.isEmpty()) return@mapNotNull null
                val originalTitle = (item.originalTitle ?: item.originalName)?.trim()?.takeIf { it.isNotEmpty() && it != title }
                val date = (item.releaseDate ?: item.firstAirDate)?.trim()?.takeIf { it.isNotEmpty() }
                val typeSegment = if (resolvedKind == WorkKind.TV) "tv" else "movie"
                MetadataCandidate(
                    canonicalKey = "tmdb:$typeSegment:${item.id}",
                    providerId = PROVIDER_ID,
                    externalId = "$typeSegment:${item.id}",
                    title = title,
                    originalTitle = originalTitle,
                    releaseDate = date,
                    posterUrl = imageUrl(item.posterPath, POSTER_SIZE),
                    kind = resolvedKind,
                    score = item.popularity.toFloat(),
                )
            }
        }
    }

    /**
     * Fetches full TMDB metadata for [externalId].
     * Accepts either typed IDs (`"movie:550"`, `"tv:1399"`, `"tmdb:movie:550"`) or a bare numeric ID
     * paired with [kind].
     */
    override suspend fun fetchDetail(
        externalId: String,
        kind: WorkKind?,
        language: String,
    ): Result<MetadataFetchResult?> {
        if (apiKey.isBlank()) return Result.success(null)
        val (typeSegment, numericId) = parseExternalId(externalId, kind) ?: return Result.success(null)
        return if (typeSegment == "tv") {
            fetchTvDetail(numericId, language)
        } else {
            fetchMovieDetail(numericId, language)
        }
    }

    /** Fetches episodes for a specific TV season as [WorkUnit] entries. */
    suspend fun fetchSeasonUnits(
        tvId: String,
        seasonNumber: Int,
        language: String = "zh-CN",
    ): Result<List<WorkUnit>> {
        if (apiKey.isBlank()) return Result.success(emptyList())
        val workKey = "tmdb:tv:${tvId.trim()}"
        return get(
            path = "/tv/${tvId.trim().encodeURLPathPart()}/season/$seasonNumber",
            params = { parameter("language", language) },
        ) { body ->
            val season = json.decodeFromString(TmdbSeasonDetail.serializer(), body)
            season.episodes.map { ep ->
                WorkUnit(
                    unitKey = WorkUnit.canonicalUnitKey(ep.seasonNumber, ep.episodeNumber),
                    workKey = workKey,
                    seasonNumber = ep.seasonNumber,
                    episodeNumber = ep.episodeNumber,
                    title = ep.name.trim().ifEmpty { null },
                    overview = ep.overview.trim().ifEmpty { null },
                    airDate = ep.airDate?.trim()?.ifEmpty { null },
                    stillUrl = imageUrl(ep.stillPath, STILL_SIZE),
                )
            }
        }
    }

    private suspend fun fetchMovieDetail(id: String, language: String): Result<MetadataFetchResult?> =
        get(
            path = "/movie/${id.encodeURLPathPart()}",
            params = {
                parameter("language", language)
                parameter("append_to_response", "credits")
            },
        ) { body ->
            val movie = json.decodeFromString(TmdbMovieDetail.serializer(), body)
            val now = clockMillis()
            val canonicalKey = "tmdb:movie:${movie.id}"
            val metadata = WorkMetadata(
                canonicalKey = canonicalKey,
                title = movie.title.trim().ifEmpty { movie.originalTitle.trim() },
                originalTitle = movie.originalTitle.trim().takeIf { it.isNotEmpty() && it != movie.title.trim() },
                overview = movie.overview.trim().ifEmpty { null },
                releaseDate = movie.releaseDate?.trim()?.ifEmpty { null },
                posterUrl = imageUrl(movie.posterPath, POSTER_SIZE),
                backdropUrl = imageUrl(movie.backdropPath, BACKDROP_SIZE),
                actors = movie.credits?.cast.orEmpty().map { it.name.trim() }.filter(String::isNotEmpty).distinct().take(MAX_ACTORS),
                tags = movie.genres.map { it.name.trim() }.filter(String::isNotEmpty).distinct(),
                studio = movie.productionCompanies.firstOrNull()?.name?.trim()?.ifEmpty { null },
                series = movie.belongsToCollection?.name?.trim()?.ifEmpty { null },
                kind = WorkKind.MOVIE,
                providerId = PROVIDER_ID,
                updatedAt = now,
            )
            val aliases = listOfNotNull(
                movie.imdbId?.trim()?.takeIf { it.isNotEmpty() }?.let { imdb ->
                    WorkKeyAlias(aliasKey = "imdb:$imdb", canonicalKey = canonicalKey, providerId = "imdb", createdAt = now)
                },
            )
            MetadataFetchResult(metadata = metadata, aliases = aliases)
        }.recoverNotFound()

    private suspend fun fetchTvDetail(id: String, language: String): Result<MetadataFetchResult?> =
        get(
            path = "/tv/${id.encodeURLPathPart()}",
            params = {
                parameter("language", language)
                parameter("append_to_response", "credits")
            },
        ) { body ->
            val tv = json.decodeFromString(TmdbTvDetail.serializer(), body)
            val now = clockMillis()
            val canonicalKey = "tmdb:tv:${tv.id}"
            val isAnime = tv.genres.any { it.id == ANIME_GENRE_ID } &&
                tv.originCountry.any { it.equals("JP", ignoreCase = true) }
            val metadata = WorkMetadata(
                canonicalKey = canonicalKey,
                title = tv.name.trim().ifEmpty { tv.originalName.trim() },
                originalTitle = tv.originalName.trim().takeIf { it.isNotEmpty() && it != tv.name.trim() },
                overview = tv.overview.trim().ifEmpty { null },
                releaseDate = tv.firstAirDate?.trim()?.ifEmpty { null },
                posterUrl = imageUrl(tv.posterPath, POSTER_SIZE),
                backdropUrl = imageUrl(tv.backdropPath, BACKDROP_SIZE),
                actors = tv.credits?.cast.orEmpty().map { it.name.trim() }.filter(String::isNotEmpty).distinct().take(MAX_ACTORS),
                tags = tv.genres.map { it.name.trim() }.filter(String::isNotEmpty).distinct(),
                studio = (tv.productionCompanies.firstOrNull() ?: tv.networks.firstOrNull())?.name?.trim()?.ifEmpty { null },
                series = null,
                kind = if (isAnime) WorkKind.ANIME else WorkKind.TV,
                providerId = PROVIDER_ID,
                updatedAt = now,
            )
            val units = tv.seasons
                .filter { it.seasonNumber > 0 && it.episodeCount > 0 }
                .flatMap { season ->
                    (1..season.episodeCount).map { epNum ->
                        WorkUnit(
                            unitKey = WorkUnit.canonicalUnitKey(season.seasonNumber, epNum),
                            workKey = canonicalKey,
                            seasonNumber = season.seasonNumber,
                            episodeNumber = epNum,
                            title = null,
                        )
                    }
                }
            MetadataFetchResult(metadata = metadata, units = units)
        }.recoverNotFound()

    private fun parseExternalId(externalId: String, kind: WorkKind?): Pair<String, String>? {
        val cleaned = externalId.trim().removePrefix("tmdb:")
        if (cleaned.isEmpty()) return null
        return when {
            cleaned.startsWith("movie:") -> "movie" to cleaned.removePrefix("movie:")
            cleaned.startsWith("tv:") -> "tv" to cleaned.removePrefix("tv:")
            else -> {
                val segment = if (kind == WorkKind.TV || kind == WorkKind.ANIME) "tv" else "movie"
                segment to cleaned
            }
        }
    }

    private fun imageUrl(path: String?, size: String): String? {
        val clean = path?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (clean.startsWith("http://") || clean.startsWith("https://")) return clean
        val normalizedPath = if (clean.startsWith("/")) clean else "/$clean"
        return "$imageBase/$size$normalizedPath"
    }

    private suspend fun <T> get(
        path: String,
        params: HttpRequestBuilder.() -> Unit = {},
        parse: (String) -> T,
    ): Result<T> = runSuspendCatching {
        val body = withTimeoutOrNull(timeoutMillis) {
            http.prepareGet(base + path) {
                expectSuccess = false
                if (useBearerAuth) {
                    header(HttpHeaders.Authorization, "Bearer ${apiKey.trim()}")
                } else {
                    parameter("api_key", apiKey.trim())
                }
                params()
            }.execute { response ->
                try {
                    val text = response.bodyAsText()
                    if (!response.status.isSuccess()) {
                        val message = runCatching {
                            json.decodeFromString(TmdbErrorResponse.serializer(), text).statusMessage
                        }.getOrNull()
                        throw MetadataProviderHttpException(PROVIDER_ID, response.status, message)
                    }
                    text
                } finally {
                    runCatching { response.bodyAsChannel().cancel(null) }
                }
            }
        } ?: throw MetadataProviderTimeoutException(PROVIDER_ID, timeoutMillis)
        parse(body)
    }

    private fun Result<MetadataFetchResult?>.recoverNotFound(): Result<MetadataFetchResult?> =
        recoverCatching { err ->
            if (err is MetadataProviderHttpException && err.status == HttpStatusCode.NotFound) null else throw err
        }

    companion object {
        const val PROVIDER_ID = "tmdb"
        const val DEFAULT_BASE_URL = "https://api.themoviedb.org/3"
        const val DEFAULT_IMAGE_BASE_URL = "https://image.tmdb.org/t/p"
        const val DEFAULT_TIMEOUT_MILLIS = 15_000L
        private const val POSTER_SIZE = "w500"
        private const val BACKDROP_SIZE = "w1280"
        private const val STILL_SIZE = "w500"
        private const val MAX_ACTORS = 12
        private const val ANIME_GENRE_ID = 16
        private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    }
}

@Serializable
private data class TmdbSearchResponse(
    val results: List<TmdbSearchItem> = emptyList(),
)

@Serializable
private data class TmdbSearchItem(
    val id: Long = 0L,
    @SerialName("media_type") val mediaType: String? = null,
    val title: String? = null,
    @SerialName("original_title") val originalTitle: String? = null,
    val name: String? = null,
    @SerialName("original_name") val originalName: String? = null,
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("first_air_date") val firstAirDate: String? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    val popularity: Double = 0.0,
)

@Serializable
private data class TmdbNamedEntity(
    val id: Int = 0,
    val name: String = "",
)

@Serializable
private data class TmdbCastMember(
    val name: String = "",
)

@Serializable
private data class TmdbCredits(
    val cast: List<TmdbCastMember> = emptyList(),
)

@Serializable
private data class TmdbCollection(
    val id: Long = 0L,
    val name: String = "",
)

@Serializable
private data class TmdbMovieDetail(
    val id: Long = 0L,
    val title: String = "",
    @SerialName("original_title") val originalTitle: String = "",
    val overview: String = "",
    @SerialName("release_date") val releaseDate: String? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    @SerialName("backdrop_path") val backdropPath: String? = null,
    @SerialName("imdb_id") val imdbId: String? = null,
    val genres: List<TmdbNamedEntity> = emptyList(),
    @SerialName("production_companies") val productionCompanies: List<TmdbNamedEntity> = emptyList(),
    @SerialName("belongs_to_collection") val belongsToCollection: TmdbCollection? = null,
    val credits: TmdbCredits? = null,
)

@Serializable
private data class TmdbSeasonSummary(
    @SerialName("season_number") val seasonNumber: Int = 0,
    @SerialName("episode_count") val episodeCount: Int = 0,
)

@Serializable
private data class TmdbTvDetail(
    val id: Long = 0L,
    val name: String = "",
    @SerialName("original_name") val originalName: String = "",
    val overview: String = "",
    @SerialName("first_air_date") val firstAirDate: String? = null,
    @SerialName("poster_path") val posterPath: String? = null,
    @SerialName("backdrop_path") val backdropPath: String? = null,
    @SerialName("origin_country") val originCountry: List<String> = emptyList(),
    val genres: List<TmdbNamedEntity> = emptyList(),
    @SerialName("production_companies") val productionCompanies: List<TmdbNamedEntity> = emptyList(),
    val networks: List<TmdbNamedEntity> = emptyList(),
    val seasons: List<TmdbSeasonSummary> = emptyList(),
    val credits: TmdbCredits? = null,
)

@Serializable
private data class TmdbSeasonDetail(
    val episodes: List<TmdbEpisodeDetail> = emptyList(),
)

@Serializable
private data class TmdbEpisodeDetail(
    @SerialName("season_number") val seasonNumber: Int = 1,
    @SerialName("episode_number") val episodeNumber: Int = 0,
    val name: String = "",
    val overview: String = "",
    @SerialName("air_date") val airDate: String? = null,
    @SerialName("still_path") val stillPath: String? = null,
)

@Serializable
private data class TmdbErrorResponse(
    @SerialName("status_message") val statusMessage: String? = null,
)
