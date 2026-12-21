package dev.piko.shared.media.subtitle

import dev.piko.shared.i18n.tr
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

enum class AlignmentConfidence {
    High,
    Medium,
    Low,
}

data class AlignmentCandidate(
    val scaleA: Double,
    val offsetB: Long,
    val score: Double,
)

data class AlignmentResult(
    val confidence: AlignmentConfidence,
    val best: AlignmentCandidate?,
    val candidates: List<AlignmentCandidate> = emptyList(),
    val requiresConfirmation: Boolean = false,
    val reason: String? = null,
)

/**
 * 纯 Kotlin 原地 Radix-2 FFT 互相关对齐引擎，共同服务于「参考字幕对字幕」与「单窗 Silero VAD 听声对齐」。
 */
object SubtitleFftAligner {
    const val DEFAULT_BIN_MS = 32
    const val FINE_BIN_MS = 10
    private const val MAX_TIMELINE_SPAN_MS = 21_600_000L // 6 hours cap against sentinel timestamps like 99:59:59
    private const val MAX_COARSE_BINS = 200_000
    private const val MAX_FINE_SPAN_MS = 9_000_000L // 150 minutes
    private const val MAX_FINE_BINS = 900_000
    const val MIN_ACTIVE_RATIO = 0.02f
    const val MIN_ACCEPTED_SCORE = 0.12
    const val HIGH_CONFIDENCE_SCORE = 0.24
    const val HIGH_CONFIDENCE_PEAK_RATIO = 1.35
    const val CONFIRM_LARGE_OFFSET_MS = 180_000L
    private const val PEAK_EXCLUSION_MS = 1_000L
    private const val MIN_CANDIDATE_SEPARATION_MS = 600L

    val STANDARD_RATE_SCALES: DoubleArray = doubleArrayOf(
        1.0,
        25.0 / 23.976,
        23.976 / 25.0,
        24.0 / 23.976,
        23.976 / 24.0,
        25.0 / 24.0,
        24.0 / 25.0,
    )

    /**
     * 将对白时间区间栅格化为软脉冲活跃序列（每槽 [binMs] 毫秒），边界做轻度 1 槽过渡以抑制量化抖动。
     */
    fun rasterizeCues(
        cues: List<SubtitleCueItem>,
        binMs: Int = DEFAULT_BIN_MS,
        scaleA: Double = 1.0,
        originMs: Long = 0L,
        lengthBins: Int,
    ): FloatArray {
        val out = FloatArray(lengthBins.coerceAtLeast(1))
        if (cues.isEmpty() || lengthBins <= 0) return out
        val invBin = 1.0 / binMs.toDouble()
        for (cue in cues) {
            val scaledStart = cue.startMs.toDouble() * scaleA - originMs.toDouble()
            val scaledEnd = cue.endMs.toDouble() * scaleA - originMs.toDouble()
            if (scaledEnd < 0.0) continue
            val firstBin = (scaledStart * invBin).toInt().coerceAtLeast(0)
            val lastBin = (scaledEnd * invBin).toInt().coerceAtMost(lengthBins - 1)
            if (firstBin > lastBin) continue
            for (b in firstBin..lastBin) {
                out[b] = 1.0f
            }
            if (firstBin - 1 >= 0 && out[firstBin - 1] < 0.35f) out[firstBin - 1] = 0.35f
            if (lastBin + 1 < lengthBins && out[lastBin + 1] < 0.35f) out[lastBin + 1] = 0.35f
        }
        return out
    }

