package dev.piko.ui.screens.player

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BrightnessMedium
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Rotate90DegreesCw
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.material.icons.outlined.SubtitlesOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalWindowInfo
import dev.piko.shared.i18n.tr
import dev.piko.shared.media.player.MediaTrack
import dev.piko.shared.media.player.PlayerAspectRatio
import dev.piko.shared.media.player.clampSubtitleDelayMillis
import dev.piko.shared.media.player.formatSubtitleDelayDisplay
import dev.piko.shared.media.player.trackDisplayName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

private const val CONTROLS_HIDE_DELAY_MILLIS = 4_500L
private const val CURSOR_HIDE_DELAY_MILLIS = CONTROLS_HIDE_DELAY_MILLIS
private const val AUTO_HIDE_POLL_STEP_MILLIS = 500L
private const val RESUME_TIP_DURATION_MILLIS = 5_000L
private const val DOUBLE_TAP_FEEDBACK_MILLIS = 700L
private const val SEEK_PEEK_MILLIS = 900L
private const val KEY_VOLUME_HUD_MILLIS = 800L
private const val INDICATOR_FLASH_MILLIS = 1_200L
private val DIAL_SPEED_FLASH_SUPPRESS_WINDOW = 400.milliseconds
internal const val VOLUME_KEY_STEP = 0.05f
private const val UNMUTE_FALLBACK_VOLUME = 0.5f
private const val LONG_SEEK_STEP_MILLIS = 60_000L
private const val HOLD_ARROW_MILLIS = 350L
private const val HOLD_REWIND_STEP_MILLIS = 5_000L
private const val HOLD_REWIND_INTERVAL_MILLIS = 500L
private const val MAX_HUD_TRACK_CHARS = 20

private val DigitKeys = listOf(
    Key.Zero, Key.One, Key.Two, Key.Three, Key.Four, Key.Five, Key.Six, Key.Seven, Key.Eight, Key.Nine,
)

/**
 * 播放器控件层的纯 UI 元素状态持有者（遵循 Compose `state-hoisting.md` Plain State Holder 规范）：
 * 仅封装控件显隐计时、双击进退累加、方向键长按倍速/快退、瞬态 HUD 读数与面板开关等 UI 元素状态与逻辑，
 * 业务播放状态仍完全由外部 `PlayerScreenState` 单向流入。
 */
