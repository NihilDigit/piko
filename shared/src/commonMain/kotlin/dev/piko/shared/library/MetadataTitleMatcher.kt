package dev.piko.shared.library

import dev.piko.shared.naming.av.normalizeAvCode
import kotlin.math.abs

/**
 * Clean, deterministic title matcher modeled on Animeko (`MediaListFilters` + `StringMatcher`) and
 * Jellyfin/MoviePilot structural filtering:
 *
 * 1. Hard structural filters reject media-format mismatches (no `MOVIE`/`剧场版` for episodic or
 *    seasonal queries), season mismatches, and large release-year discrepancies (> 2 years).
 * 2. Title matching compares normalized query and candidate names (across `title`, `originalTitle`,
 *    and `aliases`) using exact match, safe containment/prefix match, or Levenshtein similarity >= 80%.
 */
internal object MetadataTitleMatcher {
    const val MIN_LEVENSHTEIN_SIMILARITY: Float = 0.80f

    /**
     * Selects the best verified candidate from [candidates] for [query], or returns `null` if no
     * candidate passes the hard structural filters and title match gate.
     */
    fun selectBestCandidate(
        query: MetadataQuery,
        candidates: List<MetadataCandidate>,
    ): MetadataCandidate? {
        if (candidates.isEmpty()) return null
        val normalizedCode = query.code?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedQueryTitle = query.title.trim()
        val querySeason = query.seasonNumber ?: extractSeasonNumber(normalizedQueryTitle)
        val episodicQuery = query.isEpisodic || querySeason != null

        var bestCandidate: MetadataCandidate? = null
        var bestRank = Float.NEGATIVE_INFINITY

        for (candidate in candidates) {
            if (candidate.title.isBlank()) continue

            // 1. Hard AV code fast path (MetaTube already verifies normalized code match via sameCode).
            if (normalizedCode != null && (
                candidate.providerId.equals(MetaTubeMetadataProvider.PROVIDER_ID, ignoreCase = true) ||
                    matchesAvCode(normalizedCode, candidate)
                )
            ) {
                return candidate
            }
            if (normalizedQueryTitle.isEmpty()) continue

            // 2. Hard media-format filter:
            //    - Episodic/seasonal queries never accept movies or theatrical films.
            //    - Explicit movie queries (e.g. "Yuru Camp Movie" / "剧场版") never accept non-movie TV series.
            val isMovieCandidate = candidate.kind == WorkKind.MOVIE ||
                candidate.isMovieOrTheatrical ||
                isMovieTitle(candidate)
            val isExplicitMovieQuery = !episodicQuery && (
                query.kind == WorkKind.MOVIE ||
                    MOVIE_TITLE_MARKER_REGEX.containsMatchIn(normalizedQueryTitle)
                )
            if (episodicQuery && isMovieCandidate) continue
            if (isExplicitMovieQuery && !isMovieCandidate) continue

            // 3. Hard season filter: explicit season N never matches a different explicit season M.
            val candidateSeason = extractCandidateSeasonNumber(candidate)
            if (querySeason != null && candidateSeason != null && candidateSeason != querySeason) continue
            // On season-split Bangumi, a Season 2+ query should not fall back to an unmarked Season 1 entry
            // unless no season-matched entry exists — handled by tiebreak below, while explicit mismatch is hard-skipped.

            // 4. Hard year filter: reject candidates whose release year differs by more than 2 years.
            val candidateYear = extractYear(candidate.releaseDate)
            if (query.year != null && candidateYear != null && abs(query.year - candidateYear) > 2) continue

            // 5. Animeko-style title verification across primary title, original title, and aliases.
            val matchScore = bestCandidateTitleSimilarity(normalizedQueryTitle, candidate)
            if (matchScore < MIN_LEVENSHTEIN_SIMILARITY) continue

            // Deterministic tie-breaking among already-verified candidates.
            val seasonTiebreak = when {
                querySeason != null && candidateSeason == querySeason -> 0.10f
                querySeason != null && querySeason > 1 && candidateSeason == null -> -0.05f
                else -> 0f
            }
            val yearTiebreak = when {
                query.year != null && candidateYear == query.year -> 0.05f
                else -> 0f
            }
            val kindTiebreak = when {
                query.kind == WorkKind.MOVIE && isMovieCandidate -> 0.04f
                query.kind != null && candidate.kind == query.kind -> 0.02f
                else -> 0f
            }
            val providerTiebreak = (candidate.score.coerceIn(0f, 100f) / 100f) * 0.01f
            val rank = matchScore + seasonTiebreak + yearTiebreak + kindTiebreak + providerTiebreak

            if (rank > bestRank) {
                bestRank = rank
                bestCandidate = candidate
            }
        }
        return bestCandidate
    }