    /**
     * 针对两个完整对白轨（参考字幕对错位字幕）搜索最优 `(scaleA, offsetB)`。
     */
    fun alignCueStreams(
        referenceCues: List<SubtitleCueItem>,
        targetCues: List<SubtitleCueItem>,
        binMs: Int = DEFAULT_BIN_MS,
        allowRateSearch: Boolean = true,
        refineFineWindow: Boolean = true,
    ): AlignmentResult {
        if (referenceCues.isEmpty() || targetCues.isEmpty()) {
            return AlignmentResult(
                confidence = AlignmentConfidence.Low,
                best = null,
                reason = tr("字幕内容为空，无法对齐", "Subtitle has no dialogue cues", "字幕に対話行がありません", "자막에 대사가 없습니다", "字幕內容為空，無法對齊"),
            )
        }
        val validRefCues = referenceCues.filter { it.startMs >= 0L && it.endMs <= MAX_TIMELINE_SPAN_MS }
        val validTargetCues = targetCues.filter { it.startMs >= 0L && it.endMs <= MAX_TIMELINE_SPAN_MS }
        if (validRefCues.isEmpty() || validTargetCues.isEmpty()) {
            return AlignmentResult(
                confidence = AlignmentConfidence.Low,
                best = null,
                reason = tr("字幕内容为空，无法对齐", "Subtitle has no dialogue cues", "字幕に対話行がありません", "자막에 대사가 없습니다", "字幕內容為空，無法對齊"),
            )
        }
        val refMaxMs = validRefCues.maxOf { it.endMs }.coerceAtLeast(1_000L)
        val targetMaxMs = validTargetCues.maxOf { it.endMs }.coerceAtLeast(1_000L)
        val maxSpanMs = (max(refMaxMs, (targetMaxMs * 1.10).roundToLong()) + 5_000L)
            .coerceAtMost(MAX_TIMELINE_SPAN_MS + 5_000L)
        val effectiveBinMs = maxOf(binMs, ((maxSpanMs + MAX_COARSE_BINS - 1L) / MAX_COARSE_BINS).toInt().coerceAtLeast(1))
        val lengthBins = ((maxSpanMs + effectiveBinMs - 1) / effectiveBinMs).toInt().coerceIn(64, MAX_COARSE_BINS)
        val refSignal = rasterizeCues(validRefCues, binMs = effectiveBinMs, scaleA = 1.0, originMs = 0L, lengthBins = lengthBins)
        val refRatio = activeRatio(refSignal)
        if (refRatio < MIN_ACTIVE_RATIO) {
            return AlignmentResult(
                confidence = AlignmentConfidence.Low,
                best = null,
                reason = tr("参考字幕对白过少，无法可靠对齐", "Too little dialogue in reference subtitle", "参照字幕の台詞が少なすぎます", "참조 자막의 대사가 너무 적습니다", "參考字幕對白過少，無法可靠對齊"),
            )
        }

        val scales = if (allowRateSearch) STANDARD_RATE_SCALES else doubleArrayOf(1.0)
        val maxLagMs = maxSpanMs / 2L
        val allCandidates = ArrayList<AlignmentCandidate>(scales.size * 3)
        var bestOverallScore = -1.0
        var winningSecondScore = 0.0

        for (scale in scales) {
            if (scale < SubtitleCalibrationMath.MIN_SCALE_A || scale > SubtitleCalibrationMath.MAX_SCALE_A) continue
            val targetSignal = rasterizeCues(validTargetCues, binMs = effectiveBinMs, scaleA = scale, originMs = 0L, lengthBins = lengthBins)
            if (activeRatio(targetSignal) < MIN_ACTIVE_RATIO) continue
            val corr = correlateNormalized(
                reference = refSignal,
                target = targetSignal,
                binMs = effectiveBinMs,
                referenceOriginMs = 0L,
                targetOriginMs = 0L,
                minLagMs = -maxLagMs,
                maxLagMs = maxLagMs,
            )
            val bestPeak = corr.peaks.firstOrNull() ?: continue
            if (bestPeak.score > bestOverallScore) {
                bestOverallScore = bestPeak.score
                winningSecondScore = corr.secondPeakScore
            }
            for (peak in corr.peaks) {
                allCandidates += AlignmentCandidate(
                    scaleA = scale,
                    offsetB = peak.offsetB,
                    score = peak.score,
                )
            }
        }

        val merged = deduplicateCandidates(allCandidates).take(3)
        val top = merged.firstOrNull()
        if (top == null || top.score < MIN_ACCEPTED_SCORE) {
            return AlignmentResult(
                confidence = AlignmentConfidence.Low,
                best = null,
                candidates = emptyList(),
                reason = tr(
                    "未找到可靠的节奏匹配，请改用按句对齐或双点校准",
                    "No reliable match found; try cue picker or 2-point calibration",
                    "信頼できる一致が見つかりません。セリフ合わせまたは2点校正をお試しください",
                    "신뢰할 수 있는 일치를 찾지 못했습니다. 대사 맞추기 또는 2점 보정을 사용해 보세요",
                    "未找到可靠的節奏匹配，請改用按句對齊或雙點校準",
                ),
            )
        }

        val refinedBest = if (refineFineWindow && effectiveBinMs > FINE_BIN_MS) {
            refineLocalPeak(
                referenceCues = validRefCues,
                targetCues = validTargetCues,
                scaleA = top.scaleA,
                coarseOffsetB = top.offsetB,
                searchHalfWindowMs = 1_500L,
                fineBinMs = FINE_BIN_MS,
            ) ?: top
        } else {
            top
        }

        val peakRatio = top.score / max(winningSecondScore, 1e-6)
        val confidence = when {
            top.score >= HIGH_CONFIDENCE_SCORE && peakRatio >= HIGH_CONFIDENCE_PEAK_RATIO -> AlignmentConfidence.High
            top.score >= MIN_ACCEPTED_SCORE -> AlignmentConfidence.Medium
            else -> AlignmentConfidence.Low
        }
        val finalCandidates = buildList {
            add(refinedBest)
            for (c in merged) {
                if (size >= 3) break
                if (abs(c.offsetB - refinedBest.offsetB) >= MIN_CANDIDATE_SEPARATION_MS || abs(c.scaleA - refinedBest.scaleA) >= 1e-3) {
                    add(c)
                }
            }
        }
        return AlignmentResult(
            confidence = confidence,
            best = refinedBest,
            candidates = finalCandidates,
            requiresConfirmation = abs(refinedBest.offsetB) > CONFIRM_LARGE_OFFSET_MS,
        )
    }

