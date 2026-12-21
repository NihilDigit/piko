package dev.piko.shared.media.subtitle

import dev.piko.shared.i18n.tr
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFile
import dev.piko.shared.media.MediaService
import dev.piko.shared.media.PlayableMediaInfo
import dev.piko.shared.media.RandomAccessMediaSource
import dev.piko.shared.media.player.AiSubtitlePcmDecoder
import dev.piko.shared.media.player.AiSubtitlePcmReader
import dev.piko.shared.media.player.SileroVad
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class VadCurveCacheKey(
    val fileId: String,
    val mediaId: String?,
    val audioStreamIndex: Int,
)

class VadSpeechCurve(
    val windowStartMs: Long,
    val binMs: Int = SileroVad.WINDOW_MS.toInt(),
    val probabilities: FloatArray,
    val speechRatio: Float,
) {
    val windowEndMs: Long
        get() = windowStartMs + probabilities.size.toLong() * binMs.toLong()
}

/**
 * 单窗 Silero VAD 听声对齐器（独立后期阶段）：
 * - 严格单窗（默认 50s）、不做全片多段拉流；
 * - 显式对齐当前播放变体（`activeMediaId`）与音轨序号（`audioStreamIndex`），规避转码与原画 `0.2~1.5s` PTS 偏差；
 * - 优先贴合 `PikoFileCachePool` 已缓存片段取窗，并在会话内缓存 VAD 语音概率曲线，试看多条字幕毫秒级零流量复算。
 */
