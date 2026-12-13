package dev.piko.shared.media.subtitle

import dev.piko.shared.media.player.ChineseSubtitleVariant
import dev.piko.shared.media.player.preferredChineseSubtitleVariant
import kotlin.math.abs

object OnlineSubtitleRanker {
    private val NON_ALNUM = Regex("""[^A-Za-z0-9]""")

    fun rankAndDeduplicate(
        candidates: List<OnlineSubtitleCandidate>,
        query: OnlineSubtitleQuery,
        prefs: OnlineSubtitlePrefs,
    ): List<OnlineSubtitleCandidate> {
        if (candidates.isEmpty()) return emptyList()

        val targetVariant = when (prefs.preferredChinese) {
            OnlineSubtitleLanguagePref.AUTO -> preferredChineseSubtitleVariant()
            OnlineSubtitleLanguagePref.SIMPLIFIED -> ChineseSubtitleVariant.Simplified
            OnlineSubtitleLanguagePref.TRADITIONAL -> ChineseSubtitleVariant.Traditional
        }
        val compactCode = query.extractedCode
            ?.replace(NON_ALNUM, "")
            ?.uppercase()
            ?.takeIf { it.length >= 3 }

        val scored = candidates.mapNotNull { item ->
            if (item.sizeBytes != null && item.sizeBytes in 1L..255L) return@mapNotNull null

            val titleCompact = item.title.replace(NON_ALNUM, "").uppercase()
            val codeMatched = compactCode != null && compactCode in titleCompact
            val durationMatched = query.durationMillis > 0L &&
                item.durationMillis != null &&
                item.durationMillis > 0L &&
                abs(item.durationMillis - query.durationMillis) <= DURATION_MATCH_TOLERANCE_MS

            var score = 0
            if (item.matchedByGcid) score += WEIGHT_GCID
            if (codeMatched) score += WEIGHT_CODE
            if (durationMatched) score += WEIGHT_DURATION
            score += languageScore(item.languageTag, item.isMachineTranslated, targetVariant)
            score += formatScore(item.format)
            if (item.sizeBytes != null && item.sizeBytes >= 1024L) score += 5

            item.copy(
                score = score,
                durationMatched = durationMatched,
                codeMatched = codeMatched,
            )
        }

        val byUrl = LinkedHashMap<String, OnlineSubtitleCandidate>(scored.size)
        for (item in scored.sortedByDescending { it.score }) {
            val urlKey = item.downloadUrl.trim()
            val existing = byUrl[urlKey]
            if (existing == null || item.score > existing.score) {
                byUrl[urlKey] = item
            }
        }

        val deduped = LinkedHashMap<String, OnlineSubtitleCandidate>(byUrl.size)
        for (item in byUrl.values) {
            val sigKey = "${item.source.name}|${item.title.trim().lowercase()}|${item.durationMillis ?: -1L}"
            val existing = deduped[sigKey]
            if (existing == null || item.score > existing.score) {
                deduped[sigKey] = item
            }
        }

        return deduped.values.sortedWith(
            compareByDescending<OnlineSubtitleCandidate> { it.score }
                .thenByDescending { it.matchedByGcid }
                .thenByDescending { it.durationMatched }
                .thenByDescending { it.codeMatched }
                .thenBy { it.title },
        )
    }

    private fun languageScore(
        languageTag: String?,
        isMachineTranslated: Boolean,
        targetVariant: ChineseSubtitleVariant,
    ): Int {
        val base = when (languageTag) {
            "zh-CN" -> when (targetVariant) {
                ChineseSubtitleVariant.Simplified -> 160
                ChineseSubtitleVariant.Traditional -> 125
                ChineseSubtitleVariant.Generic -> 150
            }
            "zh-TW" -> when (targetVariant) {
                ChineseSubtitleVariant.Traditional -> 160
                ChineseSubtitleVariant.Simplified -> 125
                ChineseSubtitleVariant.Generic -> 150
            }
            "zh" -> 140
            "ja" -> 50
            "en" -> 40
            else -> 15
        }
        return if (isMachineTranslated) base - 35 else base
    }

    private fun formatScore(format: String): Int = when (format.lowercase()) {
        "ass", "ssa" -> 20
        "srt" -> 15
        "vtt" -> 5
        else -> 0
    }

    private const val DURATION_MATCH_TOLERANCE_MS = 1_000L
    private const val WEIGHT_GCID = 500
    private const val WEIGHT_CODE = 300
    private const val WEIGHT_DURATION = 250
}