    /**
     * 单窗连续语音信号（如 50s VAD 概率序列）对目标字幕局部窗口的互相关搜索。
     */
    fun alignSignalWindowWithCues(
        referenceWindow: FloatArray,
        referenceOriginMs: Long,
        targetCues: List<SubtitleCueItem>,
        scaleA: Double,
        searchCenterOffsetB: Long,
        searchRadiusMs: Long,
        binMs: Int = DEFAULT_BIN_MS,
    ): AlignmentResult {
        if (referenceWindow.isEmpty() || targetCues.isEmpty()) {
            return AlignmentResult(AlignmentConfidence.Low, null, reason = tr("无有效对白数据", "No speech or subtitle cues", "有効な音声または字幕データがありません", "유효한 음성 또는 자막 데이터가 없습니다", "無有效對白資料"))
        }
        val refRatio = activeRatio(referenceWindow, threshold = 0.25f)
        if (refRatio < MIN_ACTIVE_RATIO) {
            return AlignmentResult(
                confidence = AlignmentConfidence.Low,
                best = null,
                reason = tr(
                    "当前片段有效人声过少，请换到对白更清晰的片段重试",
                    "Too little speech in this segment; try a dialogue-heavy scene",
                    "この区間は発話が少なすぎます。会話の多い場面で再試行してください",
                    "현재 구간에 음성이 너무 적습니다. 대사가 많은 장면에서 다시 시도하세요",
                    "目前片段有效人聲過少，請換到對白更清晰的片段重試",
                ),
            )
        }
        val windowDurationMs = referenceWindow.size.toLong() * binMs
        val targetMinScaledMs = (referenceOriginMs - searchCenterOffsetB - searchRadiusMs - 2_000L).coerceAtLeast(0L)
        val targetMaxScaledMs = referenceOriginMs + windowDurationMs - searchCenterOffsetB + searchRadiusMs + 2_000L
        val targetBins = (((targetMaxScaledMs - targetMinScaledMs) + binMs - 1L) / binMs).toInt().coerceAtLeast(referenceWindow.size)
        val targetSignal = rasterizeCues(
            cues = targetCues,
            binMs = binMs,
            scaleA = scaleA,
            originMs = targetMinScaledMs,
            lengthBins = targetBins,
        )
        if (activeRatio(targetSignal, threshold = 0.25f) < MIN_ACTIVE_RATIO) {
            return AlignmentResult(
                confidence = AlignmentConfidence.Low,
                best = null,
                reason = tr(
                    "搜索范围内字幕对白过少，建议扩大搜索范围或改用按句对齐",
                    "Too few subtitle cues in search range; expand range or use cue picker",
                    "検索範囲内の字幕が少なすぎます。範囲を広げるかセリフ合わせをお使いください",
                    "검색 범위 내 자막 대사가 너무 적습니다. 범위를 넓히거나 대사 맞추기를 사용하세요",
                    "搜尋範圍內字幕對白過少，建議擴大搜尋範圍或改用按句對齊",
                ),
            )
        }

        val corr = correlateNormalized(
            reference = referenceWindow,
            target = targetSignal,
            binMs = binMs,
            referenceOriginMs = referenceOriginMs,
            targetOriginMs = targetMinScaledMs,
            minLagMs = searchCenterOffsetB - searchRadiusMs,
            maxLagMs = searchCenterOffsetB + searchRadiusMs,
        )
        val bestPeak = corr.peaks.firstOrNull()
        if (bestPeak == null || bestPeak.score < MIN_ACCEPTED_SCORE) {
            return AlignmentResult(
                confidence = AlignmentConfidence.Low,
                best = null,
                reason = tr(
                    "未能在附近片段匹配到明显峰值，请换到对白段重试或扩大范围",
                    "No clear match near current position; try another dialogue scene or expand range",
                    "付近の区間で明確な一致が見つかりませんでした。別の会話場面か範囲拡大をお試しください",
                    "주변 구간에서 뚜렷한 일치를 찾지 못했습니다. 다른 대사 구간이나 범위 확대를 시도해 보세요",
                    "未能在附近片段匹配到明顯峰值，請換到對白段重試或擴大範圍",
                ),
            )
        }
        val peakRatio = bestPeak.score / max(corr.secondPeakScore, 1e-6)
        val confidence = when {
            bestPeak.score >= HIGH_CONFIDENCE_SCORE && peakRatio >= HIGH_CONFIDENCE_PEAK_RATIO -> AlignmentConfidence.High
            bestPeak.score >= MIN_ACCEPTED_SCORE -> AlignmentConfidence.Medium
            else -> AlignmentConfidence.Low
        }
        val candidates = corr.peaks.take(3).map { peak ->
            AlignmentCandidate(scaleA = scaleA, offsetB = peak.offsetB, score = peak.score)
        }
        val best = candidates.first()
        return AlignmentResult(
            confidence = confidence,
            best = best,
            candidates = candidates,
            requiresConfirmation = abs(best.offsetB - searchCenterOffsetB) > CONFIRM_LARGE_OFFSET_MS,
        )
    }

