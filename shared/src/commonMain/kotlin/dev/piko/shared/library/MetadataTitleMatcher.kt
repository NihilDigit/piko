package dev.piko.shared.library

import kotlin.math.abs

/**
 * Pure title similarity scorer and confidence gate preventing unrelated provider search hits
 * (such as `The Fifth Republic` -> `Null Cipher` or `胜者即是正义` -> `排球少年剧场版 胜者与败者`)
 * from being auto-bound to user media files.
 */
internal object MetadataTitleMatcher {
    const val MIN_TITLE_SIMILARITY: Float = 0.45f

    /**
     * Selects the highest-scoring candidate from [candidates] that passes [MIN_TITLE_SIMILARITY]
     * against [query], or returns `null` if no candidate is sufficiently similar.
     */
    fun selectBestCandidate(
        query: MetadataQuery,
        candidates: List<MetadataCandidate>,
    ): MetadataCandidate? {
        if (candidates.isEmpty()) return null
        val normalizedCode = query.code?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedQueryTitle = query.title.trim()

        var bestCandidate: MetadataCandidate? = null
        var bestTotalScore = Float.NEGATIVE_INFINITY

        for (candidate in candidates) {
            if (candidate.title.isBlank()) continue

            val baseSimilarity = if (normalizedCode != null && matchesAvCode(normalizedCode, candidate)) {
                1.0f
            } else {
                if (normalizedQueryTitle.isEmpty()) continue
                val primarySim = titleSimilarity(normalizedQueryTitle, candidate.title)
                val originalSim = candidate.originalTitle
                    ?.takeIf { it.isNotBlank() }
                    ?.let { titleSimilarity(normalizedQueryTitle, it) }
                    ?: 0f
                maxOf(primarySim, originalSim)
            }

            if (baseSimilarity < MIN_TITLE_SIMILARITY) continue

            val candidateYear = extractYear(candidate.releaseDate)
            val yearBonus = when {
                query.year == null || candidateYear == null -> 0f
                query.year == candidateYear -> 0.15f
                abs(query.year - candidateYear) == 1 -> 0.03f
                else -> -0.10f
            }
            val kindBonus = when {
                query.kind == null -> 0f
                candidate.kind == query.kind -> 0.08f
                else -> 0f
            }
            val providerTiebreaker = (candidate.score.coerceIn(0f, 100f) / 100f) * 0.05f
            val totalScore = baseSimilarity + yearBonus + kindBonus + providerTiebreaker

            if (totalScore > bestTotalScore) {
                bestTotalScore = totalScore
                bestCandidate = candidate
            }
        }
        return bestCandidate
    }

    /**
     * Computes a normalized similarity in `[0f, 1f]` between [queryTitle] and [candidateTitle],
     * combining exact/substring matching, word-token Dice similarity, and character-bigram Dice similarity.
     */
    fun titleSimilarity(queryTitle: String, candidateTitle: String): Float {
        val compactA = normalizeCompact(queryTitle)
        val compactB = normalizeCompact(candidateTitle)
        if (compactA.isEmpty() || compactB.isEmpty()) return 0f
        if (compactA == compactB) return 1.0f

        var best = 0f

        // Controlled substring containment: require meaningful length and ratio so short words
        // (e.g. "it" in "titanic") or tiny shared prefixes do not pass falsely.
        val shorter = if (compactA.length <= compactB.length) compactA else compactB
        val longer = if (compactA.length <= compactB.length) compactB else compactA
        val hasCjk = shorter.any(::isCjk)
        val minSubLen = if (hasCjk) 2 else 4
        if (shorter.length >= minSubLen && longer.contains(shorter)) {
            val ratio = shorter.length.toFloat() / longer.length.toFloat()
            if (ratio >= 0.35f) {
                best = maxOf(best, 0.55f + 0.40f * ratio)
            }
        }

        // Token-level Dice similarity (especially effective for Latin multi-word titles).
        val tokensA = normalizeTokens(queryTitle)
        val tokensB = normalizeTokens(candidateTitle)
        if (tokensA.isNotEmpty() && tokensB.isNotEmpty()) {
            val tokenDice = diceCoefficient(tokensA, tokensB)
            best = maxOf(best, tokenDice)
        }

        // Character bigram Dice similarity (effective for CJK and minor spelling/spacing differences).
        val bigramsA = characterBigrams(compactA)
        val bigramsB = characterBigrams(compactB)
        if (bigramsA.isNotEmpty() && bigramsB.isNotEmpty()) {
            val bigramDice = diceCoefficient(bigramsA, bigramsB)
            best = maxOf(best, bigramDice)
        }

        return best.coerceIn(0f, 1f)
    }

    private fun matchesAvCode(code: String, candidate: MetadataCandidate): Boolean {
        val normCode = normalizeCompact(code)
        if (normCode.isEmpty()) return false
        return normalizeCompact(candidate.externalId) == normCode ||
            normalizeCompact(candidate.canonicalKey).endsWith(normCode) ||
            normalizeCompact(candidate.title).contains(normCode)
    }

    private fun extractYear(releaseDate: String?): Int? {
        val raw = releaseDate?.trim() ?: return null
        if (raw.length < 4) return null
        val prefix = raw.substring(0, 4)
        return if (prefix.all { it in '0'..'9' }) prefix.toIntOrNull() else null
    }

    private fun normalizeCompact(raw: String): String = buildString(raw.length) {
        for (ch in raw.lowercase()) {
            if (ch.isLetterOrDigit()) append(ch)
        }
    }

    private fun normalizeTokens(raw: String): Set<String> {
        val out = LinkedHashSet<String>()
        val current = StringBuilder()
        for (ch in raw.lowercase()) {
            if (ch.isLetterOrDigit() && !isCjk(ch)) {
                current.append(ch)
            } else {
                if (current.isNotEmpty()) {
                    out.add(current.toString())
                    current.setLength(0)
                }
                if (isCjk(ch)) {
                    out.add(ch.toString())
                }
            }
        }
        if (current.isNotEmpty()) out.add(current.toString())
        return out
    }

    private fun characterBigrams(compact: String): Set<String> {
        if (compact.length < 2) return emptySet()
        val out = LinkedHashSet<String>(compact.length)
        for (i in 0 until compact.length - 1) {
            out.add(compact.substring(i, i + 2))
        }
        return out
    }

    private fun <T> diceCoefficient(a: Set<T>, b: Set<T>): Float {
        if (a.isEmpty() || b.isEmpty()) return 0f
        var intersection = 0
        for (item in a) {
            if (item in b) intersection++
        }
        return (2f * intersection) / (a.size + b.size).toFloat()
    }

    private fun isCjk(c: Char): Boolean =
        c in '\u4E00'..'\u9FFF' || c in '\u3040'..'\u30FF' || c in '\uAC00'..'\uD7AF'
}
