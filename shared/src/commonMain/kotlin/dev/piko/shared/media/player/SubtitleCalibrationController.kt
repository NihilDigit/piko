package dev.piko.shared.media.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.piko.shared.data.LeasedFile
import dev.piko.shared.data.SubtitleCalibrationProfileStore
import dev.piko.shared.i18n.tr
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFile
import dev.piko.shared.media.MediaService
import dev.piko.shared.media.PlayableMediaInfo
import dev.piko.shared.media.RandomAccessMediaSource
import dev.piko.shared.media.subtitle.ActiveSubtitleTextHandle
import dev.piko.shared.media.subtitle.AlignmentCandidate
import dev.piko.shared.media.subtitle.AlignmentConfidence
import dev.piko.shared.media.subtitle.AlignmentResult
import dev.piko.shared.media.subtitle.DriveSubtitleSaveResult
import dev.piko.shared.media.subtitle.DriveSubtitleSaver
import dev.piko.shared.media.subtitle.LinearFitResult
import dev.piko.shared.media.subtitle.PreviewSource
import dev.piko.shared.media.subtitle.ReferenceSubtitleOption
import dev.piko.shared.media.subtitle.SaveConflictProbe
import dev.piko.shared.media.subtitle.SaveConflictStrategy
import dev.piko.shared.media.subtitle.SubToSubAligner
import dev.piko.shared.media.subtitle.SubtitleCalibrationAnchor
import dev.piko.shared.media.subtitle.SubtitleCalibrationKeys
import dev.piko.shared.media.subtitle.SubtitleCalibrationMath
import dev.piko.shared.media.subtitle.SubtitleCalibrationSession
import dev.piko.shared.media.subtitle.SubtitleCueIndex
import dev.piko.shared.media.subtitle.SubtitleCueItem
import dev.piko.shared.media.subtitle.SubtitleFormat
import dev.piko.shared.media.subtitle.SubtitleOrigin
import dev.piko.shared.media.subtitle.SubtitleRatePreset
import dev.piko.shared.media.subtitle.SubtitleTimelineRewriter
import dev.piko.shared.media.subtitle.VadSubtitleAligner
import io.github.nihildigit.pikpak.PikPakClient
import kotlin.math.abs
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class SubtitleSaveActionKind {
    None,
    SaveOnlineToDrive,
    BakeDriveSubtitle,
    ExportOnly,
}

data class SubtitleCalibrationFeedback(
    val message: String,
    val canUndo: Boolean = false,
)

data class VadAlignmentUiState(
    val available: Boolean = false,
    val isRunning: Boolean = false,
    val progress: Float = 0f,
    val candidates: List<AlignmentCandidate> = emptyList(),
    val lowConfidenceMessage: String? = null,
    val canExpandRange: Boolean = false,
)

data class SubToSubAlignmentUiState(
    val isRunning: Boolean = false,
    val referenceLabel: String? = null,
    val candidates: List<AlignmentCandidate> = emptyList(),
    val pendingConfirmation: AlignmentCandidate? = null,
    val errorMessage: String? = null,
)

internal class MountedSubtitleEntry(
    val subtitleKey: String,
    val origin: SubtitleOrigin,
    val originalFileName: String,
    val displayTitle: String,
    val format: SubtitleFormat?,
    val detectedLanguage: String?,
    val originalUtf8Bytes: ByteArray?,
    val originalHasUtf8Bom: Boolean = false,
    var currentPreviewUrl: String,
    val isImage: Boolean = false,
    val preBakedInMount: Boolean = false,
)

private data class CalibrationUndoSnapshot(
    val subtitleKey: String,
    val scaleA: Double,
    val offsetB: Long,
    val anchors: List<SubtitleCalibrationAnchor>,
)

/**
 * 播放器字幕校准控制器：管理文本源句柄、Layer 1 自动记忆、无损热替换预览、
 * 按句对齐 / 双点锚点 / 帧率预设 / 参考字幕 FFT / 单窗 VAD 以及 Layer 2 存回网盘热更新。
 */