    internal data class PeakScore(val offsetB: Long, val score: Double)
    internal data class CorrelationSummary(val peaks: List<PeakScore>, val secondPeakScore: Double)

    internal fun correlateNormalized(
        reference: FloatArray,
        target: FloatArray,
        binMs: Int,
        referenceOriginMs: Long,
        targetOriginMs: Long,
        minLagMs: Long,
        maxLagMs: Long,
    ): CorrelationSummary {
        val refLen = reference.size
        val tgtLen = target.size
        val n = nextPowerOfTwo(refLen + tgtLen)
        val refReal = DoubleArray(n)
        val refImag = DoubleArray(n)
        val tgtReal = DoubleArray(n)
        val tgtImag = DoubleArray(n)

        var refSumTotal = 0.0
        for (i in 0 until refLen) {
            refSumTotal += reference[i].toDouble()
        }
        val refMean = refSumTotal / refLen.toDouble()

        val prefixRef = DoubleArray(refLen + 1)
        val prefixRefSq = DoubleArray(refLen + 1)
        for (i in 0 until refLen) {
            val v = reference[i].toDouble() - refMean
            refReal[i] = v
            prefixRef[i + 1] = prefixRef[i] + v
            prefixRefSq[i + 1] = prefixRefSq[i] + v * v
        }
        val refVar = prefixRefSq[refLen]

        val prefixTgt = DoubleArray(tgtLen + 1)
        val prefixTgtSq = DoubleArray(tgtLen + 1)
        for (i in 0 until tgtLen) {
            val v = target[i].toDouble()
            tgtReal[i] = v
            prefixTgt[i + 1] = prefixTgt[i] + v
            prefixTgtSq[i + 1] = prefixTgtSq[i] + v * v
        }

        fft(refReal, refImag, inverse = false)
        fft(tgtReal, tgtImag, inverse = false)

        // IFFT(FFT(ref) * conj(FFT(target))) -> sum_k refReal[k] * target[k - m]
        val prodReal = DoubleArray(n)
        val prodImag = DoubleArray(n)
        for (i in 0 until n) {
            val ar = refReal[i]
            val ai = refImag[i]
            val br = tgtReal[i]
            val bi = -tgtImag[i]
            prodReal[i] = ar * br - ai * bi
            prodImag[i] = ar * bi + ai * br
        }
        fft(prodReal, prodImag, inverse = true)

        val minShiftBins = ((minLagMs - (referenceOriginMs - targetOriginMs)) / binMs.toDouble()).roundToInt()
            .coerceAtLeast(-(tgtLen - 1))
        val maxShiftBins = ((maxLagMs - (referenceOriginMs - targetOriginMs)) / binMs.toDouble()).roundToInt()
            .coerceAtMost(refLen - 1)
        if (minShiftBins > maxShiftBins) {
            return CorrelationSummary(emptyList(), 0.0)
        }

        // Minimum energy floor prevents tiny-overlap edges from spiking to 1.0
        val minEnergyFloor = max(8.0, refVar * 0.25)
        val rawScores = ArrayList<PeakScore>(maxShiftBins - minShiftBins + 1)
        for (m in minShiftBins..maxShiftBins) {
            val kStart = max(0, m)
            val kEnd = minOf(refLen - 1, tgtLen - 1 + m)
            if (kEnd - kStart + 1 < 8) continue
            val jStart = kStart - m
            val jEnd = kEnd - m
            val overlapLen = (kEnd - kStart + 1).toDouble()
            val refOverlapSum = prefixRef[kEnd + 1] - prefixRef[kStart]
            val refOverlapSq = prefixRefSq[kEnd + 1] - prefixRefSq[kStart]
            val refOverlapVar = (refOverlapSq - refOverlapSum * refOverlapSum / overlapLen).coerceAtLeast(0.0)
            val tgtOverlapSum = prefixTgt[jEnd + 1] - prefixTgt[jStart]
            val tgtOverlapSq = prefixTgtSq[jEnd + 1] - prefixTgtSq[jStart]
            val tgtOverlapVar = (tgtOverlapSq - tgtOverlapSum * tgtOverlapSum / overlapLen).coerceAtLeast(0.0)
            val fftIdx = if (m >= 0) m else n + m
            val centeredDot = prodReal[fftIdx] - refOverlapSum * (tgtOverlapSum / overlapLen)
            val denom = sqrt(max(refOverlapVar, minEnergyFloor) * max(tgtOverlapVar, minEnergyFloor))
            val score = (centeredDot / denom).coerceIn(-1.0, 1.0)
            if (score > 0.0) {
                val offsetB = referenceOriginMs - targetOriginMs + m.toLong() * binMs.toLong()
                rawScores += PeakScore(offsetB = offsetB, score = score)
            }
        }

        if (rawScores.isEmpty()) return CorrelationSummary(emptyList(), 0.0)
        val sorted = rawScores.sortedByDescending { it.score }
        val top = sorted.first()
        val chosen = ArrayList<PeakScore>(4)
        chosen += top
        var secondPeakOutsideMain = 0.0
        for (candidate in sorted) {
            val distFromTop = abs(candidate.offsetB - top.offsetB)
            if (distFromTop >= PEAK_EXCLUSION_MS && secondPeakOutsideMain == 0.0) {
                secondPeakOutsideMain = candidate.score
            }
            if (chosen.size < 4 && chosen.none { abs(it.offsetB - candidate.offsetB) < MIN_CANDIDATE_SEPARATION_MS }) {
                chosen += candidate
            }
            if (chosen.size >= 4 && secondPeakOutsideMain > 0.0) break
        }
        return CorrelationSummary(peaks = chosen, secondPeakScore = secondPeakOutsideMain)
    }