@Stable
internal class PlayerControlsUiState(
    private val scope: CoroutineScope,
    initialResumedFromMillis: Long?,
    initialSpeed: Float?,
    initialRotation: Int?,
    initialBoostSpeed: Float,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    var controlsVisible by mutableStateOf(true)
    var isLocked by mutableStateOf(false)
    var activeGesture by mutableStateOf<PlayerGesture?>(null)
    var isScrubbing by mutableStateOf(false)
    var isDraggingVolume by mutableStateOf(false)
    var openSheet by mutableStateOf<PlayerSheet?>(null)
    var isEditingCropRegion by mutableStateOf(false)
    var aspectBeforeEdit by mutableStateOf<PlayerAspectRatio?>(null)
    var isSpeedPopupOpen by mutableStateOf(false)
    var isQualityPopupOpen by mutableStateOf(false)
    var isShortcutsOverlayOpen by mutableStateOf(false)
    var isMouseIdle by mutableStateOf(false)

    // 纯数组计数：125–1000Hz 鼠标移动与频繁交互只写普通数组，零 Compose 重组、零协程取消风暴
    private val interactionSeq = LongArray(1)
    private val mouseMoveSeq = LongArray(1)

    var doubleTapVisible by mutableStateOf(false)
    var doubleTapForward by mutableStateOf(true)
    var doubleTapSeconds by mutableIntStateOf(0)
    var doubleTapCount by mutableIntStateOf(0)
    private var doubleTapTargetMillis by mutableLongStateOf(0L)
    var tapSeekRound by mutableStateOf(false)

    var isBoosting by mutableStateOf(false)
    private var speedBeforeBoost by mutableFloatStateOf(1f)
    var skipSpeedFlash by mutableStateOf(false)
    private var dialSuppressUntil: ComparableTimeMark? = null
    var onStartHoldBoost: (() -> Unit)? = null
    var onEndHoldBoost: (() -> Unit)? = null

    var flashIndicator by mutableStateOf<CenterIndicator?>(null)
    var flashCount by mutableIntStateOf(0)

    var settledSeekMillis by mutableStateOf<Long?>(null)
    var settledSeekCount by mutableIntStateOf(0)

    var showResumeTip by mutableStateOf(initialResumedFromMillis != null)

    var keyVolume by mutableStateOf<Float?>(null)
    var keyVolumeCount by mutableIntStateOf(0)
    var volumeRevision by mutableIntStateOf(0)
    private var volumeBeforeMute by mutableStateOf<Float?>(null)
    private var lastSubtitleId by mutableStateOf<String?>(null)

    var lastObservedSpeed by mutableStateOf(initialSpeed)
    var lastObservedRotation by mutableStateOf(initialRotation)

    private var heldArrow by mutableStateOf<Key?>(null)
    private var holdJob by mutableStateOf<Job?>(null)
    private var arrowHeld by mutableStateOf(false)
    private val heldKeys = HashSet<Key>()

    // 同步当前帧最新的数据输入供事件回调读取
    var currentPositionMillis: Long = 0L
    var currentPositionProvider: (() -> Long)? = null
    val effectivePositionMillis: Long
        get() = currentPositionProvider?.invoke() ?: currentPositionMillis
    var currentDurationMillis: Long = 0L
    var currentPlaybackSpeed: Float? = initialSpeed
    var currentRotationDegrees: Int? = initialRotation
    var currentIsPlaying: Boolean = false
    var currentIsFullscreen: Boolean = false
    var currentSeekStepMillis: Long = 10_000L
    var currentLongPressSpeed: Float = initialBoostSpeed
    var currentVolumeControl: PlayerLevelControl? = null
    var currentAudioTracks: List<MediaTrack> = emptyList()
    var currentSelectedAudioId: String? = null
    var currentSubtitleTracks: List<MediaTrack> = emptyList()
    var currentSelectedSubtitleId: String? = null
    var currentSubtitleDelayMillis: Long = 0L
    var currentBakedSubtitleOffsetMillis: Long = 0L
    var currentHasPrevious: Boolean = false
    var currentHasNext: Boolean = false
    var currentHasStats: Boolean = false
    var currentIsAlwaysOnTop: Boolean? = null

    fun interacted() {
        interactionSeq[0] += 1L
    }

    fun readInteractionSeq(): Long = interactionSeq[0]

    fun recordMouseMove() {
        interactionSeq[0] += 1L
        mouseMoveSeq[0] += 1L
        if (isMouseIdle) isMouseIdle = false
        if (!controlsVisible) controlsVisible = true
    }

    fun readMouseMoveSeq(): Long = mouseMoveSeq[0]

    fun flash(indicator: CenterIndicator) {
        flashIndicator = indicator
        flashCount += 1
    }

    fun recordSettledSeek(targetMillis: Long) {
        settledSeekMillis = targetMillis
        settledSeekCount += 1
    }

    fun beginCropEdit(currentAspect: PlayerAspectRatio?, onAspectRatioChange: (PlayerAspectRatio) -> Unit) {
        aspectBeforeEdit = currentAspect ?: PlayerAspectRatio.Fit
        openSheet = null
        onAspectRatioChange(PlayerAspectRatio.Fit)
        isEditingCropRegion = true
    }

    fun cancelCropEdit(onAspectRatioChange: (PlayerAspectRatio) -> Unit) {
        isEditingCropRegion = false
        aspectBeforeEdit?.let(onAspectRatioChange)
    }

    fun stepSeek(
        forward: Boolean,
        onSeek: (Long) -> Unit,
        stepMillis: Long = currentSeekStepMillis,
        byTap: Boolean = false,
    ) {
        val continuing = doubleTapVisible && doubleTapForward == forward
        val base = if (continuing) doubleTapTargetMillis else effectivePositionMillis
        val step = if (forward) stepMillis else -stepMillis
        val target = (base + step).coerceIn(0L, currentDurationMillis.coerceAtLeast(0L))
        val stepSeconds = (stepMillis / 1000).toInt()
        doubleTapTargetMillis = target
        doubleTapSeconds = if (continuing) doubleTapSeconds + stepSeconds else stepSeconds
        doubleTapForward = forward
        doubleTapVisible = true
        doubleTapCount += 1
        tapSeekRound = byTap
        onSeek(target)
    }

    fun setVolume(fraction: Float): Float? {
        val control = currentVolumeControl ?: return null
        val applied = control.set(fraction.coerceIn(0f, 1f))
        if (applied > 0f) volumeBeforeMute = null
        volumeRevision += 1
        return applied
    }

    fun stepVolume(delta: Float) {
        val control = currentVolumeControl ?: return
        keyVolume = setVolume(control.current() + delta)
        keyVolumeCount += 1
    }

    fun toggleMute(showHud: Boolean = true) {
        val control = currentVolumeControl ?: return
        val current = control.current()
        val applied = if (current > 0f) {
            control.set(0f).also {
                volumeBeforeMute = current
                volumeRevision += 1
            }
        } else {
            setVolume(volumeBeforeMute ?: UNMUTE_FALLBACK_VOLUME) ?: return
        }
        if (showHud) {
            keyVolume = applied
            keyVolumeCount += 1
        }
    }

    fun markDialSpeedWrite(@Suppress("UNUSED_PARAMETER") target: Float) {
        dialSuppressUntil = timeSource.markNow() + DIAL_SPEED_FLASH_SUPPRESS_WINDOW
    }

    fun clearDialSpeedSuppression() {
        dialSuppressUntil = null
    }

    internal fun consumeObservedSpeedFlash(
        previous: Float?,
        speed: Float,
        isSpeedDialActive: Boolean,
    ): Boolean {
        val until = dialSuppressUntil
        val suppressedByWindow = until != null && timeSource.markNow() < until
        if (until != null && !suppressedByWindow) {
            dialSuppressUntil = null
        }
        if (previous == null || previous == speed || isBoosting || isSpeedDialActive) return false
        if (suppressedByWindow) return false
        if (skipSpeedFlash) {
            skipSpeedFlash = false
            return false
        }
        return true
    }

    fun startBoost(onSpeedChange: (Float) -> Unit) {
        val current = currentPlaybackSpeed ?: return
        if (isBoosting) return
        val speed = currentLongPressSpeed.takeIf { it.isFinite() && it > 1.0f + 0.005f } ?: LONG_PRESS_BOOST_SPEED
        speedBeforeBoost = current
        isBoosting = true
        controlsVisible = false
        val unified = onStartHoldBoost
        if (unified != null) {
            unified()
        } else {
            onSpeedChange(speed)
        }
    }

    fun endBoost(onSpeedChange: (Float) -> Unit) {
        if (!isBoosting) return
        isBoosting = false
        val unified = onEndHoldBoost
        if (unified != null) {
            unified()
        } else {
            skipSpeedFlash = speedBeforeBoost != currentLongPressSpeed
            onSpeedChange(speedBeforeBoost)
        }
    }

    fun abandonArrowHold(onSpeedChange: (Float) -> Unit) {
        holdJob?.cancel()
        holdJob = null
        if (arrowHeld && heldArrow == Key.DirectionRight) endBoost(onSpeedChange)
        heldArrow = null
        arrowHeld = false
    }

    fun releaseHeldKeys(onSpeedChange: (Float) -> Unit) {
        heldKeys.clear()
        abandonArrowHold(onSpeedChange)
        endBoost(onSpeedChange)
    }

    /**
     * 逐层退出的统一决策（Esc 与系统返回共用）：每次只收起最上层的一级状态，不穿透多层，普通播放态不直接关窗。
     */
    fun dismissTopLayer(
        onAspectRatioChange: (PlayerAspectRatio) -> Unit,
        onToggleFullscreen: () -> Unit,
    ): Boolean = when {
        isEditingCropRegion -> {
            cancelCropEdit(onAspectRatioChange)
            true
        }
        isShortcutsOverlayOpen -> {
            isShortcutsOverlayOpen = false
            true
        }
        isSpeedPopupOpen -> {
            isSpeedPopupOpen = false
            true
        }
        isQualityPopupOpen -> {
            isQualityPopupOpen = false
            true
        }
        openSheet?.parentSheet() != null -> {
            openSheet = openSheet?.parentSheet()
            true
        }
        openSheet != null -> {
            openSheet = null
            true
        }
        currentIsFullscreen -> {
            onToggleFullscreen()
            true
        }
        else -> false
    }

    private fun arrowDown(
        key: Key,
        onSeek: (Long) -> Unit,
        onSpeedChange: (Float) -> Unit,
    ) {
        if (heldArrow == key) return
        abandonArrowHold(onSpeedChange)
        heldArrow = key
        holdJob = scope.launch {
            delay(HOLD_ARROW_MILLIS)
            arrowHeld = true
            if (key == Key.DirectionRight) {
                startBoost(onSpeedChange)
            } else {
                while (true) {
                    stepSeek(forward = false, onSeek = onSeek, stepMillis = HOLD_REWIND_STEP_MILLIS)
                    delay(HOLD_REWIND_INTERVAL_MILLIS)
                }
            }
        }
    }

    private fun arrowUp(
        key: Key,
        onSeek: (Long) -> Unit,
        onSpeedChange: (Float) -> Unit,
    ): Boolean {
        if (heldArrow != key) return false
        heldArrow = null
        holdJob?.cancel()
        holdJob = null
        when {
            !arrowHeld -> stepSeek(forward = key == Key.DirectionRight, onSeek = onSeek)
            key == Key.DirectionRight -> endBoost(onSpeedChange)
        }
        arrowHeld = false
        interacted()
        return true
    }

    private fun stepSpeed(faster: Boolean, onSpeedChange: (Float) -> Unit) {
        val speed = currentPlaybackSpeed ?: return
        val next = if (faster) PlayerSpeedPresets.firstOrNull { it > speed + 0.001f }
        else PlayerSpeedPresets.lastOrNull { it < speed - 0.001f }
        next?.let(onSpeedChange)
    }

    private fun compactTrackLabel(track: MediaTrack, index: Int): String {
        val raw = trackDisplayName(track, index).trim()
        return if (raw.length > MAX_HUD_TRACK_CHARS) raw.take(MAX_HUD_TRACK_CHARS - 1) + "…" else raw
    }

    private fun toggleSubtitles(onSelectSubtitleTrack: (MediaTrack?) -> Unit) {
        val tracks = currentSubtitleTracks
        if (tracks.isEmpty()) {
            val text = tr("无可用字幕", "No subtitles", "字幕なし", "사용 가능한 자막 없음", "無可用字幕")
            flash(CenterIndicator(Icons.Outlined.SubtitlesOff, text, text))
            return
        }
        val selected = currentSelectedSubtitleId
        if (selected != null) {
            lastSubtitleId = selected
            onSelectSubtitleTrack(null)
            val text = tr("字幕：关闭", "Subtitles: Off", "字幕：オフ", "자막: 끔", "字幕：關閉")
            flash(CenterIndicator(Icons.Outlined.SubtitlesOff, text, text))
        } else {
            val targetIndex = tracks.indexOfFirst { it.id == lastSubtitleId }.let { if (it >= 0) it else 0 }
            val target = tracks[targetIndex]
            onSelectSubtitleTrack(target)
            val name = compactTrackLabel(target, targetIndex)
            val text = tr("字幕：$name", "Subtitles: $name", "字幕：$name", "자막: $name", "字幕：$name")
            flash(CenterIndicator(Icons.Outlined.Subtitles, text, text))
        }
    }

    private fun cycleAudioTrack(onSelectAudioTrack: (MediaTrack) -> Unit): Boolean {
        val tracks = currentAudioTracks
        if (tracks.isEmpty()) return false
        val targetIndex = if (tracks.size == 1) {
            0
        } else {
            val currentIndex = tracks.indexOfFirst { it.id == currentSelectedAudioId }
            ((currentIndex + 1) % tracks.size).also { onSelectAudioTrack(tracks[it]) }
        }
        val name = compactTrackLabel(tracks[targetIndex], targetIndex)
        val text = tr("音轨：$name", "Audio: $name", "音声：$name", "오디오: $name", "音軌：$name")
        flash(CenterIndicator(Icons.Filled.GraphicEq, text, text))
        return true
    }

    private fun togglePlayPauseWithFeedback(onPlayPause: () -> Unit) {
        if (!controlsVisible) {
            val pausing = currentIsPlaying
            flash(
                CenterIndicator(
                    if (pausing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    if (pausing) tr("暂停", "Pause", "一時停止", "일시 중지", "暫停") else tr("播放", "Play", "再生", "재생", "播放"),
                    if (pausing) tr("已暂停", "Paused", "一時停止中", "일시 중지됨", "已暫停") else tr("继续播放", "Continue playback", "再生を続ける", "계속 재생", "繼續播放"),
                ),
            )
        }
        onPlayPause()
    }

    private fun isRepeatableKey(key: Key, shift: Boolean): Boolean = when (key) {
        Key.DirectionUp, Key.DirectionDown,
        Key.J, Key.L, Key.MediaRewind, Key.MediaFastForward,
        Key.LeftBracket, Key.RightBracket,
        Key.Z, Key.X,
        -> true
        Key.DirectionLeft, Key.DirectionRight -> shift
        else -> false
    }

    fun handleKey(
        event: KeyEvent,
        onPlayPause: () -> Unit,
        onSeek: (Long) -> Unit,
        onSpeedChange: (Float) -> Unit,
        onAspectRatioChange: (PlayerAspectRatio) -> Unit,
        onToggleFullscreen: () -> Unit,
        onRotationChange: (Int) -> Unit,
        onSelectSubtitleTrack: (MediaTrack?) -> Unit,
        onPrevious: () -> Unit,
        onNext: () -> Unit,
        onSelectAudioTrack: (MediaTrack) -> Unit = {},
        onSubtitleDelayChange: ((Long) -> Unit)? = null,
        onToggleAlwaysOnTop: (() -> Unit)? = null,
        letFocusedControlHandleSpace: Boolean = false,
    ): Boolean {
        if (event.type == KeyEventType.KeyUp) {
            heldKeys.remove(event.key)
            return arrowUp(event.key, onSeek, onSpeedChange)
        }
        if (event.type != KeyEventType.KeyDown) return false
        if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return false
        val shift = event.isShiftPressed

        if (event.key == Key.Escape) {
            if (!heldKeys.add(Key.Escape)) return true
            val dismissed = dismissTopLayer(onAspectRatioChange, onToggleFullscreen)
            if (dismissed) interacted()
            return dismissed
        }
        if (isEditingCropRegion) return false

        // `?` (Shift + /) 切换播放器快捷键速查浮层，与全局 F1 / Ctrl+/ 互不冲突
        if (event.key == Key.Slash && shift) {
            if (!heldKeys.add(Key.Slash)) return true
            isShortcutsOverlayOpen = !isShortcutsOverlayOpen
            interacted()
            return true
        }
        if (isShortcutsOverlayOpen) return false

        // 侧边/底部面板打开时，常规方向键与空格留给面板内部控件导航与激活；仅保留专用媒体键与面板自身开关
        if (openSheet != null || isSpeedPopupOpen || isQualityPopupOpen) {
            when (event.key) {
                Key.I -> if (!shift && currentHasStats && openSheet == PlayerSheet.Stats) {
                    if (!heldKeys.add(Key.I)) return true
                    openSheet = null
                    interacted()
                    return true
                } else return false
                Key.MediaPlayPause -> {
                    if (!heldKeys.add(event.key)) return true
                    onPlayPause()
                    return true
                }
                Key.MediaPlay -> {
                    if (!heldKeys.add(event.key)) return true
                    if (!currentIsPlaying) onPlayPause()
                    return true
                }
                Key.MediaPause, Key.MediaStop -> {
                    if (!heldKeys.add(event.key)) return true
                    if (currentIsPlaying) onPlayPause()
                    return true
                }
                Key.MediaPrevious -> {
                    if (!heldKeys.add(event.key)) return true
                    if (currentHasPrevious) onPrevious() else return false
                    return true
                }
                Key.MediaNext -> {
                    if (!heldKeys.add(event.key)) return true
                    if (currentHasNext) onNext() else return false
                    return true
                }
                else -> return false
            }
        }

        if (event.key == Key.Spacebar && letFocusedControlHandleSpace) return false

        val repeatable = isRepeatableKey(event.key, shift)
        if (!repeatable && event.key in heldKeys) {
            return true
        }

        when (event.key) {
            Key.Spacebar, Key.K, Key.MediaPlayPause -> togglePlayPauseWithFeedback(onPlayPause)
            Key.MediaPlay -> if (!currentIsPlaying) togglePlayPauseWithFeedback(onPlayPause)
            Key.MediaPause, Key.MediaStop -> if (currentIsPlaying) togglePlayPauseWithFeedback(onPlayPause)
            Key.DirectionLeft, Key.DirectionRight -> {
                val forward = event.key == Key.DirectionRight
                if (shift) stepSeek(forward, onSeek, LONG_SEEK_STEP_MILLIS) else arrowDown(event.key, onSeek, onSpeedChange)
            }
            Key.J, Key.MediaRewind -> stepSeek(forward = false, onSeek = onSeek)
            Key.L, Key.MediaFastForward -> stepSeek(forward = true, onSeek = onSeek)
            Key.DirectionUp -> stepVolume(VOLUME_KEY_STEP)
            Key.DirectionDown -> stepVolume(-VOLUME_KEY_STEP)
            Key.M -> toggleMute()
            Key.F, Key.F11 -> onToggleFullscreen()
            Key.R -> onRotationChange(((currentRotationDegrees ?: return false) + 90) % 360)
            Key.LeftBracket -> stepSpeed(faster = false, onSpeedChange = onSpeedChange)
            Key.RightBracket -> stepSpeed(faster = true, onSpeedChange = onSpeedChange)
            Key.Backspace -> onSpeedChange(1f)
            Key.C -> toggleSubtitles(onSelectSubtitleTrack)
            Key.A -> if (!cycleAudioTrack(onSelectAudioTrack)) return false
            Key.Z, Key.X -> {
                val changeDelay = onSubtitleDelayChange ?: return false
                if (currentSelectedSubtitleId == null && currentSubtitleDelayMillis == 0L) return false
                val step = if (shift) 100L else 500L
                val delta = if (event.key == Key.Z) -step else step
                val next = currentSubtitleDelayMillis + delta
                val clampedNext = clampSubtitleDelayMillis(next)
                currentSubtitleDelayMillis = clampedNext
                changeDelay(next)
                val displayDelta = if (currentBakedSubtitleOffsetMillis != 0L) next else clampedNext
                val totalOffset = currentBakedSubtitleOffsetMillis + displayDelta
                val hudText = when {
                    totalOffset == 0L -> tr("字幕偏移：正常同步", "Subtitle timing: 0.0 s", "字幕タイミング：0.0 s", "자막 싱크: 0.0 s", "字幕偏移：正常同步")
                    totalOffset > 0L -> {
                        val formatted = formatSubtitleDelayDisplay(totalOffset)
                        tr("字幕延后 $formatted", "Subtitle delayed $formatted", "字幕遅延 $formatted", "자막 지연 $formatted", "字幕延後 $formatted")
                    }
                    else -> {
                        val formatted = formatSubtitleDelayDisplay(totalOffset)
                        tr("字幕提前 $formatted", "Subtitle earlier $formatted", "字幕早め $formatted", "자막 빠르게 $formatted", "字幕提前 $formatted")
                    }
                }
                flash(CenterIndicator(Icons.Outlined.Subtitles, hudText, hudText))
            }
            Key.I -> if (currentHasStats) {
                openSheet = if (openSheet == PlayerSheet.Stats) null else PlayerSheet.Stats
            } else return false
            Key.T -> {
                val onTop = currentIsAlwaysOnTop ?: return false
                val toggle = onToggleAlwaysOnTop ?: return false
                val nextOnTop = !onTop
                toggle()
                val text = if (nextOnTop) {
                    tr("已置顶", "Pinned on top", "最前面に固定", "항상 위에 고정됨", "已置頂")
                } else {
                    tr("取消置顶", "Unpinned", "最前面表示を解除", "고정 해제됨", "取消置頂")
                }
                flash(CenterIndicator(if (nextOnTop) Icons.Filled.PushPin else Icons.Outlined.PushPin, text, text))
            }
            Key.PageUp, Key.MediaPrevious -> if (currentHasPrevious) onPrevious() else return false
            Key.PageDown, Key.MediaNext -> if (currentHasNext) onNext() else return false
            Key.MoveHome -> onSeek(0L)
            else -> {
                val digit = DigitKeys.indexOf(event.key).takeIf { it >= 0 } ?: return false
                if (currentDurationMillis <= 0L) return false
                onSeek(currentDurationMillis * digit / 10)
            }
        }
        if (!repeatable) heldKeys.add(event.key)
        interacted()
        return true
    }

    fun shouldHoldControls(
        isPlaying: Boolean,
        errorMessage: String?,
        isHoveringControls: Boolean,
    ): Boolean = !isPlaying || isScrubbing || isDraggingVolume || openSheet != null ||
        isSpeedPopupOpen || isQualityPopupOpen || isShortcutsOverlayOpen || errorMessage != null || isHoveringControls || isEditingCropRegion

    /** 侧边精简电平条读数（亮度 / 音量），滚轮/键盘默认停靠右侧。 */
    fun computeActiveLevel(): PlayerGesture.Adjust? =
        (activeGesture as? PlayerGesture.Adjust)
            ?: keyVolume?.let { PlayerGesture.Adjust(VerticalAdjust.Volume, it, dockEnd = true) }
}

@Composable
internal fun rememberPlayerControlsUiState(
    currentFileId: String,
    isPlaying: Boolean,
    isHoveringControls: Boolean,
    resumedFromMillis: Long?,
    playbackSpeed: Float?,
    rotationDegrees: Int?,
    longPressSpeed: Float,
    errorMessage: String?,
    onSpeedChange: (Float) -> Unit,
    isSpeedDialActive: Boolean = false,
): PlayerControlsUiState {
    val scope = rememberCoroutineScope()
    val accessibilityManager = LocalAccessibilityManager.current
    val state = remember {
        PlayerControlsUiState(
            scope = scope,
            initialResumedFromMillis = resumedFromMillis,
            initialSpeed = playbackSpeed,
            initialRotation = rotationDegrees,
            initialBoostSpeed = longPressSpeed,
        )
    }
    val holdControls = state.shouldHoldControls(isPlaying, errorMessage, isHoveringControls)

    LaunchedEffect(resumedFromMillis) {
        state.showResumeTip = resumedFromMillis != null
    }

    val hideDelayMillis = remember(accessibilityManager) {
        accessibilityManager?.calculateRecommendedTimeoutMillis(
            originalTimeoutMillis = CONTROLS_HIDE_DELAY_MILLIS,
            containsIcons = true,
            containsText = true,
            containsControls = true,
        ) ?: CONTROLS_HIDE_DELAY_MILLIS
    }

    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(windowFocused) {
        if (!windowFocused) {
            state.releaseHeldKeys(onSpeedChange)
        }
    }

    LaunchedEffect(state.controlsVisible, holdControls, hideDelayMillis) {
        if (!state.controlsVisible || holdControls || hideDelayMillis == Long.MAX_VALUE) return@LaunchedEffect
        var seen = state.readInteractionSeq()
        var idleMs = 0L
        val stepMs = hideDelayMillis.coerceAtMost(AUTO_HIDE_POLL_STEP_MILLIS)
        while (idleMs < hideDelayMillis) {
            val waitMs = (hideDelayMillis - idleMs).coerceAtMost(stepMs)
            delay(waitMs)
            val current = state.readInteractionSeq()
            if (current != seen) {
                seen = current
                idleMs = 0L
            } else {
                idleMs += waitMs
            }
        }
        state.controlsVisible = false
    }

    LaunchedEffect(state.isMouseIdle) {
        if (state.isMouseIdle) return@LaunchedEffect
        var seen = state.readMouseMoveSeq()
        var idleMs = 0L
        while (idleMs < CURSOR_HIDE_DELAY_MILLIS) {
            val waitMs = (CURSOR_HIDE_DELAY_MILLIS - idleMs).coerceAtMost(AUTO_HIDE_POLL_STEP_MILLIS)
            delay(waitMs)
            val current = state.readMouseMoveSeq()
            if (current != seen) {
                seen = current
                idleMs = 0L
            } else {
                idleMs += waitMs
            }
        }
        state.isMouseIdle = true
    }

    LaunchedEffect(errorMessage) {
        if (errorMessage != null) {
            state.controlsVisible = true
            state.isEditingCropRegion = false
        }
    }

    LaunchedEffect(currentFileId) {
        state.isEditingCropRegion = false
    }

    LaunchedEffect(state.settledSeekCount) {
        if (state.settledSeekMillis != null) {
            delay(SEEK_PEEK_MILLIS)
            state.settledSeekMillis = null
        }
    }

    LaunchedEffect(state.showResumeTip) {
        if (state.showResumeTip) {
            delay(RESUME_TIP_DURATION_MILLIS)
            state.showResumeTip = false
        }
    }

    LaunchedEffect(state.doubleTapCount) {
        if (state.doubleTapCount > 0) {
            delay(DOUBLE_TAP_FEEDBACK_MILLIS)
            state.doubleTapVisible = false
        }
    }

    LaunchedEffect(state.keyVolumeCount) {
        if (state.keyVolume != null) {
            delay(KEY_VOLUME_HUD_MILLIS)
            state.keyVolume = null
        }
    }

    LaunchedEffect(state.flashCount) {
        if (state.flashIndicator != null) {
            delay(INDICATOR_FLASH_MILLIS)
            state.flashIndicator = null
        }
    }

    LaunchedEffect(playbackSpeed) {
        val previous = state.lastObservedSpeed
        state.lastObservedSpeed = playbackSpeed
        val speed = playbackSpeed ?: return@LaunchedEffect
        if (!state.consumeObservedSpeedFlash(previous, speed, isSpeedDialActive)) return@LaunchedEffect
        state.flash(
            CenterIndicator(
                Icons.Outlined.Speed,
                formatSpeedMultiplier(speed),
                tr("倍速 ${formatSpeedPreset(speed)}", "Speed ${formatSpeedPreset(speed)}", "再生速度 ${formatSpeedPreset(speed)}", "재생 속도 ${formatSpeedPreset(speed)}", "倍速 ${formatSpeedPreset(speed)}"),
            ),
        )
    }

    LaunchedEffect(rotationDegrees) {
        val previous = state.lastObservedRotation
        state.lastObservedRotation = rotationDegrees
        val degrees = rotationDegrees ?: return@LaunchedEffect
        if (previous == null || previous == degrees) return@LaunchedEffect
        state.flash(
            CenterIndicator(
                Icons.Outlined.Rotate90DegreesCw,
                "$degrees°",
                tr("画面旋转 $degrees 度", "Rotation: $degrees°", "画面回転 $degrees 度", "화면 회전 ${degrees}도", "畫面旋轉 $degrees 度"),
            ),
        )
    }

    return state
}