    private fun bestCandidateTitleSimilarity(
        queryTitle: String,
        candidate: MetadataCandidate,
    ): Float {
        var best = titleSimilarity(queryTitle, candidate.title)
        candidate.originalTitle?.takeIf { it.isNotBlank() }?.let {
            best = maxOf(best, titleSimilarity(queryTitle, it))
        }
        for (alias in candidate.aliases) {
            if (alias.isBlank()) continue
            best = maxOf(best, titleSimilarity(queryTitle, alias))
        }
        return best
    }

    /**
     * Computes a normalized match score in `[0f, 1f]` between [queryTitle] and [candidateTitle]:
     * - `1.0f` for normalized exact equality
     * - `0.88f..0.95f` for safe prefix/containment (e.g. light-novel subtitle or season suffix)
     * - `levenshteinSimilarity(a, b)` when `>= 0.80f` (Animeko `StringMatcher` rule)
     */
    fun titleSimilarity(queryTitle: String, candidateTitle: String): Float {
        val normA = normalizeForCompare(queryTitle)
        val normB = normalizeForCompare(candidateTitle)
        if (normA.isEmpty() || normB.isEmpty()) return 0f
        if (normA == normB) return 1.0f

        var best = levenshteinSimilarity(normA, normB)

        // Safe prefix / containment:
        // - Candidate starts with query (e.g. "Saijo no Osewa" vs "Saijo no Osewa: Takane no...",
        //   or "Silicon Valley" vs "Silicon Valley (Season 1)").
        // - Shorter string is contained in longer string with >= 50% length coverage (e.g. "5th Republic" in "The 5th Republic",
        //   or "House" in "Dr House").
        val hasCjkA = normA.any(::isCjk)
        val minPrefixLen = if (hasCjkA) 2 else 4
        if (normA.length >= minPrefixLen && normB.startsWith(normA)) {
            val ratio = normA.length.toFloat() / normB.length.toFloat()
            val suffix = normB.removePrefix(normA)
            val suffixHasSpecialMarker = SPECIAL_SUFFIX_MARKER_REGEX.containsMatchIn(suffix) &&
                !SPECIAL_SUFFIX_MARKER_REGEX.containsMatchIn(normA)
            if (ratio >= 0.45f || !suffixHasSpecialMarker) {
                best = maxOf(best, 0.88f + 0.07f * ratio)
            }
        } else {
            val shorter = if (normA.length <= normB.length) normA else normB
            val longer = if (normA.length <= normB.length) normB else normA
            val minSubLen = if (shorter.any(::isCjk)) 2 else 4
            if (shorter.length >= minSubLen && longer.contains(shorter)) {
                val ratio = shorter.length.toFloat() / longer.length.toFloat()
                if (ratio >= 0.50f) {
                    best = maxOf(best, 0.82f + 0.13f * ratio)
                }
            }
        }

        // Token-coverage match for Latin/mixed titles with extra subtitle or edition words
        // (e.g. "Steins;Gate Deja vu" vs "Steins;Gate: The Movie - Load Region of Déjà Vu").
        val queryTokens = tokenizeForCompare(queryTitle)
        if (queryTokens.size >= 3) {
            val candidateTokens = tokenizeForCompare(candidateTitle).toSet()
            val matchedCount = queryTokens.count { token ->
                token in candidateTokens || (token.length >= 4 && candidateTokens.any { it.contains(token) })
            }
            val coverage = matchedCount.toFloat() / queryTokens.size.toFloat()
            if (coverage >= 0.85f) {
                best = maxOf(best, 0.84f + 0.08f * coverage)
            }
        }

        return best.coerceIn(0f, 1f)
    }

    private fun tokenizeForCompare(raw: String): List<String> {
        val folded = foldLatinDiacritics(normalizeFullwidth(raw).lowercase())
        return TOKEN_SPLIT_REGEX.split(folded)
            .map { it.trim() }
            .filter { it.length >= 2 }
    }

