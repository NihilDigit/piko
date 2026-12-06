package dev.piko.shared.media.subtitle

import dev.piko.shared.naming.av.normalizeAvCode

data class ExtractedSubtitleKeyword(
    val keyword: String,
    val extractedCode: String?,
)

object OnlineSubtitleKeywordExtractor {
    private val EXTENSION_SUFFIX = Regex("""\.[A-Za-z0-9]{2,5}$""")
    private val LEADING_SITE_AT = Regex("""^(?:[A-Za-z0-9.-]+@)+""")
    private val LEADING_DOMAIN_PREFIX = Regex("""^(?:[A-Za-z0-9-]+\.)+(?:com|net|org|cc|tv|me|io|xyz|top|vip|club|info|biz|la|pw|ws|co|jp)[-_.\s]*""", RegexOption.IGNORE_CASE)
    private val BRACKET_TAG = Regex("""\[[^\]]*\]|【[^】]*】|\((?:1080p|720p|480p|4k|2160p|hd|fhd|uhd|x264|x265|h264|h265|hevc|avc|mp4|mkv|uncensored|ch|chs|cht|sub|中字|中文|無修正|无码|破解)[^)]*\)""", RegexOption.IGNORE_CASE)
    private val NOISE_TOKEN = Regex("""(?:^|[\s._-])(?:2160p|1080p|720p|480p|360p|4k|8k|fhd|uhd|hd|sd|60fps|30fps|h\.?264|h\.?265|x264|x265|hevc|avc|aac|ac3|web-dl|webrip|bdrip|bluray|uncensored|leaked|leak|ch|chs|cht|sub|subbed|chinese|无码|有码|流出|破解|中文字幕|中字|高清|字幕)(?=$|[\s._-])""", RegexOption.IGNORE_CASE)
    private val CHINESE_SUFFIX = Regex("""[-_](?:UC|CU|C|CH|CHS|CHT|U)(?=$|[\s._-])""", RegexOption.IGNORE_CASE)
    private val MULTI_SPACE = Regex("""[\s_]+""")

    private val FALLBACK_FC2 = Regex("""FC2[-_\s]*(?:PPV[-_\s]*)?([0-9]{5,8})""", RegexOption.IGNORE_CASE)
    private val FALLBACK_HEYZO = Regex("""HEYZO[-_\s]*([0-9]{4})""", RegexOption.IGNORE_CASE)
    private val FALLBACK_DATED_UNDERSCORE = Regex("""([0-9]{6})[-_]([0-9]{2,3})""")
    private val FALLBACK_STANDARD_CODE = Regex("""([A-Za-z]{2,6})-([0-9]{3,5})""")

    fun extract(rawFileName: String): ExtractedSubtitleKeyword {
        val trimmed = rawFileName.trim()
        if (trimmed.isEmpty()) return ExtractedSubtitleKeyword(keyword = "", extractedCode = null)

        val stem = trimmed.replace(EXTENSION_SUFFIX, "")
        val normalizedAv = normalizeAvCode(stem)
        if (!normalizedAv.isNullOrBlank()) {
            return ExtractedSubtitleKeyword(keyword = normalizedAv, extractedCode = normalizedAv)
        }

        val cleaned = cleanFileName(stem)
        val fallbackCode = extractFallbackCode(cleaned) ?: extractFallbackCode(stem)
        if (!fallbackCode.isNullOrBlank()) {
            return ExtractedSubtitleKeyword(keyword = fallbackCode, extractedCode = fallbackCode)
        }

        val fallbackKeyword = cleaned.ifBlank { stem }.ifBlank { trimmed }
        return ExtractedSubtitleKeyword(keyword = fallbackKeyword, extractedCode = null)
    }

    internal fun cleanFileName(stem: String): String {
        var text = stem.trim()
        text = text.replace(LEADING_SITE_AT, "")
        text = text.replace(LEADING_DOMAIN_PREFIX, "")
        text = text.replace(BRACKET_TAG, " ")
        text = text.replace(CHINESE_SUFFIX, " ")
        text = text.replace(NOISE_TOKEN, " ")
        text = text.replace(MULTI_SPACE, " ")
        return text.trim(' ', '-', '_', '.', '[', ']', '(', ')')
    }

    private fun extractFallbackCode(text: String): String? {
        FALLBACK_FC2.find(text)?.let { return "FC2-PPV-${it.groupValues[1]}" }
        FALLBACK_HEYZO.find(text)?.let { return "HEYZO-${it.groupValues[1]}" }
        FALLBACK_STANDARD_CODE.find(text)?.let {
            val prefix = it.groupValues[1].uppercase()
            val number = it.groupValues[2]
            if (prefix !in NON_CODE_PREFIXES) {
                return "$prefix-$number"
            }
        }
        FALLBACK_DATED_UNDERSCORE.find(text)?.let {
            return "${it.groupValues[1]}-${it.groupValues[2]}"
        }
        return null
    }

    private val NON_CODE_PREFIXES = setOf("MP", "AVC", "HEVC", "WEB", "FPS", "HDR", "AAC", "DVD", "ISO")
}
