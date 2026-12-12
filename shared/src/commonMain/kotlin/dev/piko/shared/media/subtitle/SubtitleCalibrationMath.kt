package dev.piko.shared.media.subtitle

import dev.piko.shared.i18n.tr
import kotlin.math.abs
import kotlin.math.roundToLong

enum class SubtitleRatePhenomenon {
    SubtitlesTooEarly,
    SubtitlesTooLate,
}

enum class SubtitleRatePreset(
    val phenomenon: SubtitleRatePhenomenon,
    val scaleA: Double,
) {
    /** 23.976 fps 字幕播在 25 fps 视频上：时间越往后字幕跑得越早，需略微拉长（> 1.0）。 */
    Fps23976To25Early(SubtitleRatePhenomenon.SubtitlesTooEarly, 25.0 / 23.976),
    Fps23976To24Early(SubtitleRatePhenomenon.SubtitlesTooEarly, 24.0 / 23.976),
    Fps24To25Early(SubtitleRatePhenomenon.SubtitlesTooEarly, 25.0 / 24.0),

    /** 25 fps 字幕播在 23.976 fps 视频上：时间越往后字幕越迟，需略微收紧（< 1.0）。 */
    Fps25To23976Late(SubtitleRatePhenomenon.SubtitlesTooLate, 23.976 / 25.0),
    Fps24To23976Late(SubtitleRatePhenomenon.SubtitlesTooLate, 23.976 / 24.0),
    Fps25To24Late(SubtitleRatePhenomenon.SubtitlesTooLate, 24.0 / 25.0),
    ;

    fun description(): String = when (this) {
        Fps23976To25Early -> tr(
            "约 +4.3%，常见于 23.976 与 25 fps 混用",
            "About +4.3%, common for 23.976 vs 25 fps",
            "約 +4.3%、23.976 と 25 fps の混在で頻出",
            "약 +4.3%, 23.976 / 25 fps 혼용 시 흔함",
            "約 +4.3%，常見於 23.976 與 25 fps 混用",
        )
        Fps23976To24Early -> tr(
            "约 +0.1%，常见于 23.976 与 24 fps 微差",
            "About +0.1%, common for 23.976 vs 24 fps",
            "約 +0.1%、23.976 と 24 fps の微小差",
            "약 +0.1%, 23.976 / 24 fps 미세 차이",
            "約 +0.1%，常見於 23.976 與 24 fps 微差",
        )
        Fps24To25Early -> tr(
            "约 +4.2%，常见于 24 与 25 fps 混用",
            "About +4.2%, common for 24 vs 25 fps",
            "約 +4.2%、24 と 25 fps の混在",
            "약 +4.2%, 24 / 25 fps 혼용",
            "約 +4.2%，常見於 24 與 25 fps 混用",
        )
        Fps25To23976Late -> tr(
            "约 -4.1%，常见于 25 与 23.976 fps 混用",
            "About -4.1%, common for 25 vs 23.976 fps",
            "約 -4.1%、25 と 23.976 fps の混在で頻出",
            "약 -4.1%, 25 / 23.976 fps 혼용 시 흔함",
            "約 -4.1%，常見於 25 與 23.976 fps 混用",
        )
        Fps24To23976Late -> tr(
            "约 -0.1%，常见于 24 与 23.976 fps 微差",
            "About -0.1%, common for 24 vs 23.976 fps",
            "約 -0.1%、24 と 23.976 fps の微小差",
            "약 -0.1%, 24 / 23.976 fps 미세 차이",
            "約 -0.1%，常見於 24 與 23.976 fps 微差",
        )
        Fps25To24Late -> tr(
            "约 -4.0%，常见于 25 与 24 fps 混用",
            "About -4.0%, common for 25 vs 24 fps",
            "約 -4.0%、25 と 24 fps の混在",
            "약 -4.0%, 25 / 24 fps 혼용",
            "約 -4.0%，常見於 25 與 24 fps 混用",
        )
    }
}

sealed interface LinearFitResult {
    data class Success(
        val scaleA: Double,
        val offsetB: Long,
        val maxResidualMs: Long,
        val spanMs: Long,
    ) : LinearFitResult