    /**
     * 在粗搜最优偏移 `coarseOffsetB ± searchHalfWindowMs` 内按 `fineBinMs`（默认 10ms，仅 ~301 个滞后点）
     * 直接对有序区间做双指针重叠相关性精修，零大数组分配，避免 90~150 分钟长片在 Android 端触发 OOM。
     */
    private fun refineLocalPeak(
        referenceCues: List<SubtitleCueItem>,
        targetCues: List<SubtitleCueItem>,
        scaleA: Double,
        coarseOffsetB: Long,
        searchHalfWindowMs: Long,
        fineBinMs: Int,
    ): AlignmentCandidate? {
        val refIntervals = mergeCueIntervals(referenceCues, scaleA = 1.0)
        val tgtIntervals = mergeCueIntervals(targetCues, scaleA = scaleA)
        if (refIntervals.isEmpty() || tgtIntervals.isEmpty()) return null
        var refTotalMs = 0L
        for (i in refIntervals.indices step 2) refTotalMs += (refIntervals[i + 1] - refIntervals[i])
        var tgtTotalMs = 0L
        for (i in tgtIntervals.indices step 2) tgtTotalMs += (tgtIntervals[i + 1] - tgtIntervals[i])
        if (refTotalMs <= 0L || tgtTotalMs <= 0L) return null
        val denom = kotlin.math.sqrt(refTotalMs.toDouble() * tgtTotalMs.toDouble())
        if (denom <= 1e-6) return null

        val step = fineBinMs.toLong().coerceAtLeast(1L)
        val minOffset = coarseOffsetB - searchHalfWindowMs
        val maxOffset = coarseOffsetB + searchHalfWindowMs
        var bestOffset = coarseOffsetB
        var bestScore = -1.0
        var lag = minOffset
        while (lag <= maxOffset) {
            val overlap = computeOverlapMillis(refIntervals, tgtIntervals, lag)
            val score = overlap.toDouble() / denom
            if (score > bestScore) {
                bestScore = score
                bestOffset = lag
            }
            lag += step
        }
        return if (bestScore > 0.0) {
            AlignmentCandidate(scaleA = scaleA, offsetB = bestOffset, score = bestScore)
        } else {
            null
        }
    }

