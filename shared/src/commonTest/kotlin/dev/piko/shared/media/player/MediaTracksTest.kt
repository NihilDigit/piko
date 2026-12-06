package dev.piko.shared.media.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MediaTracksTest {

    @Test
    fun standaloneHanMarkersIdentifySimplifiedAndTraditional() {
        assertEquals(
            ChineseSubtitleVariant.Simplified,
            detectChineseSubtitleVariant(language = null, title = "[简] 中文字幕"),
        )
        assertEquals(
            ChineseSubtitleVariant.Simplified,
            detectChineseSubtitleVariant(language = null, title = "簡/日"),
        )
        assertEquals(
            ChineseSubtitleVariant.Traditional,
            detectChineseSubtitleVariant(language = null, title = "(繁)"),
        )
        assertEquals(
            ChineseSubtitleVariant.Traditional,
            detectChineseSubtitleVariant(language = null, title = "繁-英"),
        )
    }

    @Test
    fun hanMarkersInsideWordsOrAdjacentToExtBHanDoNotFalseMatch() {
        assertNull(detectChineseSubtitleVariant(language = null, title = "简单爱"))
        assertNull(detectChineseSubtitleVariant(language = null, title = "繁荣世界"))
        assertNull(detectChineseSubtitleVariant(language = null, title = "\uD840\uDC00简"))
        assertNull(detectChineseSubtitleVariant(language = null, title = "繁\uD840\uDC00"))
    }

    @Test
    fun dualScriptAndAsciiVariantsClassifyAsExpected() {
        assertEquals(
            ChineseSubtitleVariant.Generic,
            detectChineseSubtitleVariant(language = null, title = "简繁字幕"),
        )
        assertEquals(
            ChineseSubtitleVariant.Generic,
            detectChineseSubtitleVariant(language = null, title = "chs&cht"),
        )
        assertEquals(
            ChineseSubtitleVariant.Simplified,
            detectChineseSubtitleVariant(language = "zh-Hans", title = null),
        )
        assertEquals(
            ChineseSubtitleVariant.Traditional,
            detectChineseSubtitleVariant(language = "zh-Hant", title = null),
        )
    }
}
