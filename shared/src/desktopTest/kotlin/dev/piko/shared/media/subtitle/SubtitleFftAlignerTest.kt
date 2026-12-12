package dev.piko.shared.media.subtitle

import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class SubtitleFftAlignerTest {
    private fun syntheticCues(
        count: Int = 80,
        scaleA: Double = 1.0,
        offsetB: Long = 0L,
    ): List<SubtitleCueItem> {
        val out = ArrayList<SubtitleCueItem>(count)
        var t = 15_000L
        for (i in 0 until count) {
            val dur = 1_200L + ((i * 537) % 1_900)
            val gap = 1_100L + ((i * 997) % 4_300)
            val start = (t * scaleA + offsetB).roundToLong().coerceAtLeast(0L)
            val end = ((t + dur) * scaleA + offsetB).roundToLong().coerceAtLeast(start + 200L)
            out += SubtitleCueItem(i, start, end, "Line $i")
            t += dur + gap
        }
        return out
    }

    @Test
    fun `alignCueStreams recovers fixed offset within 64ms`() {
        val reference = syntheticCues(count = 90)
        // Target is earlier by 4.2s, so required offsetB = +4200ms
        val target = syntheticCues(count = 90, scaleA = 1.0, offsetB = -4_200L)

        val result = SubtitleFftAligner.alignCueStreams(
            referenceCues = reference,
            targetCues = target,
            allowRateSearch = false,
            refineFineWindow = true,
        )
        assertEquals(AlignmentConfidence.High, result.confidence)
        val best = assertNotNull(result.best)
        assertTrue(abs(best.offsetB - 4_200L) <= 64L, "Expected ~4200ms, got ${best.offsetB}")
    }

    @Test
    fun `alignCueStreams recovers 23_976 to 25 fps drift and offset`() {
        val refCues = syntheticCues(count = 120, scaleA = 25.0 / 23.976, offsetB = 7_500L)
        val targetCues = syntheticCues(count = 120, scaleA = 1.0, offsetB = 0L)

        val result = SubtitleFftAligner.alignCueStreams(
            referenceCues = refCues,
            targetCues = targetCues,
            allowRateSearch = true,
            refineFineWindow = true,
        )
        assertEquals(AlignmentConfidence.High, result.confidence)
        val best = assertNotNull(result.best)
        assertTrue(abs(best.scaleA - (25.0 / 23.976)) < 1e-3, "Expected ~1.0427, got ${best.scaleA}")
        assertTrue(abs(best.offsetB - 7_500L) <= 64L, "Expected ~7500ms, got ${best.offsetB}")
    }

    @Test
    fun `quality gate rejects sparse or uncorrelated cue streams`() {
        val reference = syntheticCues(count = 40)
        val emptyTarget = emptyList<SubtitleCueItem>()
        val emptyRes = SubtitleFftAligner.alignCueStreams(reference, emptyTarget)
        assertEquals(AlignmentConfidence.Low, emptyRes.confidence)

        val sparseTarget = listOf(SubtitleCueItem(0, 1_000_000L, 1_001_000L, "Only one"))
        val sparseRes = SubtitleFftAligner.alignCueStreams(reference, sparseTarget)
        assertEquals(AlignmentConfidence.Low, sparseRes.confidence)
    }

    @Test
    fun `subToSubAligner forces confirmation on low-confidence online reference`() = runBlocking {
        val refBytes = """
            1
            00:00:15,000 --> 00:00:17,000
            Alpha

            2
            00:00:22,000 --> 00:00:24,500
            Beta

            3
            00:00:31,000 --> 00:00:33,000
            Gamma

            4
            00:00:44,000 --> 00:00:46,200
            Delta

            5
            00:00:55,000 --> 00:00:57,800
            Epsilon

            6
            00:01:08,000 --> 00:01:10,500
            Zeta
        """.trimIndent().encodeToByteArray()

        val targetBytes = """
            1
            00:00:10,000 --> 00:00:12,000
            甲

            2
            00:00:17,000 --> 00:00:19,500
            乙

            3
            00:00:26,000 --> 00:00:28,000
            丙

            4
            00:00:39,000 --> 00:00:41,200
            丁

            5
            00:00:50,000 --> 00:00:52,800
            戊

            6
            00:01:03,000 --> 00:01:05,500
            己
        """.trimIndent().encodeToByteArray()

        val targetCues = SubtitleCueIndex.parse(targetBytes, SubtitleFormat.SRT)
        val onlineRef = ReferenceSubtitleOption(
            id = "online:1",
            displayLabel = "Online EN",
            language = "eng",
            lowConfidenceSource = true,
            loadUtf8 = { refBytes to SubtitleFormat.SRT },
        )
        val result = SubToSubAligner.align(targetCues, onlineRef, allowRateSearch = false)
        assertTrue(result.confidence != AlignmentConfidence.Low)
        assertTrue(result.requiresConfirmation)
        val best = assertNotNull(result.best)
        assertTrue(abs(best.offsetB - 5_000L) <= 64L)
    }
}