    data class RejectedTooClose(val spanMs: Long) : LinearFitResult
    data class RejectedOutOfRange(val computedScaleA: Double) : LinearFitResult
    data object NotEnoughAnchors : LinearFitResult
}

object SubtitleCalibrationMath {
    const val DEFAULT_REACTION_COMPENSATION_MS = 250L
    const val MIN_ANCHOR_SPAN_MS = 60_000L
    const val MIN_SCALE_A = 0.90
    const val MAX_SCALE_A = 1.10

    fun offsetForCueAlignment(
        playheadMs: Long,
        cueStartMs: Long,
        scaleA: Double,
        reactionCompensationMs: Long = DEFAULT_REACTION_COMPENSATION_MS,
    ): Long {
        val targetVideoMs = (playheadMs - reactionCompensationMs).coerceAtLeast(0L)
        return (targetVideoMs.toDouble() - cueStartMs.toDouble() * scaleA).roundToLong()
    }

    /**
     * 以当前播放位置 [pivotPlayheadMs] 为支点应用新斜率，保证当前正在对齐的位置在缩放后映射不变。
     */
    fun applyRatePresetAtPivot(
        pivotPlayheadMs: Long,
        oldScaleA: Double,
        oldOffsetB: Long,
        newScaleA: Double,
    ): Long {
        val safeOldScale = if (abs(oldScaleA) < 1e-6) 1.0 else oldScaleA
        val subtitleAtPivot = (pivotPlayheadMs.toDouble() - oldOffsetB.toDouble()) / safeOldScale
        return (pivotPlayheadMs.toDouble() - newScaleA * subtitleAtPivot).roundToLong()
    }

    fun anchorFromPlayhead(
        playheadMs: Long,
        scaleA: Double,
        effectiveOffsetB: Long,
        cueText: String? = null,
    ): SubtitleCalibrationAnchor {
        val safeScale = if (abs(scaleA) < 1e-6) 1.0 else scaleA
        val subtitleMs = ((playheadMs.toDouble() - effectiveOffsetB.toDouble()) / safeScale).roundToLong().coerceAtLeast(0L)
        return SubtitleCalibrationAnchor(
            subtitleMs = subtitleMs,
            videoMs = playheadMs.coerceAtLeast(0L),
            cueText = cueText,
        )
    }

    fun anchorFromCue(
        playheadMs: Long,
        cueStartMs: Long,
        cueText: String?,
        reactionCompensationMs: Long = DEFAULT_REACTION_COMPENSATION_MS,
    ): SubtitleCalibrationAnchor = SubtitleCalibrationAnchor(
        subtitleMs = cueStartMs.coerceAtLeast(0L),
        videoMs = (playheadMs - reactionCompensationMs).coerceAtLeast(0L),
        cueText = cueText,
    )

    fun solveLinearFit(anchors: List<SubtitleCalibrationAnchor>): LinearFitResult {
        if (anchors.size < 2) return LinearFitResult.NotEnoughAnchors
        val minTs = anchors.minOf { it.subtitleMs }
        val maxTs = anchors.maxOf { it.subtitleMs }
        val spanMs = maxTs - minTs
        if (spanMs < MIN_ANCHOR_SPAN_MS) {
            return LinearFitResult.RejectedTooClose(spanMs)
        }

        val scaleA: Double
        val offsetB: Long
        if (anchors.size == 2) {
            val a0 = anchors[0]
            val a1 = anchors[1]
            val dtSub = (a1.subtitleMs - a0.subtitleMs).toDouble()
            if (abs(dtSub) < 1.0) return LinearFitResult.RejectedTooClose(0L)
            scaleA = (a1.videoMs - a0.videoMs).toDouble() / dtSub
            offsetB = (a0.videoMs.toDouble() - scaleA * a0.subtitleMs.toDouble()).roundToLong()
        } else {
            val n = anchors.size.toDouble()
            val meanTs = anchors.sumOf { it.subtitleMs.toDouble() } / n
            val meanTv = anchors.sumOf { it.videoMs.toDouble() } / n
            var num = 0.0
            var den = 0.0
            for (anchor in anchors) {
                val dx = anchor.subtitleMs.toDouble() - meanTs
                val dy = anchor.videoMs.toDouble() - meanTv
                num += dx * dy
                den += dx * dx
            }
            if (abs(den) < 1.0) return LinearFitResult.RejectedTooClose(spanMs)
            scaleA = num / den
            offsetB = (meanTv - scaleA * meanTs).roundToLong()
        }

        if (!scaleA.isFinite() || scaleA < MIN_SCALE_A || scaleA > MAX_SCALE_A) {
            return LinearFitResult.RejectedOutOfRange(scaleA)
        }

        val maxResidual = anchors.maxOf { anchor ->
            val predicted = (scaleA * anchor.subtitleMs.toDouble() + offsetB.toDouble()).roundToLong()
            abs(predicted - anchor.videoMs)
        }
        return LinearFitResult.Success(
            scaleA = scaleA,
            offsetB = offsetB,
            maxResidualMs = maxResidual,
            spanMs = spanMs,
        )
    }

