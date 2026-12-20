package dev.piko.shared.media.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OnlineSubtitleKeywordExtractorTest {
    @Test
    fun extractsStandardCatalogCodesAndStripsSiteNoise() {
        val case1 = OnlineSubtitleKeywordExtractor.extract("hhd800.com@ABP-123-UC[1080p].mp4")
        assertEquals("ABP-123", case1.extractedCode)
        assertEquals("ABP-123", case1.keyword)

        val case2 = OnlineSubtitleKeywordExtractor.extract("[ThZu.Cc]fc2-ppv-1234567_CH.mkv")
        assertEquals("FC2-PPV-1234567", case2.extractedCode)
        assertEquals("FC2-PPV-1234567", case2.keyword)

        val case3 = OnlineSubtitleKeywordExtractor.extract("sis001.com-ssis00456-C.mp4")
        assertEquals("SSIS-456", case3.extractedCode)
        assertEquals("SSIS-456", case3.keyword)
    }

    @Test
    fun fallsBackToCleanedFilenameWhenNoCatalogCodeExists() {
        val result = OnlineSubtitleKeywordExtractor.extract("jav.club@Some_Movie_Title[1080p][HEVC].mp4")
        assertNull(result.extractedCode)
        assertEquals("Some Movie Title", result.keyword)
    }
}
