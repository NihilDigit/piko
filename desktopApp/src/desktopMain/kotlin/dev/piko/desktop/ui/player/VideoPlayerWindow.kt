package dev.piko.desktop.ui.player

import dev.piko.shared.i18n.tr

import dev.piko.ui.ObserveMessages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CropSquare
import androidx.compose.material.icons.filled.FilterNone
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshots.Snapshot
import dev.piko.data.auth.PlayerGestureDefaults
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import coil3.compose.AsyncImage
import dev.piko.desktop.DesktopSettingsStore
import dev.piko.desktop.MacOs
import dev.piko.desktop.PikoWindow
import dev.piko.desktop.PixelAlignedContentEffect
import dev.piko.desktop.TitleBarColors
import dev.piko.desktop.TitleBarThemeEffect
import dev.piko.desktop.WindowFrame
import dev.piko.desktop.bringToFront
import dev.piko.desktop.LinuxDesktop
import dev.piko.desktop.LinuxFullscreen
import dev.piko.desktop.ObserveLinuxFullscreenEffect
import dev.piko.desktop.isLinux
import dev.piko.desktop.isMacOs
import dev.piko.desktop.rememberRememberedWindowState
import dev.piko.desktop.winrt.SmtcActionListener
import dev.piko.desktop.winrt.SmtcState
import dev.piko.desktop.winrt.WinRTSupport
import dev.piko.desktop.winrt.WindowsFullscreen
import dev.piko.desktop.winrt.WindowsSmtcSession
import dev.piko.shared.media.player.PlaybackBackend
import dev.piko.shared.media.player.PlayerScreenState
import dev.piko.shared.media.player.SubtitleStylePrefs
import dev.piko.shared.i18n.PikoLocale
import dev.piko.ui.LocalAppLanguage
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.PikoServices
import dev.piko.ui.VideoPlayerRequest
import dev.piko.ui.components.LocalPointerSource
import dev.piko.ui.components.PointerSource
import dev.piko.ui.components.TooltipIconButton
import dev.piko.ui.components.trackInputModality
import dev.piko.ui.components.trackPointerSource
import dev.piko.ui.i18n.stringResource
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.ui.platform.PikoPlatform
import dev.piko.ui.resources.Res
import dev.piko.ui.resources.player_maximize
import dev.piko.ui.resources.player_minimize
import dev.piko.ui.resources.player_restore
import dev.piko.ui.screens.player.ListenScreen
import dev.piko.ui.screens.player.LocalPlayerLayoutPrefs
import dev.piko.ui.screens.player.MobilePlayerControls
import dev.piko.ui.workbench.ShortcutsDialog
import dev.piko.desktop.AwtDialogs
import dev.piko.ui.screens.player.rememberPlayerFileActions
import kotlinx.coroutines.launch
import dev.piko.ui.screens.player.PlayerLevelControl
import dev.piko.ui.screens.player.PlayerTheme
import dev.piko.ui.screens.player.CustomizablePlayerTopBar
import dev.piko.ui.screens.player.PlayerWindowActions
import dev.piko.ui.screens.player.SubtitleCalibrationDialogsHost
import dev.piko.ui.screens.player.rememberScrubFrameCache
import dev.piko.ui.screens.player.rememberSubtitleCalibrationHostController
import dev.piko.ui.screens.player.playlistOf
import dev.piko.ui.screens.player.siblingMedia
import dev.piko.ui.theme.Appearance
import dev.piko.ui.theme.LocalWindowVisible
import dev.piko.ui.components.PikoSnackbarHost
import dev.piko.ui.components.showBrief
import dev.piko.ui.components.showError
import dev.piko.ui.theme.PikoTheme
import dev.piko.shared.media.player.PLAYER_SUBTITLE_EXTENSIONS
import dev.piko.shared.media.player.isPlayerSubtitleName
import io.github.nihildigit.pikpak.FileStat
import androidx.compose.ui.awt.ComposeWindow
import dev.piko.shared.log.PikoLog
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.onEach
import androidx.compose.runtime.snapshotFlow
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Toolkit
import java.awt.Window
import java.awt.image.BufferedImage
import java.io.File
import org.openani.mediamp.ExperimentalMediampApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.openani.mediamp.MediampPlayer

@Stable
internal class PlayerWindowSlot(initialRequest: VideoPlayerRequest) {
    var request by mutableStateOf(initialRequest)
    // 每次覆盖播放请求递增，避免窗口内切到其他集后再次打开初始同一 VideoPlayerRequest 时因结构相等跳过重载
    var requestGeneration by mutableIntStateOf(0)
    var raise by mutableIntStateOf(0)
}

internal fun openPlayerRequest(
    slots: MutableList<PlayerWindowSlot>,
    request: VideoPlayerRequest,
    replaceExisting: Boolean,
) {
    if (replaceExisting && slots.isNotEmpty()) {
        val retained = slots.last()
        while (slots.size > 1) {
            slots.removeAt(0)
        }
        retained.request = request
        retained.requestGeneration++
        retained.raise++
    } else {
        slots += PlayerWindowSlot(request)
    }
}

