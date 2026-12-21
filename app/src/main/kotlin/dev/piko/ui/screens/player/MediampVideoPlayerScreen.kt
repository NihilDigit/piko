package dev.piko.ui.screens.player

import dev.piko.shared.i18n.tr

import dev.piko.ui.ObserveMessages

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.view.KeyEvent
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import dev.piko.MainActivity
import dev.piko.R
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import dev.piko.shared.media.player.isPlayerSubtitleName
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.platform.LocalPikoPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import dev.piko.ui.components.PikoSnackbarHost
import dev.piko.ui.components.showBrief
import dev.piko.ui.components.showError
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import dev.piko.data.auth.PlayerGestureDefaults
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.piko.PikoApplication
import dev.piko.download.DownloadStatus
import dev.piko.platform.isAndroidLocalPathPresent
import dev.piko.shared.media.player.PlayerScreenState
import dev.piko.shared.media.player.SubtitleStylePrefs
import io.github.nihildigit.pikpak.FileStat
import java.io.File

/**
 * Android 播放器。取流策略、续播与重连在共用的 [PlayerScreenState]，播放后端是 libmpv，
 * 控件是 ui 模块里两端共用的 [MobilePlayerControls]；这里只负责画面表面与系统胶水
 * （横竖屏、常亮、生命周期、窗口亮度与系统媒体音量）。
 *
 * 名字沿用 MediaMP 时期的入口，导航处的调用无需改动。
 */
