package dev.piko.shared.media.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OnlineSubtitleRankerTest {
    @Test
    fun ranksGcidAndCodeAndDurationMatchHighestAndDeduplicatesUrls() {
        val query = OnlineSubtitleQuery(
            rawFileName = "ABP-123.mp4",
            keyword = "ABP-123",
            extractedCode = "ABP-123",
            gcid = "GCID1",
            durationMillis = 7_200_000L,
        )
        val candidates = listOf(
            OnlineSubtitleCandidate(
                id = "1",
                source = OnlineSubtitleSource.SUBTITLECAT,
                title = "ABP-123 [zh-CN].srt",
                downloadUrl = "https://example.com/1.srt",
                format = "srt",
                languageTag = "zh-CN",
                isMachineTranslated = true,
            ),
            OnlineSubtitleCandidate(
                id = "2",
                source = OnlineSubtitleSource.XUNLEI,
                title = "ABP123.简体.ass",
                downloadUrl = "https://example.com/2.ass",
                format = "ass",
                languageTag = "zh-CN",
                durationMillis = 7_200_500L,
                matchedByGcid = true,
            ),
            OnlineSubtitleCandidate(
                id = "2-dup",
                source = OnlineSubtitleSource.XUNLEI,
                title = "ABP123.简体.ass",
                downloadUrl = "https://example.com/2.ass",
                format = "ass",
                languageTag = "zh-CN",
                durationMillis = 7_200_500L,
                matchedByGcid = true,
            ),
            OnlineSubtitleCandidate(
                id = "tiny",
                source = OnlineSubtitleSource.XUNLEI,
                title = "ABP-123.tiny.srt",
                downloadUrl = "https://example.com/tiny.srt",
                format = "srt",
                languageTag = "zh-CN",
                sizeBytes = 64L,
            ),
        )

        val ranked = OnlineSubtitleRanker.rankAndDeduplicate(
            candidates,
            query,
            OnlineSubtitlePrefs(preferredChinese = OnlineSubtitleLanguagePref.SIMPLIFIED),
        )
        assertEquals(2, ranked.size)
        assertEquals("2", ranked[0].id)
        assertTrue(ranked[0].matchedByGcid)
        assertTrue(ranked[0].durationMatched)
        assertTrue(ranked[0].codeMatched)
    }
}
