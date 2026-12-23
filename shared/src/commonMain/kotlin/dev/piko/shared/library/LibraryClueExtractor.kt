package dev.piko.shared.library

import dev.piko.shared.naming.Confidence
import dev.piko.shared.naming.FileKind
import dev.piko.shared.naming.MediaTag
import dev.piko.shared.naming.NameKind
import dev.piko.shared.naming.ParsedName
import dev.piko.shared.naming.Section
import dev.piko.shared.naming.TagKind
import dev.piko.shared.naming.av.partNumber
import dev.piko.shared.naming.parseMediaName

/**
 * Pure, UI-independent clue extracted from a [LibraryFileInput] (and optional parent folder name)
 * for metadata lookup and [WorkBinding] construction.
 */
data class ExtractedMediaClue(
    val avCode: String? = null,
    val title: String? = null,
    val year: Int? = null,
    val kindHint: WorkKind = WorkKind.OTHER,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val unitKey: String? = null,
    val partIndex: Int? = null,
    val role: BindingRole = BindingRole.MAIN,
    val versionAttrs: Set<String> = emptySet(),
    val confidence: Float = 0.5f,
) {
    /** Normalized deduplication key so episodes/parts of the same work share one remote lookup. */
    val scrapeGroupKey: String?
        get() = when {
            !avCode.isNullOrBlank() -> "av:${avCode.uppercase()}"
            !title.isNullOrBlank() -> {
                val normTitle = title.trim().lowercase().replace(WHITESPACE_REGEX, " ")
                val yearPart = year?.toString().orEmpty()
                "${kindHint.name}:$normTitle:$yearPart"
            }
            else -> null
        }

    companion object {
        private val WHITESPACE_REGEX = Regex("""\s+""")
    }
}

/**
 * Stateless wrapper over `shared/naming/` utilities to extract AV codes, clean movie/TV/anime titles,
 * season/episode numbers, split part indices (CD1/CD2), and version attributes (4K, 1080p, 中字, 无码, etc.)
 * from [LibraryFileInput] without coupling to Drive UI.
 */
object LibraryClueExtractor {

    fun extract(
        file: LibraryFileInput,
        parentFolderName: String? = null,
        grandParentFolderName: String? = null,
    ): ExtractedMediaClue {
        val knownKind = when {
            file.isVideo -> FileKind.VIDEO
            file.isImage -> FileKind.IMAGE
            file.mimeType?.startsWith("video/", ignoreCase = true) == true -> FileKind.VIDEO
            file.mimeType?.startsWith("image/", ignoreCase = true) == true -> FileKind.IMAGE
            else -> null
        }

        val parsed = parseMediaName(file.name, knownKind)
        val parentParsed = parentFolderName?.trim()?.takeIf { it.isNotEmpty() }?.let {
            parseMediaName("$it.mp4", FileKind.VIDEO)
        }
        val grandParentParsed = grandParentFolderName?.trim()?.takeIf { it.isNotEmpty() }?.let {
            parseMediaName("$it.mp4", FileKind.VIDEO)
        }

        val avInfo = parsed.av ?: parentParsed?.av ?: grandParentParsed?.av
        val avCode = avInfo?.code

        val role = resolveRole(file.name, parsed)
        val versionAttrs = extractVersionAttrs(file.name, parsed, parentFolderName)
        val partIndex = extractPartIndex(file.name, parsed)

        if (avCode != null) {
            val avTitle = avInfo.title?.trim()?.takeIf { it.isNotEmpty() }
            return ExtractedMediaClue(
                avCode = avCode,
                title = avTitle,
                year = null,
                kindHint = WorkKind.AV,
                seasonNumber = null,
                episodeNumber = null,
                unitKey = null,
                partIndex = partIndex,
                role = role,
                versionAttrs = versionAttrs,
                confidence = if (parsed.av != null) 0.95f else 0.8f,
            )
        }

        val (seasonNumber, episodeNumber) = extractSeasonEpisode(file.name, parsed, parentFolderName)
        val unitKey = if (episodeNumber != null) {
            WorkUnit.canonicalUnitKey(seasonNumber, episodeNumber)
        } else {
            null
        }

        val (cleanTitle, extractedYear) = extractTitleAndYearFromCandidates(
            parsed = parsed,
            parentParsed = parentParsed,
            parentFolderName = parentFolderName,
            grandParentParsed = grandParentParsed,
            grandParentFolderName = grandParentFolderName,
            fileName = file.name,
        )

        val kindHint = inferWorkKind(
            parsed = parsed,
            parentParsed = parentParsed,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            year = extractedYear,
            cleanTitle = cleanTitle,
            fileName = file.name,
            parentFolderName = parentFolderName,
        )

        val confidence = when {
            cleanTitle.isNullOrBlank() -> 0.1f
            parsed.opaque -> 0.2f
            parsed.confidence == Confidence.HIGH -> 0.85f
            else -> 0.55f
        }

        return ExtractedMediaClue(
            avCode = null,
            title = cleanTitle,
            year = extractedYear,
            kindHint = kindHint,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            unitKey = unitKey,
            partIndex = partIndex,
            role = role,
            versionAttrs = versionAttrs,
            confidence = confidence,
        )
    }