    fun formatScaleFactor(scaleA: Double): String {
        val thousandths = (scaleA * 1000.0).roundToLong()
        val whole = thousandths / 1000L
        val frac = abs(thousandths % 1000L).toString().padStart(3, '0')
        return "$whole.${frac}x"
    }

    fun formatScaleFactor4(scaleA: Double): String {
        val tenThousandths = (scaleA * 10_000.0).roundToLong()
        val whole = tenThousandths / 10_000L
        val frac = abs(tenThousandths % 10_000L).toString().padStart(4, '0')
        return "$whole.${frac}x"
    }

    fun describeRateRatio(scaleA: Double): String {
        val rateStr = formatScaleFactor4(scaleA)
        if (abs(scaleA - 1.0) < 1e-4) {
            return tr(
                "速率 $rateStr（无明显帧率漂移）",
                "Rate $rateStr (no significant drift)",
                "速度 $rateStr（ドリフトなし）",
                "속도 $rateStr (드리프트 없음)",
                "速率 $rateStr（無明顯影格率漂移）",
            )
        }
        val matched = SubtitleRatePreset.entries.minByOrNull { abs(it.scaleA - scaleA) }
        val nearDesc = if (matched != null && abs(matched.scaleA - scaleA) <= 0.002) {
            when (matched) {
                SubtitleRatePreset.Fps23976To25Early, SubtitleRatePreset.Fps25To23976Late -> tr(
                    "接近 23.976 到 25 fps 转换",
                    "close to 23.976 / 25 fps conversion",
                    "23.976 / 25 fps 変換に近い",
                    "23.976 / 25 fps 변환에 근접",
                    "接近 23.976 到 25 fps 轉換",
                )
                SubtitleRatePreset.Fps23976To24Early, SubtitleRatePreset.Fps24To23976Late -> tr(
                    "接近 23.976 到 24 fps 转换",
                    "close to 23.976 / 24 fps conversion",
                    "23.976 / 24 fps 変換に近い",
                    "23.976 / 24 fps 변환에 근접",
                    "接近 23.976 到 24 fps 轉換",
                )
                SubtitleRatePreset.Fps24To25Early, SubtitleRatePreset.Fps25To24Late -> tr(
                    "接近 24 到 25 fps 转换",
                    "close to 24 / 25 fps conversion",
                    "24 / 25 fps 変換に近い",
                    "24 / 25 fps 변환에 근접",
                    "接近 24 到 25 fps 轉換",
                )
            }
        } else {
            null
        }
        return if (nearDesc != null) {
            tr(
                "速率 $rateStr（$nearDesc）",
                "Rate $rateStr ($nearDesc)",
                "速度 $rateStr（$nearDesc）",
                "속도 $rateStr ($nearDesc)",
                "速率 $rateStr（$nearDesc）",
            )
        } else {
            tr(
                "速率 $rateStr",
                "Rate $rateStr",
                "速度 $rateStr",
                "속도 $rateStr",
                "速率 $rateStr",
            )
        }
    }
}