    private fun mergeCueIntervals(cues: List<SubtitleCueItem>, scaleA: Double): LongArray {
        val pairs = ArrayList<Pair<Long, Long>>(cues.size)
        for (cue in cues) {
            val s = (cue.startMs * scaleA).roundToLong().coerceAtLeast(0L)
            val e = (cue.endMs * scaleA).roundToLong()
            if (e > s) pairs += (s to e)
        }
        if (pairs.isEmpty()) return LongArray(0)
        pairs.sortBy { it.first }
        val merged = LongArray(pairs.size * 2)
        var size = 0
        var curS = pairs[0].first
        var curE = pairs[0].second
        for (i in 1 until pairs.size) {
            val (s, e) = pairs[i]
            if (s <= curE) {
                if (e > curE) curE = e
            } else {
                merged[size++] = curS
                merged[size++] = curE
                curS = s
                curE = e
            }
        }
        merged[size++] = curS
        merged[size++] = curE
        return if (size == merged.size) merged else merged.copyOf(size)
    }

    private fun computeOverlapMillis(ref: LongArray, tgt: LongArray, offsetB: Long): Long {
        var i = 0
        var j = 0
        var overlap = 0L
        while (i < ref.size && j < tgt.size) {
            val rs = ref[i]
            val re = ref[i + 1]
            val ts = tgt[j] + offsetB
            val te = tgt[j + 1] + offsetB
            val start = max(rs, ts)
            val end = minOf(re, te)
            if (end > start) overlap += (end - start)
            if (re < te) i += 2 else j += 2
        }
        return overlap
    }