/**
 * 独立的视频播放窗口。取流、续播与重连在共用的 [PlayerScreenState]，控件是与 Android 共用的
 * [MobilePlayerControls]；这里只负责窗口、画面表面、窗口全屏、防锁屏与播放器音量这些平台胶水。
 *
 * 独立窗口不在主窗口的 PikoApp 之下，主题与 [LocalPikoServices]、[LocalPikoPlatform] 要自己再提供一遍：
 * 选集缩略图的防窥模糊要问平台支不支持。
 */
@Composable
fun VideoPlayerWindow(
    request: VideoPlayerRequest,
    services: PikoServices,
    platform: PikoPlatform,
    settings: DesktopSettingsStore,
    appearance: Appearance,
    icon: Painter?,
    onClose: () -> Unit,
    requestGeneration: Int = 0,
    raise: Int = 0,
) {
    // 无边框全屏不改 WindowState 的 placement，窗口尺寸却铺满了屏幕，要告诉位置记忆此时别存
    var isFullscreen by remember { mutableStateOf(false) }
    // 窗口眼下是否随画面横竖对调着。只记真正对调过的次数：最大化与全屏时转画面不动窗口，
    // 按画面的旋转角算就与窗口对不上
    var windowTurned by remember { mutableStateOf(false) }
    // 所有播放窗口共用一份记忆，下一个窗口开在上一个关掉时的位置与大小。新窗口的画面不带旋转，
    // 所以存的是对调前的尺寸，否则转过一次之后每个新窗口都是竖的
    val windowState = rememberRememberedWindowState(
        settings = settings,
        name = "player",
        defaultSize = DpSize(1000.dp, 620.dp),
        isBorderlessFullscreen = { isFullscreen },
        sizeToSave = { size -> if (windowTurned) DpSize(size.height, size.width) else size },
    )
    val closeScope = rememberCoroutineScope()
    var closeRequested by remember { mutableStateOf(false) }
    var closeGuard by remember { mutableStateOf<((() -> Unit) -> Unit)?>(null) }
    val performClose: () -> Unit = {
        if (!closeRequested) {
            closeRequested = true
            if (isMacOs && windowState.placement == WindowPlacement.Fullscreen) {
                // 先退出 AppKit 原生全屏空间，再移除窗口组合。
                windowState.placement = WindowPlacement.Floating
                closeScope.launch {
                    delay(220)
                    onClose()
                }
            } else {
                onClose()
            }
        }
    }
    val requestClose: () -> Unit = {
        val guard = closeGuard
        if (guard != null) {
            guard(performClose)
        } else {
            performClose()
        }
    }
    // 换集或覆盖窗口后标题跟着当前这集走
    var title by remember(request, requestGeneration) { mutableStateOf(request.fileName) }
    var shortcutsOpen by remember { mutableStateOf(false) }
    var fallbackKeyHandler by remember { mutableStateOf<((KeyEvent) -> Boolean)?>(null) }
    val shortcutModifier = platform.shortcutModifier

    val windowVisible = !windowState.isMinimized
    PikoWindow(
        onCloseRequest = requestClose,
        title = tr("$title - Piko 播放器", "$title - Piko Player", "$title - Pikoプレーヤー", "$title - Piko 플레이어", "$title - Piko 播放器"),
        icon = icon,
        state = windowState,
        windowVisible = windowVisible,
        onPreviewKeyEvent = { event ->
            if (event.type == KeyEventType.KeyDown &&
                (event.key == Key.F1 || (shortcutModifier.isPressed(event) && event.key == Key.Slash))
            ) {
                shortcutsOpen = !shortcutsOpen
                true
            } else if (event.type == KeyEventType.KeyDown && shortcutModifier.isPressed(event) && event.key == Key.W) {
                requestClose()
                true
            } else if (shortcutsOpen && event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                shortcutsOpen = false
                true
            } else {
                false
            }
        },
        onKeyEvent = { event ->
            if (shortcutsOpen) false else fallbackKeyHandler?.invoke(event) == true
        },
    ) {
        // 画面四周是黑的，窗口外框不随应用主题，始终用深色
        TitleBarThemeEffect(window, dark = true)
        PixelAlignedContentEffect(window)
        val windowId = remember(window) { "player-${System.identityHashCode(window)}" }
        val focused = LocalWindowInfo.current.isWindowFocused
        LaunchedEffect(windowId, focused) {
            services.onWindowFocusChanged(windowId, focused)
        }
        DisposableEffect(windowId) {
            onDispose { services.onWindowClosed(windowId) }
        }
        LaunchedEffect(raise) {
            if (raise > 0) {
                if (windowState.isMinimized) windowState.isMinimized = false
                bringToFront(window)
            }
        }
        val windowsFullscreen = remember(window) { if (WinRTSupport.isWindows) WindowsFullscreen(window) else null }
        val linuxFullscreen = remember(window) { if (isLinux) LinuxFullscreen(window) else null }
        ObserveLinuxFullscreenEffect(window, linuxFullscreen) { isFullscreen = it }
        // 播放窗口是独立的组合树，主窗口根部的输入来源追踪与播放器布局偏好需要显式注入；桌面端初始按鼠标/键盘落点就绪
        val pointerSource = remember { PointerSource(initialTouchLike = false) }
        val effectiveLanguage by PikoLocale.effectiveLanguageState
        val playerLayoutPrefs by services.preferences.playerLayoutPrefsFlow
            .collectAsState(initial = services.preferences.currentSnapshot.playerLayout)
        val driveAppearancePrefs by services.preferences.driveAppearancePrefsFlow
            .collectAsState(initial = services.preferences.currentSnapshot.driveAppearance)
        CompositionLocalProvider(
            LocalAppLanguage provides effectiveLanguage,
            LocalPikoServices provides services,
            LocalPikoPlatform provides platform,
            LocalPointerSource provides pointerSource,
            LocalWindowVisible provides windowVisible,
            LocalPlayerLayoutPrefs provides playerLayoutPrefs,
            dev.piko.ui.screens.drive.LocalDriveAppearancePrefs provides driveAppearancePrefs,
        ) {
            // Windows 走无边框全屏（WindowsFullscreen），Linux 优先走 X11 EWMH _NET_WM_STATE_FULLSCREEN（LinuxFullscreen），
            // macOS 与 Linux 回退路径走 WindowPlacement.Fullscreen
            val inFullscreen = isFullscreen || windowState.placement == WindowPlacement.Fullscreen
            PikoTheme(appearance = appearance) {
                WindowFrame(
                    title = tr("$title - Piko 播放器", "$title - Piko Player", "$title - Pikoプレーヤー", "$title - Piko 플레이어", "$title - Piko 播放器"),
                    icon = icon,
                    colors = PlayerTitleBarColors,
                    // macOS 保留透明原生红绿灯，不再在内容上方叠第二条不透明标题栏；Windows 经 onCloseInContent 交给播放器顶栏
                    // 全局快捷键弹窗打开时同样收起无边框拖动区，避免 Win32 HTCAPTION 拦截弹窗顶部点击
                    showTitleBar = !inFullscreen && !isMacOs && !shortcutsOpen,
                    onCloseInContent = requestClose,
                    immersiveFullscreen = inFullscreen,
                ) {
                    val toggleFullscreen = {
                        when {
                            windowsFullscreen != null -> {
                                if (windowsFullscreen.isFullscreen) windowsFullscreen.exit() else windowsFullscreen.enter()
                                isFullscreen = windowsFullscreen.isFullscreen
                            }
                            linuxFullscreen != null -> {
                                // 优先经 X11 EWMH _NET_WM_STATE_FULLSCREEN 交由窗口管理器全屏，避免 AWT 独占全屏在 KDE/XWayland + GLX 下冻结；
                                // 若 libX11 或 X11 句柄不可用则安全回退到 WindowPlacement.Fullscreen。
                                if (windowState.placement == WindowPlacement.Fullscreen) {
                                    windowState.placement = WindowPlacement.Floating
                                } else if (linuxFullscreen.isFullscreen) {
                                    if (linuxFullscreen.exit()) isFullscreen = false
                                } else if (linuxFullscreen.enter()) {
                                    isFullscreen = true
                                } else {
                                    windowState.placement = WindowPlacement.Fullscreen
                                }
                            }
                            else -> {
                                // macOS 走系统的全屏空间；按标题栏绿灯进出全屏时 placement 同样跟着变
                                windowState.placement = if (windowState.placement == WindowPlacement.Fullscreen) {
                                    WindowPlacement.Floating
                                } else {
                                    WindowPlacement.Fullscreen
                                }
                            }
                        }
                    }
                    val framelessWindow = dev.piko.ui.platform.LocalFramelessWindow.current
                    var alwaysOnTop by remember(window) { mutableStateOf(window.isAlwaysOnTop) }
                    val effectiveAlwaysOnTop = framelessWindow?.isAlwaysOnTop ?: alwaysOnTop
                    val windowActions = PlayerWindowActions(
                        isMaximized = windowState.placement == WindowPlacement.Maximized,
                        isFullscreen = inFullscreen,
                        isAlwaysOnTop = effectiveAlwaysOnTop,
                        showWindowButtons = WinRTSupport.isWindows,
                        topChromePadding = if (isMacOs && !inFullscreen) 36.dp else 0.dp,
                        onMinimize = { windowState.isMinimized = true },
                        onToggleMaximize = {
                            if (inFullscreen) {
                                toggleFullscreen()
                            } else {
                                windowState.placement = if (windowState.placement == WindowPlacement.Maximized) {
                                    WindowPlacement.Floating
                                } else {
                                    WindowPlacement.Maximized
                                }
                            }
                        },
                        onToggleAlwaysOnTop = {
                            val next = !effectiveAlwaysOnTop
                            if (framelessWindow != null) {
                                framelessWindow.setAlwaysOnTop(next)
                            } else {
                                window.isAlwaysOnTop = next
                            }
                            alwaysOnTop = next
                        },
                        onClose = requestClose,
                    )
                    LaunchedEffect(request, requestGeneration) {
                        if (windowTurned && !inFullscreen && turnWindow(window, windowState)) {
                            windowTurned = false
                        }
                    }
                    VideoPlayerContent(
                        request = request,
                        requestGeneration = requestGeneration,
                        services = services,
                        settings = settings,
                        window = window,
                        isFullscreen = inFullscreen,
                        windowActions = windowActions,
                        onToggleFullscreen = toggleFullscreen,
                        onTitleChange = { title = it },
                        onQuarterTurn = {
                            if (!inFullscreen && turnWindow(window, windowState)) windowTurned = !windowTurned
                        },
                        onClose = requestClose,
                        registerCloseGuard = { closeGuard = it },
                        registerKeyFallback = { fallbackKeyHandler = it },
                        modifier = Modifier.trackInputModality().trackPointerSource(pointerSource),
                    )
                    if (shortcutsOpen) {
                        ShortcutsDialog(shortcutModifier, onDismiss = { shortcutsOpen = false })
                    }
                }
            }
        }
    }
}