    private fun resolveRole(fileName: String, parsed: ParsedName): BindingRole {
        if (parsed.fileKind == FileKind.SUBTITLE) return BindingRole.SUBTITLE
        val lower = fileName.lowercase()
        if (SAMPLE_REGEX.containsMatchIn(lower)) return BindingRole.SAMPLE
        return when (parsed.section) {
            Section.PREVIEW -> BindingRole.TRAILER
            Section.BONUS, Section.CREDITLESS, Section.MENU, Section.SPECIAL -> BindingRole.EXTRA
            else -> if (TRAILER_REGEX.containsMatchIn(lower)) BindingRole.TRAILER else BindingRole.MAIN
        }
    }

    private fun extractPartIndex(fileName: String, parsed: ParsedName): Int? {
        parsed.av?.partNumber?.let { return it }
        val stem = fileName.substringBeforeLast('.')
        PART_NUMBER_REGEX.find(stem)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { num ->
            if (num in 1..20) return num
        }
        return null
    }

    private fun extractSeasonEpisode(
        fileName: String,
        parsed: ParsedName,
        parentFolderName: String?,
    ): Pair<Int?, Int?> {
        var season = parsed.episode?.season
        var episode = parsed.episode?.number
        if (episode == null) {
            val stem = fileName.substringBeforeLast('.')
            SEASON_EPISODE_REGEX.find(stem)?.let { m ->
                season = season ?: m.groupValues[1].toIntOrNull()
                episode = m.groupValues[2].toIntOrNull()
            } ?: CJK_EPISODE_REGEX.find(stem)?.let { m ->
                episode = m.groupValues[1].toIntOrNull()
            } ?: DASH_OR_BRACKET_EPISODE_REGEX.find(stem)?.let { m ->
                episode = (1..2).firstNotNullOfOrNull { idx -> m.groupValues.getOrNull(idx)?.toIntOrNull() }
            }
        }
        if (season == null && parentFolderName != null) {
            SEASON_ONLY_REGEX.find(parentFolderName)?.let { m ->
                season = (1..3).firstNotNullOfOrNull { idx -> m.groupValues.getOrNull(idx)?.toIntOrNull() }
            }
        }
        return season to episode
    }

