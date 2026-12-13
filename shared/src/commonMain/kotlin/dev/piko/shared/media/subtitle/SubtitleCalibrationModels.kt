package dev.piko.shared.media.subtitle

import dev.piko.shared.data.LeasedFile
import dev.piko.shared.data.LocalLocation
import dev.piko.shared.media.player.MediaTrack
import kotlin.math.abs
import kotlinx.serialization.Serializable

sealed interface SubtitleOrigin {
    data object Online : SubtitleOrigin
    data class Drive(val fileId: String, val localPath: String? = null) : SubtitleOrigin
    data class Local(val path: String) : SubtitleOrigin
    data class ExtractedEmbedded(val trackNumber: Int, val codecId: String? = null) : SubtitleOrigin
}

data class ActiveSubtitleTextHandle(
    val subtitleKey: String,
    val origin: SubtitleOrigin,
    val originalFileName: String,
    val format: SubtitleFormat,
    val detectedLanguage: String?,
    val originalUtf8Bytes: ByteArray?,
    val originalHasUtf8Bom: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ActiveSubtitleTextHandle) return false
        return subtitleKey == other.subtitleKey &&
            origin == other.origin &&
            originalFileName == other.originalFileName &&
            format == other.format &&
            detectedLanguage == other.detectedLanguage &&
            originalHasUtf8Bom == other.originalHasUtf8Bom &&
            when {
                originalUtf8Bytes == null && other.originalUtf8Bytes == null -> true
                originalUtf8Bytes != null && other.originalUtf8Bytes != null ->
                    originalUtf8Bytes.contentEquals(other.originalUtf8Bytes)
                else -> false
            }
    }

    override fun hashCode(): Int {
        var result = subtitleKey.hashCode()
        result = 31 * result + origin.hashCode()
        result = 31 * result + originalFileName.hashCode()
        result = 31 * result + format.hashCode()
        result = 31 * result + (detectedLanguage?.hashCode() ?: 0)
        result = 31 * result + (originalUtf8Bytes?.contentHashCode() ?: 0)
        result = 31 * result + originalHasUtf8Bom.hashCode()
        return result
    }
}

@Serializable
data class SubtitleCalibrationAnchor(
    val subtitleMs: Long,
    val videoMs: Long,
    val cueText: String? = null,
)

enum class PreviewSource {
    SubDelayOnly,
    RewrittenInlineStream,
}

data class SubtitleCalibrationSession(
    val videoKey: String,
    val subtitleKey: String,
    val handle: ActiveSubtitleTextHandle?,
    val isImageTrack: Boolean,
    val scaleA: Double = 1.0,
    val bakedScaleA: Double = 1.0,
    val bakedOffsetB: Long = 0L,
    val subDelayDeltaMs: Long = 0L,
    val anchors: List<SubtitleCalibrationAnchor> = emptyList(),
    val previewSource: PreviewSource = PreviewSource.SubDelayOnly,
    val isAutoRemembered: Boolean = false,
) {
    val effectiveOffsetB: Long
        get() = bakedOffsetB + subDelayDeltaMs

    val hasSlope: Boolean
        get() = abs(scaleA - 1.0) >= 1e-7

    val isCalibrated: Boolean
        get() = hasSlope || effectiveOffsetB != 0L
}

object SubtitleCalibrationKeys {
    fun videoKey(
        fileId: String,
        localPath: String?,
        gcid: String?,
        isLeased: Boolean = LeasedFile.isLeased(fileId),
    ): String {
        val trimmedGcid = gcid?.trim()?.uppercase().orEmpty()
        if (isLeased && trimmedGcid.isNotEmpty()) {
            return "gcid:$trimmedGcid"
        }
        if (fileId.isNotBlank() && !LocalLocation.isLocal(fileId)) {
            return "drive:$fileId"
        }
        val rawLocal = localPath?.takeIf { it.isNotBlank() } ?: fileId
        return "local:${normalizeLocalPath(rawLocal)}"
    }

    fun driveSubtitleKey(fileId: String): String = "drive:$fileId"

    fun localSubtitleKey(path: String): String = "local:${normalizeLocalPath(path)}"

    fun embeddedSubtitleKey(track: MediaTrack): String {
        val streamPart = track.streamIndex?.toString() ?: "-1"
        val langPart = track.language?.trim()?.lowercase().orEmpty()
        val titlePart = track.title?.trim().orEmpty()
        val codecPart = track.codec?.trim()?.lowercase().orEmpty()
        return "embedded:$streamPart:$langPart:$titlePart:$codecPart"
    }

    fun extractedEmbeddedSubtitleKey(
        trackNumber: Int,
        language: String?,
        title: String?,
        codecId: String?,
    ): String {
        val langPart = language?.trim()?.lowercase().orEmpty()
        val titlePart = title?.trim().orEmpty()
        val codecPart = codecId?.trim()?.lowercase().orEmpty()
        return "extracted:$trackNumber:$langPart:$titlePart:$codecPart"
    }

    fun isCloudSyncableKey(videoKey: String, subtitleKey: String): Boolean =
        videoKey.isNotBlank() &&
            subtitleKey.isNotBlank() &&
            !videoKey.startsWith("local:") &&
            !subtitleKey.startsWith("local:")

    internal fun normalizeLocalPath(path: String): String =
        path.trim().replace('\\', '/')
}
