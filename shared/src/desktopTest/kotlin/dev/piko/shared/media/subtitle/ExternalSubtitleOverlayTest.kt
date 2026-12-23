package dev.piko.shared.media.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ExternalSubtitleOverlayTest {

    @Test
    fun parsesMultilineSrtAndAppliesSubtitleDelay() {
        val srt = """
            1
            00:00:01,000 --> 00:00:04,000
            <i>第一行台词</i>
            Second line

            2
            00:00:02,000 --> 00:00:03,000
            补充说明
        """.trimIndent()
        val timeline = ExternalSubtitleOverlayParser.parse(srt.encodeToByteArray(), "demo.srt")

        assertNull(timeline.activeTextAt(500L))
        assertEquals("第一行台词\nSecond line", timeline.activeTextAt(1_500L))
        assertEquals("第一行台词\nSecond line\n补充说明", timeline.activeTextAt(2_500L))
        assertNull(timeline.activeTextAt(4_000L))

        // 正 delayMillis 表示字幕延后 1 秒出现
        assertNull(timeline.activeTextAt(1_500L, delayMillis = 1_000L))
        assertEquals("第一行台词\nSecond line", timeline.activeTextAt(2_500L, delayMillis = 1_000L))
        // 负 delayMillis 表示字幕提前 0.5 秒出现
        assertEquals("第一行台词\nSecond line", timeline.activeTextAt(600L, delayMillis = -500L))
    }

    @Test
    fun parsesAssStrippingOverrideTagsAndSkippingVectorDrawings() {
        val ass = """
            [Script Info]
            Title: Demo

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:05.00,0:00:08.50,Default,,0,0,0,,{\an8\fs30}上行台词\N下行台词
            Dialogue: 0,0:00:05.00,0:00:08.50,Default,,0,0,0,,{\p1}m 0 0 l 100 0 100 100
        """.trimIndent()
        // 不传文件名，验证基于内容自动识别 ASS
        val timeline = ExternalSubtitleOverlayParser.parse(ass.encodeToByteArray())
        assertEquals("上行台词\n下行台词", timeline.activeTextAt(6_000L))
        assertNull(timeline.activeTextAt(8_500L))
    }

    @Test
    fun parsesWebVttWithShortTimestamps() {
        val vtt = """
            WEBVTT

            NOTE ignore this comment

            00:10.000 --> 00:12.500
            <b>Hello</b>
            World
        """.trimIndent()
        val timeline = ExternalSubtitleOverlayParser.parse(vtt.encodeToByteArray(), "sample.vtt")
        assertEquals("Hello\nWorld", timeline.activeTextAt(11_000L))
        assertNull(timeline.activeTextAt(13_000L))
    }
}