internal class SubtitleCalibrationController(
    private val repository: MediaService,
    private val backend: PlaybackBackend,
    private val scope: CoroutineScope,
    private val calibrationStore: SubtitleCalibrationProfileStore?,
    private val driveSubtitleSaver: DriveSubtitleSaver?,
    private val resolveVideoParentId: (suspend (fileId: String) -> String?)?,
    private val isTargetFolderLocked: ((account: String, folderId: String) -> Boolean)?,
    private val readLocalFileBytes: (suspend (path: String, maxBytes: Int) -> ByteArray?)?,
    aiSubtitleDecoder: AiSubtitlePcmDecoder?,
    aiSubtitleVadFactory: (() -> SileroVad?)?,
    openLocalRandomAccess: (suspend (String) -> RandomAccessMediaSource?)?,
    private val fileIdProvider: () -> String,
    private val fileTitleProvider: () -> String,
    private val localPathProvider: () -> String?,
    private val isLocalPlaybackProvider: () -> Boolean,
    private val mediaInfoProvider: () -> PlayableMediaInfo?,
    private val durationMillisProvider: () -> Long,
    private val positionMillisProvider: () -> Long,
    private val accountClientProvider: () -> PikPakClient?,
    private val playlistSubtitlesProvider: () -> List<SubtitleRef>,
    private val onRegisterStream: (AutoCloseable) -> Unit,
    private val onRetireStream: (String) -> Unit = {},
    private val onSubtitleDelayStateChanged: (Long) -> Unit,
    private val onUpdateManualInlineBytes: (url: String, newUrl: String, bakedBytes: ByteArray) -> Unit,
    private val onUpdateManualDriveSaved: (oldUrl: String, newUrl: String, newFileId: String, newName: String, bakedBytes: ByteArray) -> Unit,
) {
    private val vadAligner = VadSubtitleAligner(
        repository = repository,
        decoder = aiSubtitleDecoder,
        vadFactory = aiSubtitleVadFactory,
        openLocalRandomAccess = openLocalRandomAccess,
    )

    private val fileSessionsByKey = LinkedHashMap<String, SubtitleCalibrationSession>()
    private var _session by mutableStateOf<SubtitleCalibrationSession?>(null)
    var session: SubtitleCalibrationSession?
        get() = _session
        private set(value) {
            _session = value
            if (value != null) {
                fileSessionsByKey[value.subtitleKey] = value
            }
        }

    var activeCues by mutableStateOf<List<SubtitleCueItem>>(emptyList())
        private set

    var isLoadingCues by mutableStateOf(false)
        private set

    var availableReferenceSubtitles by mutableStateOf<List<ReferenceSubtitleOption>>(emptyList())
        private set

    var vadState by mutableStateOf(VadAlignmentUiState(available = aiSubtitleDecoder != null && aiSubtitleVadFactory != null))
        private set

    var subToSubState by mutableStateOf(SubToSubAlignmentUiState())
        private set

    var isSaving by mutableStateOf(false)
        private set

    private val _feedback = MutableSharedFlow<SubtitleCalibrationFeedback>(extraBufferCapacity = 8)
    val feedback: SharedFlow<SubtitleCalibrationFeedback> = _feedback.asSharedFlow()

    private val mountedByUrl = LinkedHashMap<String, MountedSubtitleEntry>()
    private val mountedByKey = LinkedHashMap<String, MountedSubtitleEntry>()
    private var lastSyncedTrackSignature: String? = null
    private var pendingHotSwapUrl: String? = null
    private var pendingHotSwapReplacedUrl: String? = null
    private var pendingHotSwapOldTrackId: String? = null
    private var pendingHotSwapPreExistingTrackIds: Set<String> = emptySet()
    private var pendingHotSwapSession: SubtitleCalibrationSession? = null
    private val supersededHotSwapUrls = HashSet<String>()
    private var persistDebounceJob: Job? = null
    private var hotSwapJob: Job? = null
    private var vadJob: Job? = null
    private var subToSubJob: Job? = null
    private var cueLoadJob: Job? = null
    private var undoSnapshot: CalibrationUndoSnapshot? = null
    private var resolvedParentIdCache: Pair<String, String?>? = null
    private val sessionSavedFileNames = LinkedHashMap<String, String>()
    private var preservedSessionBeforeStreamReset: SubtitleCalibrationSession? = null

    val canUndo: Boolean
        get() = undoSnapshot != null && undoSnapshot?.subtitleKey == session?.subtitleKey

    val hasUnsavedOnlineCalibration: Boolean
        get() {
            val s = session ?: return false
            val origin = s.handle?.origin ?: return false
            return origin is SubtitleOrigin.Online && s.isCalibrated
        }

    fun isSavedInCurrentSession(subtitleKey: String?): Boolean {
        if (subtitleKey == null || !subtitleKey.startsWith("drive:")) return false
        val id = subtitleKey.removePrefix("drive:")
        return id in sessionSavedFileNames
    }

    fun saveActionKind(): SubtitleSaveActionKind {
        val s = session ?: return SubtitleSaveActionKind.None
        if (s.isImageTrack || s.handle == null) return SubtitleSaveActionKind.None
        val origin = s.handle.origin
        val fileId = fileIdProvider()
        val isCloudWritableVideo = !isLocalPlaybackProvider() &&
            fileId.isNotBlank() &&
            !LeasedFile.isLeased(fileId) &&
            driveSubtitleSaver != null &&
            accountClientProvider() != null
        return when {
            origin is SubtitleOrigin.Online -> {
                if (isCloudWritableVideo) SubtitleSaveActionKind.SaveOnlineToDrive else SubtitleSaveActionKind.ExportOnly
            }
            origin is SubtitleOrigin.Drive -> {
                if (s.isCalibrated) {
                    if (isCloudWritableVideo) SubtitleSaveActionKind.BakeDriveSubtitle else SubtitleSaveActionKind.ExportOnly
                } else {
                    SubtitleSaveActionKind.None
                }
            }
            origin is SubtitleOrigin.Local || origin is SubtitleOrigin.ExtractedEmbedded -> {
                if (isCloudWritableVideo) SubtitleSaveActionKind.SaveOnlineToDrive else SubtitleSaveActionKind.ExportOnly
            }
            else -> SubtitleSaveActionKind.None
        }
    }

    fun resetForNewFile() {
        persistDebounceJob?.cancel()
        hotSwapJob?.cancel()
        vadJob?.cancel()
        subToSubJob?.cancel()
        cueLoadJob?.cancel()
        vadAligner.clearSessionCache()
        mountedByUrl.clear()
        mountedByKey.clear()
        fileSessionsByKey.clear()
        sessionSavedFileNames.clear()
        resolvedParentIdCache = null
        lastSyncedTrackSignature = null
        pendingHotSwapUrl = null
        pendingHotSwapReplacedUrl = null
        pendingHotSwapOldTrackId = null
        pendingHotSwapPreExistingTrackIds = emptySet()
        pendingHotSwapSession = null
        supersededHotSwapUrls.clear()
        preservedSessionBeforeStreamReset = null
        undoSnapshot = null
        session = null
        activeCues = emptyList()
        vadState = vadState.copy(isRunning = false, progress = 0f, candidates = emptyList(), lowConfidenceMessage = null, canExpandRange = false)
        subToSubState = SubToSubAlignmentUiState()
        availableReferenceSubtitles = emptyList()
    }

    fun onQualityOrStreamReset() {
        vadJob?.cancel()
        hotSwapJob?.cancel()
        pendingHotSwapUrl = null
        pendingHotSwapReplacedUrl = null
        pendingHotSwapOldTrackId = null
        pendingHotSwapPreExistingTrackIds = emptySet()
        pendingHotSwapSession = null
        supersededHotSwapUrls.clear()
        vadState = vadState.copy(isRunning = false, progress = 0f, candidates = emptyList(), lowConfidenceMessage = null)
        if (session != null) {
            preservedSessionBeforeStreamReset = session
        }
        lastSyncedTrackSignature = null
    }

    fun release() {
        resetForNewFile()
    }

    fun registerMountedSubtitle(entry: MountedSubtitleEntry) {
        mountedByUrl[entry.currentPreviewUrl] = entry
        mountedByKey[entry.subtitleKey] = entry
        refreshReferenceOptions()
    }

    fun hasPendingHotSwap(): Boolean = pendingHotSwapUrl != null

    fun isStreamUrlMounted(url: String): Boolean =
        url.isNotEmpty() && (url in mountedByUrl || url == pendingHotSwapUrl)

    private fun beginHotSwap(
        newUrl: String,
        replacedUrl: String,
        nextSession: SubtitleCalibrationSession,
    ) {
        pendingHotSwapUrl?.takeIf { it.isNotEmpty() && it != newUrl }?.let { supersededHotSwapUrls += it }
        pendingHotSwapReplacedUrl?.takeIf { it.isNotEmpty() && it != newUrl }?.let { supersededHotSwapUrls += it }
        pendingHotSwapUrl = newUrl
        pendingHotSwapReplacedUrl = replacedUrl
        pendingHotSwapOldTrackId = backend.selectedSubtitleTrackId
        pendingHotSwapPreExistingTrackIds = backend.subtitleTracks.mapTo(HashSet()) { it.id }
        pendingHotSwapSession = nextSession
    }

    /**
     * 当 `backend.subtitleTracks` 或 `backend.selectedSubtitleTrackId` 更新时调用：
     * 1. 处理含斜率热替换的「挂新 -> 选中 -> 移除旧轨」事务；
     * 2. 匹配当前选中的轨道并从 Layer 1 恢复自动记忆偏移。
     */
    fun onBackendTracksUpdated(
        tracks: List<MediaTrack>,
        selectedTrackId: String?,
        pendingManualSelection: Boolean,
    ) {
        val hotUrl = pendingHotSwapUrl
        if (supersededHotSwapUrls.isNotEmpty()) {
            val orphans = tracks.filter {
                it.isExternal && it.externalFilename != null && it.externalFilename != hotUrl && it.externalFilename in supersededHotSwapUrls
            }
            for (orphan in orphans) {
                val orphanUrl = orphan.externalFilename ?: continue
                supersededHotSwapUrls.remove(orphanUrl)
                backend.removeSubtitle(orphan.id)
                onRetireStream(orphanUrl)
            }
        }
        if (hotUrl != null) {
            val newTrack = tracks.lastOrNull { it.isExternal && it.externalFilename == hotUrl }
                ?: tracks.lastOrNull {
                    it.isExternal &&
                        it.externalFilename == null &&
                        it.id !in pendingHotSwapPreExistingTrackIds &&
                        it.title == pendingHotSwapSession?.handle?.displayTitleOrName()
                }
            if (newTrack != null) {
                val oldId = pendingHotSwapOldTrackId
                val replacedUrl = pendingHotSwapReplacedUrl
                val nextSession = pendingHotSwapSession
                pendingHotSwapUrl = null
                pendingHotSwapReplacedUrl = null
                pendingHotSwapOldTrackId = null
                pendingHotSwapPreExistingTrackIds = emptySet()
                pendingHotSwapSession = null
                backend.selectSubtitleTrack(newTrack.id)
                if (oldId != null && oldId != newTrack.id) {
                    backend.removeSubtitle(oldId)
                }
                if (!replacedUrl.isNullOrEmpty() && replacedUrl != hotUrl) {
                    supersededHotSwapUrls.remove(replacedUrl)
                    onRetireStream(replacedUrl)
                }
                backend.setSubtitleDelay(nextSession?.subDelayDeltaMs ?: 0L)
                onSubtitleDelayStateChanged(nextSession?.subDelayDeltaMs ?: 0L)
                if (nextSession != null) {
                    session = nextSession
                    lastSyncedTrackSignature = trackSignature(newTrack)
                }
                return
            }
        }

        if (pendingManualSelection) return
        val selectedTrack = selectedTrackId?.let { id -> tracks.firstOrNull { it.id == id } }
        if (selectedTrack == null) {
            if (session != null) {
                hotSwapJob?.cancel()
                cueLoadJob?.cancel()
                isLoadingCues = false
                vadJob?.cancel()
                subToSubJob?.cancel()
                lastSyncedTrackSignature = null
                session = null
                activeCues = emptyList()
                refreshReferenceOptions()
            }
            return
        }
        val sig = trackSignature(selectedTrack)
        if (sig == lastSyncedTrackSignature && session != null) return
        lastSyncedTrackSignature = sig
        activateSessionForTrack(selectedTrack)
    }

    fun findPreferredExternalTrack(tracks: List<MediaTrack>): MediaTrack? {
        val videoKey = currentVideoKey()
        val preferredKey = calibrationStore?.getPreferredSubtitleKey(videoKey) ?: return null
        val mounted = mountedByKey[preferredKey] ?: return null
        return tracks.firstOrNull { track ->
            track.isExternal && (
                track.externalFilename == mounted.currentPreviewUrl ||
                    track.title == mounted.displayTitle ||
                    track.title == mounted.originalFileName
                )
        }
    }

    private fun activateSessionForTrack(track: MediaTrack) {
        hotSwapJob?.cancel()
        cueLoadJob?.cancel()
        isLoadingCues = false
        vadJob?.cancel()
        subToSubJob?.cancel()
        val mounted = resolveMountedEntry(track)
        val videoKey = currentVideoKey()
        val subtitleKey = mounted?.subtitleKey ?: SubtitleCalibrationKeys.embeddedSubtitleKey(track)
        val isImage = track.isImage || mounted?.isImage == true
        val handle = if (!isImage && mounted?.format != null) {
            ActiveSubtitleTextHandle(
                subtitleKey = subtitleKey,
                origin = mounted.origin,
                originalFileName = mounted.originalFileName,
                format = mounted.format,
                detectedLanguage = mounted.detectedLanguage,
                originalUtf8Bytes = mounted.originalUtf8Bytes,
                originalHasUtf8Bom = mounted.originalHasUtf8Bom,
            )
        } else {
            null
        }

        val preserved = preservedSessionBeforeStreamReset?.takeIf { it.subtitleKey == subtitleKey }
        if (preserved != null) {
            preservedSessionBeforeStreamReset = null
            val restoredHandle = handle ?: preserved.handle
            if (preserved.previewSource == PreviewSource.RewrittenInlineStream &&
                mounted?.preBakedInMount != true &&
                !isImage &&
                restoredHandle != null
            ) {
                session = preserved.copy(
                    handle = restoredHandle,
                    bakedScaleA = 1.0,
                    bakedOffsetB = 0L,
                    subDelayDeltaMs = 0L,
                    previewSource = PreviewSource.SubDelayOnly,
                )
                refreshReferenceOptions()
                applyLinearParameters(
                    targetScaleA = preserved.scaleA,
                    targetOffsetB = preserved.effectiveOffsetB,
                    anchors = preserved.anchors,
                    recordUndo = false,
                    autoRemembered = preserved.isAutoRemembered,
                    persistToLayer1 = false,
                )
                return
            }
            val restoredSession = preserved.copy(handle = restoredHandle)
            session = restoredSession
            refreshReferenceOptions()
            backend.setSubtitleDelay(restoredSession.subDelayDeltaMs)
            onSubtitleDelayStateChanged(restoredSession.subDelayDeltaMs)
            return
        }

        val inMemory = fileSessionsByKey[subtitleKey]?.takeIf { it.videoKey == videoKey }
        if (inMemory != null) {
            val restoredHandle = handle ?: inMemory.handle
            val currentMountedUrl = mounted?.currentPreviewUrl
            val trackMatchesPreview = inMemory.previewSource != PreviewSource.RewrittenInlineStream ||
                track.externalFilename == null ||
                track.externalFilename == currentMountedUrl
            if (trackMatchesPreview) {
                val restoredSession = inMemory.copy(handle = restoredHandle)
                session = restoredSession
                refreshReferenceOptions()
                backend.setSubtitleDelay(restoredSession.subDelayDeltaMs)
                onSubtitleDelayStateChanged(restoredSession.subDelayDeltaMs)
                return
            } else if (!isImage && restoredHandle != null) {
                session = inMemory.copy(
                    handle = restoredHandle,
                    bakedScaleA = 1.0,
                    bakedOffsetB = 0L,
                    subDelayDeltaMs = 0L,
                    previewSource = PreviewSource.SubDelayOnly,
                )
                refreshReferenceOptions()
                applyLinearParameters(
                    targetScaleA = inMemory.scaleA,
                    targetOffsetB = inMemory.effectiveOffsetB,
                    anchors = inMemory.anchors,
                    recordUndo = false,
                    autoRemembered = inMemory.isAutoRemembered,
                    persistToLayer1 = false,
                )
                return
            }
        }

        val isOnline = mounted?.origin is SubtitleOrigin.Online
        val stored = if (!isOnline) calibrationStore?.getProfile(videoKey, subtitleKey) else null
        val restoredScale = if (!isImage && stored != null && abs(stored.scaleA - 1.0) >= 1e-7) stored.scaleA else 1.0
        val restoredOffset = stored?.offsetB ?: 0L
        val restoredAnchors = if (!isImage) stored?.anchors.orEmpty() else emptyList()

        val initialSession = SubtitleCalibrationSession(
            videoKey = videoKey,
            subtitleKey = subtitleKey,
            handle = handle,
            isImageTrack = isImage,
            scaleA = restoredScale,
            bakedScaleA = 1.0,
            bakedOffsetB = 0L,
            subDelayDeltaMs = 0L,
            anchors = restoredAnchors,
            previewSource = PreviewSource.SubDelayOnly,
            isAutoRemembered = stored != null && (abs(restoredScale - 1.0) >= 1e-7 || restoredOffset != 0L),
        )
        session = initialSession
        activeCues = emptyList()
        undoSnapshot = null
        refreshReferenceOptions()

        if (stored != null && (abs(restoredScale - 1.0) >= 1e-7 || restoredOffset != 0L)) {
            if (!isImage && handle != null && (abs(restoredScale - 1.0) >= 1e-7 || abs(restoredOffset) > SUBTITLE_DELAY_MAX_MILLIS)) {
                applyLinearParameters(
                    targetScaleA = restoredScale,
                    targetOffsetB = restoredOffset,
                    anchors = restoredAnchors,
                    recordUndo = false,
                    autoRemembered = true,
                    persistToLayer1 = false,
                )
            } else {
                val clamped = clampSubtitleDelayMillis(restoredOffset)
                session = initialSession.copy(subDelayDeltaMs = clamped)
                backend.setSubtitleDelay(clamped)
                onSubtitleDelayStateChanged(clamped)
            }
        } else {
            backend.setSubtitleDelay(0L)
            onSubtitleDelayStateChanged(0L)
        }
    }

    /**
     * 常规 `±0.2s` / `±1s` / `Z / X` 偏移调节：
     * 当处于纯平移模式时走零延迟 `sub-delay`；当处于已烘焙斜率模式时仅更新增量 `δ`，不重烘焙。
     */
    fun onManualDelayChanged(newDelayMillis: Long) {
        val current = session
        if (current == null) {
            val clamped = clampSubtitleDelayMillis(newDelayMillis)
            backend.setSubtitleDelay(clamped)
            onSubtitleDelayStateChanged(clamped)
            return
        }
        val clampedDelta = clampSubtitleDelayMillis(newDelayMillis)
        val totalOffset = current.bakedOffsetB + clampedDelta
        if ((current.hasSlope || current.previewSource == PreviewSource.RewrittenInlineStream) &&
            newDelayMillis != clampedDelta &&
            current.handle != null
        ) {
            // 超出 mpv ±600s 范围时重新烘焙
            applyLinearParameters(
                targetScaleA = current.scaleA,
                targetOffsetB = current.bakedOffsetB + newDelayMillis,
                anchors = current.anchors,
                recordUndo = false,
                autoRemembered = true,
                persistToLayer1 = true,
            )
            return
        }
        val updated = current.copy(
            subDelayDeltaMs = clampedDelta,
            isAutoRemembered = current.originAllowsAutoMemory(),
        )
        session = updated
        backend.setSubtitleDelay(clampedDelta)
        onSubtitleDelayStateChanged(clampedDelta)
        if (totalOffset == 0L && !updated.hasSlope && updated.anchors.isEmpty()) {
            scheduleTombstonePersist(updated.videoKey, updated.subtitleKey)
        } else {
            scheduleProfilePersist(updated)
        }
    }

    fun ensureCuesLoaded() {
        val s = session ?: return
        val handle = s.handle ?: return
        if (activeCues.isNotEmpty() || isLoadingCues) return
        cueLoadJob?.cancel()
        isLoadingCues = true
        cueLoadJob = scope.launch {
            try {
                val loadedHandle = ensureHandleUtf8Bytes(handle) ?: return@launch
                if (session?.subtitleKey != s.subtitleKey) return@launch
                val bytes = loadedHandle.originalUtf8Bytes ?: return@launch
                val cues = withContext(Dispatchers.Default) {
                    SubtitleCueIndex.parse(bytes, loadedHandle.format)
                }
                if (session?.subtitleKey == s.subtitleKey) {
                    session = session?.copy(handle = loadedHandle)
                    activeCues = cues
                }
            } finally {
                isLoadingCues = false
            }
        }
    }

    fun alignToCue(cue: SubtitleCueItem, playheadMs: Long = positionMillisProvider()) {
        val current = session ?: return
        if (current.isImageTrack) return
        saveUndoSnapshot(current)
        val newOffset = SubtitleCalibrationMath.offsetForCueAlignment(
            playheadMs = playheadMs,
            cueStartMs = cue.startMs,
            scaleA = current.scaleA,
        )
        applyLinearParameters(
            targetScaleA = current.scaleA,
            targetOffsetB = newOffset,
            anchors = current.anchors,
            recordUndo = false,
            autoRemembered = current.originAllowsAutoMemory(),
            persistToLayer1 = true,
        )
        val formatted = formatSubtitleDelayDisplay(newOffset)
        _feedback.tryEmit(
            SubtitleCalibrationFeedback(
                message = tr(
                    "已对齐至该句（偏移 $formatted）",
                    "Aligned to cue ($formatted)",
                    "セリフに合わせました（$formatted）",
                    "대사에 맞춤 ($formatted)",
                    "已對齊至該句（偏移 $formatted）",
                ),
                canUndo = true,
            ),
        )
    }

    fun addAnchorAtPlayhead(cue: SubtitleCueItem? = null, playheadMs: Long = positionMillisProvider()): LinearFitResult? {
        val current = session ?: return null
        if (current.isImageTrack) return null
        val anchor = if (cue != null) {
            SubtitleCalibrationMath.anchorFromCue(
                playheadMs = playheadMs,
                cueStartMs = cue.startMs,
                cueText = cue.plainText,
            )
        } else {
            SubtitleCalibrationMath.anchorFromPlayhead(
                playheadMs = playheadMs,
                scaleA = current.scaleA,
                effectiveOffsetB = current.effectiveOffsetB,
            )
        }
        val nextAnchors = (current.anchors + anchor).sortedBy { it.subtitleMs }
        if (nextAnchors.size < 2) {
            val updated = current.copy(anchors = nextAnchors)
            session = updated
            scheduleProfilePersist(updated)
            return null
        }
        return fitAndApplyAnchors(current, nextAnchors)
    }

    fun removeAnchorAt(index: Int) {
        val current = session ?: return
        if (index !in current.anchors.indices) return
        val nextAnchors = current.anchors.toMutableList().apply { removeAt(index) }
        if (nextAnchors.size >= 2) {
            fitAndApplyAnchors(current, nextAnchors)
        } else {
            val updated = current.copy(anchors = nextAnchors)
            session = updated
            scheduleProfilePersist(updated)
        }
    }

    private fun fitAndApplyAnchors(
        current: SubtitleCalibrationSession,
        nextAnchors: List<SubtitleCalibrationAnchor>,
    ): LinearFitResult {
        val fit = SubtitleCalibrationMath.solveLinearFit(nextAnchors)
        when (fit) {
            is LinearFitResult.Success -> {
                saveUndoSnapshot(current)
                applyLinearParameters(
                    targetScaleA = fit.scaleA,
                    targetOffsetB = fit.offsetB,
                    anchors = nextAnchors,
                    recordUndo = false,
                    autoRemembered = current.originAllowsAutoMemory(),
                    persistToLayer1 = true,
                )
                val desc = SubtitleCalibrationMath.describeRateRatio(fit.scaleA)
                _feedback.tryEmit(
                    SubtitleCalibrationFeedback(
                        message = tr(
                            "双点线性校准完成：$desc",
                            "Linear calibration applied: $desc",
                            "2点線形校正完了：$desc",
                            "선형 보정 완료: $desc",
                            "雙點線性校準完成：$desc",
                        ),
                        canUndo = true,
                    ),
                )
            }
            is LinearFitResult.RejectedTooClose -> {
                _feedback.tryEmit(
                    SubtitleCalibrationFeedback(
                        message = tr(
                            "两个锚点间隔不足 60 秒，请拉大前后片段距离后重试",
                            "Anchors must be at least 60 s apart; pick a wider span",
                            "2つの基準点は60秒以上離して設定してください",
                            "두 기준점 간격은 60초 이상이어야 합니다",
                            "兩個錨點間隔不足 60 秒，請拉大前後片段距離後重試",
                        ),
                    ),
                )
            }
            is LinearFitResult.RejectedOutOfRange -> {
                _feedback.tryEmit(
                    SubtitleCalibrationFeedback(
                        message = tr(
                            "计算速率异常（${SubtitleCalibrationMath.formatScaleFactor(fit.computedScaleA)}），未应用；请重新核对锚点",
                            "Computed rate out of safe range (${SubtitleCalibrationMath.formatScaleFactor(fit.computedScaleA)}); ignored",
                            "算出された速度が異常範囲です（${SubtitleCalibrationMath.formatScaleFactor(fit.computedScaleA)}）",
                            "계산된 속도가 허용 범위를 벗어났습니다 (${SubtitleCalibrationMath.formatScaleFactor(fit.computedScaleA)})",
                            "計算速率異常（${SubtitleCalibrationMath.formatScaleFactor(fit.computedScaleA)}），未套用；請重新核對錨點",
                        ),
                    ),
                )
            }
            LinearFitResult.NotEnoughAnchors -> Unit
        }
        return fit
    }

    fun applyRatePreset(preset: SubtitleRatePreset, pivotPlayheadMs: Long = positionMillisProvider()) {
        val current = session ?: return
        if (current.isImageTrack || current.handle == null) return
        saveUndoSnapshot(current)
        val newOffsetB = SubtitleCalibrationMath.applyRatePresetAtPivot(
            pivotPlayheadMs = pivotPlayheadMs,
            oldScaleA = current.scaleA,
            oldOffsetB = current.effectiveOffsetB,
            newScaleA = preset.scaleA,
        )
        applyLinearParameters(
            targetScaleA = preset.scaleA,
            targetOffsetB = newOffsetB,
            anchors = current.anchors,
            recordUndo = false,
            autoRemembered = current.originAllowsAutoMemory(),
            persistToLayer1 = true,
        )
        val desc = SubtitleCalibrationMath.describeRateRatio(preset.scaleA)
        _feedback.tryEmit(
            SubtitleCalibrationFeedback(
                message = tr("已应用速率：$desc", "Applied rate: $desc", "速度を適用：$desc", "속도 적용됨: $desc", "已套用速率：$desc"),
                canUndo = true,
            ),
        )
    }

    fun resetToOriginalTimeline() {
        val current = session ?: return
        saveUndoSnapshot(current)
        applyLinearParameters(
            targetScaleA = 1.0,
            targetOffsetB = 0L,
            anchors = emptyList(),
            recordUndo = false,
            autoRemembered = false,
            persistToLayer1 = false,
        )
        scheduleTombstonePersist(current.videoKey, current.subtitleKey)
        _feedback.tryEmit(
            SubtitleCalibrationFeedback(
                message = tr("已恢复原始时间轴", "Restored original timeline", "元のタイムラインに戻しました", "원본 타임라인으로 복원했습니다", "已還原原始時間軸"),
                canUndo = true,
            ),
        )
    }

    fun undoLastCalibration() {
        val snap = undoSnapshot ?: return
        val current = session ?: return
        if (snap.subtitleKey != current.subtitleKey) return
        undoSnapshot = null
        applyLinearParameters(
            targetScaleA = snap.scaleA,
            targetOffsetB = snap.offsetB,
            anchors = snap.anchors,
            recordUndo = false,
            autoRemembered = current.originAllowsAutoMemory(),
            persistToLayer1 = true,
        )
    }

    fun runSubToSubAlignment(option: ReferenceSubtitleOption) {
        val current = session ?: return
        val handle = current.handle ?: return
        subToSubJob?.cancel()
        subToSubState = SubToSubAlignmentUiState(isRunning = true, referenceLabel = option.displayLabel)
        subToSubJob = scope.launch {
            try {
                val loadedHandle = ensureHandleUtf8Bytes(handle)
                val targetBytes = loadedHandle?.originalUtf8Bytes
                if (loadedHandle == null || targetBytes == null) {
                    subToSubState = SubToSubAlignmentUiState(
                        errorMessage = tr("无法读取当前字幕内容", "Unable to read current subtitle", "現在の字幕を読み込めません", "현재 자막을 읽을 수 없습니다", "無法讀取目前字幕內容"),
                    )
                    return@launch
                }
                val cues = activeCues.ifEmpty {
                    withContext(Dispatchers.Default) { SubtitleCueIndex.parse(targetBytes, loadedHandle.format) }.also {
                        if (session?.subtitleKey == current.subtitleKey) activeCues = it
                    }
                }
                val result = SubToSubAligner.align(targetCues = cues, referenceOption = option)
                if (session?.subtitleKey != current.subtitleKey) return@launch
                when (result.confidence) {
                    AlignmentConfidence.High -> {
                        val best = result.best
                        if (best != null && !result.requiresConfirmation) {
                            applyAlignmentCandidate(best, sourceLabel = option.displayLabel)
                            subToSubState = SubToSubAlignmentUiState()
                        } else if (best != null) {
                            subToSubState = SubToSubAlignmentUiState(
                                referenceLabel = option.displayLabel,
                                candidates = result.candidates,
                                pendingConfirmation = best,
                            )
                        } else {
                            subToSubState = SubToSubAlignmentUiState(errorMessage = result.reason)
                        }
                    }
                    AlignmentConfidence.Medium -> {
                        subToSubState = SubToSubAlignmentUiState(
                            referenceLabel = option.displayLabel,
                            candidates = result.candidates,
                            pendingConfirmation = result.best,
                        )
                    }
                    AlignmentConfidence.Low -> {
                        subToSubState = SubToSubAlignmentUiState(
                            errorMessage = result.reason ?: tr("未找到可靠的参考匹配", "No reliable match found", "信頼できる一致が見つかりません", "신뢰할 수 있는 일치를 찾지 못했습니다", "未找到可靠的參考匹配"),
                        )
                    }
                }
            } catch (e: CancellationException) {
                subToSubState = SubToSubAlignmentUiState()
                throw e
            }
        }
    }

    fun runSingleWindowVadAlignment(expandedRange: Boolean = false) {
        val current = session ?: return
        val handle = current.handle ?: return
        vadJob?.cancel()
        val radiusMs = if (expandedRange) VadSubtitleAligner.EXPANDED_SEARCH_RADIUS_MS else VadSubtitleAligner.DEFAULT_SEARCH_RADIUS_MS
        vadState = vadState.copy(isRunning = true, progress = 0f, candidates = emptyList(), lowConfidenceMessage = null, canExpandRange = false)
        vadJob = scope.launch {
            try {
                val loadedHandle = ensureHandleUtf8Bytes(handle)
                val targetBytes = loadedHandle?.originalUtf8Bytes
                if (loadedHandle == null || targetBytes == null) {
                    vadState = vadState.copy(
                        isRunning = false,
                        lowConfidenceMessage = tr("无法读取当前字幕内容", "Unable to read current subtitle", "現在の字幕を読み込めません", "현재 자막을 읽을 수 없습니다", "無法讀取目前字幕內容"),
                    )
                    return@launch
                }
                val cues = activeCues.ifEmpty {
                    withContext(Dispatchers.Default) { SubtitleCueIndex.parse(targetBytes, loadedHandle.format) }.also {
                        if (session?.subtitleKey == current.subtitleKey) activeCues = it
                    }
                }
                val selectedAudioId = backend.selectedAudioTrackId
                val audioStreamIdx = backend.audioTracks.indexOfFirst { it.id == selectedAudioId }
                val result = vadAligner.align(
                    fileId = fileIdProvider(),
                    fileName = fileTitleProvider(),
                    isLocalPlayback = isLocalPlaybackProvider(),
                    resolvedLocalPath = localPathProvider(),
                    mediaInfo = mediaInfoProvider(),
                    audioStreamIndex = audioStreamIdx,
                    playheadMs = positionMillisProvider(),
                    durationMillis = durationMillisProvider(),
                    cues = cues,
                    currentScaleA = current.scaleA,
                    currentOffsetB = current.effectiveOffsetB,
                    searchRadiusMs = radiusMs,
                    onProgress = { p -> vadState = vadState.copy(progress = p) },
                )
                if (session?.subtitleKey != current.subtitleKey) return@launch
                when (result.confidence) {
                    AlignmentConfidence.High -> {
                        val best = result.best
                        if (best != null && !result.requiresConfirmation) {
                            applyAlignmentCandidate(best, sourceLabel = "VAD")
                            vadState = vadState.copy(isRunning = false, progress = 1f, candidates = emptyList(), lowConfidenceMessage = null, canExpandRange = false)
                        } else if (best != null) {
                            vadState = vadState.copy(
                                isRunning = false,
                                progress = 1f,
                                candidates = result.candidates,
                                lowConfidenceMessage = null,
                                canExpandRange = false,
                            )
                        } else {
                            vadState = vadState.copy(isRunning = false, progress = 0f, lowConfidenceMessage = result.reason, canExpandRange = !expandedRange)
                        }
                    }
                    AlignmentConfidence.Medium -> {
                        vadState = vadState.copy(
                            isRunning = false,
                            progress = 1f,
                            candidates = result.candidates,
                            lowConfidenceMessage = null,
                            canExpandRange = !expandedRange,
                        )
                    }
                    AlignmentConfidence.Low -> {
                        vadState = vadState.copy(
                            isRunning = false,
                            progress = 0f,
                            candidates = emptyList(),
                            lowConfidenceMessage = result.reason,
                            canExpandRange = !expandedRange,
                        )
                    }
                }
            } catch (e: CancellationException) {
                vadState = vadState.copy(isRunning = false, progress = 0f)
                throw e
            }
        }
    }

    fun cancelVadAlignment() {
        vadJob?.cancel()
        vadJob = null
        vadState = vadState.copy(isRunning = false, progress = 0f)
    }

    fun applyAlignmentCandidate(candidate: AlignmentCandidate, sourceLabel: String = "") {
        val current = session ?: return
        saveUndoSnapshot(current)
        applyLinearParameters(
            targetScaleA = candidate.scaleA,
            targetOffsetB = candidate.offsetB,
            anchors = current.anchors,
            recordUndo = false,
            autoRemembered = current.originAllowsAutoMemory(),
            persistToLayer1 = true,
        )
        val formatted = formatSubtitleDelayDisplay(candidate.offsetB)
        val msg = if (abs(candidate.scaleA - 1.0) >= 1e-4) {
            tr(
                "已对齐（偏移 $formatted / 速率 ${SubtitleCalibrationMath.formatScaleFactor(candidate.scaleA)}）",
                "Aligned ($formatted / ${SubtitleCalibrationMath.formatScaleFactor(candidate.scaleA)})",
                "同期完了（$formatted / ${SubtitleCalibrationMath.formatScaleFactor(candidate.scaleA)}）",
                "정렬됨 ($formatted / ${SubtitleCalibrationMath.formatScaleFactor(candidate.scaleA)})",
                "已對齊（偏移 $formatted / 速率 ${SubtitleCalibrationMath.formatScaleFactor(candidate.scaleA)}）",
            )
        } else {
            tr(
                "已对齐（偏移 $formatted）",
                "Aligned ($formatted)",
                "同期完了（$formatted）",
                "정렬됨 ($formatted)",
                "已對齊（偏移 $formatted）",
            )
        }
        _feedback.tryEmit(SubtitleCalibrationFeedback(message = msg, canUndo = true))
        subToSubState = SubToSubAlignmentUiState()
        vadState = vadState.copy(candidates = emptyList(), lowConfidenceMessage = null)
    }

    fun suggestedSaveFileName(): String? {
        val handle = session?.handle ?: return null
        return DriveSubtitleSaver.suggestedFileName(
            videoFileName = fileTitleProvider(),
            origin = handle.origin,
            originalSubtitleName = handle.originalFileName,
            detectedLanguage = handle.detectedLanguage,
            format = handle.format,
        )
    }

    suspend fun resolveVideoParentFolderId(): String? {
        val fileId = fileIdProvider()
        if (fileId.isBlank() || isLocalPlaybackProvider()) return null
        resolvedParentIdCache?.let { (cachedId, parent) ->
            if (cachedId == fileId) return parent
        }
        val parent = resolveVideoParentId?.invoke(fileId)
        resolvedParentIdCache = fileId to parent
        return parent
    }

    suspend fun probeSaveConflict(desiredName: String): Result<SaveConflictProbe>? {
        val saver = driveSubtitleSaver ?: return null
        val client = accountClientProvider() ?: return null
        val parentId = resolveVideoParentFolderId() ?: return null
        return saver.probeConflict(client, parentId, desiredName)
    }

    suspend fun bakeActiveSubtitleBytes(): ByteArray? {
        val s = session ?: return null
        val rawHandle = s.handle ?: return null
        val handle = ensureHandleUtf8Bytes(rawHandle) ?: return null
        val sourceBytes = handle.originalUtf8Bytes ?: return null
        return withContext(Dispatchers.Default) {
            if (!s.isCalibrated) {
                if (handle.originalHasUtf8Bom && handle.format != SubtitleFormat.VTT) {
                    sourceBytes
                } else {
                    SubtitleTimelineRewriter.stripUtf8Bom(sourceBytes)
                }
            } else {
                SubtitleTimelineRewriter.rewrite(
                    utf8Bytes = sourceBytes,
                    format = handle.format,
                    scaleA = s.scaleA,
                    offsetB = s.effectiveOffsetB,
                    preserveUtf8Bom = handle.originalHasUtf8Bom,
                ).bytes
            }
        }
    }

    suspend fun saveActiveSubtitleToDrive(
        desiredName: String? = null,
        conflictStrategy: SaveConflictStrategy? = null,
    ): DriveSubtitleSaveResult {
        val s = session ?: return DriveSubtitleSaveResult.Failed(tr("没有可保存的文本字幕", "No text subtitle active", "保存可能なテキスト字幕がありません", "저장할 텍스트 자막이 없습니다", "沒有可儲存的文字字幕"))
        val rawHandle = s.handle ?: return DriveSubtitleSaveResult.Failed(tr("图形字幕不支持文本固化保存", "Image subtitles cannot be saved as text", "画像字幕はテキスト保存できません", "이미지 자막은 텍스트로 저장할 수 없습니다", "圖形字幕不支援文字固化儲存"))
        val saver = driveSubtitleSaver ?: return DriveSubtitleSaveResult.Failed(tr("网盘保存服务不可用", "Drive saver unavailable", "ドライブ保存が利用できません", "드라이브 저장을 사용할 수 없습니다", "雲端儲存服務無法使用"))
        val client = accountClientProvider() ?: return DriveSubtitleSaveResult.Failed(tr("账号未登录", "Not signed in", "ログインしていません", "로그인되어 있지 않습니다", "帳號未登入"))
        val videoFileId = fileIdProvider()
        val parentId = resolveVideoParentFolderId()
            ?: return DriveSubtitleSaveResult.Failed(tr("无法确定视频所在目录", "Unable to determine video folder", "動画のフォルダーを特定できません", "동영상 폴더를 확인할 수 없습니다", "無法確定影片所在目錄"))
        val locked = isTargetFolderLocked?.invoke(client.account, parentId) == true

        isSaving = true
        try {
            val bakedBytes = bakeActiveSubtitleBytes()
                ?: return DriveSubtitleSaveResult.Failed(tr("无法读取字幕内容", "Unable to read subtitle content", "字幕を読み込めません", "자막 내용을 읽을 수 없습니다", "無法讀取字幕內容"))
            val targetName = desiredName?.takeIf { it.isNotBlank() } ?: suggestedSaveFileName() ?: rawHandle.originalFileName
            val defaultStrategy = if (rawHandle.origin is SubtitleOrigin.Drive) {
                SaveConflictStrategy.ReplaceExisting
            } else {
                SaveConflictStrategy.SaveAsNew
            }
            val result = saver.save(
                client = client,
                videoFileId = videoFileId,
                videoFileName = fileTitleProvider(),
                parentId = parentId,
                desiredFileName = targetName,
                bakedBytes = bakedBytes,
                conflictStrategy = conflictStrategy ?: defaultStrategy,
                isTargetFolderLocked = locked,
            )
            if (result is DriveSubtitleSaveResult.Saved) {
                onDriveSaveSucceeded(
                    previousSession = s,
                    previousHandle = rawHandle,
                    saved = result,
                    bakedBytes = bakedBytes,
                )
            }
            return result
        } finally {
            isSaving = false
        }
    }

    suspend fun retryPendingReplaceResult(
        pending: DriveSubtitleSaveResult,
        bakedBytes: ByteArray,
    ): DriveSubtitleSaveResult {
        val saver = driveSubtitleSaver ?: return pending
        val client = accountClientProvider() ?: return pending
        val s = session ?: return pending
        val rawHandle = s.handle ?: return pending
        isSaving = true
        return try {
            val result = when (pending) {
                is DriveSubtitleSaveResult.SavedAsTempTrashFailed -> saver.retryTrashAndRename(
                    client = client,
                    newFileId = pending.newFileId,
                    tempName = pending.tempFileName,
                    oldFileId = pending.oldFileId,
                    desiredName = pending.desiredName,
                    parentId = pending.parentId,
                )
                is DriveSubtitleSaveResult.SavedAsTempRenameFailed -> saver.retryRename(
                    client = client,
                    newFileId = pending.newFileId,
                    tempName = pending.tempFileName,
                    desiredName = pending.desiredName,
                    parentId = pending.parentId,
                )
                else -> pending
            }
            if (result is DriveSubtitleSaveResult.Saved) {
                onDriveSaveSucceeded(
                    previousSession = s,
                    previousHandle = rawHandle,
                    saved = result,
                    bakedBytes = bakedBytes,
                )
            }
            result
        } finally {
            isSaving = false
        }
    }

    private suspend fun onDriveSaveSucceeded(
        previousSession: SubtitleCalibrationSession,
        previousHandle: ActiveSubtitleTextHandle,
        saved: DriveSubtitleSaveResult.Saved,
        bakedBytes: ByteArray,
    ) {
        val videoKey = previousSession.videoKey
        val newKey = SubtitleCalibrationKeys.driveSubtitleKey(saved.newFileId)
        val account = accountClientProvider()?.account

        // 写回成功后立即清除旧 fileId 的 Layer 1 记忆（写墓碑）防双倍叠加；内封导出后写优先外挂键
        if (previousHandle.origin is SubtitleOrigin.Drive) {
            calibrationStore?.deleteProfileAsTombstone(videoKey, SubtitleCalibrationKeys.driveSubtitleKey(previousHandle.origin.fileId), expectedAccount = account)
            if (saved.replacedOldFileId != null && saved.replacedOldFileId != previousHandle.origin.fileId) {
                calibrationStore?.deleteProfileAsTombstone(videoKey, SubtitleCalibrationKeys.driveSubtitleKey(saved.replacedOldFileId), expectedAccount = account)
            }
        } else if (previousHandle.origin is SubtitleOrigin.ExtractedEmbedded) {
            calibrationStore?.setPreferredSubtitleKey(videoKey, newKey, expectedAccount = account)
        }
        calibrationStore?.deleteProfileAsTombstone(videoKey, newKey, expectedAccount = account)

        sessionSavedFileNames[saved.newFileId] = saved.fileName

        val oldEntry = mountedByKey[previousHandle.subtitleKey]
        val oldUrl = oldEntry?.currentPreviewUrl.orEmpty()
        val prepared = repository.prepareInlineSubtitle(saved.fileName, bakedBytes, knownLanguage = previousHandle.detectedLanguage)
        val newUrl = prepared?.stream?.url ?: oldUrl
        if (prepared != null) {
            onRegisterStream(prepared.stream)
        }

        val upgradedHandle = ActiveSubtitleTextHandle(
            subtitleKey = newKey,
            origin = SubtitleOrigin.Drive(saved.newFileId),
            originalFileName = saved.fileName,
            format = previousHandle.format,
            detectedLanguage = previousHandle.detectedLanguage ?: prepared?.detectedLanguage,
            originalUtf8Bytes = bakedBytes,
            originalHasUtf8Bom = false,
        )
        val newEntry = MountedSubtitleEntry(
            subtitleKey = newKey,
            origin = SubtitleOrigin.Drive(saved.newFileId),
            originalFileName = saved.fileName,
            displayTitle = saved.fileName,
            format = previousHandle.format,
            detectedLanguage = upgradedHandle.detectedLanguage,
            originalUtf8Bytes = bakedBytes,
            originalHasUtf8Bom = false,
            currentPreviewUrl = newUrl,
        )
        mountedByKey.remove(previousHandle.subtitleKey)
        fileSessionsByKey.remove(previousHandle.subtitleKey)
        if (oldUrl.isNotEmpty()) mountedByUrl.remove(oldUrl)
        mountedByKey[newKey] = newEntry
        if (newUrl.isNotEmpty()) mountedByUrl[newUrl] = newEntry

        onUpdateManualDriveSaved(oldUrl, newUrl, saved.newFileId, saved.fileName, bakedBytes)
        undoSnapshot = null

        val zeroedSession = SubtitleCalibrationSession(
            videoKey = videoKey,
            subtitleKey = newKey,
            handle = upgradedHandle,
            isImageTrack = false,
            scaleA = 1.0,
            bakedScaleA = 1.0,
            bakedOffsetB = 0L,
            subDelayDeltaMs = 0L,
            anchors = emptyList(),
            previewSource = if (prepared != null) PreviewSource.RewrittenInlineStream else PreviewSource.SubDelayOnly,
            isAutoRemembered = false,
        )

        if (prepared != null) {
            beginHotSwap(newUrl = prepared.stream.url, replacedUrl = oldUrl, nextSession = zeroedSession)
            backend.addSubtitle(ExternalSubtitle(prepared.stream.url, saved.fileName, upgradedHandle.detectedLanguage))
        } else {
            session = zeroedSession
            backend.setSubtitleDelay(0L)
            onSubtitleDelayStateChanged(0L)
        }
        activeCues = withContext(Dispatchers.Default) {
            SubtitleCueIndex.parse(bakedBytes, upgradedHandle.format)
        }
        refreshReferenceOptions()
    }

    private fun applyLinearParameters(
        targetScaleA: Double,
        targetOffsetB: Long,
        anchors: List<SubtitleCalibrationAnchor>,
        recordUndo: Boolean,
        autoRemembered: Boolean,
        persistToLayer1: Boolean,
    ) {
        val current = session ?: return
        if (recordUndo) saveUndoSnapshot(current)

        val needsBake = !current.isImageTrack &&
            current.handle != null &&
            (abs(targetScaleA - 1.0) >= 1e-7 || abs(targetOffsetB) > SUBTITLE_DELAY_MAX_MILLIS)

        if (!needsBake) {
            val clamped = clampSubtitleDelayMillis(targetOffsetB)
            val next = current.copy(
                scaleA = 1.0,
                bakedScaleA = 1.0,
                bakedOffsetB = 0L,
                subDelayDeltaMs = clamped,
                anchors = anchors,
                previewSource = PreviewSource.SubDelayOnly,
                isAutoRemembered = autoRemembered,
            )
            // 若之前处于烘焙态，恢复回原始轨道后再应用平移
            if (current.previewSource == PreviewSource.RewrittenInlineStream && current.handle != null) {
                hotSwapJob?.cancel()
                hotSwapJob = scope.launch {
                    val loaded = ensureHandleUtf8Bytes(current.handle) ?: return@launch
                    val bytes = loaded.originalUtf8Bytes ?: return@launch
                    val prepared = repository.prepareInlineSubtitle(loaded.originalFileName, bytes, loaded.detectedLanguage) ?: return@launch
                    if (session?.subtitleKey != current.subtitleKey) {
                        runCatching { prepared.stream.close() }
                        return@launch
                    }
                    onRegisterStream(prepared.stream)
                    val entry = mountedByKey[loaded.subtitleKey]
                    val oldUrl = entry?.currentPreviewUrl.orEmpty()
                    if (entry != null) {
                        entry.currentPreviewUrl = prepared.stream.url
                        if (oldUrl.isNotEmpty()) mountedByUrl.remove(oldUrl)
                        mountedByUrl[prepared.stream.url] = entry
                    }
                    onUpdateManualInlineBytes(oldUrl, prepared.stream.url, bytes)
                    beginHotSwap(newUrl = prepared.stream.url, replacedUrl = oldUrl, nextSession = next.copy(handle = loaded))
                    val displayTitle = entry?.displayTitle ?: loaded.originalFileName
                    backend.addSubtitle(ExternalSubtitle(prepared.stream.url, displayTitle, loaded.detectedLanguage))
                }
            } else {
                session = next
                backend.setSubtitleDelay(clamped)
                onSubtitleDelayStateChanged(clamped)
            }
            if (persistToLayer1) {
                if (clamped == 0L && anchors.isEmpty()) scheduleTombstonePersist(next.videoKey, next.subtitleKey)
                else scheduleProfilePersist(next)
            }
            return
        }

        val handle = current.handle ?: return
        hotSwapJob?.cancel()
        hotSwapJob = scope.launch {
            val loadedHandle = ensureHandleUtf8Bytes(handle) ?: return@launch
            val sourceBytes = loadedHandle.originalUtf8Bytes ?: return@launch
            val rewritten = withContext(Dispatchers.Default) {
                SubtitleTimelineRewriter.rewrite(
                    utf8Bytes = sourceBytes,
                    format = loadedHandle.format,
                    scaleA = targetScaleA,
                    offsetB = targetOffsetB,
                    preserveUtf8Bom = loadedHandle.originalHasUtf8Bom,
                )
            }
            val prepared = repository.prepareInlineSubtitle(
                fileName = loadedHandle.originalFileName,
                utf8Bytes = rewritten.bytes,
                knownLanguage = loadedHandle.detectedLanguage,
            ) ?: return@launch
            if (session?.subtitleKey != current.subtitleKey) {
                runCatching { prepared.stream.close() }
                return@launch
            }
            onRegisterStream(prepared.stream)

            val entry = mountedByKey[loadedHandle.subtitleKey]
            val oldUrl = entry?.currentPreviewUrl.orEmpty()
            if (entry != null) {
                entry.currentPreviewUrl = prepared.stream.url
                if (oldUrl.isNotEmpty()) mountedByUrl.remove(oldUrl)
                mountedByUrl[prepared.stream.url] = entry
            }
            onUpdateManualInlineBytes(oldUrl, prepared.stream.url, rewritten.bytes)

            val next = current.copy(
                handle = loadedHandle,
                scaleA = targetScaleA,
                bakedScaleA = targetScaleA,
                bakedOffsetB = targetOffsetB,
                subDelayDeltaMs = 0L,
                anchors = anchors,
                previewSource = PreviewSource.RewrittenInlineStream,
                isAutoRemembered = autoRemembered,
            )
            beginHotSwap(newUrl = prepared.stream.url, replacedUrl = oldUrl, nextSession = next)
            val displayTitle = entry?.displayTitle ?: loadedHandle.originalFileName
            backend.addSubtitle(ExternalSubtitle(prepared.stream.url, displayTitle, loadedHandle.detectedLanguage))

            if (persistToLayer1) {
                scheduleProfilePersist(next)
            }
        }
    }

    private suspend fun ensureHandleUtf8Bytes(handle: ActiveSubtitleTextHandle): ActiveSubtitleTextHandle? {
        if (handle.originalUtf8Bytes != null) return handle
        val localPath = when (val origin = handle.origin) {
            is SubtitleOrigin.Local -> origin.path
            is SubtitleOrigin.Drive -> origin.localPath
            else -> null
        } ?: return null
        val raw = withContext(Dispatchers.IO) {
            readLocalFileBytes?.invoke(localPath, MAX_LOCAL_SUBTITLE_BYTES)
                ?: repository.readDocumentBytes(localPath, MAX_LOCAL_SUBTITLE_BYTES, localPath = localPath).getOrNull()?.bytes
        } ?: return null
        val hasBom = SubtitleTimelineRewriter.hasUtf8Bom(raw)
        val utf8 = withContext(Dispatchers.Default) {
            SubtitleEncoding.current.normalizeToUtf8(raw)
        }
        val upgraded = handle.copy(originalUtf8Bytes = utf8, originalHasUtf8Bom = hasBom)
        mountedByKey[handle.subtitleKey]?.let { oldEntry ->
            val updatedEntry = MountedSubtitleEntry(
                subtitleKey = oldEntry.subtitleKey,
                origin = oldEntry.origin,
                originalFileName = oldEntry.originalFileName,
                displayTitle = oldEntry.displayTitle,
                format = oldEntry.format,
                detectedLanguage = oldEntry.detectedLanguage,
                originalUtf8Bytes = utf8,
                originalHasUtf8Bom = hasBom,
                currentPreviewUrl = oldEntry.currentPreviewUrl,
                isImage = oldEntry.isImage,
            )
            mountedByKey[handle.subtitleKey] = updatedEntry
            mountedByUrl[updatedEntry.currentPreviewUrl] = updatedEntry
        }
        return upgraded
    }

    private fun refreshReferenceOptions() {
        val currentKey = session?.subtitleKey
        val options = ArrayList<ReferenceSubtitleOption>()
        val seenIds = HashSet<String>()

        // 1. 已挂载的网盘外挂 / 原画提取字幕（高置信度）
        for (entry in mountedByKey.values) {
            if (entry.subtitleKey == currentKey || entry.isImage || entry.format == null) continue
            if (entry.origin is SubtitleOrigin.Online) continue
            if (!seenIds.add(entry.subtitleKey)) continue
            options += ReferenceSubtitleOption(
                id = entry.subtitleKey,
                displayLabel = entry.displayTitle.ifBlank { entry.originalFileName },
                language = entry.detectedLanguage,
                lowConfidenceSource = false,
                loadUtf8 = {
                    val bytes = entry.originalUtf8Bytes ?: run {
                        val path = (entry.origin as? SubtitleOrigin.Local)?.path
                            ?: (entry.origin as? SubtitleOrigin.Drive)?.localPath
                        if (path != null) {
                            withContext(Dispatchers.IO) {
                                readLocalFileBytes?.invoke(path, MAX_LOCAL_SUBTITLE_BYTES)
                                    ?: repository.readDocumentBytes(path, MAX_LOCAL_SUBTITLE_BYTES, localPath = path).getOrNull()?.bytes
                            }?.let { SubtitleEncoding.current.normalizeToUtf8(it) }
                        } else null
                    }
                    bytes?.let { it to entry.format }
                },
            )
        }

        // 2. 播放列表里同目录尚未挂出的其余文本字幕
        for (ref in playlistSubtitlesProvider()) {
            val key = SubtitleCalibrationKeys.driveSubtitleKey(ref.fileId)
            val fmt = SubtitleFormat.fromFileName(ref.name) ?: continue
            if (key == currentKey || !seenIds.add(key)) continue
            options += ReferenceSubtitleOption(
                id = key,
                displayLabel = ref.name,
                language = ref.language,
                lowConfidenceSource = false,
                loadUtf8 = {
                    val localPath = repository.localPath(ref.fileId, subtitle = true)
                    if (localPath != null) {
                        val raw = withContext(Dispatchers.IO) {
                            readLocalFileBytes?.invoke(localPath, MAX_LOCAL_SUBTITLE_BYTES)
                                ?: repository.readDocumentBytes(localPath, MAX_LOCAL_SUBTITLE_BYTES, localPath = localPath).getOrNull()?.bytes
                        }
                        raw?.let { SubtitleEncoding.current.normalizeToUtf8(it) to fmt }
                    } else {
                        val prep = repository.prepareExternalSubtitle(ref.fileId, knownLanguage = ref.language)
                        val bytes = prep?.utf8Bytes
                        prep?.stream?.close()
                        bytes?.let { it to fmt }
                    }
                },
            )
        }

        // 3. 当前会话挂载的其他在线字幕（低置信度参照，强制确认）
        for (entry in mountedByKey.values) {
            if (entry.subtitleKey == currentKey || entry.isImage || entry.format == null) continue
            if (entry.origin !is SubtitleOrigin.Online) continue
            if (!seenIds.add(entry.subtitleKey)) continue
            val bytes = entry.originalUtf8Bytes ?: continue
            options += ReferenceSubtitleOption(
                id = entry.subtitleKey,
                displayLabel = entry.displayTitle.ifBlank { entry.originalFileName },
                language = entry.detectedLanguage,
                lowConfidenceSource = true,
                loadUtf8 = { bytes to entry.format },
            )
        }

        availableReferenceSubtitles = options
    }

    private fun resolveMountedEntry(track: MediaTrack): MountedSubtitleEntry? {
        if (!track.isExternal) return null
        track.externalFilename?.let { extPath ->
            mountedByUrl[extPath]?.let { return it }
        }
        return mountedByKey.values.lastOrNull {
            it.displayTitle == track.title || it.originalFileName == track.title
        }
    }

    private fun currentVideoKey(): String = SubtitleCalibrationKeys.videoKey(
        fileId = fileIdProvider(),
        localPath = localPathProvider(),
        gcid = mediaInfoProvider()?.gcid,
    )

    private fun scheduleProfilePersist(s: SubtitleCalibrationSession) {
        if (!s.originAllowsAutoMemory()) return
        val store = calibrationStore ?: return
        val account = accountClientProvider()?.account
        persistDebounceJob?.cancel()
        persistDebounceJob = scope.launch {
            delay(PROFILE_PERSIST_DEBOUNCE_MS)
            store.upsertProfile(
                videoKey = s.videoKey,
                subtitleKey = s.subtitleKey,
                scaleA = s.scaleA,
                offsetB = s.effectiveOffsetB,
                anchors = s.anchors,
                nowMs = Clock.System.now().toEpochMilliseconds(),
                expectedAccount = account,
            )
        }
    }

    private fun scheduleTombstonePersist(videoKey: String, subtitleKey: String) {
        val s = session
        if (s != null && !s.originAllowsAutoMemory()) return
        val store = calibrationStore ?: return
        val account = accountClientProvider()?.account
        persistDebounceJob?.cancel()
        persistDebounceJob = scope.launch {
            delay(PROFILE_PERSIST_DEBOUNCE_MS)
            store.deleteProfileAsTombstone(
                videoKey = videoKey,
                subtitleKey = subtitleKey,
                nowMs = Clock.System.now().toEpochMilliseconds(),
                expectedAccount = account,
            )
        }
    }

    private fun saveUndoSnapshot(s: SubtitleCalibrationSession) {
        undoSnapshot = CalibrationUndoSnapshot(
            subtitleKey = s.subtitleKey,
            scaleA = s.scaleA,
            offsetB = s.effectiveOffsetB,
            anchors = s.anchors,
        )
    }

    private fun SubtitleCalibrationSession.originAllowsAutoMemory(): Boolean =
        handle?.origin !is SubtitleOrigin.Online

    private fun ActiveSubtitleTextHandle.displayTitleOrName(): String =
        mountedByKey[subtitleKey]?.displayTitle ?: originalFileName

    private fun trackSignature(track: MediaTrack): String =
        "${track.id}|${track.externalFilename.orEmpty()}|${track.title.orEmpty()}|${track.streamIndex ?: -1}"

    private companion object {
        const val PROFILE_PERSIST_DEBOUNCE_MS = 500L
        const val MAX_LOCAL_SUBTITLE_BYTES = 8 * 1024 * 1024
    }
}
