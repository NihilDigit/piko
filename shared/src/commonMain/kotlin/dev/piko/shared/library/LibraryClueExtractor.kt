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
    val alternateTitles: List<String> = emptyList(),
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
    /** Normalized deduplication key so episodes, extras, and parts of the same work share one remote lookup. */
    val scrapeGroupKey: String?
        get() = when {
            !avCode.isNullOrBlank() -> "av:${avCode.uppercase()}"
            !title.isNullOrBlank() -> {
                val normTitle = title.trim().lowercase().replace(WHITESPACE_REGEX, " ")
                val yearPart = year?.toString().orEmpty()
                "title:$normTitle:$yearPart"
            }
            else -> null
        }

    companion object {
        private val WHITESPACE_REGEX = Regex("""\s+""")
    }
}

/**
 * Stateless media clue extractor combining AnitomyJ (on JVM/Android via [parseMediaFilenameWithAnitomy])
 * with Piko's existing `shared/naming/` AV-code and media parser to extract AV codes, clean titles,
 * alternate multi-language / folder titles, season/episode numbers, split part indices (CD1/CD2),
 * binding roles (MAIN/EXTRA/TRAILER/SAMPLE/SUBTITLE), and version attributes.
 */
object LibraryClueExtractor {
    /**
     * Bumped whenever extraction semantics improve materially so stale [BindingSource.AUTO] bindings
     * from earlier versions are re-evaluated on the next scan while preserving [BindingSource.MANUAL] bindings.
     */
    const val EXTRACTOR_VERSION: Int = 5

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
            ?: extractFc2CodeFallback(file.name)
            ?: parentFolderName?.let(::extractFc2CodeFallback)
            ?: grandParentFolderName?.let(::extractFc2CodeFallback)

        val anitomy = if (avCode == null) parseMediaFilenameWithAnitomy(file.name) else ParsedMediaFilename()
        val role = resolveRole(file.name, parsed, anitomy, parentFolderName)
        val versionAttrs = extractVersionAttrs(file.name, parsed, anitomy, parentFolderName)
        val partIndex = extractPartIndex(file.name, parsed, avCode)

