package dev.piko.shared.media.subtitle

import dev.piko.shared.media.player.JvmSubtitleTextTranscoder
import dev.piko.shared.media.player.SubtitleEncoding
import java.nio.charset.Charset
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class OnlineSubtitleValidatorTest {
    @BeforeTest
    fun setUp() {
        SubtitleEncoding.install(JvmSubtitleTextTranscoder)
    }

    @Test
    fun transcodesGb18030ToUtf8AndDetectsChineseVariant() {
        val srt = "1\r\n00:00:01,000 --> 00:00:04,000\r\n测试在线字幕挂载，这句是简体中文。\r\n"
        val gbBytes = srt.toByteArray(Charset.forName("GB18030"))
        val res = OnlineSubtitleValidator.validateAndNormalize(gbBytes, "ABP-123.srt")
        val ok = assertIs<OnlineSubtitleDownloadResult.Success>(res)
        assertEquals(srt, ok.subtitle.utf8Bytes.decodeToString())
        assertEquals("chs", ok.subtitle.detectedLanguage)
    }

    @Test
    fun rejectsGarbledReplacementCharactersAndHtmlErrorPages() {
        val garbled = "1\n00:00:01,000 --> 00:00:03,000\n\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\n".encodeToByteArray()
        assertIs<OnlineSubtitleDownloadResult.RejectedBadSubtitle>(
            OnlineSubtitleValidator.validateAndNormalize(garbled, "bad.srt"),
        )

        val html = "<!DOCTYPE html><html><body>403 Forbidden</body></html>".encodeToByteArray()
        assertIs<OnlineSubtitleDownloadResult.RejectedBadSubtitle>(
            OnlineSubtitleValidator.validateAndNormalize(html, "error.srt"),
        )

        val noTimeline = "Just some random non-subtitle text without timestamps".encodeToByteArray()
        assertIs<OnlineSubtitleDownloadResult.RejectedBadSubtitle>(
            OnlineSubtitleValidator.validateAndNormalize(noTimeline, "plain.srt"),
        )
    }

    @Test
    fun acceptsValidAssDialogueSubtitle() {
        val ass = """
            [Script Info]
            Title: Test
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:04.00,Default,,0,0,0,,繁體中文字幕測試，請勿出現亂碼
        """.trimIndent().encodeToByteArray()
        val res = OnlineSubtitleValidator.validateAndNormalize(ass, "test.ass")
        val ok = assertIs<OnlineSubtitleDownloadResult.Success>(res)
        assertEquals("cht", ok.subtitle.detectedLanguage)
    }
}