@Composable
fun MediampVideoPlayerScreen(
    initialFileId: String,
    initialFileName: String,
    initialLocalPath: String? = null,
    initialStartMillis: Long? = null,
    onBackClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val app = PikoApplication.instance
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val driveRepo = app.driveRepository

    var siblingVideos by remember(initialFileId) { mutableStateOf<List<FileStat>>(emptyList()) }

    val preferences = LocalPikoServices.current.preferences
    val platform = LocalPikoPlatform.current
    val backend = remember(initialFileId) {
        // 启动时已预热内存偏好快照，无锁直取，不在组合首帧阻塞主线程
        val snapshot = preferences.currentSnapshot
        MpvPlaybackBackend(
            context.applicationContext,
            hardwareDecoding = snapshot.hardwareDecoding,
            gpuCompatMode = platform.videoRenderCompatMode?.enabled?.value == true,
            initialSubtitleStyle = snapshot.subtitleStyle,
        )
    }
    val state = remember(initialFileId, backend) {
        PlayerScreenState(
            repository = app.mediampMediaRepository,
            backend = backend,
            scope = scope,
            initialFileId = initialFileId,
            initialFileName = initialFileName,
            initialLocalPath = initialLocalPath,
            initialStartMillis = initialStartMillis,
            resolveLocalPath = { fileId, hint ->
                hint?.takeIf { isAndroidLocalPathPresent(context, it) }
                    ?: completedDownloadPath(context, fileId)
                    ?: siblingVideos.find { it.id == fileId }?.let { app.downloadManager.findCompletedLocalPath(it) }
            },
            defaultMaxHeight = { preferences.playbackMaxHeightFlow.first() },
            aiSubtitleDecoder = AndroidAiSubtitlePcmDecoder(),
            aiSubtitleVadFactory = { dev.piko.shared.media.player.JvmSileroVadLoader.create() },
            initialAiSubtitleLanguage = preferences.currentSnapshot.aiSubtitleLanguage,
            onPersistAiSubtitleLanguage = { preferences.setAiSubtitleLanguage(it) },
            initialAiSubtitleOnDemand = preferences.currentSnapshot.aiSubtitleOnDemand,
            onPersistAiSubtitleOnDemand = { preferences.setAiSubtitleOnDemand(it) },
            initialAiSubtitleSavedSeconds = preferences.currentSnapshot.aiSubtitleSavedSeconds,
            onAddAiSubtitleSavedSeconds = { preferences.addAiSubtitleSavedSeconds(it) },
            calibrationStore = app.services.subtitleCalibrations,
            driveSubtitleSaver = app.services.driveSubtitleSaver,
            resolveVideoParentId = { vid ->
                driveRepo.knownParentOf(vid)
                    ?: driveRepo.knownFile(vid)?.parentId
                    ?: driveRepo.locateFolder(vid).getOrNull()?.lastOrNull()?.id
                    ?: driveRepo.getFileDetail(vid).getOrNull()?.parentId
            },
            isTargetFolderLocked = { account, folderId ->
                folderId in app.services.receivingActivity.exclusiveRoots(account)
            },
            openLocalRandomAccess = { path ->
                openAndroidLocalRandomAccess(context, path)
            },
        )
    }
    val aiSubtitleState by state.aiSubtitleState.collectAsStateWithLifecycle()
    DisposableEffect(state, backend) {
        onDispose {
            try {
                state.release()
            } finally {
                backend.release()
            }
        }
    }

    // 是否处于主动开启的沉浸全屏。原先把 isLandscape 当全屏只适合手机：平板本来就是横屏，或手机开启自动旋转后
    // 直接横握打开视频，把 isLandscape 当全屏会导致第一次按返回键只调一次 setPortrait()（平板不转屏或手机转回竖屏），
    // 需要按两次甚至在横屏平板上永远无法通过返回手势退出播放器（Issue #30）。
    var isFullscreen by rememberSaveable { mutableStateOf(false) }
    val orientationController = rememberOrientationController()

    // 全屏时屏幕方向跟着片子走：横片横屏，竖片竖屏。与桌面端转画面时窗口横竖对调是同一件事
    fun enterFullscreen(landscapeVideo: Boolean) {
        isFullscreen = true
        if (landscapeVideo) orientationController.setLandscape() else orientationController.setPortraitFullscreen()
    }

    fun exitFullscreen() {
        isFullscreen = false
        orientationController.resetOrientation()
    }
    val brightness = rememberWindowBrightness()
    val mediaVolume = rememberMediaVolume()
    val snackbarHostState = remember { SnackbarHostState() }
    var playerBusyMessage by remember { mutableStateOf<String?>(null) }
    val isSpoilerBlurEnabled by app.sessionManager.spoilerBlurFlow.collectAsStateWithLifecycle(
        initialValue = app.sessionManager.currentSnapshot.spoilerBlurEnabled,
    )
    val seekStepSeconds by preferences.playerSeekStepSecondsFlow
        .collectAsStateWithLifecycle(initialValue = PlayerGestureDefaults.SEEK_STEP_SECONDS)
    val longPressSpeed by preferences.playerBoostSpeedFlow
        .collectAsStateWithLifecycle(initialValue = PlayerGestureDefaults.BOOST_SPEED)
    val playerLayoutPrefs by preferences.playerLayoutPrefsFlow
        .collectAsStateWithLifecycle(initialValue = preferences.currentSnapshot.playerLayout)
    val subtitleStyle by preferences.subtitleStylePrefsFlow
        .collectAsStateWithLifecycle(initialValue = preferences.currentSnapshot.subtitleStyle)
    LaunchedEffect(backend, subtitleStyle) {
        backend.setSubtitleStyle(subtitleStyle)
    }
    var listenMode by rememberSaveable(initialFileId) { mutableStateOf(false) }
    val showListen = !state.isImage && (state.isAudioFile || listenMode)

    LaunchedEffect(initialFileId) {
        val siblings = driveRepo.siblingMedia(initialFileId)
        siblingVideos = siblings.videos
        state.playlist = playlistOf(siblingVideos, app.sessionManager, siblings.subtitles, currentFileId = initialFileId)
    }

    // 内存任务表 App 重启就空：同目录元数据到了之后，用磁盘再验一次，
    // 下好的片子直接从当前位置换到本地文件，不必再从云端取流
    LaunchedEffect(state.fileId, siblingVideos) {
        if (state.isLocalPlayback) return@LaunchedEffect
        val stat = siblingVideos.find { it.id == state.fileId } ?: return@LaunchedEffect
        app.downloadManager.findCompletedLocalPath(stat)?.let(state::useLocalCopy)
    }

    ObserveMessages(state.messages, snackbarHostState)

    val calibrationHost = rememberSubtitleCalibrationHostController(
        state = state,
        scope = scope,
        snackbarHostState = snackbarHostState,
        platform = LocalPikoPlatform.current,
    )

    // 弹出选择框时正在放的视频。回调只带 URI，选文件与复制期间可能已连播到下一集；
    // 选择框开着时 Activity 可能被重建，所以存进 rememberSaveable
    var subtitlePickedFor by rememberSaveable { mutableStateOf("") }
    val subtitleLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val videoFileId = subtitlePickedFor
        scope.launch {
            when (val copied = withContext(Dispatchers.IO) { copySubtitleToCache(context, uri) }) {
                is LocalSubtitle.Copied -> state.addLocalSubtitle(videoFileId, copied.file.absolutePath, copied.file.name)
                LocalSubtitle.Unsupported -> snackbarHostState.showError(tr("不支持此字幕格式", "Unsupported subtitle format", "未対応の字幕形式です", "지원하지 않는 자막 형식입니다", "不支援此字幕格式"))
                LocalSubtitle.Unreadable -> snackbarHostState.showError(tr("无法读取字幕文件", "Unable to read subtitle file", "字幕ファイルを読み込めません", "자막 파일을 읽을 수 없습니다", "無法讀取字幕檔案"))
            }
        }
    }
    // 字幕的 MIME 类型各家登记得不一，按类型过滤会把 .ass 这类藏起来，只能全列、选完按扩展名判断
    val pickLocalSubtitle: () -> Unit = remember(state, subtitleLauncher) {
        {
            subtitlePickedFor = state.fileId
            subtitleLauncher.launch(arrayOf("*/*"))
        }
    }

    LaunchedEffect(isFullscreen) {
        if (isFullscreen) orientationController.hideSystemBars() else orientationController.showSystemBars()
    }

    LaunchedEffect(showListen) {
        backend.setAudioOnlyMode(showListen)
        if (showListen && isFullscreen) exitFullscreen()
    }

    // 听音频 / 听视频模式允许系统正常息屏，仅在观看视频画面时保持屏幕常亮
    DisposableEffect(showListen) {
        val window = context.findActivity()?.window
        if (!showListen) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // 视频模式退到后台时暂停（Surface 随 ON_STOP 销毁）；听音频 / 听视频模式允许息屏与后台继续播放
    val latestShowListen by androidx.compose.runtime.rememberUpdatedState(showListen)
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, state) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                state.flushProgress()
                if (!latestShowListen) state.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Android 系统媒体控制（AudioFocus + MediaSession + MediaStyle Notification）：
    // 只有持有 AudioFocus 的活跃 MediaSession 才能稳定接收蓝牙耳机按键路由
    val audioManager = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    val audioFocusRequest = remember(audioManager, state) {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { focusChange ->
                when (focusChange) {
                    AudioManager.AUDIOFOCUS_LOSS,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                    -> state.pause()
                }
            }
            .build()
    }
    LaunchedEffect(audioManager, audioFocusRequest, state.isPlaying, state.isImage) {
        if (!state.isImage && state.isPlaying) {
            runCatching { audioManager?.requestAudioFocus(audioFocusRequest) }
        }
    }
    DisposableEffect(audioManager, audioFocusRequest) {
        onDispose {
            runCatching { audioManager?.abandonAudioFocusRequest(audioFocusRequest) }
        }
    }

    val notificationManager = remember(context) { context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager }
    val latestSeekStepSeconds by androidx.compose.runtime.rememberUpdatedState(seekStepSeconds)
    val mediaSession = remember(context, state) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                MEDIA_CHANNEL_ID,
                tr("媒体播放", "Media playback", "メディア再生", "미디어 재생", "媒體播放"),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = tr("视频播放时的系统媒体控制", "System media controls during video playback", "動画再生中のシステムメディア操作", "동영상 재생 중 시스템 미디어 제어", "影片播放時的系統媒體控制")
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
        val sessionActivity = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        MediaSession(context, "PikoPlayer").apply {
            setSessionActivity(sessionActivity)
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val event = IntentCompat.getParcelableExtra(mediaButtonIntent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    if (event != null && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        when (event.keyCode) {
                            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                            KeyEvent.KEYCODE_HEADSETHOOK,
                            -> {
                                state.togglePlayPause()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                                state.play()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PAUSE,
                            KeyEvent.KEYCODE_MEDIA_STOP,
                            -> {
                                state.pause()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                                state.playNext()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                                state.playPrevious()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                                state.seekBy(latestSeekStepSeconds * 1_000L)
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                                state.seekBy(-latestSeekStepSeconds * 1_000L)
                                return true
                            }
                        }
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }

                override fun onPlay() = state.play()
                override fun onPause() = state.pause()
                override fun onStop() = state.pause()
                override fun onSkipToNext() = state.playNext()
                override fun onSkipToPrevious() = state.playPrevious()
                override fun onFastForward() = state.seekBy(latestSeekStepSeconds * 1_000L)
                override fun onRewind() = state.seekBy(-latestSeekStepSeconds * 1_000L)
                override fun onSeekTo(pos: Long) = state.seekTo(pos)
            })
            isActive = true
        }
    }
    DisposableEffect(mediaSession) {
        onDispose {
            runCatching { notificationManager.cancel(MEDIA_NOTIFICATION_ID) }
            mediaSession.isActive = false
            mediaSession.release()
        }
    }
    val artistLabel = remember(state.currentEntry, state.title) {
        state.currentEntry?.sectionLabel?.takeIf { it.isNotBlank() && it != state.title } ?: "Piko"
    }
    LaunchedEffect(mediaSession, state.title, artistLabel, state.durationMillis, state.isImage) {
        if (!state.isImage) {
            mediaSession.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, state.title)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, state.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, artistLabel)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, artistLabel)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, state.durationMillis.coerceAtLeast(0L))
                    .build(),
            )
        } else {
            runCatching { notificationManager.cancel(MEDIA_NOTIFICATION_ID) }
        }
    }
    LaunchedEffect(mediaSession, state.title, artistLabel, state.isPlaying, state.isImage) {
        if (!state.isImage && state.title.isNotEmpty()) {
            val hasPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            if (hasPermission) {
                val openIntent = PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val notification = Notification.Builder(context, MEDIA_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_piko)
                    .setContentTitle(state.title)
                    .setContentText(artistLabel)
                    .setSubText("Piko")
                    .setContentIntent(openIntent)
                    .setOngoing(state.isPlaying)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setStyle(Notification.MediaStyle().setMediaSession(mediaSession.sessionToken))
                    .build()
                runCatching { notificationManager.notify(MEDIA_NOTIFICATION_ID, notification) }
            }
        }
    }
    LaunchedEffect(mediaSession, state) {
        var lastPlaybackState = -1
        var lastActions = -1L
        var lastSpeed = Float.NaN
        var lastReportedPosMs = -1L
        var lastReportedElapsedMs = 0L
        snapshotFlow {
            Triple(
                state.isPlaying,
                state.isLoading,
                state.positionMillis / 1_000L,
            ) to Triple(
                state.playbackSpeed,
                (state.previousEntry != null) to (state.nextEntry != null),
                state.isImage,
            )
        }.collect { (playInfo, extraInfo) ->
            val (playing, loading, posSeconds) = playInfo
            val (speed, navFlags, isImg) = extraInfo
            val (hasPrev, hasNext) = navFlags
            if (!isImg) {
                var actions = PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_STOP or
                    PlaybackState.ACTION_SEEK_TO or
                    PlaybackState.ACTION_FAST_FORWARD or
                    PlaybackState.ACTION_REWIND
                if (hasPrev) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
                if (hasNext) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
                val playbackState = when {
                    loading -> PlaybackState.STATE_BUFFERING
                    playing -> PlaybackState.STATE_PLAYING
                    else -> PlaybackState.STATE_PAUSED
                }
                val effectiveSpeed = speed ?: 1f
                val posMs = (posSeconds * 1_000L).coerceAtLeast(0L)
                val nowElapsedMs = android.os.SystemClock.elapsedRealtime()
                val extrapolatedPosMs = if (lastPlaybackState == PlaybackState.STATE_PLAYING) {
                    lastReportedPosMs + ((nowElapsedMs - lastReportedElapsedMs) * lastSpeed).toLong()
                } else {
                    lastReportedPosMs
                }
                val unchanged = playbackState == lastPlaybackState &&
                    actions == lastActions &&
                    effectiveSpeed == lastSpeed &&
                    lastReportedPosMs >= 0L &&
                    kotlin.math.abs(posMs - extrapolatedPosMs) <= 1_500L
                if (!unchanged) {
                    lastPlaybackState = playbackState
                    lastActions = actions
                    lastSpeed = effectiveSpeed
                    lastReportedPosMs = posMs
                    lastReportedElapsedMs = nowElapsedMs
                    mediaSession.setPlaybackState(
                        PlaybackState.Builder()
                            .setActions(actions)
                            .setState(playbackState, posMs, effectiveSpeed)
                            .build(),
                    )
                }
            }
        }
    }

    val leave = remember(orientationController, onBackClick, calibrationHost) {
        {
            calibrationHost.guardUnsavedOnlineBefore {
                orientationController.resetOrientation()
                onBackClick()
            }
        }
    }

    BackHandler {
        when {
            isFullscreen -> exitFullscreen()
            listenMode && !state.isAudioFile -> listenMode = false
            else -> leave()
        }
    }
    val positionMillisProvider = remember(state) { { state.positionMillis } }
    val bufferedPositionMillisProvider = remember(state) { { state.bufferedPositionMillis } }
    val toggleFullscreen = remember(isFullscreen, orientationController, state) {
        // 比例还没拿到时按横片进，与原先一律横屏全屏相同
        { if (isFullscreen) exitFullscreen() else enterFullscreen(state.isLandscapeVideo != false) }
    }
    val handleSeekStepChange: (Int) -> Unit = remember(scope, preferences) {
        { scope.launch { preferences.setPlayerSeekStepSeconds(it) } }
    }
    val handleLongPressSpeedChange: (Float) -> Unit = remember(scope, preferences) {
        { scope.launch { preferences.setPlayerBoostSpeed(it) } }
    }
    val handleRotationChange: (Int) -> Unit = remember(state, isFullscreen, orientationController) {
        { degrees ->
            // 转了 90 度，片子横竖对调。全屏时屏幕跟着换方向；不在全屏时只转画面，页面照旧，
            // 如同桌面窗口最大化时不动窗口。新比例由后端观察 video-params 异步报回，这里按对调直接推算
            val turned = (degrees - state.rotationDegrees) % 180 != 0
            val landscapeVideo = state.isLandscapeVideo
            state.setRotation(degrees)
            if (turned && isFullscreen && landscapeVideo != null) enterFullscreen(!landscapeVideo)
        }
    }
    val pickDriveSubtitle: (FileStat) -> Unit = remember(state) {
        { file -> state.addDriveSubtitle(file.id, file.name) }
    }
    val mountOnlineSubtitle: (String, String, ByteArray, String?) -> Unit = remember(state) {
        { forFileId, name, utf8Bytes, language -> state.addOnlineSubtitle(forFileId, name, utf8Bytes, language) }
    }
    val handleSubtitleStylePreview: (SubtitleStylePrefs) -> Unit = remember(backend) {
        { backend.setSubtitleStyle(it) }
    }
    val handleSubtitleStyleChange: (SubtitleStylePrefs) -> Unit = remember(backend, scope, preferences) {
        { updated ->
            val sanitized = updated.sanitize()
            backend.setSubtitleStyle(sanitized)
            scope.launch { preferences.setSubtitleStylePrefs(sanitized) }
        }
    }

    CompositionLocalProvider(LocalPlayerLayoutPrefs provides playerLayoutPrefs) {
        Box(modifier.fillMaxSize().background(Color.Black)) {
            if (state.isImage) {
                AsyncImage(
                    model = state.mediaInfo?.currentUrl,
                    contentDescription = state.title,
                    modifier = Modifier.fillMaxSize(),
                )
                PlayerTheme {
                    CustomizablePlayerTopBar(
                        title = state.title,
                        episodeLabel = null,
                        isLocalPlayback = state.isLocalPlayback,
                        onBackClick = leave,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                }
            } else if (showListen) {
                // 纯音频文件或主动切入「听视频」：不挂载 SurfaceView，mpv 音频不中断继续播放，切回视频无缝重建画面
                ListenScreen(
                    state = state,
                    onBackClick = leave,
                    volumeControl = mediaVolume,
                    onSwitchToVideo = if (!state.isAudioFile) ({ listenMode = false }) else null,
                    modifier = Modifier.fillMaxSize(),
                )
                PikoSnackbarHost(
                    hostState = snackbarHostState,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp),
                )
            } else {
                MpvVideoSurface(backend, Modifier.fillMaxSize())

                val platform = LocalPikoPlatform.current
                val scrubFrameCache = rememberScrubFrameCache(
                    state = state,
                    storyboardCache = app.services.storyboardCache,
                    mediaRepository = app.mediampMediaRepository,
                    platform = platform,
                )

                MobilePlayerControls(
                    title = state.title,
                    isLocalPlayback = state.isLocalPlayback,
                    isPlaying = state.isPlaying,
                    isLoading = state.isLoading,
                    loadingSpeedText = state.loadingSpeedText,
                    durationMillis = state.durationMillis,
                    positionMillisProvider = positionMillisProvider,
                    bufferedPositionMillisProvider = bufferedPositionMillisProvider,
                    playbackSpeed = state.playbackSpeed,
                    aspectRatio = state.aspectRatio,
                    cropRegion = state.cropRegion,
                    videoAspect = state.videoAspect,
                    qualityOptions = state.qualityOptions,
                    currentQuality = state.currentQuality,
                    autoResolvedQuality = state.autoResolvedQuality,
                    scrubFrameCache = scrubFrameCache,
                    originalSubtitleHints = state.originalSubtitleHints,
                    aiSubtitleState = aiSubtitleState,
                    onToggleAiSubtitles = state::setAiSubtitlesEnabled,
                    onSelectAiSubtitleLanguage = state::selectAiSubtitleLanguage,
                    onToggleAiSubtitleOnDemand = state::setAiSubtitleOnDemand,
                    errorMessage = state.errorMessage,
                    resumedFromMillis = state.resumedFromMillis,
                    onPlayPause = state::togglePlayPause,
                    onPausePlayback = state::pause,
                    onResumePlayback = state::play,
                    onSeek = state::seekTo,
                    onSpeedChange = state::setSpeed,
                    onAspectRatioChange = state::setAspectRatio,
                    onCropRegionChange = state::setCropRegion,
                    videoZoomProvider = state::videoZoom,
                    isVideoZoomed = state.isVideoZoomed,
                    supportsVideoZoom = state.supportsVideoZoom,
                    videoZoomUsesCroppedSurface = state.videoZoomUsesCroppedSurface,
                    onVideoZoomChange = state::setVideoZoom,
                    onQualityChange = state::selectQuality,
                    onRetry = state::retry,
                    onRestartFromBeginning = state::restartFromBeginning,
                    onBack = leave,
                    onToggleFullscreen = toggleFullscreen,
                    isFullscreen = isFullscreen,
                    isLandscapeVideo = state.isLandscapeVideo,
                    playlist = state.playlist,
                    currentFileId = state.fileId,
                    hasPrevious = state.previousEntry != null,
                    hasNext = state.nextEntry != null,
                    onPrevious = { calibrationHost.guardUnsavedOnlineBefore { state.playPrevious() } },
                    onNext = { calibrationHost.guardUnsavedOnlineBefore { state.playNext() } },
                    onSelectEntry = { entry -> calibrationHost.guardUnsavedOnlineBefore { state.playEntry(entry) } },
                    hideEpisodeThumbnails = isSpoilerBlurEnabled,
                    seekStepSeconds = seekStepSeconds,
                    onSeekStepChange = handleSeekStepChange,
                    longPressSpeed = longPressSpeed,
                    onLongPressSpeedChange = handleLongPressSpeedChange,
                    playbackStats = state::stats,
                    audioTracks = state.audioTracks,
                    selectedAudioTrackId = state.selectedAudioTrackId,
                    onSelectAudioTrack = state::selectAudioTrack,
                    subtitleTracks = state.subtitleTracks,
                    selectedSubtitleTrackId = state.selectedSubtitleTrackId,
                    onSelectSubtitleTrack = state::selectSubtitleTrack,
                    brightness = brightness,
                    volume = mediaVolume,
                    snackbarHost = { PikoSnackbarHost(snackbarHostState, busyMessage = playerBusyMessage) },
                    fileActions = rememberPlayerFileActions(
                        fileId = state.fileId,
                        isLocalPlayback = state.isLocalPlayback,
                        onBusyChange = { playerBusyMessage = it },
                    ) { message ->
                        scope.launch { snackbarHostState.showBrief(message) }
                    },
                    rotationDegrees = state.rotationDegrees.takeIf { state.supportsRotation },
                    onRotationChange = handleRotationChange,
                    onPickLocalSubtitle = pickLocalSubtitle.takeIf { state.canAddSubtitle },
                    onPickDriveSubtitle = pickDriveSubtitle.takeIf { state.canAddSubtitle },
                    subtitleDelayMillis = state.subtitleDelayMillis,
                    onSubtitleDelayChange = if (state.supportsSubtitleDelay) state::setSubtitleDelay else null,
                    videoGcid = state.currentGcid,
                    onMountOnlineSubtitle = mountOnlineSubtitle.takeIf { state.canAddSubtitle && app.services.onlineSubtitles != null },
                    subtitleStyle = subtitleStyle,
                    supportsVideoSubtitleStyle = backend.supportsSubtitleStyle,
                    onSubtitleStylePreview = handleSubtitleStylePreview,
                    onSubtitleStyleChange = handleSubtitleStyleChange,
                    onSwitchToListen = {
                        if (isFullscreen) exitFullscreen()
                        listenMode = true
                    },
                    calibrationSession = state.calibrationSession,
                    saveActionKind = state.activeSubtitleSaveActionKind,
                    isSavingSubtitle = state.isSavingSubtitleToDrive,
                    onSaveOrExportSubtitle = calibrationHost::triggerSaveOrExport,
                    onResetCalibration = state::resetSubtitleCalibration,
                    calibrationCues = state.calibrationCues,
                    isLoadingCalibrationCues = state.isLoadingCalibrationCues,
                    availableReferenceSubtitles = state.availableReferenceSubtitles,
                    subToSubState = state.subToSubAlignmentState,
                    vadAlignmentState = state.vadAlignmentState,
                    onLoadCalibrationCues = state::loadCalibrationCues,
                    onAlignSubtitleToCue = state::alignSubtitleToCue,
                    onAddSubtitleCalibrationAnchor = { state.addSubtitleCalibrationAnchor() },
                    onRemoveSubtitleCalibrationAnchor = state::removeSubtitleCalibrationAnchor,
                    onApplySubtitleRatePreset = state::applySubtitleRatePreset,
                    onRunSubToSubAlignment = state::alignSubtitleWithReference,
                    onRunVadAlignment = state::alignSubtitleWithVad,
                    onCancelVadAlignment = state::cancelVadSubtitleAlignment,
                    onApplyAlignmentCandidate = state::applySubtitleAlignmentCandidate,
                )
            }
            SubtitleCalibrationDialogsHost(controller = calibrationHost, state = state)
        }
    }
}

