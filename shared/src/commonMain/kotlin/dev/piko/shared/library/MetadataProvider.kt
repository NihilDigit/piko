package dev.piko.shared.library

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.Serializable

/** Unified query passed to any [MetadataProvider]. */
@Serializable
data class MetadataQuery(
    val title: String,
    val year: Int? = null,
    val kind: WorkKind? = null,
    val code: String? = null,
    val externalId: String? = null,
    val language: String = "zh-CN",
)

/** Lightweight search hit returned by [MetadataProvider.search]. */
@Serializable
data class MetadataCandidate(
    val canonicalKey: String,
    val providerId: String,
    val externalId: String,
    val title: String,
    val originalTitle: String? = null,
    val releaseDate: String? = null,
    val posterUrl: String? = null,
    val kind: WorkKind = WorkKind.OTHER,
    val score: Float = 0f,
)

/** Rich detail bundle returned by [MetadataProvider.fetchDetail] or `.nfo` parsing. */
@Serializable
data class MetadataFetchResult(
    val metadata: WorkMetadata,
    val units: List<WorkUnit> = emptyList(),
    val aliases: List<WorkKeyAlias> = emptyList(),
)

/**
 * Unified pure-Kotlin metadata scraper interface implemented by local `.nfo`, TMDB, Bangumi, and MetaTube providers.
 */
interface MetadataProvider {
    val providerId: String

    suspend fun search(query: MetadataQuery): Result<List<MetadataCandidate>>

    suspend fun fetchDetail(
        externalId: String,
        kind: WorkKind? = null,
        language: String = "zh-CN",
    ): Result<MetadataFetchResult?>
}

/** HTTP error returned by a remote metadata provider. */
class MetadataProviderHttpException(
    val providerId: String,
    val status: HttpStatusCode,
    val serverMessage: String? = null,
) : Exception(
    "Metadata provider '$providerId' returned HTTP ${status.value}" +
        (serverMessage?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""),
)

/** Timeout error returned by a remote metadata provider (never leaks CancellationException). */
class MetadataProviderTimeoutException(
    val providerId: String,
    val timeoutMillis: Long,
) : Exception("Metadata provider '$providerId' timed out after ${timeoutMillis}ms")