/**
 * 画面转了 90 度之后把窗口也横竖对调，绕窗口中心转：只转画面的话，竖过来的片子缩在横窗口正中，两边全是黑的。
 * 对调后超出屏幕可用区域的，按比例缩到放得下，再挪回屏幕里。最大化与全屏时不动，那时窗口大小由系统定。
 *
 * WindowState 的尺寸与 AWT 的屏幕坐标都是逻辑像素，同一个单位，直接比较。
 * 返回窗口是否真的对调了。
 */
private fun turnWindow(window: Window, windowState: WindowState): Boolean {
    if (windowState.placement != WindowPlacement.Floating) return false
    val config = window.graphicsConfiguration ?: return false
    val insets = Toolkit.getDefaultToolkit().getScreenInsets(config)
    val screen = config.bounds
    val usableLeft = screen.x + insets.left
    val usableTop = screen.y + insets.top
    val usableWidth = (screen.width - insets.left - insets.right).toFloat()
    val usableHeight = (screen.height - insets.top - insets.bottom).toFloat()

    val old = windowState.size
    val fit = minOf(1f, usableWidth / old.height.value, usableHeight / old.width.value)
    val width = old.height.value * fit
    val height = old.width.value * fit
    val centerX = window.x + window.width / 2f
    val centerY = window.y + window.height / 2f
    val x = (centerX - width / 2).coerceIn(usableLeft.toFloat(), maxOf(usableLeft.toFloat(), usableLeft + usableWidth - width))
    val y = (centerY - height / 2).coerceIn(usableTop.toFloat(), maxOf(usableTop.toFloat(), usableTop + usableHeight - height))
    windowState.size = DpSize(width.dp, height.dp)
    windowState.position = WindowPosition(x.dp, y.dp)
    return true
}

