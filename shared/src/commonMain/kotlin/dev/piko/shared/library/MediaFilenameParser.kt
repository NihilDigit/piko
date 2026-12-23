package dev.piko.shared.library

/**
 * Structured media filename parse result backed by AnitomyJ on JVM/Android
 * and a lightweight fallback on iOS.
 */
internal data class ParsedMediaFilename(
    val title: String? = null,
    val year: Int? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val episodeTitle: String? = null,
    val releaseGroup: String? = null,
    val animeTypes: List<String> = emptyList(),
    val videoResolution: String? = null,
    val videoTerms: List<String> = emptyList(),
    val audioTerms: List<String> = emptyList(),
    val sourceTerms: List<String> = emptyList(),
    val otherTerms: List<String> = emptyList(),
)

internal expect fun parseMediaFilenameWithAnitomy(fileName: String): ParsedMediaFilename