class VadSubtitleAligner(
    private val repository: MediaService,
    private val decoder: AiSubtitlePcmDecoder?,
    private val vadFactory: (() -> SileroVad?)?,
    private val openLocalRandomAccess: (suspend (String) -> RandomAccessMediaSource?)? = null,
) {
    private val cacheLock = dev.piko.shared.util.PikoLock()
    private var cachedKey: VadCurveCacheKey? = null
    private val cachedCurves = ArrayList<VadSpeechCurve>(4)

    fun clearSessionCache() {
        dev.piko.shared.util.withPikoLock(cacheLock) {
            cachedKey = null
            cachedCurves.clear()
        }
    }

    fun hasCachedCurveNear(
        fileId: String,
        mediaId: String?,
        audioStreamIndex: Int,
        playheadMs: Long,
    ): Boolean = findCachedCurve(VadCurveCacheKey(fileId, mediaId, audioStreamIndex), playheadMs) != null

    suspend fun align(
        fileId: String,
        fileName: String,
        isLocalPlayback: Boolean,
        resolvedLocalPath: String?,
        mediaInfo: PlayableMediaInfo?,
        audioStreamIndex: Int,
        playheadMs: Long,
        durationMillis: Long,
        cues: List<SubtitleCueItem>,
        currentScaleA: Double,
        currentOffsetB: Long,
        searchRadiusMs: Long = DEFAULT_SEARCH_RADIUS_MS,
        windowDurationMs: Long = DEFAULT_WINDOW_DURATION_MS,
        onProgress: ((Float) -> Unit)? = null,
    ): AlignmentResult {
        if (cues.isEmpty()) {
            return AlignmentResult(
                confidence = AlignmentConfidence.Low,
                best = null,
                reason = tr("当前字幕没有可对齐的对白", "Current subtitle has no dialogue cues", "現在の字幕に対話行がありません", "현재 자막에 대사가 없습니다", "目前字幕沒有可對齊的對白"),
            )
        }
        val activeMediaId = if (isLocalPlayback || mediaInfo == null || mediaInfo.isOrigin) null else mediaInfo.mediaId
        val key = VadCurveCacheKey(fileId = fileId, mediaId = activeMediaId, audioStreamIndex = audioStreamIndex)
        dev.piko.shared.util.withPikoLock(cacheLock) {
            if (cachedKey != key) {
                cachedKey = key
                cachedCurves.clear()
            }
        }

        val curve = findCachedCurve(key, playheadMs)?.also {
            onProgress?.invoke(0.9f)
        } ?: extractSingleWindowCurve(
            fileId = fileId,
            fileName = fileName,
            isLocalPlayback = isLocalPlayback,
            resolvedLocalPath = resolvedLocalPath,
            mediaInfo = mediaInfo,
            activeMediaId = activeMediaId,
            audioStreamIndex = audioStreamIndex,
            playheadMs = playheadMs,
            durationMillis = durationMillis,
            windowDurationMs = windowDurationMs,
            onProgress = onProgress,
        ).also { extracted ->
            if (extracted != null) {
                dev.piko.shared.util.withPikoLock(cacheLock) {
                    if (cachedKey == key) {
                        if (cachedCurves.size >= MAX_CACHED_CURVES) cachedCurves.removeAt(0)
                        cachedCurves += extracted
                    }
                }
            }
        } ?: return AlignmentResult(
            confidence = AlignmentConfidence.Low,
            best = null,
            reason = tr(
                "当前环境无法解码音频进行听声对齐，请改用按句对齐",
                "Audio decoding unavailable for VAD alignment; try cue picker",
                "音声認識のデコードが利用できません。セリフ合わせをお使いください",
                "음성 정렬용 오디오 디코딩을 사용할 수 없습니다. 대사 맞추기를 사용해 보세요",
                "目前環境無法解碼音訊進行聽聲對齊，請改用按句對齊",
            ),
        )

        onProgress?.invoke(0.95f)
        val result = withContext(Dispatchers.Default) {
            alignWithSpeechCurve(
                curve = curve,
                cues = cues,
                scaleA = currentScaleA,
                searchCenterOffsetB = currentOffsetB,
                searchRadiusMs = searchRadiusMs,
            )
        }
        onProgress?.invoke(1f)
        return result
    }

    private fun findCachedCurve(key: VadCurveCacheKey, playheadMs: Long): VadSpeechCurve? =
        dev.piko.shared.util.withPikoLock(cacheLock) {
            if (cachedKey != key) return@withPikoLock null
            cachedCurves.firstOrNull { curve ->
                val minValid = if (curve.windowStartMs <= 5_000L) curve.windowStartMs else curve.windowStartMs + 5_000L
                val maxValid = (curve.windowEndMs - 5_000L).coerceAtLeast(minValid)
                playheadMs in minValid..maxValid || playheadMs in curve.windowStartMs..curve.windowEndMs
            }
        }

    private suspend fun extractSingleWindowCurve(
        fileId: String,
        fileName: String,
        isLocalPlayback: Boolean,
        resolvedLocalPath: String?,
        mediaInfo: PlayableMediaInfo?,
        activeMediaId: String?,
        audioStreamIndex: Int,
        playheadMs: Long,
        durationMillis: Long,
        windowDurationMs: Long,
        onProgress: ((Float) -> Unit)?,
    ): VadSpeechCurve? {
        val activeDecoder = decoder ?: return null
        val vad = vadFactory?.invoke() ?: return null
        onProgress?.invoke(0.05f)

        val windowStartMs = chooseWindowStartMs(
            isLocalPlayback = isLocalPlayback,
            mediaInfo = mediaInfo,
            activeMediaId = activeMediaId,
            playheadMs = playheadMs,
            durationMillis = durationMillis,
            windowDurationMs = windowDurationMs,
        )
        val clampedDuration = if (durationMillis > 0L) {
            minOf(windowDurationMs, (durationMillis - windowStartMs).coerceAtLeast(MIN_WINDOW_MS))
        } else {
            windowDurationMs
        }
        val windowEndMs = windowStartMs + clampedDuration

        return withContext(Dispatchers.Default) {
            var source: RandomAccessMediaSource? = null
            var reader: AiSubtitlePcmReader? = null
            try {
                source = if (isLocalPlayback) {
                    val path = resolvedLocalPath ?: return@withContext null
                    openLocalRandomAccess?.invoke(path)
                } else {
                    repository.openRandomAccess(fileId = fileId, mediaId = activeMediaId).getOrNull()
                } ?: return@withContext null

                onProgress?.invoke(0.15f)
                val activeSource = source
                reader = withContext(Dispatchers.IO) {
                    val opened = activeDecoder.open(activeSource, audioStreamIndex = audioStreamIndex)
                    if (!currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive.let { it != false }) {
                        runCatching { opened.close() }
                        currentCoroutineContext().ensureActive()
                    }
                    opened
                }
                if (windowStartMs > 0L) {
                    reader.seekTo(windowStartMs)
                }

                val totalBins = (clampedDuration / SileroVad.WINDOW_MS).toInt().coerceAtLeast(1)
                val probs = FloatArray(totalBins)
                val floatBuf = FloatArray(SileroVad.WINDOW_SAMPLES)
                var bufferedSamples = 0
                var nextSamplePosSamples = Long.MIN_VALUE
                var speechBins = 0
                vad.reset()

                frameLoop@ while (true) {
                    currentCoroutineContext().ensureActive()
                    val frame = reader.readFrame() ?: break
                    if (frame.positionMs >= windowEndMs) break
                    if (frame.positionMs + FRAME_APPROX_MS <= windowStartMs) continue

                    val pcm = frame.pcm
                    val sampleCount = pcm.size / 2
                    if (sampleCount <= 0) continue

                    val frameStartSamples = frame.positionMs * SAMPLES_PER_MS
                    if (nextSamplePosSamples == Long.MIN_VALUE || kotlin.math.abs(frameStartSamples - nextSamplePosSamples) > MAX_CONTIGUOUS_DRIFT_SAMPLES) {
                        bufferedSamples = 0
                        nextSamplePosSamples = frameStartSamples
                    }
                    var windowStartSample = nextSamplePosSamples - bufferedSamples

                    for (s in 0 until sampleCount) {
                        val byteIdx = s * 2
                        val lo = pcm[byteIdx].toInt() and 0xFF
                        val hi = pcm[byteIdx + 1].toInt()
                        val sample = (hi shl 8) or lo
                        floatBuf[bufferedSamples++] = sample / 32768.0f

                        if (bufferedSamples == SileroVad.WINDOW_SAMPLES) {
                            val windowPosMs = windowStartSample / SAMPLES_PER_MS
                            if (windowPosMs >= windowEndMs) break@frameLoop
                            val prob = vad.scoreWindow(floatBuf, 0)
                            if (windowPosMs >= windowStartMs) {
                                val binIdx = ((windowPosMs - windowStartMs) / SileroVad.WINDOW_MS).toInt()
                                if (binIdx in 0 until totalBins) {
                                    probs[binIdx] = prob
                                    if (prob >= SPEECH_BIN_THRESHOLD) speechBins++
                                }
                            }
                            windowStartSample += SileroVad.WINDOW_SAMPLES
                            bufferedSamples = 0
                        }
                    }
                    nextSamplePosSamples = windowStartSample + bufferedSamples

                    val progress = 0.15f + 0.75f * ((frame.positionMs - windowStartMs).toFloat() / clampedDuration.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
                    onProgress?.invoke(progress)
                }

                PikoLog.d(
                    TAG,
                    "Extracted single-window VAD curve: ${logFile(fileId, fileName)}, mediaId=${activeMediaId ?: "origin"}, " +
                        "window=[$windowStartMs..$windowEndMs], bins=$totalBins, speechBins=$speechBins",
                )
                VadSpeechCurve(
                    windowStartMs = windowStartMs,
                    binMs = SileroVad.WINDOW_MS.toInt(),
                    probabilities = probs,
                    speechRatio = speechBins.toFloat() / totalBins.toFloat(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                PikoLog.w(TAG, "Single-window VAD extraction failed for ${logFile(fileId, fileName)}", t)
                null
            } finally {
                withContext(NonCancellable) {
                    runCatching { reader?.close() }
                    runCatching { source?.close() }
                }
            }
        }
    }

    private suspend fun chooseWindowStartMs(
        isLocalPlayback: Boolean,
        mediaInfo: PlayableMediaInfo?,
        activeMediaId: String?,
        playheadMs: Long,
        durationMillis: Long,
        windowDurationMs: Long,
    ): Long {
        val halfWin = windowDurationMs / 2L
        val defaultStart = (playheadMs - halfWin).coerceAtLeast(0L)
        if (isLocalPlayback || mediaInfo == null || durationMillis <= 0L) {
            return defaultStart
        }
        val totalBytes = mediaInfo.sizeBytes.takeIf { it > 0L } ?: return defaultStart
        val cachedRanges = runCatching { repository.cachedByteRanges(mediaInfo, activeMediaId) }.getOrDefault(emptyList())
        if (cachedRanges.isEmpty()) return defaultStart

        val cachedTimeWindows = cachedRanges.mapNotNull { range ->
            val startMs = ((range.first.toDouble() / totalBytes.toDouble()) * durationMillis.toDouble()).toLong()
            val endMs = (((range.last + 1L).toDouble() / totalBytes.toDouble()) * durationMillis.toDouble()).toLong()
            if (endMs - startMs >= MIN_WINDOW_MS) startMs..endMs else null
        }
        if (cachedTimeWindows.isEmpty()) return defaultStart

        // 按区间内可容纳的 50s 子窗口距 defaultStart 的最小位移选择（全片连续缓存时位移为 0，直接贴合当前播放点）
        val bestStart = cachedTimeWindows
            .map { interval ->
                val clamped = defaultStart.coerceIn(interval.first, (interval.last - windowDurationMs).coerceAtLeast(interval.first))
                clamped to abs(clamped - defaultStart)
            }
            .filter { (_, shift) -> shift <= CACHE_PICK_RADIUS_MS }
            .minByOrNull { (_, shift) -> shift }
            ?.first
        return bestStart ?: defaultStart
    }

    companion object {
        private const val TAG = "VadSubtitleAligner"
        const val DEFAULT_WINDOW_DURATION_MS = 50_000L
        const val MIN_WINDOW_MS = 20_000L
        const val DEFAULT_SEARCH_RADIUS_MS = 180_000L
        const val EXPANDED_SEARCH_RADIUS_MS = 600_000L
        private const val CACHE_PICK_RADIUS_MS = 90_000L
        private const val FRAME_APPROX_MS = 100L
        private const val SAMPLES_PER_MS = 16L
        private const val MAX_CONTIGUOUS_DRIFT_SAMPLES = 1_600L
        private const val SPEECH_BIN_THRESHOLD = 0.25f
        private const val MAX_CACHED_CURVES = 4

        /**
         * 纯算法核心：根据单窗 VAD 语音曲线与目标对白列表，在 `searchCenterOffsetB ± searchRadiusMs` 内做互相关对齐。
         */
        fun alignWithSpeechCurve(
            curve: VadSpeechCurve,
            cues: List<SubtitleCueItem>,
            scaleA: Double = 1.0,
            searchCenterOffsetB: Long = 0L,
            searchRadiusMs: Long = DEFAULT_SEARCH_RADIUS_MS,
        ): AlignmentResult = SubtitleFftAligner.alignSignalWindowWithCues(
            referenceWindow = curve.probabilities,
            referenceOriginMs = curve.windowStartMs,
            targetCues = cues,
            scaleA = scaleA,
            searchCenterOffsetB = searchCenterOffsetB,
            searchRadiusMs = searchRadiusMs,
            binMs = curve.binMs,
        )
    }
}
