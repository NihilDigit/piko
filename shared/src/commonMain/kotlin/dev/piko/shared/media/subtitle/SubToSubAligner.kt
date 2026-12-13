package dev.piko.shared.media.subtitle

import dev.piko.shared.i18n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ReferenceSubtitleOption(
    val id: String,
    val displayLabel: String,
    val language: String?,
    val lowConfidenceSource: Boolean,
    val loadUtf8: suspend () -> Pair<ByteArray, SubtitleFormat>?,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ReferenceSubtitleOption) return false
        return id == other.id &&
            displayLabel == other.displayLabel &&
            language == other.language &&
            lowConfidenceSource == other.lowConfidenceSource
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + displayLabel.hashCode()
        result = 31 * result + (language?.hashCode() ?: 0)
        result = 31 * result + lowConfidenceSource.hashCode()
        return result
    }
}

/**
 * 轻量自动对齐：参考字幕对错位字幕（零视频流量、< 1 秒），复用 [SubtitleFftAligner]。
 * 对在线搜索的其它语言候选字幕标记 `lowConfidenceSource = true`，强制确认预览而非静默覆盖。
 */
object SubToSubAligner {
    suspend fun align(
        targetCues: List<SubtitleCueItem>,
        referenceOption: ReferenceSubtitleOption,
        allowRateSearch: Boolean = true,
        refineFineWindow: Boolean = true,
    ): AlignmentResult {
        if (targetCues.isEmpty()) {
            return AlignmentResult(
                confidence = AlignmentConfidence.Low,
                best = null,
                reason = tr("当前字幕没有可对齐的对白", "Current subtitle has no dialogue cues", "現在の字幕に対話行がありません", "현재 자막에 대사가 없습니다", "目前字幕沒有可對齊的對白"),
            )
        }
        val (refBytes, refFormat) = try {
            referenceOption.loadUtf8()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: return AlignmentResult(
            confidence = AlignmentConfidence.Low,
            best = null,
            reason = tr("无法读取参考字幕内容", "Unable to read reference subtitle", "参照字幕を読み込めません", "참조 자막을 읽을 수 없습니다", "無法讀取參考字幕內容"),
        )

        return withContext(Dispatchers.Default) {
            val refCues = SubtitleCueIndex.parse(refBytes, refFormat)
            val result = SubtitleFftAligner.alignCueStreams(
                referenceCues = refCues,
                targetCues = targetCues,
                allowRateSearch = allowRateSearch,
                refineFineWindow = refineFineWindow,
            )
            if (referenceOption.lowConfidenceSource && result.confidence == AlignmentConfidence.High) {
                result.copy(
                    confidence = AlignmentConfidence.Medium,
                    requiresConfirmation = true,
                )
            } else {
                result
            }
        }
    }
}
