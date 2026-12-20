package dev.piko.shared.media.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SubtitleTimelineRewriterTest {
    @Test
    fun `srt positive and negative shift preserves tags and CRLF and renumbers dropped cues`() {
        val input = (
            "1\r\n" +
                "00:00:01,000 --> 00:00:02,500 X1:100 Y1:200\r\n" +
                "{\\an8}First line\r\n" +
                "\r\n" +
                "2\r\n" +
                "00:00:04,000 --> 00:00:06,000\r\n" +
                "<font color=\"#ffffff\">Second line</font>\r\n" +
                "\r\n" +
                "3\r\n" +
                "00:00:10,000 --> 00:00:12,000\r\n" +
                "Third line\r\n"
            ).encodeToByteArray()

        // Shift -3000ms: cue 1 ends at -500ms -> dropped; cue 2 starts at 1000ms; cue 3 starts at 7000ms
        val shifted = SubtitleTimelineRewriter.rewrite(
            utf8Bytes = input,
            format = SubtitleFormat.SRT,
            scaleA = 1.0,
            offsetB = -3_000L,
        )
        assertEquals(2, shifted.rewrittenCueCount)
        assertEquals(1, shifted.droppedCueCount)
        val out = shifted.bytes.decodeToString()
        assertTrue(out.contains("\r\n"))
        assertFalse(out.contains("First line"))
        assertTrue(out.startsWith("1\r\n00:00:01,000 --> 00:00:03,000"))
        assertTrue(out.contains("<font color=\"#ffffff\">Second line</font>"))
        assertTrue(out.contains("2\r\n00:00:07,000 --> 00:00:09,000"))

        // Cross-zero clamp: shift -1500ms -> cue 1 becomes 0..1000ms
        val clamped = SubtitleTimelineRewriter.rewrite(
            utf8Bytes = input,
            format = SubtitleFormat.SRT,
            scaleA = 1.0,
            offsetB = -1_500L,
        )
        assertEquals(3, clamped.rewrittenCueCount)
        assertEquals(0, clamped.droppedCueCount)
        assertTrue(clamped.bytes.decodeToString().contains("00:00:00,000 --> 00:00:01,000 X1:100 Y1:200"))
    }

    @Test
    fun `vtt preserves header style note blocks and cue settings and drops negative cues`() {
        val input = """
            WEBVTT

            STYLE
            ::cue { color: yellow; }

            NOTE comment block

            cue-1
            00:02.000 --> 00:04.000 align:start position:10%
            Early line

            cue-2
            00:10.000 --> 00:12.500 line:90%
            Surviving line
        """.trimIndent().encodeToByteArray()

        val result = SubtitleTimelineRewriter.rewrite(
            utf8Bytes = input,
            format = SubtitleFormat.VTT,
            scaleA = 1.0,
            offsetB = -5_000L,
            preserveUtf8Bom = true, // VTT must never emit BOM
        )
        assertFalse(SubtitleTimelineRewriter.hasUtf8Bom(result.bytes))
        assertEquals(1, result.rewrittenCueCount)
        assertEquals(1, result.droppedCueCount)
        val text = result.bytes.decodeToString()
        assertTrue(text.contains("STYLE\n::cue { color: yellow; }"))
        assertTrue(text.contains("NOTE comment block"))
        assertFalse(text.contains("cue-1"))
        assertFalse(text.contains("Early line"))
        assertTrue(text.contains("cue-2\n00:05.000 --> 00:07.500 line:90%"))
    }

    @Test
    fun `ass dynamic column order preserves effects commas comment metadata and minimum duration`() {
        val input = """
            [Script Info]
            Title: Demo

            [V4+ Styles]
            Format: Name, Fontname, Fontsize
            Style: Default,Arial,20

            [Events]
            Format: Layer, End, Style, Start, Text
            Comment: 0,0:00:00.00,Default,0:00:00.00,metadata-template
            Dialogue: 0,0:00:12.00,Default,0:00:10.00,{\pos(320,240)}Hello, world
            Dialogue: 0,0:00:01.00,Default,0:00:00.85,Too short
        """.trimIndent().encodeToByteArray()

        // Scale 25/23.976 and shift -900ms: cue2 (0.85..1.00s) -> (round(0.85*1.0427-900)=-14ms -> 0ms, end=143ms)
        val scale = 25.0 / 23.976
        val result = SubtitleTimelineRewriter.rewrite(
            utf8Bytes = input,
            format = SubtitleFormat.ASS,
            scaleA = scale,
            offsetB = -900L,
        )
        assertEquals(2, result.rewrittenCueCount)
        assertEquals(0, result.droppedCueCount)
        val out = result.bytes.decodeToString()
        assertTrue(out.contains("Comment: 0,0:00:00.00,Default,0:00:00.00,metadata-template"))
        assertTrue(out.contains("{\\pos(320,240)}Hello, world"))
        // Start (10s * 1.0427 - 0.9s = 9.527s -> 0:00:09.53), End (12s * 1.0427 - 0.9s = 11.613s -> 0:00:11.61)
        assertTrue(out.contains("0:00:11.61,Default,0:00:09.53,{\\pos(320,240)}Hello, world"))
        // Second cue clamped to 0:00:00.00 with end > start
        assertTrue(out.contains("Dialogue: 0,0:00:00.15,Default,0:00:00.00,Too short"))
    }

    @Test
    fun `bom handling strips bom by default and preserves when original had bom for non-vtt`() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val rawSrt = "1\n00:00:01,000 --> 00:00:02,000\nLine\n".encodeToByteArray()
        val withBom = bom + rawSrt

        val defaultOut = SubtitleTimelineRewriter.rewrite(withBom, SubtitleFormat.SRT, 1.0, 500L, preserveUtf8Bom = false)
        assertFalse(SubtitleTimelineRewriter.hasUtf8Bom(defaultOut.bytes))

        val preservedOut = SubtitleTimelineRewriter.rewrite(withBom, SubtitleFormat.SRT, 1.0, 500L, preserveUtf8Bom = true)
        assertTrue(SubtitleTimelineRewriter.hasUtf8Bom(preservedOut.bytes))
    }

    @Test
    fun `handles millisecond ass fractional lengths leading spaces and cross-zero inline ass tags`() {
        val srt = "1\n  00:00:01,5 --> 00:00:03,25\nShort fraction SRT\n".encodeToByteArray()
        val srtOut = SubtitleTimelineRewriter.rewrite(srt, SubtitleFormat.SRT, 1.0, 500L)
        assertEquals(1, srtOut.rewrittenCueCount)
        assertTrue(srtOut.bytes.decodeToString().contains("00:00:02,000 --> 00:00:03,750"))

        val ass = """
            [Events]
            Format: Layer, Start, End, Style, Text
            Dialogue: 0,0:00:01.000,0:00:04.500,Default,{\t(500,2500,\fad(0,0))\move(10,20,30,40,1000,3000)}Cross zero
        """.trimIndent().encodeToByteArray()
        // Shift -2000ms: rawStart = -1000ms -> clamped to 0ms (clampShiftMs = 1000ms), end = 2500ms
        // \t(500,2500,...) -> \t(0,1500,...) and \move(...,1000,3000) -> \move(...,0,2000)
        val assOut = SubtitleTimelineRewriter.rewrite(ass, SubtitleFormat.ASS, 1.0, -2_000L)
        assertEquals(1, assOut.rewrittenCueCount)
        val assText = assOut.bytes.decodeToString()
        assertTrue(assText.contains("0:00:00.00,0:00:02.50,Default,"))
        assertTrue(assText.contains("""\t(0,1500,\fad(0,0))"""), "Actual ASS text: $assText")
        assertTrue(assText.contains("""\move(10,20,30,40,0,2000)"""), "Actual ASS text: $assText")
    }
}