    private fun extractTitleAndYearFromCandidates(
        parsed: ParsedName,
        parentParsed: ParsedName?,
        parentFolderName: String?,
        grandParentParsed: ParsedName?,
        grandParentFolderName: String?,
        fileName: String,
    ): Pair<String?, Int?> {
        val candidates = buildList {
            parsed.title?.takeUnless { parsed.opaque || parsed.timed }?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            val parentIsSeasonFolder = parentFolderName?.trim()?.let { SEASON_FOLDER_ONLY_REGEX.matches(it) } == true
            if (!parentIsSeasonFolder) {
                parentParsed?.title?.takeUnless { parentParsed.opaque || parentParsed.timed }?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
                parentFolderName?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            }
            val grandIsSeasonFolder = grandParentFolderName?.trim()?.let { SEASON_FOLDER_ONLY_REGEX.matches(it) } == true
            if (!grandIsSeasonFolder) {
                grandParentParsed?.title?.takeUnless { grandParentParsed.opaque || grandParentParsed.timed }?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
                grandParentFolderName?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            }
        }

        var chosenTitle: String? = null
        var chosenYear: Int? = null
        for (candidate in candidates) {
            val (cleaned, year) = cleanTitleAndYear(candidate)
            if (chosenYear == null && year != null) chosenYear = year
            if (cleaned != null) {
                chosenTitle = cleaned
                if (year != null) chosenYear = year
                break
            }
        }

        if (chosenYear == null) {
            chosenYear = YEAR_TOKEN_REGEX.find(fileName)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: parentFolderName?.let { YEAR_TOKEN_REGEX.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
                ?: grandParentFolderName?.let { YEAR_TOKEN_REGEX.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
        }

        return chosenTitle to chosenYear
    }

    private fun cleanTitleAndYear(rawTitle: String): Pair<String?, Int?> {
        var year: Int? = null
        var cleaned = rawTitle.trim()
        if (cleaned.isEmpty() || SEASON_FOLDER_ONLY_REGEX.matches(cleaned) || GENERIC_TITLE_REGEX.matches(cleaned)) {
            return null to null
        }

        YEAR_IN_BRACKETS_REGEX.find(cleaned)?.let { m ->
            year = m.groupValues[1].toIntOrNull()
            cleaned = cleaned.replace(m.value, " ")
        }
        if (year == null) {
            TRAILING_YEAR_REGEX.find(cleaned)?.let { m ->
                val candidate = m.groupValues[1].toIntOrNull()
                if (candidate != null && candidate in 1900..2099) {
                    year = candidate
                    cleaned = cleaned.substring(0, m.range.first)
                }
            }
        }
        // Strip bracketed fansub/release tags such as [VCB-Studio], [1080p], 【简日双语】.
        cleaned = cleaned
            .replace(BRACKET_TAG_REGEX, " ")
            .replace(SEASON_EPISODE_REGEX, " ")
            .replace(CJK_EPISODE_REGEX, " ")
            .replace(PART_NUMBER_REGEX, " ")
            .replace(SEASON_ONLY_REGEX, " ")
        // Cut off trailing technical release metadata (resolution, codec, source, audio).
        TECH_TOKEN_CUTOFF_REGEX.find(cleaned)?.let { m ->
            cleaned = cleaned.substring(0, m.range.first)
        }
        // Normalize bilingual titles like "葬送的芙莉莲 / Sousou no Frieren" -> pick primary segment.
        cleaned = selectPrimaryBilingualSegment(cleaned)
        // Normalize dot/underscore word separators.
        val finalTitle = cleaned
            .replace(DOT_OR_UNDERSCORE_SEP_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim(' ', '-', '_', '.', '·', '/', '|')
            .takeIf { it.isNotEmpty() && !GENERIC_TITLE_REGEX.matches(it) && !SEASON_FOLDER_ONLY_REGEX.matches(it) }

        return finalTitle to year
    }

    private fun selectPrimaryBilingualSegment(raw: String): String {
        val parts = raw.split(BILINGUAL_SEP_REGEX).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size <= 1) return raw
        // Prefer the first CJK segment when bilingual (e.g. "葬送的芙莉莲 / Sousou no Frieren"),
        // otherwise keep the first non-empty segment.
        return parts.firstOrNull { seg -> seg.any(::isCjkChar) } ?: parts.first()
    }

    private fun isCjkChar(c: Char): Boolean =
        c in '\u4E00'..'\u9FFF' || c in '\u3040'..'\u30FF' || c in '\uAC00'..'\uD7AF'

    private fun inferWorkKind(
        parsed: ParsedName,
        parentParsed: ParsedName?,
        seasonNumber: Int?,
        episodeNumber: Int?,
        year: Int?,
        cleanTitle: String?,
        fileName: String,
        parentFolderName: String?,
    ): WorkKind {
        if (parsed.kind == NameKind.AV || parentParsed?.kind == NameKind.AV) return WorkKind.AV
        val hasAnimeSignal = parsed.group != null ||
            parentParsed?.group != null ||
            parsed.tags.any { it.kind == TagKind.GROUP || it.text in ANIME_SUBTITLE_MARKERS } ||
            ANIME_HINT_REGEX.containsMatchIn(fileName) ||
            (parentFolderName != null && ANIME_HINT_REGEX.containsMatchIn(parentFolderName))
        if (hasAnimeSignal && (episodeNumber != null || parsed.section == Section.OVA || parsed.section == Section.MOVIE)) {
            return WorkKind.ANIME
        }
        if (episodeNumber != null || seasonNumber != null || parsed.kind == NameKind.EPISODE) {
            return WorkKind.TV
        }
        if (!cleanTitle.isNullOrBlank() && (year != null || parsed.kind == NameKind.STANDALONE)) {
            return WorkKind.MOVIE
        }
        return WorkKind.OTHER
    }

    private fun extractVersionAttrs(
        fileName: String,
        parsed: ParsedName,
        parentFolderName: String?,
    ): Set<String> {
        val attrs = LinkedHashSet<String>()
        for (tag in parsed.tags) {
            when (tag.kind) {
                TagKind.RESOLUTION -> attrs.add(normalizeResolution(tag.text))
                TagKind.VIDEO_CODEC, TagKind.BIT_DEPTH, TagKind.SOURCE,
                TagKind.CENSORSHIP, TagKind.EDITION, TagKind.AUDIO_LANGUAGE,
                -> attrs.add(tag.text)
                TagKind.SUBTITLES -> if (tag.text == MediaTag.CHINESE_SUBTITLES || tag.text in SUBTITLE_ATTRS) {
                    attrs.add(tag.text)
                }
                else -> Unit
            }
        }
        parsed.av?.let { av ->
            if (av.chineseSubtitles) attrs.add(MediaTag.CHINESE_SUBTITLES)
            if (av.uncensored) attrs.add(MediaTag.UNCENSORED)
        }

        val combined = if (parentFolderName.isNullOrBlank()) fileName else "$fileName $parentFolderName"
        if (FOUR_K_REGEX.containsMatchIn(combined)) {
            attrs.add("4K")
        } else if (FHD_REGEX.containsMatchIn(combined)) {
            attrs.add("1080p")
        } else if (HD_REGEX.containsMatchIn(combined)) {
            attrs.add("720p")
        }
        if (HDR_REGEX.containsMatchIn(combined)) attrs.add("HDR")
        if (DOLBY_VISION_REGEX.containsMatchIn(combined)) attrs.add("Dolby Vision")
        if (REMUX_REGEX.containsMatchIn(combined)) attrs.add("Remux")
        if (CHINESE_SUB_REGEX.containsMatchIn(combined)) attrs.add(MediaTag.CHINESE_SUBTITLES)
        if (UNCENSORED_REGEX.containsMatchIn(combined)) attrs.add(MediaTag.UNCENSORED)
        if (MANDARIN_REGEX.containsMatchIn(combined)) attrs.add("国语")
        if (CANTONESE_REGEX.containsMatchIn(combined)) attrs.add("粤语")

        return attrs
    }

    private fun normalizeResolution(raw: String): String = when (raw.lowercase()) {
        "2160p", "4k", "uhd" -> "4K"
        "1080p", "fhd" -> "1080p"
        "720p", "hd" -> "720p"
        else -> raw
    }

    private val PART_NUMBER_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(?:cd|disc|disk|part|pt)[\s._\-]?([0-9]{1,2})(?=$|[\s._\-\]\)])""")
    private val SEASON_EPISODE_REGEX = Regex("""(?i)[Ss]([0-9]{1,2})\s*[Ee][Pp]?([0-9]{1,4})""")
    private val CJK_EPISODE_REGEX = Regex("""第\s*([0-9]{1,4})\s*[集话話回]""")
    private val DASH_OR_BRACKET_EPISODE_REGEX = Regex("""(?:\s+-\s+0?([0-9]{1,3})(?=\s*[\[\(]|$)|\[([0-9]{2,3})(?:[vV][0-9])?\])""")
    private val SEASON_ONLY_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(?:season\s*([0-9]{1,2})|S([0-9]{1,2})|第\s*([0-9]{1,2})\s*季)(?=$|[\s._\-\]\)])""")
    private val SEASON_FOLDER_ONLY_REGEX = Regex("""(?i)^(?:season\s*[0-9]{1,2}|S[0-9]{1,2}|第\s*[0-9]{1,2}\s*季|specials?|extras?|ova|oad)$""")
    private val GENERIC_TITLE_REGEX = Regex("""(?i)^(?:video|movie|clip|season|part\s*[0-9]+|cd\s*[0-9]+|[0-9]{1,4}|[Ss][0-9]{1,2}[Ee][Pp]?[0-9]{1,4}|[Ee][Pp]?[0-9]{1,4}|第\s*[0-9]{1,4}\s*[集话話回])$""")
    private val BRACKET_TAG_REGEX = Regex("""[\[【][^\]】]{1,48}[\]】]""")
    private val TECH_TOKEN_CUTOFF_REGEX = Regex("""(?i)(?:^|[\s._\-])(?:2160p|1080p|720p|480p|4k|uhd|web-?dl|webrip|blu-?ray|bdrip|remux|hdr10\+?|dovi|hevc|x264|x265|h\.?264|h\.?265|10bit|ma10p|aac|flac|ddp5\.?1)(?=$|[\s._\-])""")
    private val BILINGUAL_SEP_REGEX = Regex("""\s*(?:/|\|)\s*""")
    private val DOT_OR_UNDERSCORE_SEP_REGEX = Regex("""[._]+""")
    private val YEAR_IN_BRACKETS_REGEX = Regex("""[\(\[（【]((?:19|20)[0-9]{2})[\)\]）】]""")
    private val TRAILING_YEAR_REGEX = Regex("""[\s._\-]((?:19|20)[0-9]{2})$""")
    private val YEAR_TOKEN_REGEX = Regex("""(?:^|[\s._\-\(\[（【])((?:19|20)[0-9]{2})(?=$|[\s._\-\)\]）】])""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    private val SAMPLE_REGEX = Regex("""(?i)(?:^|[\s._\-])(sample|样片|樣片)(?:$|[\s._\-])""")
    private val TRAILER_REGEX = Regex("""(?i)(?:^|[\s._\-])(trailer|teaser|预告|預告)(?:$|[\s._\-])""")
    private val ANIME_HINT_REGEX = Regex("""(?i)(?:bdrip|webrip|vcb-?studio|lilith-?raws|loli-?house|nyaa|baha|简日|繁日|双语字幕|雙語字幕)""")
    private val FOUR_K_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(4k|2160p|uhd)(?=$|[\s._\-\]\)])""")
    private val FHD_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(1080p|fhd)(?=$|[\s._\-\]\)])""")
    private val HD_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(720p)(?=$|[\s._\-\]\)])""")
    private val HDR_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(hdr10\+?|hdr)(?=$|[\s._\-\]\)])""")
    private val DOLBY_VISION_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(dovi|dv|dolby[\s._]?vision|杜比视界)(?=$|[\s._\-\]\)])""")
    private val REMUX_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(remux)(?=$|[\s._\-\]\)])""")
    private val CHINESE_SUB_REGEX = Regex("""(?i)(?:中字|中文字幕|简中|繁中|简繁|双语|雙語|chs|cht)""")
    private val UNCENSORED_REGEX = Regex("""(?i)(?:无码|無碼|uncensored|破解|流出)""")
    private val MANDARIN_REGEX = Regex("""(?i)(?:国语|國語|mandarin)""")
    private val CANTONESE_REGEX = Regex("""(?i)(?:粤语|粵語|cantonese)""")

    private val ANIME_SUBTITLE_MARKERS = setOf("简日", "繁日", "简繁", "简中", "繁中")
    private val SUBTITLE_ATTRS = setOf("简日", "繁日", "简繁", "简中", "繁中", "内封", "内嵌")
}