// 画面四周是黑的，标题栏与之连成一片，不随应用主题
private val PlayerTitleBarColors = TitleBarColors(container = Color.Black, content = Color.White)

@Composable
@OptIn(ExperimentalMediampApi::class, FlowPreview::class)
private fun VideoPlayerContent(
    request: VideoPlayerRequest,
    requestGeneration: Int,
    services: PikoServices,
    settings: DesktopSettingsStore,
    window: ComposeWindow,
    isFullscreen: Boolean,
    windowActions: PlayerWindowActions,
    onToggleFullscreen: () -> Unit,
    onTitleChange: (String) -> Unit,
    onQuarterTurn: () -> Unit,
    onClose: () -> Unit,
    registerCloseGuard: (((() -> Unit) -> Unit)?) -> Unit = {},
    registerKeyFallback: (((KeyEvent) -> Boolean)?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    // 不使用 rememberMediampPlayer：其 RememberObserver 会在 EDT 同步销毁原生播放器。
    // 按 (request, requestGeneration) 隔离生命周期，避免窗口内切换打开新视频时旧 state 的异步销毁回调误杀新请求正在使用的 backend/player，
    // 同时也确保窗口内已切到其他集后再次打开初始同一 VideoPlayerRequest 时能强制重载。
    val playerJob = remember(request, requestGeneration) { SupervisorJob() }
    val playerScope = remember(playerJob) { CoroutineScope(Dispatchers.Main.immediate + playerJob) }
    val player = remember(playerScope) { MediampPlayer(Unit, playerScope.coroutineContext) }
    // 从已预热的内存偏好快照无锁直取，不在组合首帧阻塞 EDT
    val initialSnapshot = remember(request, requestGeneration) { services.preferences.currentSnapshot }
    var latestVolume by remember { mutableStateOf(settings.get(KEY_PLAYER_VOLUME).toFloatOrNull()) }
    val backend = remember(player) {
        MediampPlaybackBackend(
            player,
            playerScope,
            hardwareDecoding = initialSnapshot.hardwareDecoding,
            initialSubtitleStyle = initialSnapshot.subtitleStyle,
        ).also { created ->
            // mpv 的音量在换文件时保留，覆盖窗口重建后端时沿用最新非静音音量
            latestVolume?.let(created::setVolume)
        }
    }
    // 音量按本机记住，下一个窗口、下次启动照旧。不进设置同步：各台设备的音箱与系统音量不同。
    // 静音（音量为 0）不记：下次打开一片寂静，像是坏了
    LaunchedEffect(backend) {
        snapshotFlow { backend.volume }
            .filterNotNull()
            .filter { it > 0f }
            .onEach { latestVolume = it }
            .debounce(VOLUME_SAVE_DEBOUNCE_MILLIS)
            .collect { settings.set(KEY_PLAYER_VOLUME, it.toString()) }
    }
    DisposableEffect(Unit) {
        onDispose {
            latestVolume?.takeIf { it > 0f }?.let { settings.set(KEY_PLAYER_VOLUME, it.toString()) }
        }
    }
    val downloads = services.downloadManager
    // 主界面给的同目录视频；从传输页打开时为空，进来后再按父目录取
    var siblingVideos by remember(request, requestGeneration) { mutableStateOf(request.playlist) }
    val state = remember(request, requestGeneration) {
        PlayerScreenState(
            repository = services.mediaRepository,
            backend = backend,
            scope = playerScope,
            initialFileId = request.fileId,
            initialFileName = request.fileName,
            initialLocalPath = request.localPath,
            initialStartMillis = request.startMillis,
            // 本地副本按文件长度验完整性，需要对应的 FileStat，从同目录列表里取
            resolveLocalPath = { fileId, hint ->
                hint?.takeIf { File(it).exists() }
                    ?: siblingVideos.find { it.id == fileId }
                        ?.let { downloads.findCompletedLocalPath(it) }
                        ?.takeIf { File(it).exists() }
            },
            defaultMaxHeight = { services.preferences.playbackMaxHeightFlow.first() },
            aiSubtitleDecoder = dev.piko.desktop.media.DesktopAiSubtitlePcmDecoder(),
            aiSubtitleVadFactory = { dev.piko.shared.media.player.JvmSileroVadLoader.create() },
            initialAiSubtitleLanguage = initialSnapshot.aiSubtitleLanguage,
            onPersistAiSubtitleLanguage = { services.preferences.setAiSubtitleLanguage(it) },
            initialAiSubtitleOnDemand = initialSnapshot.aiSubtitleOnDemand,
            onPersistAiSubtitleOnDemand = { services.preferences.setAiSubtitleOnDemand(it) },
            initialAiSubtitleSavedSeconds = initialSnapshot.aiSubtitleSavedSeconds,
            onAddAiSubtitleSavedSeconds = { services.preferences.addAiSubtitleSavedSeconds(it) },
            calibrationStore = services.subtitleCalibrations,
            driveSubtitleSaver = services.driveSubtitleSaver,
            resolveVideoParentId = { vid ->
                services.driveRepository.knownParentOf(vid)
                    ?: services.driveRepository.knownFile(vid)?.parentId
                    ?: services.driveRepository.locateFolder(vid).getOrNull()?.lastOrNull()?.id
                    ?: services.driveRepository.getFileDetail(vid).getOrNull()?.parentId
            },
            isTargetFolderLocked = { account, folderId ->
                folderId in services.receivingActivity.exclusiveRoots(account)
            },
            openLocalRandomAccess = { path ->
                runCatching { dev.piko.shared.media.LocalFileRandomAccessSource(path) }.getOrNull()
            },
        )
    }
    val aiSubtitleState by state.aiSubtitleState.collectAsState()
    val volume = remember(backend) { Snapshot.withoutReadObservation { backend.volume }?.let { BackendVolume(backend) } }
    val isSpoilerBlurEnabled by services.preferences.spoilerBlurFlow.collectAsState(
        initial = services.preferences.currentSnapshot.spoilerBlurEnabled,
    )
    val seekStepSeconds by services.preferences.playerSeekStepSecondsFlow
        .collectAsState(initial = PlayerGestureDefaults.SEEK_STEP_SECONDS)
    val longPressSpeed by services.preferences.playerBoostSpeedFlow.collectAsState(initial = PlayerGestureDefaults.BOOST_SPEED)
    val subtitleStyle by services.preferences.subtitleStylePrefsFlow
        .collectAsState(initial = initialSnapshot.subtitleStyle)
    LaunchedEffect(backend, subtitleStyle) {
        backend.setSubtitleStyle(subtitleStyle)
    }
    val snackbarHostState = remember { SnackbarHostState() }
    var playerBusyMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(request, requestGeneration) {
        // 主界面给的只有视频，字幕文件总要自己列一次目录取；传入 currentFileId 以在单文件队列时回落到当前文件夹队列
        val siblings = services.driveRepository.siblingMedia(request.fileId)
        if (siblingVideos.isEmpty()) siblingVideos = siblings.videos
        state.playlist = playlistOf(siblingVideos, services.preferences, siblings.subtitles, currentFileId = request.fileId)
    }

    // 与 Android 相同：同目录元数据到了之后再验一次磁盘，下好的片子从当前位置换到本地文件
    LaunchedEffect(state.fileId, siblingVideos) {
        if (state.isLocalPlayback) return@LaunchedEffect
        val stat = siblingVideos.find { it.id == state.fileId } ?: return@LaunchedEffect
        downloads.findCompletedLocalPath(stat)?.takeIf { File(it).exists() }?.let(state::useLocalCopy)
    }

    LaunchedEffect(state, state.title) { onTitleChange(state.title) }

    ObserveMessages(state.messages, snackbarHostState)

    val platform = LocalPikoPlatform.current
    val calibrationHost = rememberSubtitleCalibrationHostController(
        state = state,
        scope = scope,
        snackbarHostState = snackbarHostState,
        platform = platform,
        localExportDirProvider = { state.resolvedLocalPath?.let { File(it).parent } },
    )
    DisposableEffect(calibrationHost) {
        registerCloseGuard { proceed -> calibrationHost.guardUnsavedOnlineBefore(proceed) }
        onDispose { registerCloseGuard(null) }
    }

    // Linux 上 MediaMP 的画面经 GLX 与 Skiko 共享纹理，Skiko 退到软件渲染时（没有硬件 OpenGL，llvmpipe 也被它拒绝）
    // 画面一直是黑的，打开也不返回。说一句原因，免得用户对着黑屏等。渲染方式在窗口头几帧里才定下来
    if (isLinux) {
        LaunchedEffect(window, backend) {
            delay(2_000)
            if (window.renderApi.name.startsWith("SOFTWARE") && !hasActiveLinuxVideoSurface(backend.player)) {
                PikoLog.w("Player", "Skiko is using ${window.renderApi} and GLX fallback surface is unavailable; unable to render video on Linux")
                snackbarHostState.showError(tr("未检测到可用的硬件 OpenGL，无法渲染视频画面。请检查显卡驱动程序。", "Hardware OpenGL is unavailable; unable to render video. Check your graphics driver.", "利用可能なハードウェアOpenGLがないため映像を描画できません。グラフィックスドライバーを確認してください。", "사용 가능한 하드웨어 OpenGL이 없어 동영상을 렌더링할 수 없습니다. 그래픽 드라이버를 확인해 주세요.", "未偵測到可用的硬體 OpenGL，無法繪製影片畫面。請檢查顯示卡驅動程式。"))
            }
        }
    }

    var listenMode by remember(request, requestGeneration) { mutableStateOf(false) }
    val showListen = !state.isImage && (state.isAudioFile || listenMode)
    LaunchedEffect(showListen) {
        if (showListen && isFullscreen) onToggleFullscreen()
    }

    // Windows SMTC：将系统媒体卡片、键盘多媒体键与蓝牙耳机控制绑定到当前独立播放窗口（按窗口复用，避免覆盖视频时在 EDT 重绑 HWND）
    val latestState by rememberUpdatedState(state)
    val smtcSession = remember(window) {
        if (!WinRTSupport.isWindows) {
            null
        } else {
            WindowsSmtcSession(
                listener = object : SmtcActionListener {
                    override fun onPlay() = latestState.play()
                    override fun onPause() = latestState.pause()
                    override fun onStop() = latestState.pause()
                    override fun onNext() = latestState.playNext()
                    override fun onPrevious() = latestState.playPrevious()
                },
            )
        }
    }
    DisposableEffect(smtcSession, window) {
        smtcSession?.attach(window)
        onDispose { smtcSession?.close() }
    }
    LaunchedEffect(
        smtcSession,
        state.isImage,
        state.isPlaying,
        state.isLoading,
        state.title,
        state.currentEntry,
        state.previousEntry,
        state.nextEntry,
        showListen,
    ) {
        val session = smtcSession ?: return@LaunchedEffect
        val subtitle = state.currentEntry?.sectionLabel
            ?.takeIf { it.isNotBlank() && it != state.title }
            ?: "Piko"
        session.sync(
            SmtcState(
                active = !state.isImage,
                isPlaying = state.isPlaying,
                isBuffering = state.isLoading,
                title = state.title,
                subtitle = subtitle,
                canPrevious = state.previousEntry != null,
                canNext = state.nextEntry != null,
                isVideo = !showListen,
            ),
        )
    }

    // 播放防锁屏：仅观看视频画面且正在播时持有，听音频/暂停/关窗时释放
    DisposableEffect(state.isPlaying, showListen) {
        val displayLease = when {
            !state.isPlaying || showListen -> null
            isMacOs -> MacOs.preventSleep()
            isLinux -> LinuxDesktop.preventSleep()
            else -> WinRTSupport.acquireDisplayRequest()
        }
        onDispose { displayLease?.close() }
    }

    DisposableEffect(state, backend, player) {
        onDispose {
            // release 的回调在 retireScope 的 IO 线程执行，代理流已全部关闭。
            state.release {
                backend.markClosing()
                playerJob.cancel()
                runCatching { player.close() }.onFailure { PikoLog.w("Player", "Failed to close native player", it) }
            }
        }
    }

    Box(modifier.fillMaxSize().background(Color.Black)) {
        if (state.isImage) {
            val frameless = dev.piko.ui.platform.LocalFramelessWindow.current
            val latestFullscreen by rememberUpdatedState(isFullscreen)
            val latestToggleFullscreen by rememberUpdatedState(onToggleFullscreen)
            val latestFrameless by rememberUpdatedState(frameless)
            val heldImageKeys = remember { HashSet<Key>() }
            val windowFocused = LocalWindowInfo.current.isWindowFocused
            LaunchedEffect(windowFocused) {
                if (!windowFocused) heldImageKeys.clear()
            }
            DisposableEffect(Unit) {
                registerKeyFallback { event ->
                    when (event.type) {
                        KeyEventType.KeyUp -> {
                            heldImageKeys.remove(event.key)
                            false
                        }
                        KeyEventType.KeyDown -> {
                            if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) false
                            else when (event.key) {
                                Key.F, Key.F11 -> {
                                    if (heldImageKeys.add(event.key)) latestToggleFullscreen()
                                    true
                                }
                                Key.Escape -> if (latestFullscreen) {
                                    if (heldImageKeys.add(Key.Escape)) latestToggleFullscreen()
                                    true
                                } else false
                                Key.T -> {
                                    val fw = latestFrameless ?: return@registerKeyFallback false
                                    if (heldImageKeys.add(Key.T)) fw.setAlwaysOnTop(!fw.isAlwaysOnTop)
                                    true
                                }
                                else -> false
                            }
                        }
                        else -> false
                    }
                }
                onDispose { registerKeyFallback(null) }
            }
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
                    onBackClick = onClose,
                    windowActions = windowActions,
                    modifier = Modifier.align(Alignment.TopCenter),
                )
            }
        } else if (showListen) {
            // 纯音频文件或主动切入「听视频」：不挂载视频渲染表面以零 GPU 帧开销持续播放音频，切回视频无缝恢复画面
            ListenScreen(
                state = state,
                onBackClick = { if (listenMode && !state.isAudioFile) listenMode = false else onClose() },
                volumeControl = volume,
                windowActions = { ListenWindowChromeButtons(windowActions) },
                onSwitchToVideo = if (!state.isAudioFile) ({ listenMode = false }) else null,
                topChromePadding = windowActions.topChromePadding,
                showBackButton = false,
                registerKeyFallback = registerKeyFallback,
                modifier = Modifier.fillMaxSize(),
            )
            PikoSnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp),
            )
        } else {
            PikoMpvVideoSurface(backend.player, Modifier.fillMaxSize())

            val positionMillisProvider = remember(state) { { state.positionMillis } }
            val bufferedPositionMillisProvider = remember(state) { { state.bufferedPositionMillis } }
            val handleSeekStepChange: (Int) -> Unit = remember(scope, services.preferences) {
                { scope.launch { services.preferences.setPlayerSeekStepSeconds(it) } }
            }
            val handleLongPressSpeedChange: (Float) -> Unit = remember(scope, services.preferences) {
                { scope.launch { services.preferences.setPlayerBoostSpeed(it) } }
            }
            val handleRotationChange: (Int) -> Unit = remember(state, onQuarterTurn) {
                { degrees ->
                    // 只在用户转的时候动窗口；换集时 mpv 自己保留旋转，窗口本就是转过的样子
                    val turned = (degrees - state.rotationDegrees) % 180 != 0
                    state.setRotation(degrees)
                    if (turned) onQuarterTurn()
                }
            }
            val pickLocalSubtitle: () -> Unit = remember(state, scope, snackbarHostState) {
                {
                    // 属主要在点击的当下取，launch 之后焦点可能已经变了
                    val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
                    // 文件框开着时照常播放，可能已连播到下一集
                    val videoFileId = state.fileId
                    scope.launch {
                        val file = chooseSubtitleFile(owner) ?: return@launch
                        if (isPlayerSubtitleName(file.name)) {
                            state.addLocalSubtitle(videoFileId, file.absolutePath, file.name)
                        } else {
                            snackbarHostState.showError(tr("不支持此字幕格式", "Unsupported subtitle format", "未対応の字幕形式です", "지원하지 않는 자막 형식입니다", "不支援此字幕格式"))
                        }
                    }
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
            val handleSubtitleStyleChange: (SubtitleStylePrefs) -> Unit = remember(backend, scope, services.preferences) {
                { updated ->
                    val sanitized = updated.sanitize()
                    backend.setSubtitleStyle(sanitized)
                    scope.launch { services.preferences.setSubtitleStylePrefs(sanitized) }
                }
            }

            val scrubFrameCache = rememberScrubFrameCache(
                state = state,
                storyboardCache = services.storyboardCache,
                mediaRepository = services.mediaRepository,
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
                onQualityChange = state::selectQuality,
                onRetry = state::retry,
                onRestartFromBeginning = state::restartFromBeginning,
                onBack = onClose,
                onToggleFullscreen = onToggleFullscreen,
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
                volume = volume,
                seekThumbOnHoverOnly = true,
                idleCursor = BlankPointerIcon,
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
                onMountOnlineSubtitle = mountOnlineSubtitle.takeIf { state.canAddSubtitle && services.onlineSubtitles != null },
                subtitleStyle = subtitleStyle,
                supportsVideoSubtitleStyle = backend.supportsSubtitleStyle,
                onSubtitleStylePreview = handleSubtitleStylePreview,
                onSubtitleStyleChange = handleSubtitleStyleChange,
                registerKeyFallback = registerKeyFallback,
                windowActions = windowActions,
                onSwitchToListen = { listenMode = true },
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

@Composable
private fun RowScope.ListenWindowChromeButtons(windowActions: PlayerWindowActions) {
    windowActions.onToggleAlwaysOnTop?.let { onPin ->
        TooltipIconButton(
            icon = if (windowActions.isAlwaysOnTop) Icons.Filled.PushPin else Icons.Outlined.PushPin,
            label = if (windowActions.isAlwaysOnTop) {
                tr("取消置顶", "Unpin", "最前面表示を解除", "고정 해제", "取消置頂")
            } else {
                tr("置顶", "Pin on top", "最前面に表示", "항상 위에 표시", "置頂")
            },
            onClick = onPin,
            shortcut = "T",
        )
    }
    if (windowActions.showWindowButtons) {
        windowActions.onMinimize?.let { onMin ->
            TooltipIconButton(
                icon = Icons.Filled.Remove,
                label = stringResource(Res.string.player_minimize),
                onClick = onMin,
            )
        }
        windowActions.onToggleMaximize?.let { onMax ->
            val restored = windowActions.isMaximized || windowActions.isFullscreen
            TooltipIconButton(
                icon = if (restored) Icons.Filled.FilterNone else Icons.Filled.CropSquare,
                label = stringResource(if (restored) Res.string.player_restore else Res.string.player_maximize),
                onClick = onMax,
            )
        }
        windowActions.onClose?.let { onClose ->
            TooltipIconButton(
                icon = Icons.Filled.Close,
                label = tr("关闭", "Close", "閉じる", "닫기", "關閉"),
                onClick = onClose,
            )
        }
    }
}

/** 系统的文件框，只挑一个字幕文件，经 [AwtDialogs] 弹。取消时为 null。 */
private suspend fun chooseSubtitleFile(owner: Window?): File? = AwtDialogs.chooseFiles(
    owner = owner,
    title = tr("选择字幕文件", "Choose subtitle file", "字幕ファイルを選択", "자막 파일 선택", "選擇字幕檔案"),
    multiple = false,
    pattern = PLAYER_SUBTITLE_EXTENSIONS.joinToString(";") { "*.$it" },
    filter = ::isPlayerSubtitleName,
).firstOrNull()

// settings.properties 里的键，与 DesktopPikoPreferences 的 player.* 同一命名空间，只是不经偏好接口：Android 用系统音量，用不上
private const val KEY_PLAYER_VOLUME = "player.volume"
// 拖滑块、滚滚轮时连续在变，停下来再写盘
private const val VOLUME_SAVE_DEBOUNCE_MILLIS = 500L

/** 桌面没有系统媒体音量可借，音量手势、方向键与底栏滑块调的是 mpv 自身的音量。 */
@Stable
private class BackendVolume(private val backend: PlaybackBackend) : PlayerLevelControl {
    override fun current(): Float = backend.volume ?: 1f

    override fun set(fraction: Float): Float {
        backend.setVolume(fraction)
        return fraction
    }
}

// 控件收起后连指针一起藏起来，全屏看片时指针停在画面中央很碍眼
private val BlankPointerIcon = PointerIcon(
    Toolkit.getDefaultToolkit().createCustomCursor(
        BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB),
        Point(0, 0),
        "piko-blank",
    ),
)