    /**
     * Animeko-style normalization (`removeSpecials(removeWhitespace = true, replaceNumbers = true)`):
     * normalizes fullwidth characters, Roman/CJK season numerals, English ordinals (`fifth` -> `5th`),
     * and strips punctuation and whitespace.
     */
    internal fun normalizeForCompare(raw: String): String {
        val normalized = foldLatinDiacritics(normalizeFullwidth(raw).lowercase())
        val withOrdinals = ORDINAL_WORD_REGEX.replace(normalized) { m ->
            ORDINAL_EQUIVALENTS[m.value] ?: m.value
        }
        val withCjkSeasonNumbers = SEASON_CJK_REGEX.replace(withOrdinals) { m ->
            val n = parseCjkNumber(m.groupValues[1])
            if (n != null) "第${n}季" else m.value
        }
        val withRomanNumbers = TRAILING_ROMAN_SEASON_REGEX.replace(withCjkSeasonNumbers.trim()) { m ->
            val n = ROMAN_NUMERALS[m.groupValues[1].uppercase()]
            if (n != null) " $n" else m.value
        }
        return buildString(withRomanNumbers.length) {
            for (ch in withRomanNumbers) {
                if (ch.isLetterOrDigit()) append(ch)
            }
        }
    }

    /**
     * Computes `1 - levenshteinDistance(a, b) / max(a.length, b.length)` in `[0f, 1f]`,
     * matching Animeko's `StringMatcher.calculateMatchRate`.
     */
    internal fun levenshteinSimilarity(a: String, b: String): Float {
        if (a.isEmpty() && b.isEmpty()) return 1.0f
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 1.0f
        val distance = levenshteinDistance(a, b)
        return (1.0f - distance.toFloat() / maxLen.toFloat()).coerceIn(0f, 1f)
    }

    private fun levenshteinDistance(s1: String, s2: String): Int {
        val len1 = s1.length
        val len2 = s2.length
        var prev = IntArray(len2 + 1) { it }
        var curr = IntArray(len2 + 1)
        for (i in 1..len1) {
            curr[0] = i
            val c1 = s1[i - 1]
            for (j in 1..len2) {
                val cost = if (c1 == s2[j - 1]) 0 else 1
                curr[j] = minOf(
                    prev[j] + 1,
                    curr[j - 1] + 1,
                    prev[j - 1] + cost,
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[len2]
    }

    /** Extracts a season number (1..20) from a title or alias, or `null` if none is present. */
    fun extractSeasonNumber(raw: String): Int? {
        val normalized = normalizeFullwidth(raw)
        SEASON_ARABIC_REGEX.find(normalized)?.let { m ->
            val n = (1..2).firstNotNullOfOrNull { idx -> m.groupValues.getOrNull(idx)?.toIntOrNull() }
            if (n != null && n in 1..20) return n
        }
        SEASON_CJK_REGEX.find(normalized)?.let { m ->
            val n = parseCjkNumber(m.groupValues[1])
            if (n != null && n in 1..20) return n
        }
        TRAILING_ROMAN_SEASON_REGEX.find(normalized.trim())?.let { m ->
            return ROMAN_NUMERALS[m.groupValues[1].uppercase()]
        }
        return null
    }

    private fun extractCandidateSeasonNumber(candidate: MetadataCandidate): Int? {
        extractSeasonNumber(candidate.title)?.let { return it }
        candidate.originalTitle?.let { extractSeasonNumber(it)?.let { s -> return s } }
        for (alias in candidate.aliases) {
            extractSeasonNumber(alias)?.let { return it }
        }
        return null
    }

    private fun isMovieTitle(candidate: MetadataCandidate): Boolean {
        val titles = buildList {
            add(candidate.title)
            candidate.originalTitle?.let(::add)
            addAll(candidate.aliases)
        }
        return titles.any { MOVIE_TITLE_MARKER_REGEX.containsMatchIn(it) }
    }

    private fun matchesAvCode(code: String, candidate: MetadataCandidate): Boolean {
        val canonicalCode = normalizeAvCode(code)
        if (canonicalCode != null) {
            val extCanonical = normalizeAvCode(candidate.externalId)
            val keyCanonical = normalizeAvCode(candidate.canonicalKey.removePrefix("av:"))
            if (extCanonical == canonicalCode || keyCanonical == canonicalCode) return true
        }
        val normCode = normalizeForCompare(code)
        if (normCode.isEmpty()) return false
        return normalizeForCompare(candidate.externalId) == normCode ||
            normalizeForCompare(candidate.canonicalKey).endsWith(normCode) ||
            normalizeForCompare(candidate.title).contains(normCode)
    }

    private fun extractYear(releaseDate: String?): Int? {
        val raw = releaseDate?.trim() ?: return null
        if (raw.length < 4) return null
        val prefix = raw.substring(0, 4)
        return if (prefix.all { it in '0'..'9' }) prefix.toIntOrNull() else null
    }

    private fun foldLatinDiacritics(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            append(
                when (ch) {
                    'á', 'à', 'â', 'ä', 'ã', 'å', 'ā' -> 'a'
                    'é', 'è', 'ê', 'ë', 'ē' -> 'e'
                    'í', 'ì', 'î', 'ï', 'ī' -> 'i'
                    'ó', 'ò', 'ô', 'ö', 'õ', 'ø', 'ō' -> 'o'
                    'ú', 'ù', 'û', 'ü', 'ū' -> 'u'
                    'ç', 'ć', 'č' -> 'c'
                    'ñ', 'ń' -> 'n'
                    'ý', 'ÿ' -> 'y'
                    'š' -> 's'
                    'ž' -> 'z'
                    else -> ch
                },
            )
        }
    }

    private fun normalizeFullwidth(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                in '\uFF10'..'\uFF19' -> append(('0'.code + (ch.code - '\uFF10'.code)).toChar())
                'Ⅰ' -> append("I")
                'Ⅱ' -> append("II")
                'Ⅲ' -> append("III")
                'Ⅳ' -> append("IV")
                'Ⅴ' -> append("V")
                'Ⅵ' -> append("VI")
                else -> append(ch)
            }
        }
    }

