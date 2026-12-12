package dev.piko.shared.media.subtitle

import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SubtitleCalibrationMathTest {
    @Test
    fun `two point fit recovers 23_976 to 25 fps drift within 20ms`() {
        val trueScale = 25.0 / 23.976
        val trueOffset = -1_450L
        val t1Sub = 180_000L
        val t2Sub = 3_420_000L
        val a1 = SubtitleCalibrationAnchor(
            subtitleMs = t1Sub,
            videoMs = (t1Sub * trueScale + trueOffset).roundToLong(),
        )
        val a2 = SubtitleCalibrationAnchor(
            subtitleMs = t2Sub,
            videoMs = (t2Sub * trueScale + trueOffset).roundToLong(),
        )
        val fit = assertIs<LinearFitResult.Success>(SubtitleCalibrationMath.solveLinearFit(listOf(a1, a2)))
        assertTrue(abs(fit.scaleA - trueScale) < 1e-5)
        assertTrue(abs(fit.offsetB - trueOffset) <= 20L)
    }

    @Test
    fun `three plus anchors mix playhead and cue anchors via OLS fit`() {
        val trueScale = 23.976 / 25.0
        val trueOffset = 2_200L
        val cueAnchor1 = SubtitleCalibrationMath.anchorFromCue(
            playheadMs = (120_000L * trueScale + trueOffset).roundToLong() + SubtitleCalibrationMath.DEFAULT_REACTION_COMPENSATION_MS,
            cueStartMs = 120_000L,
            cueText = "Line 1",
        )
        val playheadAnchor2 = SubtitleCalibrationMath.anchorFromPlayhead(
            playheadMs = (1_800_000L * trueScale + trueOffset).roundToLong(),
            scaleA = trueScale,
            effectiveOffsetB = trueOffset,
        )
        val cueAnchor3 = SubtitleCalibrationMath.anchorFromCue(
            playheadMs = (3_600_000L * trueScale + trueOffset).roundToLong() + SubtitleCalibrationMath.DEFAULT_REACTION_COMPENSATION_MS,
            cueStartMs = 3_600_000L,
            cueText = "Line 3",
        )

        val fit = assertIs<LinearFitResult.Success>(
            SubtitleCalibrationMath.solveLinearFit(listOf(cueAnchor1, playheadAnchor2, cueAnchor3)),
        )
        assertTrue(abs(fit.scaleA - trueScale) < 1e-5)
        assertTrue(abs(fit.offsetB - trueOffset) <= 5L)
        assertTrue(fit.maxResidualMs <= 5L)
    }

    @Test
    fun `rate preset pivoted at current playhead preserves exact current subtitle mapping`() {
        val playheadMs = 600_000L
        val oldScale = 1.0
        val oldOffset = -1_500L
        val subTimeAtPlayheadBefore = (playheadMs - oldOffset) / oldScale

        val newScale = SubtitleRatePreset.Fps23976To25Early.scaleA
        val newOffset = SubtitleCalibrationMath.applyRatePresetAtPivot(
            pivotPlayheadMs = playheadMs,
            oldScaleA = oldScale,
            oldOffsetB = oldOffset,
            newScaleA = newScale,
        )
        val mappedAfter = (subTimeAtPlayheadBefore * newScale + newOffset).roundToLong()
        assertTrue(abs(mappedAfter - playheadMs) <= 1L)
    }

    @Test
    fun `guards reject anchors closer than 60s or slope out of 0_90 to 1_10`() {
        val tooClose = SubtitleCalibrationMath.solveLinearFit(
            listOf(
                SubtitleCalibrationAnchor(10_000L, 10_000L),
                SubtitleCalibrationAnchor(40_000L, 41_000L),
            ),
        )
        assertIs<LinearFitResult.RejectedTooClose>(tooClose)

        val outOfRange = SubtitleCalibrationMath.solveLinearFit(
            listOf(
                SubtitleCalibrationAnchor(10_000L, 10_000L),
                SubtitleCalibrationAnchor(200_000L, 260_000L),
            ),
        )
        val rejected = assertIs<LinearFitResult.RejectedOutOfRange>(outOfRange)
        assertTrue(rejected.computedScaleA > 1.10)
    }

    @Test
    fun `cue alignment offset compensates reaction delay`() {
        val offset = SubtitleCalibrationMath.offsetForCueAlignment(
            playheadMs = 15_250L,
            cueStartMs = 10_000L,
            scaleA = 1.0,
            reactionCompensationMs = 250L,
        )
        assertEquals(5_000L, offset)
    }
}
