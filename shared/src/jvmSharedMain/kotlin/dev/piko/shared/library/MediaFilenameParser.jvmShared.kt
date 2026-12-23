package dev.piko.shared.library

import com.dgtlrepublic.anitomyj.AnitomyJ
import com.dgtlrepublic.anitomyj.Element

internal actual fun parseMediaFilenameWithAnitomy(fileName: String): ParsedMediaFilename {
    if (fileName.isBlank()) return ParsedMediaFilename()
    val elements = runCatching { AnitomyJ.parse(fileName) }.getOrElse { return ParsedMediaFilename() }

    var title: String? = null
    var year: Int? = null
    var seasonNumber: Int? = null
    var episodeNumber: Int? = null
    var episodeTitle: String? = null
    var releaseGroup: String? = null
    var videoResolution: String? = null
    val animeTypes = mutableListOf<String>()
    val videoTerms = mutableListOf<String>()
    val audioTerms = mutableListOf<String>()
    val sourceTerms = mutableListOf<String>()
    val otherTerms = mutableListOf<String>()

    for (element in elements) {
        val value = element.value?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        when (element.category) {
            Element.ElementCategory.kElementAnimeTitle -> {
                if (title == null) title = value
            }
            Element.ElementCategory.kElementAnimeYear -> {
                if (year == null) {
                    val parsed = value.toIntOrNull()
                    if (parsed != null && parsed in 1900..2099) year = parsed
                }
            }
            Element.ElementCategory.kElementAnimeSeason -> {
                if (seasonNumber == null) {
                    seasonNumber = parseLeadingPositiveInt(value)
                }
            }
            Element.ElementCategory.kElementEpisodeNumber -> {
                if (episodeNumber == null) {
                    episodeNumber = parseLeadingNonNegativeInt(value)
                }
            }
            Element.ElementCategory.kElementEpisodeTitle -> {
                if (episodeTitle == null) episodeTitle = value
            }
            Element.ElementCategory.kElementReleaseGroup -> {
                if (releaseGroup == null) releaseGroup = value
            }
            Element.ElementCategory.kElementAnimeType -> animeTypes.add(value)
            Element.ElementCategory.kElementVideoResolution -> {
                if (videoResolution == null) videoResolution = value
            }
            Element.ElementCategory.kElementVideoTerm -> videoTerms.add(value)
            Element.ElementCategory.kElementAudioTerm -> audioTerms.add(value)
            Element.ElementCategory.kElementSource -> sourceTerms.add(value)
            Element.ElementCategory.kElementOther -> otherTerms.add(value)
            else -> Unit
        }
    }

    return ParsedMediaFilename(
        title = title,
        year = year,
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber,
        episodeTitle = episodeTitle,
        releaseGroup = releaseGroup,
        animeTypes = animeTypes,
        videoResolution = videoResolution,
        videoTerms = videoTerms,
        audioTerms = audioTerms,
        sourceTerms = sourceTerms,
        otherTerms = otherTerms,
    )
}

private fun parseLeadingPositiveInt(raw: String): Int? {
    val digits = raw.takeWhile { it in '0'..'9' }
    return digits.toIntOrNull()?.takeIf { it > 0 }
}

private fun parseLeadingNonNegativeInt(raw: String): Int? {
    val digits = raw.takeWhile { it in '0'..'9' }
    return digits.toIntOrNull()?.takeIf { it >= 0 }
}