    private fun parseCjkNumber(raw: String): Int? = raw.toIntOrNull() ?: when (raw) {
        "一" -> 1
        "二" -> 2
        "三" -> 3
        "四" -> 4
        "五" -> 5
        "六" -> 6
        "七" -> 7
        "八" -> 8
        "九" -> 9
        "十" -> 10
        else -> null
    }

    private fun isCjk(c: Char): Boolean =
        c in '\u4E00'..'\u9FFF' || c in '\u3040'..'\u30FF' || c in '\uAC00'..'\uD7AF'

    private val TOKEN_SPLIT_REGEX = Regex("""[^0-9a-zA-Z\u4e00-\u9fff\u3040-\u30ff\uac00-\ud7af]+""")
    private val SPECIAL_SUFFIX_MARKER_REGEX = Regex("""(?i)(?:^[0-9]+β|ova|oad|sp$|special|剧场版|劇場版|特别篇|特別篇|番外)""")

    private val ORDINAL_EQUIVALENTS = mapOf(
        "first" to "1st",
        "second" to "2nd",
        "third" to "3rd",
        "fourth" to "4th",
        "fifth" to "5th",
        "sixth" to "6th",
        "seventh" to "7th",
        "eighth" to "8th",
        "ninth" to "9th",
        "tenth" to "10th",
    )

    private val ROMAN_NUMERALS = mapOf(
        "II" to 2,
        "III" to 3,
        "IV" to 4,
        "V" to 5,
        "VI" to 6,
    )

    private val ORDINAL_WORD_REGEX = Regex("""\b(?:first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth)\b""")
    private val SEASON_ARABIC_REGEX = Regex("""(?i)(?:^|[\s._\-\(\[])(?:season\s*([0-9]{1,2})|s([0-9]{1,2}))(?=$|[\s._\-\)\]])""")
    private val SEASON_CJK_REGEX = Regex("""第\s*([0-9一二三四五六七八九十]{1,2})\s*季""")
    private val TRAILING_ROMAN_SEASON_REGEX = Regex("""(?:\s+|^)(II|III|IV|V|VI)$""")
    private val MOVIE_TITLE_MARKER_REGEX = Regex("""(?i)(?:剧场版|劇場版|映画|电影|電影|\bmovie\b|\bthe\s+movie\b|\bfilm\b)""")
}
