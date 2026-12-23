package dev.piko.shared.library

import dev.piko.shared.naming.av.normalizeAvCode
import dev.piko.shared.naming.parseMediaName
import dev.piko.shared.scrape.MetaTubeService

/**
 * [MetadataProvider] adapter over the upgraded [MetaTubeService].
 */
class MetaTubeMetadataProvider(
    private val metaTubeService: MetaTubeService,
) : MetadataProvider {
    override val providerId: String = PROVIDER_ID

    override suspend fun search(query: MetadataQuery): Result<List<MetadataCandidate>> {
        val candidateCode = extractCode(query.code ?: query.externalId ?: query.title)
            ?: return Result.success(emptyList())
        return metaTubeService.workMetadata(candidateCode).map { meta ->
            if (meta == null) {
                emptyList()
            } else {
                listOf(
                    MetadataCandidate(
                        canonicalKey = meta.canonicalKey,
                        providerId = PROVIDER_ID,
                        externalId = meta.canonicalKey.removePrefix("av:"),
                        title = meta.title,
                        originalTitle = meta.originalTitle,
                        releaseDate = meta.releaseDate,
                        posterUrl = meta.posterUrl,
                        kind = WorkKind.AV,
                        score = 1.0f,
                    ),
                )
            }
        }
    }

    override suspend fun fetchDetail(
        externalId: String,
        kind: WorkKind?,
        language: String,
    ): Result<MetadataFetchResult?> {
        val code = extractCode(externalId.removePrefix("av:")) ?: return Result.success(null)
        return metaTubeService.workMetadata(code).map { meta ->
            meta?.let { MetadataFetchResult(metadata = it) }
        }
    }

    private fun extractCode(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        parseMediaName("$trimmed.mp4").av?.let { return it.code }
        normalizeAvCode(trimmed)?.let { return it }
        val isCompactAsciiCode = trimmed.length in 4..24 &&
            trimmed.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' } &&
            trimmed.any { it in '0'..'9' } &&
            trimmed.any { it in 'A'..'Z' || it in 'a'..'z' }
        return if (isCompactAsciiCode) trimmed.uppercase() else null
    }

    companion object {
        const val PROVIDER_ID = "metatube"
    }
}