private fun openAndroidLocalRandomAccess(
    context: Context,
    path: String,
): dev.piko.shared.media.RandomAccessMediaSource? = runCatching {
    if (!path.startsWith("content:")) {
        return@runCatching dev.piko.shared.media.LocalFileRandomAccessSource(path)
    }
    val pfd = context.contentResolver.openFileDescriptor(Uri.parse(path), "r") ?: return@runCatching null
    val channel = java.io.FileInputStream(pfd.fileDescriptor).channel
    val totalSize = pfd.statSize.takeIf { it > 0L } ?: runCatching { channel.size() }.getOrDefault(0L)
    object : dev.piko.shared.media.RandomAccessMediaSource {
        override val size: Long = totalSize
        override suspend fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int =
            withContext(Dispatchers.IO) {
                if (position >= size) return@withContext -1
                val bb = java.nio.ByteBuffer.wrap(buffer, offset, length)
                channel.read(bb, position)
            }

        override fun close() {
            runCatching { channel.close() }
            runCatching { pfd.close() }
        }
    }
}.getOrNull()

private sealed interface LocalSubtitle {
    class Copied(val file: File) : LocalSubtitle
    data object Unsupported : LocalSubtitle
    data object Unreadable : LocalSubtitle
}

/**
 * 把选中的字幕复制进缓存目录，交给 mpv 的是普通路径。
 *
 * 不交 content: URI：mpv 读不了。也不像本地视频那样交 fdclose:// 描述符：描述符由 mpv 读完即关，
 * 而换清晰度、断线重连都要重开文件、再挂一遍这条字幕，那时描述符早已关掉。字幕只有几十到几百 KB，复制一份最省事。
 * 保留原文件名：mpv 按扩展名认格式，列表里也显示它。
 */