        if (avCode != null) {
            val avTitle = avInfo?.title?.trim()?.takeIf { it.isNotEmpty() }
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
                confidence = if (parsed.av != null || extractFc2CodeFallback(file.name) != null) 0.95f else 0.8f,
            )
        }

        val (rawSeasonNumber, rawEpisodeNumber) = extractSeasonEpisode(
            fileName = file.name,
            parsed = parsed,
            anitomy = anitomy,
            parentFolderName = parentFolderName,
        )

        val titleExtraction = extractTitleAndYearFromCandidates(
            anitomy = anitomy,
            parsed = parsed,
            parentParsed = parentParsed,
            parentFolderName = parentFolderName,
            grandParentParsed = grandParentParsed,
            grandParentFolderName = grandParentFolderName,
            fileName = file.name,
        )

        val cleanTitle = titleExtraction.primaryTitle
        val alternateTitles = titleExtraction.alternateTitles
        val extractedYear = titleExtraction.year
        val seasonNumber = rawSeasonNumber
            ?: cleanTitle?.let { MetadataTitleMatcher.extractSeasonNumber(it) }

        // Extras, trailers, samples, and subtitles must never claim a main episode slot.
        val episodeNumber = if (role == BindingRole.MAIN) rawEpisodeNumber else null
        val unitKey = if (role == BindingRole.MAIN && episodeNumber != null) {
            WorkUnit.canonicalUnitKey(seasonNumber, episodeNumber)
        } else {
            null
        }

        val kindHint = inferWorkKind(
            anitomy = anitomy,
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
            parsed.opaque && anitomy.title.isNullOrBlank() -> 0.2f
            !anitomy.title.isNullOrBlank() || parsed.confidence == Confidence.HIGH -> 0.85f
            else -> 0.55f
        }

        return ExtractedMediaClue(
            avCode = null,
            title = cleanTitle,
            alternateTitles = alternateTitles,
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

    private fun extractFc2CodeFallback(raw: String): String? =
        FC2_ANYWHERE_REGEX.find(raw)?.groupValues?.getOrNull(1)?.let { digits -> "FC2-PPV-$digits" }

    private fun stripKnownExtension(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return fileName
        val ext = fileName.substring(dot + 1).lowercase()
        return if (ext in KNOWN_MEDIA_EXTENSIONS) fileName.substring(0, dot) else fileName
    }

    private fun resolveRole(
        fileName: String,
        parsed: ParsedName,
        anitomy: ParsedMediaFilename,
        parentFolderName: String? = null,
    ): BindingRole {
        if (parsed.fileKind == FileKind.SUBTITLE) return BindingRole.SUBTITLE
        val stem = stripKnownExtension(fileName)
        val lower = stem.lowercase()
        if (SAMPLE_REGEX.containsMatchIn(lower)) return BindingRole.SAMPLE

        // Check AnitomyJ anime_type tokens first (CM, PV, NCOP, NCED, Menu, Preview, SP, etc.).
        val anitomyTypeTokens = anitomy.animeTypes.map { it.trim().lowercase() }
        if (anitomyTypeTokens.any { isTrailerToken(it) }) return BindingRole.TRAILER
        if (anitomyTypeTokens.any { isExtraToken(it) }) return BindingRole.EXTRA

        // Inspect bracketed tokens explicitly for extra/trailer markers such as [CM], [IV02_1], [PV_02], [片段], [花絮], [特典].
        val bracketTokens = extractBracketTokens(stem)
        for (token in bracketTokens) {
            val normalized = token.trim().lowercase()
            if (isTrailerToken(normalized)) return BindingRole.TRAILER
            if (isExtraToken(normalized)) return BindingRole.EXTRA
        }

        val trimmedParent = parentFolderName?.trim()?.lowercase()
        if (trimmedParent != null && EXTRA_PARENT_FOLDER_REGEX.matches(trimmedParent)) {
            return BindingRole.EXTRA
        }

        return when (parsed.section) {
            Section.PREVIEW -> BindingRole.TRAILER
            Section.BONUS, Section.CREDITLESS, Section.MENU, Section.SPECIAL -> BindingRole.EXTRA
            else -> when {
                TRAILER_REGEX.containsMatchIn(lower) -> BindingRole.TRAILER
                EXTRA_STANDALONE_REGEX.containsMatchIn(lower) -> BindingRole.EXTRA
                else -> BindingRole.MAIN
            }
        }
    }

    private fun extractPartIndex(fileName: String, parsed: ParsedName, avCode: String? = null): Int? {
        parsed.av?.partNumber?.let { return it }
        val stem = stripKnownExtension(fileName)
        PART_NUMBER_REGEX.find(stem)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { num ->
            if (num in 1..99) return num
        }
        if (avCode != null) {
            // Trailing part/episode index after a multi-segment AV code (e.g. heydouga4017-240-26 -> part 26).
            val trailingMatch = TRAILING_AV_PART_REGEX.find(stem)
            val trailingNum = trailingMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (trailingNum != null && trailingNum in 1..99) {
                val avTailDigits = avCode.substringAfterLast('-').trimStart('0').ifEmpty { "0" }
                val trailingDigits = trailingNum.toString()
                val prefixBeforeTrailing = stem.substring(0, trailingMatch.range.first)
                if (prefixBeforeTrailing.endsWith(avTailDigits, ignoreCase = true) && trailingDigits != avTailDigits) {
                    return trailingNum
                }
            }
        }
        return null
    }

    private fun extractSeasonEpisode(
        fileName: String,
        parsed: ParsedName,
        anitomy: ParsedMediaFilename,
        parentFolderName: String?,
    ): Pair<Int?, Int?> {
        val stem = stripKnownExtension(fileName)

        // 1. Season extraction: explicit SxxEyy, Season N, 第N季, AnitomyJ season, or parent folder.
        var season = anitomy.seasonNumber
            ?: parsed.episode?.season
            ?: SEASON_EPISODE_REGEX.find(stem)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: SEASON_ONLY_REGEX.find(stem)?.let { m ->
                (1..3).firstNotNullOfOrNull { idx -> m.groupValues.getOrNull(idx)?.toIntOrNull() }
            }

        // 2. Episode extraction: strip season markers & tech numbers first so "Season 2" or "1080p" never leak.
        val scrubbedStem = scrubSeasonAndTechTokens(stem)

        var episode = SEASON_EPISODE_REGEX.find(stem)?.groupValues?.getOrNull(2)?.toIntOrNull()
            ?: anitomy.episodeNumber
            ?: EXPLICIT_EP_REGEX.find(scrubbedStem)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: CJK_EPISODE_REGEX.find(scrubbedStem)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: DASH_OR_BRACKET_EPISODE_REGEX.find(scrubbedStem)?.let { m ->
                (1..2).firstNotNullOfOrNull { idx -> m.groupValues.getOrNull(idx)?.toIntOrNull() }
            }

        // Only trust parseMediaName's episode if we didn't already get one AND it didn't come from a bare Season N leak.
        if (episode == null) {
            val parsedEp = parsed.episode?.number
            if (parsedEp != null && (season == null || parsedEp != season || hasExplicitEpisodeMarker(scrubbedStem))) {
                episode = parsedEp
            }
        }

        if (season == null && parentFolderName != null) {
            SEASON_ONLY_REGEX.find(parentFolderName)?.let { m ->
                season = (1..3).firstNotNullOfOrNull { idx -> m.groupValues.getOrNull(idx)?.toIntOrNull() }
            }
        }
        return season to episode
    }

    private fun scrubSeasonAndTechTokens(stem: String): String = stem
        .replace(SEASON_ONLY_REGEX, " ")
        .replace(TECH_NUMBER_TOKEN_REGEX, " ")

    private fun hasExplicitEpisodeMarker(scrubbedStem: String): Boolean =
        SEASON_EPISODE_REGEX.containsMatchIn(scrubbedStem) ||
            EXPLICIT_EP_REGEX.containsMatchIn(scrubbedStem) ||
            CJK_EPISODE_REGEX.containsMatchIn(scrubbedStem) ||
            DASH_OR_BRACKET_EPISODE_REGEX.containsMatchIn(scrubbedStem)

    private data class TitleExtractionResult(
        val primaryTitle: String?,
        val alternateTitles: List<String>,
        val year: Int?,
    )

    private data class BracketTitleExtraction(
        val title: String,
        val isCompound: Boolean,
        val subTitles: List<String> = emptyList(),
    )

    private fun extractTitleAndYearFromCandidates(
        anitomy: ParsedMediaFilename,
        parsed: ParsedName,
        parentParsed: ParsedName?,
        parentFolderName: String?,
        grandParentParsed: ParsedName?,
        grandParentFolderName: String?,
        fileName: String,
    ): TitleExtractionResult {
        val stem = stripKnownExtension(fileName)
        val bracketTitle = extractTitleFromAllBracketedName(stem, anitomy.releaseGroup)

        val fileCandidates = buildList {
            if (bracketTitle?.isCompound == true) {
                // All-bracketed spin-off/subtitled releases like `[Group][Series][Spin-off Title][01]...`:
                // AnitomyJ truncates at the first `]`, so prefer the complete compound title first.
                add(bracketTitle.title)
            }
            anitomy.title?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            if (bracketTitle != null && !bracketTitle.isCompound) {
                add(bracketTitle.title)
            }
            parsed.title?.takeUnless { parsed.opaque || parsed.timed }?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }

        val folderCandidates = buildList {
            val parentIsSeasonFolder = parentFolderName?.trim()?.let { SEASON_FOLDER_ONLY_REGEX.matches(it) } == true
            if (!parentIsSeasonFolder) {
                parentFolderName?.trim()?.takeIf { it.isNotEmpty() }?.let { rawParent ->
                    extractTitleFromAllBracketedName(rawParent, null)?.title?.let(::add)
                    add(rawParent)
                }
                parentParsed?.title?.takeUnless { parentParsed.opaque || parentParsed.timed }?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            }
            val grandIsSeasonFolder = grandParentFolderName?.trim()?.let { SEASON_FOLDER_ONLY_REGEX.matches(it) } == true
            if (!grandIsSeasonFolder) {
                grandParentFolderName?.trim()?.takeIf { it.isNotEmpty() }?.let { rawGrand ->
                    extractTitleFromAllBracketedName(rawGrand, null)?.title?.let(::add)
                    add(rawGrand)
                }
                grandParentParsed?.title?.takeUnless { grandParentParsed.opaque || grandParentParsed.timed }?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            }
        }

        var chosenTitle: String? = null
        var chosenYear: Int? = anitomy.year
        val alternates = LinkedHashSet<String>()

        fun addAlternate(candidate: String) {
            val trimmed = candidate.trim()
            if (trimmed.isEmpty()) return
            if (chosenTitle != null && trimmed.equals(chosenTitle, ignoreCase = true)) return
            if (alternates.none { it.equals(trimmed, ignoreCase = true) }) {
                alternates.add(trimmed)
            }
        }

        // 1. Primary title + multi-language segments from filename candidates.
        for (candidate in fileCandidates) {
            val (segments, year) = cleanTitleSegmentsAndYear(candidate)
            if (chosenYear == null && year != null) chosenYear = year
            if (segments.isNotEmpty()) {
                chosenTitle = segments.first()
                if (year != null) chosenYear = year
                for (seg in segments.drop(1)) addAlternate(seg)
                break
            }
        }

        // 1b. For compound bracketed spin-off titles like `[Steins;Gate][Soumei Eichi no Cognitive Computing]`,
        // include distinct secondary subtitle(s) as fallback search keywords so Bangumi/TMDB can match directly.
        if (bracketTitle?.isCompound == true && bracketTitle.subTitles.isNotEmpty()) {
            val subCandidates = buildList {
                if (bracketTitle.subTitles.size >= 2) {
                    add(bracketTitle.subTitles.joinToString(" "))
                }
                addAll(bracketTitle.subTitles)
            }
            for (sub in subCandidates) {
                val (segments, _) = cleanTitleSegmentsAndYear(sub)
                for (seg in segments) {
                    if (seg.length >= 3 || (seg.length >= 2 && seg.any(::isCjkChar))) {
                        addAlternate(seg)
                    }
                }
            }
        }

        // 2. Folder candidates: supply fallback primary title when filename had none, OR supply alternate
        // titles (e.g. Korean folder "[2005][한] 제5공화국 E01-E41 [완]" for "The Fifth Republic", or
        // "Dr House - House M.D. S01 - S08 (2004 - 2012)" for "Dr House").
        // Skip folder alternates for compound spin-off titles (e.g. `[Steins;Gate][Soumei Eichi ...]`)
        // so they never fall back to the parent series pack folder title and collide with main episodes.
        val allowFolderAlternates = chosenTitle == null || bracketTitle?.isCompound != true
        if (allowFolderAlternates) {
            for (candidate in folderCandidates) {
                val (segments, year) = cleanTitleSegmentsAndYear(candidate)
                if (chosenYear == null && year != null) chosenYear = year
                if (segments.isEmpty()) continue
                if (chosenTitle == null) {
                    chosenTitle = segments.first()
                    for (seg in segments.drop(1)) addAlternate(seg)
                } else {
                    for (seg in segments) addAlternate(seg)
                }
            }
        }

        // 3. If primary title ends with a Roman numeral season (e.g. "... II"), also add the base title without it.
        chosenTitle?.let { primary ->
            TRAILING_ROMAN_NUMERAL_REGEX.find(primary)?.let { m ->
                val base = primary.substring(0, m.range.first).trim()
                if (base.length >= 3) addAlternate(base)
            }
        }

        if (chosenYear == null) {
            chosenYear = YEAR_TOKEN_REGEX.find(fileName)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: parentFolderName?.let { YEAR_TOKEN_REGEX.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
                ?: grandParentFolderName?.let { YEAR_TOKEN_REGEX.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
        }

        return TitleExtractionResult(
            primaryTitle = chosenTitle,
            alternateTitles = alternates.toList(),
            year = chosenYear,
        )
    }

    /**
     * Handles all-bracketed CJK/fansub filenames such as
     * `[DBD-Raws][胜者即是正义][片段][01][1080P][BDRip][HEVC-10bit][FLAC]`
     * and compound spin-off releases such as
     * `[DBD-Raws][Steins;Gate][Soumei Eichi no Cognitive Computing][01][1080P][BDRip][HEVC-10bit][FLAC]`
     * where every component is enclosed in `[...]` or `【...】`.
     *
     * Collects consecutive title tokens before the episode/extra/tech boundary so spin-off subtitles
     * remain part of the work title while post-episode version tags (e.g. `[23][Beta.Ver]`) do not.
     */
    private fun extractTitleFromAllBracketedName(
        stem: String,
        anitomyReleaseGroup: String?,
    ): BracketTitleExtraction? {
        val tokens = extractBracketTokens(stem)
        if (tokens.size < 2) return null
        val outsideBrackets = BRACKET_TAG_REGEX.replace(stem, " ")
            .replace(DUPLICATE_COPY_SUFFIX_REGEX, " ")
            .trim()
        if (outsideBrackets.isNotEmpty()) return null

        val meaningful = mutableListOf<String>()
        for ((index, rawToken) in tokens.withIndex()) {
            val token = rawToken.trim()
            if (token.isEmpty()) continue
            val lower = token.lowercase()
            val isBoundary = isTechBracketToken(lower) ||
                isEpisodeBracketToken(lower) ||
                isExtraToken(lower) ||
                isTrailerToken(lower)
            if (isBoundary) {
                if (meaningful.isNotEmpty()) break
                continue
            }
            if (isReleaseGroupToken(token, lower, index, tokens.size, anitomyReleaseGroup)) continue
            meaningful.add(token)
        }
        if (meaningful.isEmpty()) return null
        return BracketTitleExtraction(
            title = meaningful.joinToString(" "),
            isCompound = meaningful.size >= 2,
            subTitles = if (meaningful.size >= 2) meaningful.drop(1) else emptyList(),
        )
    }

    private fun extractBracketTokens(stem: String): List<String> =
        BRACKET_CAPTURE_REGEX.findAll(stem).mapNotNull { m ->
            m.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        }.toList()

    private fun isReleaseGroupToken(
        token: String,
        lower: String,
        index: Int,
        totalTokens: Int,
        anitomyReleaseGroup: String?,
    ): Boolean {
        if (anitomyReleaseGroup != null && token.equals(anitomyReleaseGroup, ignoreCase = true)) return true
        if (RELEASE_GROUP_KEYWORD_REGEX.containsMatchIn(lower)) return true
        // First bracket token is typically the release group when followed by other bracket tokens
        // and looks like an ASCII/Latin group tag (e.g. [DBD-Raws], [ANi], [VCB-Studio]).
        if (index == 0 && totalTokens >= 3 && !token.any(::isCjkChar)) return true
        return false
    }

    private fun isTechBracketToken(lower: String): Boolean {
        if (YEAR_ONLY_REGEX.matches(lower)) return true
        if (TECH_BRACKET_WHOLE_REGEX.matches(lower)) return true
        val subTokens = lower.split(TECH_SPLIT_REGEX).filter { it.isNotEmpty() }
        return subTokens.isNotEmpty() && subTokens.all { it in KNOWN_TECH_SUBTOKENS || TECH_SUBTOKEN_REGEX.matches(it) }
    }

    private fun isEpisodeBracketToken(lower: String): Boolean =
        BRACKET_EPISODE_WHOLE_REGEX.matches(lower) || EPISODE_RANGE_BRACKET_REGEX.matches(lower)

    private fun isTrailerToken(lower: String): Boolean =
        lower in TRAILER_TYPE_TOKENS || TRAILER_TOKEN_WHOLE_REGEX.matches(lower)

    private fun isExtraToken(lower: String): Boolean =
        lower in EXTRA_TYPE_TOKENS || EXTRA_TOKEN_WHOLE_REGEX.matches(lower)

    /**
     * Cleans [rawTitle] and splits multi-language titles (separated by double spaces, `/`, `|`, or ` - `
     * when both sides are distinct titles like `Dr House - House M.D.`) into an ordered list of clean
     * query candidates plus any extracted release year.
     */
    private fun cleanTitleSegmentsAndYear(rawTitle: String): Pair<List<String>, Int?> {
        var year: Int? = null
        var cleaned = rawTitle.trim()
        if (cleaned.isEmpty() || SEASON_FOLDER_ONLY_REGEX.matches(cleaned) || GENERIC_TITLE_REGEX.matches(cleaned)) {
            return emptyList<String>() to null
        }

        // Extract year ranges like "(2004 - 2012)" first so the start year is captured cleanly.
        YEAR_RANGE_IN_BRACKETS_REGEX.find(cleaned)?.let { m ->
            year = m.groupValues[1].toIntOrNull()
            cleaned = cleaned.replace(m.value, " ")
        }
        if (year == null) {
            YEAR_IN_BRACKETS_REGEX.find(cleaned)?.let { m ->
                year = m.groupValues[1].toIntOrNull()
                cleaned = cleaned.replace(m.value, " ")
            }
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

        cleaned = cleaned
            .replace(BRACKET_TAG_REGEX, " ")
            .replace(SEASON_RANGE_REGEX, " ")
            .replace(EPISODE_RANGE_REGEX, " ")
            .replace(SEASON_EPISODE_REGEX, " ")
            .replace(EXPLICIT_EP_REGEX, " ")
            .replace(CJK_EPISODE_REGEX, " ")
            .replace(PART_NUMBER_REGEX, " ")
            .replace(SEASON_ONLY_REGEX, " ")
            .replace(EDITION_PAREN_REGEX, " ")

        // Cut off trailing technical release metadata (resolution, codec, source, audio, broadcast).
        TECH_TOKEN_CUTOFF_REGEX.find(cleaned)?.let { m ->
            cleaned = cleaned.substring(0, m.range.first)
        }

        // Split multi-language / dual-title strings on double-spaces, '/', '|', or ' - '.
        val rawSegments = splitMultiLanguageSegments(cleaned)
        val cleanedSegments = rawSegments.mapNotNull { seg ->
            seg.replace(HYPHEN_TITLE_JOIN_REGEX, " ")
                .replace(DOT_OR_UNDERSCORE_SEP_REGEX, " ")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim(' ', '-', '_', '.', '·', '/', '|')
                .takeIf {
                    it.isNotEmpty() &&
                        !GENERIC_TITLE_REGEX.matches(it) &&
                        !SEASON_FOLDER_ONLY_REGEX.matches(it) &&
                        !GENERIC_SECTION_FOLDER_REGEX.matches(it)
                }
        }.distinctBy { it.lowercase() }

        if (cleanedSegments.size <= 1) return cleanedSegments to year

        // Prefer CJK segment first when bilingual (e.g. "葬送的芙莉莲 / Sousou no Frieren"),
        // while keeping all remaining segments in order as fallback query candidates.
        val firstCjkIndex = cleanedSegments.indexOfFirst { seg -> seg.any(::isCjkChar) }
        val ordered = if (firstCjkIndex > 0) {
            buildList(cleanedSegments.size) {
                add(cleanedSegments[firstCjkIndex])
                for (i in cleanedSegments.indices) {
                    if (i != firstCjkIndex) add(cleanedSegments[i])
                }
            }
        } else {
            cleanedSegments
        }
        return ordered to year
    }

    private fun splitMultiLanguageSegments(raw: String): List<String> {
        val primary = raw.split(MULTI_LANG_SEP_REGEX).map { it.trim() }.filter { it.isNotEmpty() }
        if (primary.size > 1) return primary
        // Also split "Title A - Title B" when both sides look like standalone multi-char titles (e.g. "Dr House - House M.D.").
        val dashParts = raw.split(SPACED_DASH_SEP_REGEX).map { it.trim() }.filter { it.length >= 3 }
        return if (dashParts.size == 2) dashParts else primary
    }

    private fun isCjkChar(c: Char): Boolean =
        c in '\u4E00'..'\u9FFF' || c in '\u3040'..'\u30FF' || c in '\uAC00'..'\uD7AF'

    private fun inferWorkKind(
        anitomy: ParsedMediaFilename,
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
        val hasAnimeSignal = !anitomy.releaseGroup.isNullOrBlank() ||
            parsed.group != null ||
            parentParsed?.group != null ||
            parsed.tags.any { it.kind == TagKind.GROUP || it.text in ANIME_SUBTITLE_MARKERS } ||
            ANIME_HINT_REGEX.containsMatchIn(fileName) ||
            (parentFolderName != null && ANIME_HINT_REGEX.containsMatchIn(parentFolderName))
        if (hasAnimeSignal && (episodeNumber != null || seasonNumber != null || parsed.section == Section.OVA || parsed.section == Section.MOVIE)) {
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
        anitomy: ParsedMediaFilename,
        parentFolderName: String?,
    ): Set<String> {
        val attrs = LinkedHashSet<String>()
        anitomy.videoResolution?.let { attrs.add(normalizeResolution(it)) }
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
        // Subtitle and audio-track tags must come from the video filename itself, never leaked
        // from a parent pack folder (e.g. "[简繁日双语外挂]") onto raw MKV files.
        if (CHINESE_SUB_REGEX.containsMatchIn(fileName)) attrs.add(MediaTag.CHINESE_SUBTITLES)
        if (UNCENSORED_REGEX.containsMatchIn(combined)) attrs.add(MediaTag.UNCENSORED)
        if (MANDARIN_REGEX.containsMatchIn(fileName)) attrs.add("国语")
        if (CANTONESE_REGEX.containsMatchIn(fileName)) attrs.add("粤语")

        return attrs
    }

    private fun normalizeResolution(raw: String): String = when (raw.lowercase()) {
        "2160p", "4k", "uhd", "3840x2160" -> "4K"
        "1080p", "fhd", "1920x1080" -> "1080p"
        "720p", "hd", "1280x720" -> "720p"
        else -> raw
    }

    private val KNOWN_MEDIA_EXTENSIONS = setOf(
        "mkv", "mp4", "avi", "ts", "m2ts", "wmv", "mov", "flv", "rmvb", "webm", "iso", "m4v", "mpg", "mpeg",
        "srt", "ass", "ssa", "sub", "vtt", "sup", "idx",
    )

    private val PART_NUMBER_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(?:cd|disc|disk|part|pt)[\s._\-]?([0-9]{1,2})(?=$|[\s._\-\]\)])""")
    private val TRAILING_AV_PART_REGEX = Regex("""[-_]([0-9]{1,2})$""")
    private val FC2_ANYWHERE_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(【（])FC2[\s_-]*(?:PPV[\s_-]*)?([0-9]{5,8})(?=$|[^0-9])""")
    private val SEASON_EPISODE_REGEX = Regex("""(?i)[Ss]([0-9]{1,2})\s*[Ee][Pp]?([0-9]{1,4})""")
    private val EXPLICIT_EP_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])[Ee][Pp]?([0-9]{1,4})(?=$|[\s._\-\]\)])""")
    private val CJK_EPISODE_REGEX = Regex("""第\s*([0-9]{1,4})\s*[集话話回]""")
    private val DASH_OR_BRACKET_EPISODE_REGEX = Regex("""(?:\s+-\s+0?([0-9]{1,3})(?=\s*[\[\(]|$)|\[([0-9]{2,3})(?:[vV][0-9])?\])""")
    private val SEASON_ONLY_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(?:season\s*([0-9]{1,2})|S([0-9]{1,2})|第\s*([0-9]{1,2})\s*季)(?=$|[\s._\-\]\)])""")
    private val SEASON_RANGE_REGEX = Regex("""(?i)(?:^|[\s._\-])S[0-9]{1,2}\s*[-~～]\s*S[0-9]{1,2}(?=$|[\s._\-\(\[])""")
    private val EPISODE_RANGE_REGEX = Regex("""(?i)(?:^|[\s._\-])[Ee][Pp]?[0-9]{1,4}\s*[-~～]\s*[Ee]?[Pp]?[0-9]{1,4}(?=$|[\s._\-\(\[])""")
    private val SEASON_FOLDER_ONLY_REGEX = Regex("""(?i)^(?:season\s*[0-9]{1,2}|S[0-9]{1,2}|第\s*[0-9]{1,2}\s*季|specials?|extras?|ova|oad)$""")
    private val GENERIC_TITLE_REGEX = Regex("""(?i)^(?:video|movie|clip|season|part\s*[0-9]+|cd\s*[0-9]+|[0-9]{1,4}|[Ss][0-9]{1,2}[Ee][Pp]?[0-9]{1,4}|[Ee][Pp]?[0-9]{1,4}|第\s*[0-9]{1,4}\s*[集话話回])$""")
    private val GENERIC_SECTION_FOLDER_REGEX = Regex("""(?i)^(?:dramas?|movies?|anime|shows?|tv|videos?|series|films?|downloads?|media|library|电影|剧集|番剧|动漫|美剧|日剧|韩剧)$""")
    private val BRACKET_TAG_REGEX = Regex("""[\[【][^\]】]{1,64}[\]】]""")
    private val BRACKET_CAPTURE_REGEX = Regex("""[\[【]([^\]】]{1,64})[\]】]""")
    private val EDITION_PAREN_REGEX = Regex("""[\(（][^\)）]{1,32}(?:版|uncensored|censored|bd|dvd|web|hevc|10bit)[^\)）]{0,16}[\)）]""", RegexOption.IGNORE_CASE)
    private val TECH_NUMBER_TOKEN_REGEX = Regex("""(?i)(?:2160p|1080p|720p|480p|4k|x265|x264|h\.?265|h\.?264|10bit|8bit|ma10p|hi10p|hdr10\+?|ddp5\.?1|ac3|5\.1|7\.1)""")
    private val TECH_TOKEN_CUTOFF_REGEX = Regex("""(?i)(?:^|[\s._\-])(?:2160p|1080p|720p|480p|4k|uhd|web-?dl|webrip|sdtvrip|hdtvrip|hdtv|blu-?ray|bdrip|dvdrip|remux|hdr10\+?|dovi|hevc|x264|x265|xvid|divx|h\.?264|h\.?265|10bit|8bit|ma10p|hi10p|aac|flac|ddp5\.?1|truehd|mbc|kbs|sbs|tvn|jtbc)(?=$|[\s._\-])""")
    private val MULTI_LANG_SEP_REGEX = Regex("""(?:\s*(?:/|\|)\s*|\s{2,})""")
    private val SPACED_DASH_SEP_REGEX = Regex("""\s+-\s+""")
    private val HYPHEN_TITLE_JOIN_REGEX = Regex("""(?<=[A-Za-z0-9])-(?=[A-Z])""")
    private val DOT_OR_UNDERSCORE_SEP_REGEX = Regex("""[._]+""")
    private val YEAR_RANGE_IN_BRACKETS_REGEX = Regex("""[\(\[（【]((?:19|20)[0-9]{2})\s*[-~～]\s*(?:19|20)[0-9]{2}[\)\]）】]""")
    private val YEAR_IN_BRACKETS_REGEX = Regex("""[\(\[（【]((?:19|20)[0-9]{2})[\)\]）】]""")
    private val YEAR_ONLY_REGEX = Regex("""^(?:19|20)[0-9]{2}$""")
    private val TRAILING_YEAR_REGEX = Regex("""[\s._\-]((?:19|20)[0-9]{2})$""")
    private val YEAR_TOKEN_REGEX = Regex("""(?:^|[\s._\-\(\[（【])((?:19|20)[0-9]{2})(?=$|[\s._\-\)\]）】])""")
    private val TRAILING_ROMAN_NUMERAL_REGEX = Regex("""\s+(II|III|IV|V|VI)$""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    private val SAMPLE_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(sample|样片|樣片)(?:$|[\s._\-\]\)])""")
    private val TRAILER_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(trailer|teaser|preview|pv(?:[_-]?[0-9a-z]+)*|预告|預告)(?:$|[\s._\-\]\)])""")
    private val EXTRA_STANDALONE_REGEX = Regex(
        """(?i)(?:^|[\s._\-\[\(])(ncop[0-9a-z_-]*|nced[0-9a-z_-]*|menu[0-9a-z_-]*|cm(?:[_-]?[0-9a-z]+)*|iv[0-9]{1,3}(?:[_-][0-9a-z]+)*|sp[0-9]{1,3}(?:[_-][0-9a-z]+)+|片段|花絮|特典|映像特典|音声特典)(?:$|[\s._\-\]\)])""",
    )
    private val TRAILER_TOKEN_WHOLE_REGEX = Regex("""^(?:pv|trailer|teaser|preview|预告|預告)(?:[0-9a-z_\-\s]*)$""")
    private val EXTRA_TOKEN_WHOLE_REGEX = Regex("""^(?:cm|iv|ncop|nced|menu|sp|special|extra|bonus|片段|花絮|特典|映像特典|音声特典)(?:[0-9a-z_\-\s+]*)$""")
    private val BRACKET_EPISODE_WHOLE_REGEX = Regex("""^(?:[Ee][Pp]?|SP)?[0-9]{1,4}(?:[vV][0-9])?$""")
    private val EPISODE_RANGE_BRACKET_REGEX = Regex("""^[0-9]{1,3}\s*[-~～]\s*[0-9]{1,3}.*$""")
    private val RELEASE_GROUP_KEYWORD_REGEX = Regex("""(?:raws|sub|subs|studio|压制|壓制|字幕|airota|nekomoe|vcb|lilith|lolihouse|reinforce|snow-raws|jsum|ank-raws|dbd|hbo)""")
    private val TECH_SPLIT_REGEX = Regex("""[\s._\-/+]+""")
    private val TECH_BRACKET_WHOLE_REGEX = Regex("""^(?:[0-9]{3,4}p|4k|uhd|bdrip|webrip|web-dl|sdtvrip|hdtv|remux|hevc|avc|x265|x264|xvid|10bit|8bit|ma10p|hi10p|flac|aac|ac3|dts|hdr|hdr10\+?|dovi|简繁|簡繁|简日|繁日|简中|繁中|内封|內封|内嵌|內嵌|国语|國語|粤语|粵語|中字|双语|雙語|chs|cht|jpn|eng|end|fin|한|완)$""")
    private val TECH_SUBTOKEN_REGEX = Regex("""^(?:[0-9]{3,4}p|x26[45]|h26[45]|10bit|8bit|ma10p|hi10p|hdr10\+?|flacx?[0-9]?|aacx?[0-9]?|srtx?[0-9]?|[0-9]+ch|5\.1|7\.1)$""")
    private val KNOWN_TECH_SUBTOKENS = setOf(
        "4k", "uhd", "fhd", "hd", "bdrip", "bd", "webrip", "web", "dl", "sdtvrip", "hdtvrip", "hdtv",
        "dvdrip", "remux", "hevc", "avc", "xvid", "divx", "flac", "aac", "ac3", "eac3", "dts", "opus",
        "hdr", "dovi", "dv", "chs", "cht", "jpn", "eng", "chi", "baha", "nyaa", "gb", "big5", "mkv", "mp4",
        "end", "fin", "한", "완",
        "简繁", "簡繁", "简日", "繁日", "简中", "繁中", "内封", "內封", "内嵌", "內嵌", "国语", "國語", "粤语", "粵語", "中字", "双语", "雙語",
        "简繁内封字幕", "简繁日双语外挂", "简繁内封",
    )

    private val TRAILER_TYPE_TOKENS = setOf("pv", "trailer", "teaser", "preview", "预告", "預告")
    private val EXTRA_TYPE_TOKENS = setOf(
        "cm", "iv", "ncop", "nced", "menu", "sp", "special", "extra", "bonus",
        "片段", "花絮", "特典", "映像特典", "音声特典",
    )

    private val ANIME_HINT_REGEX = Regex("""(?i)(?:bdrip|webrip|vcb-?studio|lilith-?raws|loli-?house|nyaa|baha|简日|繁日|双语字幕|雙語字幕)""")
    private val FOUR_K_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(4k|2160p|uhd)(?=$|[\s._\-\]\)])""")
    private val FHD_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(1080p|fhd)(?=$|[\s._\-\]\)])""")
    private val HD_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(720p)(?=$|[\s._\-\]\)])""")
    private val HDR_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(hdr10\+?|hdr)(?=$|[\s._\-\]\)])""")
    private val DOLBY_VISION_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(dovi|dv|dolby[\s._]?vision|杜比视界)(?=$|[\s._\-\]\)])""")
    private val REMUX_REGEX = Regex("""(?i)(?:^|[\s._\-\[\(])(remux)(?=$|[\s._\-\]\)])""")
    private val EXTRA_PARENT_FOLDER_REGEX = Regex("""^(?:sp|sps|special|specials|ova|oad|extra|extras|bonus|特典|映像特典|特典映像|花絮)$""")
    private val DUPLICATE_COPY_SUFFIX_REGEX = Regex("""\([0-9]+\)""")
    private val CHINESE_SUB_REGEX = Regex("""(?i)(?:中字|中文字幕|简中|繁中|简繁|双语|雙語|(?:^|[\s._\-\[\(])(?:chs|cht|chi)(?=$|[\s._\-\]\)]))""")
    private val UNCENSORED_REGEX = Regex("""(?i)(?:无码|無碼|uncensored|破解|流出)""")
    private val MANDARIN_REGEX = Regex("""(?i)(?:国语|國語|(?:^|[\s._\-\[\(])mandarin(?=$|[\s._\-\]\)]))""")
    private val CANTONESE_REGEX = Regex("""(?i)(?:粤语|粵語|(?:^|[\s._\-\[\(])cantonese(?=$|[\s._\-\]\)]))""")

    private val ANIME_SUBTITLE_MARKERS = setOf("简日", "繁日", "简繁", "简中", "繁中")
    private val SUBTITLE_ATTRS = setOf("简日", "繁日", "简繁", "简中", "繁中", "内封", "内嵌")
}