    private fun deduplicateCandidates(list: List<AlignmentCandidate>): List<AlignmentCandidate> {
        val sorted = list.sortedByDescending { it.score }
        val out = ArrayList<AlignmentCandidate>(4)
        for (item in sorted) {
            val duplicate = out.any {
                abs(it.offsetB - item.offsetB) < MIN_CANDIDATE_SEPARATION_MS &&
                    abs(it.scaleA - item.scaleA) < 1e-3
            }
            if (!duplicate) out += item
        }
        return out
    }

    private fun activeRatio(signal: FloatArray, threshold: Float = 0.25f): Float {
        if (signal.isEmpty()) return 0f
        var count = 0
        for (v in signal) {
            if (v >= threshold) count++
        }
        return count.toFloat() / signal.size.toFloat()
    }

    internal fun nextPowerOfTwo(v: Int): Int {
        var n = 1
        while (n < v) n = n shl 1
        return n
    }

    /**
     * 原地迭代 Cooley-Tukey Radix-2 FFT（长度须为 2 的整数次幂）。
     */
    internal fun fft(real: DoubleArray, imag: DoubleArray, inverse: Boolean) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]
                real[i] = real[j]
                real[j] = tr
                val ti = imag[i]
                imag[i] = imag[j]
                imag[j] = ti
            }
        }
        var len = 2
        val sign = if (inverse) 1.0 else -1.0
        while (len <= n) {
            val half = len shr 1
            val ang = sign * 2.0 * PI / len.toDouble()
            val wLenR = cos(ang)
            val wLenI = sin(ang)
            var i = 0
            while (i < n) {
                var wR = 1.0
                var wI = 0.0
                for (k in 0 until half) {
                    val idx1 = i + k
                    val idx2 = idx1 + half
                    val uR = real[idx1]
                    val uI = imag[idx1]
                    val tR = real[idx2] * wR - imag[idx2] * wI
                    val tI = real[idx2] * wI + imag[idx2] * wR
                    real[idx1] = uR + tR
                    imag[idx1] = uI + tI
                    real[idx2] = uR - tR
                    imag[idx2] = uI - tI
                    val nextWR = wR * wLenR - wI * wLenI
                    wI = wR * wLenI + wI * wLenR
                    wR = nextWR
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) {
            val invN = 1.0 / n.toDouble()
            for (i in 0 until n) {
                real[i] *= invN
                imag[i] *= invN
            }
        }
    }
}