private fun copySubtitleToCache(context: Context, uri: Uri): LocalSubtitle {
    val resolver = context.contentResolver
    val name = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: return LocalSubtitle.Unreadable
    if (!isPlayerSubtitleName(name)) return LocalSubtitle.Unsupported
    val target = File(File(context.cacheDir, "subtitles").apply { mkdirs() }, name.replace('/', '_'))
    return runCatching {
        resolver.openInputStream(uri)?.use { input ->
            if (!dev.piko.shared.media.player.isTextSubtitleName(name)) {
                // 二进制字幕（如 .sup PGS，通常 30–120 MB）严禁整包读入内存，直接流式拷贝
                target.outputStream().use { output -> input.copyTo(output) }
            } else {
                val maxTextBytes = 8 * 1024 * 1024
                val buffer = java.io.ByteArrayOutputStream(minOf(64 * 1024, maxTextBytes))
                val chunk = ByteArray(16 * 1024)
                var exceeded = false
                while (true) {
                    val remaining = (maxTextBytes + 1) - buffer.size()
                    if (remaining <= 0) {
                        exceeded = true
                        break
                    }
                    val n = input.read(chunk, 0, minOf(chunk.size, remaining))
                    if (n <= 0) break
                    buffer.write(chunk, 0, n)
                    if (buffer.size() > maxTextBytes) {
                        exceeded = true
                        break
                    }
                }
                if (exceeded) {
                    target.outputStream().use { output ->
                        buffer.writeTo(output)
                        input.copyTo(output)
                    }
                } else {
                    val normalized = dev.piko.shared.media.player.JvmSubtitleTextTranscoder.normalizeToUtf8(buffer.toByteArray())
                    target.writeBytes(normalized)
                }
            }
        } ?: error(tr("无法打开文件", "Unable to open file", "ファイルを開けません", "파일을 열 수 없습니다", "無法開啟檔案"))
        LocalSubtitle.Copied(target)
    }.getOrElse { LocalSubtitle.Unreadable }
}

private const val MEDIA_CHANNEL_ID = "piko_media_playback"
private const val MEDIA_NOTIFICATION_ID = 9528

/**
 * 这个文件已下载到本地的完整副本，没有则为 null。
 *
 * 分段下载的片段不算，路径对应的文件也要还在。
 */
private fun completedDownloadPath(context: Context, fileId: String): String? =
    PikoApplication.instance.downloadManager.tasks.value.values
        .find { it.fileId == fileId && it.status == DownloadStatus.COMPLETED && !it.isSegment }
        ?.destinationPath
        ?.takeIf { isAndroidLocalPathPresent(context, it) }
