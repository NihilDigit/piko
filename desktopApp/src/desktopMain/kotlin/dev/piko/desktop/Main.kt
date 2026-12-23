package dev.piko.desktop

import dev.piko.shared.i18n.enCount

import dev.piko.ui.resources.*
import dev.piko.ui.i18n.stringResource

import dev.piko.shared.i18n.tr

import java.util.Locale
import dev.piko.shared.i18n.PikoLocale

import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import dev.piko.ui.components.PikoDialog
import dev.piko.ui.components.PikoDialogConfirm
import dev.piko.shared.PikoHome
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.loadImageBitmap
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.awaitApplication
import dev.piko.desktop.motion.SystemReducedMotion
import dev.piko.ui.theme.PikoMotionScale
import androidx.compose.ui.window.Tray
import dev.piko.desktop.ui.clips.ClipFeedWindow
import dev.piko.desktop.ui.player.PlayerWindowSlot
import dev.piko.desktop.ui.player.VideoPlayerWindow
import dev.piko.desktop.ui.player.MpvLogBridge
import dev.piko.desktop.ui.player.openPlayerRequest
import dev.piko.desktop.ui.viewer.ImageViewerWindow
import dev.piko.desktop.update.DesktopAppUpdater
import dev.piko.desktop.update.WindowsInstaller
import dev.piko.desktop.winrt.WinRTSupport
import dev.piko.desktop.winrt.WindowsEfficiencyMode
import dev.piko.desktop.winrt.WindowsLinkAssociation
import dev.piko.download.DownloadStatus
import dev.piko.download.DownloadTask
import dev.piko.shared.data.FilePikoCacheStore
import dev.piko.shared.data.streamingCodec
import kotlinx.serialization.json.Json
import dev.piko.shared.sync.JvmSyncCipher
import dev.piko.shared.media.subtitle.OnlineSubtitleService
import dev.piko.shared.network.createPikoAuxiliaryHttpClient
import dev.piko.shared.scrape.MetaTubeService
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import dev.piko.shared.data.PikoClientManager
import dev.piko.shared.state.InstantSheetState
import dev.piko.shared.state.TorrentMagnet
import dev.piko.shared.state.launchOnAccountLeave
import dev.piko.shared.download.PikoDownloadCoordinator
import dev.piko.shared.log.LogLevel
import dev.piko.shared.log.PikoLog
import dev.piko.shared.media.FileClipCache
import dev.piko.shared.media.PikoMediaRepository
import dev.piko.shared.memory.PikoMemoryGovernor
import dev.piko.shared.memory.cacheBudget
import dev.piko.shared.net.PikoProxySelector
import dev.piko.shared.upload.UploadTask
import dev.piko.ui.PikoApp
import dev.piko.ui.PikoServices
import dev.piko.ui.ClipFeedLinks
import dev.piko.ui.ImageViewerRequest
import dev.piko.ui.VideoPlayerHost
import dev.piko.ui.VideoPlayerRequest
import dev.piko.ui.backgroundWorkChanges
import dev.piko.ui.hasBackgroundWork
import dev.piko.ui.hasDesktopResumeContext
import dev.piko.ui.desktopSessionChanges
import dev.piko.ui.workNotices
import dev.piko.ui.components.LocalAntiDiagonalResizeCursor
import dev.piko.ui.components.LocalDiagonalResizeCursor
import dev.piko.ui.components.LocalHorizontalResizeCursor
import dev.piko.ui.components.LocalVerticalResizeCursor
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.ui.theme.LocalWindowVisible
import dev.piko.ui.theme.PikoTheme
import dev.piko.ui.theme.frame
import androidx.compose.ui.platform.LocalDensity
import dev.piko.ui.theme.appearanceFlow
import dev.piko.ui.theme.isDark
import java.awt.Dimension
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 打包 release 时 Compose 以这个系统属性跑一遍 AOT 训练。训练进程要自己退出，JVM 在退出时
 * 写出 AOT 缓存；给它足够的时间走完开窗、首屏与列表这段启动路径。
 */
private const val AOT_TRAINING_PROPERTY = "compose.aot.training-run"
private const val AOT_TRAINING_MILLIS = 12_000L
private const val CLOSE_BEHAVIOR_ASKED_KEY = "window.closeToTrayAsked"
private const val CLOSE_BEHAVIOR_REMEMBER_CHECKED_KEY = "window.closeToTrayRememberChecked"
private const val BACKGROUND_HINT_SHOWN_KEY = "window.backgroundHintShown"

fun main(args: Array<String>) {
    if ("--disable-gpu" in args && System.getProperty("skiko.renderApi").isNullOrBlank()) {
        System.setProperty("skiko.renderApi", "SOFTWARE_FAST")
    } else if (isLinux) {
        LinuxDesktop.enableWslgHardwareOpenGl()
    }
    PikoLocale.bindSystemLocale(Locale.getDefault().toLanguageTag())
    dev.piko.shared.media.player.SubtitleEncoding.install(dev.piko.shared.media.player.JvmSubtitleTextTranscoder)
    dev.piko.shared.media.reader.DocumentTextDecoder.install(dev.piko.shared.media.reader.JvmDocumentCharsetDecoder)
    if (isMacOs) {
        dev.piko.shared.media.cache.PlatformFileClone.tryClone = { src, dst ->
            MacOs.mapCloneErrno(MacOs.tryCloneFile(src, dst))
        }
    }
    // 最先做：之后任何一处碰到 JNA / sqlite-bundled 都会让它们按当时的属性初始化
    useBundledJnaDispatch()
    useBundledSqlite()
    // 走系统代理：JVM 默认只认 http.proxyHost 一类属性，不看 Windows 与 macOS 设置里的代理，
    // 在系统里开了代理（例如代理软件的「系统代理」模式）也照样直连。这个属性在 ProxySelector
    // 首次初始化时读取，所以放在一切网络请求之前。Android 不用设，系统会把网络的代理同步给进程
    System.setProperty("java.net.useSystemProxies", "true")
    val isAotTraining = System.getProperty(AOT_TRAINING_PROPERTY) == "true"
    if (isAotTraining) {
        Thread({ Thread.sleep(AOT_TRAINING_MILLIS); exitProcess(0) }, "Piko-Aot-Training")
            .apply { isDaemon = true; start() }
    }
    System.getProperty(SELF_TEST_PROPERTY)?.let { name ->
        installLog(isSelfTest = true)
        val code = runSelfTest(name)
        runBlocking { withTimeoutOrNull(2_000) { PikoLog.flush() } }
        exitProcess(code)
    }
    // 打包机上可能正开着一个 Piko，训练进程不能把自己当成后来者转交后退出
    val singleInstance = if (isAotTraining) null else SingleInstance.acquireOrForward(absoluteTorrentPaths(args.toList())) ?: return
    // 拿到单实例锁之后才装：转交完参数就退出的后来者不该和主实例写同一个文件
    installLog()
    restoreClasspathTimes()
    // 赶在建窗口之前，理由见 setWmClass
    if (isLinux) LinuxDesktop.setWmClass()
    if (WinRTSupport.isWindows) {
        // 进程级 AUMID 必须在建窗口/发 Toast 之前设置；通知登记放后台线程，不挡启动。
        // magnet 与种子的关联不在这里静默写入：那会每次启动都抢走别的下载工具的协议，改为首次启动时询问，
        // 见 LinkAssociationPrompt
        runCatching { WinRTSupport.ensureAppUserModelId() }
            .onFailure { PikoLog.w("WinRT", "Failed to set process AppUserModelID", it) }
            .onSuccess { ok -> if (!ok) PikoLog.w("WinRT", "SetCurrentProcessExplicitAppUserModelID returned false") }
        Thread(
            {
                // 便携版同样有旧名缓存，放在只限安装版的登记之前
                WindowsLinkAssociation.forgetStaleName()
                // 只有 MSI 装的那份写登记：便携版、测试镜像与 gradle run 写的话，会盖掉安装版的通知图标
                val installedExe = runCatching { WindowsInstaller.installedExecutable() }
                    .onFailure { PikoLog.w("WinRT", "Failed to query MSI installed executable", it) }
                    .getOrNull() ?: return@Thread
                // 图标随安装包放在资源目录里，与窗口图标同源
                val icon = System.getProperty("compose.application.resources.dir")?.let { File(it, "app-icon.png") }
                runCatching { WinRTSupport.ensureNotificationRegistration(icon) }
                    .onFailure { PikoLog.w("WinRT", "Failed to register AUMID for toast notifications (${installedExe.name})", it) }
                    .onSuccess { ok -> if (!ok) PikoLog.w("WinRT", "Toast AUMID registration reported failure (${installedExe.name})") }
            },
            "Piko-Win32-Setup",
        ).apply { isDaemon = true; start() }
    }

    BundledMpvRuntime.prepareInBackground()

    val settings = DesktopSettingsStore()
    val preferences = DesktopPikoPreferences(settings, ::desktopPreferenceSecrets)
    val initialLanguage = runBlocking { preferences.appLanguageFlow.first() }
    Locale.setDefault(Locale.forLanguageTag(PikoLocale.resolve(initialLanguage).tag))
    PikoLocale.apply(initialLanguage)
    // 赶在任何 OkHttpClient（含图片加载器与 SDK）建出来之前，理由见 PikoProxySelector
    PikoProxySelector.install(runBlocking { preferences.proxySettingFlow.first() })
    CoroutineScope(Dispatchers.Default).launch { preferences.proxySettingFlow.collect(PikoProxySelector::apply) }
    installImageLoader()
    val motionScale = PikoMotionScale()
    SystemReducedMotion.follow(motionScale)
    motionScale.appReduced = runBlocking { preferences.reduceMotionFlow.first() }
    motionScale.einkReduced = runBlocking { preferences.einkModeFlow.first() }
    CoroutineScope(Dispatchers.Default).launch { preferences.reduceMotionFlow.collect { motionScale.appReduced = it } }
    CoroutineScope(Dispatchers.Default).launch { preferences.einkModeFlow.collect { motionScale.einkReduced = it } }
    val platform = DesktopPikoPlatform(settings, motionScale)
    val services = createServices(settings, preferences)
    val invalidTorrentNotices = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    // 外面送来的链接交给添加链接面板，四条路进来：启动参数、后来的进程转交、macOS 的 openURI 与 openFiles。
    // 记一行日志，只记哪一类、从哪条路来，不记链接本身：安装冒烟据此确认系统真把链接交给了 Piko
    fun deliverIncoming(args: List<String>, via: String): Boolean {
        val torrentCount = args.count(::isTorrentPath)
        val link = magnetIn(args)
        if (link == null) {
            if (torrentCount > 0) {
                PikoLog.w("App", "Failed to parse $torrentCount incoming .torrent file(s) via $via (corrupted or BitTorrent v2-only)")
                invalidTorrentNotices.tryEmit(Unit)
            }
            return false
        }
        PikoLog.i("IncomingLink", "Received incoming ${linkKindOf(args)} link via $via")
        services.instantMagnetRepository.onIncomingMagnet(link)
        return true
    }
    // magnet: 链接与种子经登记的关联唤起时，以启动参数进来；已在运行时由后来的进程转交过来
    val launchedWithLink = deliverIncoming(args.toList(), "args")
    // 带着链接启动时添加链接面板正要弹出，不再叠一个询问框，留到下次普通启动再问；训练进程没人回答
    val askLinkAssociation = !launchedWithLink && !isAotTraining
    val activations = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    singleInstance?.listen { forwarded ->
        deliverIncoming(forwarded, "single-instance")
        activations.tryEmit(Unit)
    }
    val quitRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    installMacHandlers(
        onOpenUri = { uri ->
            deliverIncoming(listOf(uri), "openURI")
            activations.tryEmit(Unit)
        },
        // 种子要读文件再算 infohash，回调在界面线程上，挪到后台做
        onOpenFiles = { files ->
            CoroutineScope(Dispatchers.IO).launch {
                deliverIncoming(files.map { it.absolutePath }, "openFiles")
                activations.tryEmit(Unit)
            }
        },
        onQuit = { quitRequests.tryEmit(Unit) },
        onReopen = { activations.tryEmit(Unit) },
    )

    val appearanceFlow = preferences.appearanceFlow(platform.supportsDynamicColor)
    // 偏好在内存里，同步读很快；先读好再开窗，首帧就是用户选的主题
    val initialAppearance = runBlocking { appearanceFlow.first() }

    // 与 application {} 相同，只是给根协程带上动画时长缩放：应用的 Recomposer 取这个上下文，各窗口（主窗口、
    // 播放器、信息流）的 Recomposer 又取自应用组合里的协程作用域，弹层与对话框共用所在窗口的，一路都带着它。
    // Compose Desktop 自己不提供 MotionDurationScale，不注入的话减少动画无从生效
    runBlocking(motionScale) { awaitApplication {
        // 任务栏/标题栏图标：desktopMain/resources/app-icon.png（docs/icon.svg 同源）。
        val appIcon = remember {
            object {}.javaClass.getResourceAsStream("/app-icon.png")
                ?.use { BitmapPainter(loadImageBitmap(it)) }
        }
        val appearance by appearanceFlow.collectAsState(initialAppearance)
        val players = remember { mutableStateListOf<PlayerWindowSlot>() }
        val imageViewers = remember { mutableStateListOf<ImageViewerRequest>() }
        // 信息流从网盘页弹出，只开一个窗口；已开着时再弹一次是把它调到前台。开着的这段时间应用内的侧栏收起，
        // 收回时再出现；关窗是关掉信息流，见 ClipFeedLinks
        var clipFeed by remember { mutableStateOf<ClipFeedLinks?>(null) }
        var clipFeedRaises by remember { mutableIntStateOf(0) }
        var mainWindow by remember { mutableStateOf<java.awt.Frame?>(null) }
        var portableFallback by remember { mutableStateOf(pendingPortableFallback(settings)) }
        // 播放器与信息流窗口等 mpv 运行库准备好再建，理由见 BundledMpvRuntime；启动后立刻打开的先排着
        val mpvReady by produceState(BundledMpvRuntime.isPrepared) {
            withContext(Dispatchers.IO) { BundledMpvRuntime.ensure() }
            value = true
        }
        val videoPlayer = remember {
            VideoPlayerHost.Detached(
                open = { request ->
                    openPlayerRequest(
                        slots = players,
                        request = request,
                        replaceExisting = platform.replacePlayerWindow.enabled.value,
                    )
                },
                openClipFeed = {
                    clipFeed = it
                    clipFeedRaises++
                },
                isClipFeedOpen = { clipFeed != null },
                closeClipFeed = { clipFeed = null },
                hasActivePlayer = { players.isNotEmpty() },
                openImage = { imageViewers += it },
            )
        }
        // 播放器、看图与信息流窗口在主界面之外，换号时主界面重建、它们不会跟着走：放的是上一个账号的文件，
        // 信息流与看图窗口的回调还指着上一个账号的主界面。随进程级会话一起关掉
        LaunchedEffect(Unit) {
            launchOnAccountLeave(services.clientManager) {
                players.clear()
                imageViewers.clear()
                clipFeed = null
            }
        }
        val hasActiveTransfers by remember(services) { services.backgroundWorkChanges() }
            .collectAsState(initial = services.hasBackgroundWork())
        val keepSessionAlive by remember(services) { services.desktopSessionChanges() }
            .collectAsState(initial = services.hasBackgroundWork() || services.hasDesktopResumeContext())
        // 执行结束但仍有待输入、报告或未知结果时保留托盘，避免自动退出丢失恢复入口。
        var isInBackground by remember { mutableStateOf(false) }
        var manualTraySession by remember { mutableStateOf(false) }
        var isMainWindowFocused by remember { mutableStateOf(true) }
        var askCloseBehavior by remember { mutableStateOf(false) }

        // 主窗口在前台时列表与 Snackbar 已经说明了，不再弹 Toast
        WorkNotifications(services) { isInBackground || !isMainWindowFocused }

        val closeToTray = platform.closeToTray?.enabled?.collectAsState()?.value == true
        var trayInstallFailed by remember { mutableStateOf(false) }
        val isTraySupported = remember {
            runCatching { java.awt.SystemTray.isSupported() }
                .onFailure { PikoLog.w("Tray", "Failed to query SystemTray support", it) }
                .getOrDefault(false)
        } && !trayInstallFailed
        var showInvalidTorrentDialog by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            invalidTorrentNotices.collect { showInvalidTorrentDialog = true }
        }
        val exitWatchdogStarted = remember { AtomicBoolean(false) }
        val armExitWatchdog = remember {
            {
                if (exitWatchdogStarted.compareAndSet(false, true)) {
                    startExitWatchdog()
                }
            }
        }
        val quitNow = remember(services, settings) {
            {
                runBlocking {
                    withTimeoutOrNull(PLAY_HISTORY_FLUSH_TIMEOUT_MILLIS) {
                        services.mediaRepository.flushPlayHistory(PLAY_HISTORY_FLUSH_TIMEOUT_MILLIS)
                    }
                }
                armExitWatchdog()
                runCatching { settings.flush() }
                    .onFailure { PikoLog.w("Settings", "Failed to flush desktop settings before exit", it) }
                runBlocking {
                    withTimeoutOrNull(800) {
                        services.downloadManager.flushPersistence()
                        services.uploadManager.flushPersistence()
                    }
                }
                exitApplication()
            }
        }
        val hasDetachedWindows = players.isNotEmpty() || imageViewers.isNotEmpty() || clipFeed != null
        LaunchedEffect(isInBackground) {
            if (!isInBackground) manualTraySession = false
        }
        LaunchedEffect(isInBackground, manualTraySession, keepSessionAlive, closeToTray, isTraySupported, hasDetachedWindows) {
            if (isInBackground && !manualTraySession && !(closeToTray && isTraySupported) && !keepSessionAlive && !hasDetachedWindows && !services.hasBackgroundWork() && !services.hasDesktopResumeContext()) quitNow()
        }
        // 更新脚本等本进程退出后才替换文件。下载会被中断，更新对话框已先征得用户同意
        LaunchedEffect(Unit) {
            platform.updater?.exitRequests?.collect { quitNow() }
        }

        if (isInBackground && isTraySupported) {
            BackgroundSystemTray(
                services = services,
                hasActiveTransfers = hasActiveTransfers,
                darkTheme = appearance.isDark(),
                appIcon = appIcon,
                onShow = { isInBackground = false },
                onOpenTransfers = {
                    services.requestOpenTransfers()
                    isInBackground = false
                    mainWindow?.let(::bringToFront)
                },
                onQuit = quitNow,
                onUnavailable = {
                    trayInstallFailed = true
                    isInBackground = false
                },
            )
        }

        val hideToTray: (manual: Boolean) -> Unit = { manual ->
            manualTraySession = manual && isTraySupported
            isInBackground = true
            // 用户已主动开启「最小化到托盘」或在询问框中点击该选项时，不再每次关窗都弹通知打扰；
            // 仅当用户未开启常驻托盘、因后台仍有未完任务而首次自动转入后台时提示一次。
            if (!(closeToTray && isTraySupported) && !(manual && isTraySupported) && settings.get(BACKGROUND_HINT_SHOWN_KEY) != "true") {
                settings.set(BACKGROUND_HINT_SHOWN_KEY, "true")
                Thread {
                    val reopenHint = when {
                        isMacOs -> tr("可从菜单栏图标重新打开", "Reopen from the menu bar icon", "メニューバーのアイコンから開けます", "메뉴 막대 아이콘에서 다시 열 수 있습니다", "可從選單列圖示重新開啟")
                        isLinux -> LinuxDesktop.backgroundHint()
                        else -> tr("可从通知区域图标重新打开", "Reopen from the notification area icon", "通知領域のアイコンから開けます", "알림 영역 아이콘에서 다시 열 수 있습니다", "可從通知區域圖示重新開啟")
                    }
                    if (services.hasBackgroundWork()) showSystemNotification(tr("Piko 在后台继续处理", "Piko is working in the background", "Pikoはバックグラウンドで処理中です", "Piko가 백그라운드에서 작업 중입니다", "Piko 在背景繼續處理"), tr("任务完成后将自动退出；待确认的结果会保留，$reopenHint。", "Quits automatically when tasks finish. Results requiring attention are kept. $reopenHint.", "タスク完了後に自動終了します。確認が必要な結果は保持されます。$reopenHint。", "작업 완료 후 자동 종료됩니다. 확인이 필요한 결과는 유지됩니다. $reopenHint.", "任務完成後將自動結束；待確認的結果會保留，$reopenHint。"))
                    else showSystemNotification(tr("Piko 已保留待处理工作", "Piko kept your pending work", "Pikoは未処理の作業を保持しています", "Piko가 대기 중인 작업을 유지했습니다", "Piko 已保留待處理工作"), tr("重新打开窗口可继续处理，$reopenHint。", "Reopen the window to continue. $reopenHint.", "ウィンドウを開き直すと続行できます。$reopenHint。", "창을 다시 열어 계속할 수 있습니다. $reopenHint.", "重新開啟視窗即可繼續處理，$reopenHint。"))
                }.start()
            }
        }

        val closeMainWindow = {
            if (services.hasBackgroundWork() || services.hasDesktopResumeContext() || hasDetachedWindows || (closeToTray && isTraySupported)) {
                hideToTray(closeToTray && isTraySupported)
            } else if (isTraySupported && platform.closeToTray != null && settings.get(CLOSE_BEHAVIOR_ASKED_KEY) != "true") {
                askCloseBehavior = true
            } else {
                quitNow()
            }
        }
        val currentCloseMainWindow by rememberUpdatedState(closeMainWindow)
        // macOS 的 Cmd+Q：窗口还开着时同关窗；已经藏进后台再退出，是明确要结束传输
        LaunchedEffect(Unit) {
            quitRequests.collect { if (isInBackground) quitNow() else currentCloseMainWindow() }
        }

        val mainWindowState = rememberRememberedWindowState(settings, "main", DpSize(1120.dp, 760.dp))
        val mainWindowVisible = !isInBackground && !mainWindowState.isMinimized
        // Detached playback/feed/viewer windows keep the process visible even when the main window is hidden.
        val memoryVisible = mainWindowVisible || players.isNotEmpty() || imageViewers.isNotEmpty() || clipFeed != null
        LaunchedEffect(memoryVisible) {
            PikoMemoryGovernor.Shared.onVisibilityChanged(memoryVisible)
        }
        // Windows 进程能效模式（EcoQoS）：仅在主窗最小化/藏入托盘，且无独立窗口、无在途传输、无活跃信息流会话时启用，
        // 避免拖慢后台下载/上传/转封装或副屏停靠信息流播放。
        val clipFeedActive = clipFeed != null || services.clipFeedSession.root != null
        val shouldUseEfficiencyMode = !mainWindowVisible && !hasDetachedWindows && !hasActiveTransfers && !clipFeedActive
        LaunchedEffect(shouldUseEfficiencyMode) {
            WindowsEfficiencyMode.setEnabled(shouldUseEfficiencyMode)
        }
        DisposableEffect(Unit) {
            onDispose { WindowsEfficiencyMode.setEnabled(false) }
        }
        PikoWindow(
            onCloseRequest = closeMainWindow,
            onFatalClose = {
                armExitWatchdog()
                exitApplication()
            },
            visible = !isInBackground,
            windowVisible = mainWindowVisible,
            title = "Piko",
            icon = appIcon,
            state = mainWindowState,
        ) {
            // 再窄就放不下 compact 布局的底部导航与列表了；宽度下限等于一台窄手机
            LaunchedEffect(Unit) {
                window.minimumSize = Dimension(360, 560)
                mainWindow = window
            }
            val focused = LocalWindowInfo.current.isWindowFocused
            LaunchedEffect(focused) {
                services.onWindowFocusChanged("main", focused)
            }
            DisposableEffect(Unit) {
                onDispose { services.onWindowClosed("main") }
            }
            SideEffect { isMainWindowFocused = focused }
            TitleBarThemeEffect(window, appearance.isDark())
            PixelAlignedContentEffect(window)
            TaskbarDownloadProgress(window, services.downloadManager)
            LaunchedEffect(Unit) {
                activations.collect {
                    isInBackground = false
                    bringToFront(window)
                }
            }
            // 标题栏与 PikoApp 共用外层单份 PikoTheme（避免重复 animateColorScheme 与双层 Surface）；PikoTheme 读平台字体，平台须先提供
            CompositionLocalProvider(
                LocalPikoPlatform provides platform,
                LocalWindowVisible provides mainWindowVisible,
                LocalHorizontalResizeCursor provides HorizontalResizeCursor,
                LocalVerticalResizeCursor provides VerticalResizeCursor,
                LocalDiagonalResizeCursor provides DiagonalResizeCursor,
                LocalAntiDiagonalResizeCursor provides AntiDiagonalResizeCursor,
            ) {
                PikoTheme(appearance = appearance) {
                    // 与侧边栏、网盘页顶栏同为外框色；窗口窄于 600dp 或矮于 480dp 时侧边栏收起为紧凑导航，见 FormFactor
                    val colors = MaterialTheme.colorScheme
                    // 开着也只在有侧边栏的界面上收起标题栏，由界面声明（WindowCaption.Host），窄窗口与登录页仍有标题栏
                    val compactTitleBar = platform.compactTitleBar?.enabled?.collectAsState()?.value == true
                    WindowFrame(
                        title = "Piko",
                        icon = appIcon,
                        colors = TitleBarColors(colors.frame, colors.onSurface),
                        compactCaption = compactTitleBar,
                        // macOS 的全屏空间里系统收起了红绿灯，标题栏也跟着让出来
                        showTitleBar = mainWindowState.placement != WindowPlacement.Fullscreen,
                    ) {
                        MagnetDropTarget(
                            platform = platform,
                            appearance = appearance,
                            onMagnet = services.instantMagnetRepository::onIncomingMagnet,
                            onUpload = services.uploadManager::request,
                            onInvalidTorrent = { showInvalidTorrentDialog = true },
                        ) {
                            PikoApp(
                                onLanguageChanged = { Locale.setDefault(Locale.forLanguageTag(it.tag)) },
                                services = services,
                                platform = platform,
                                appearance = appearance,
                                videoPlayer = videoPlayer,
                                provideTheme = false,
                            )
                        }
                        if (askCloseBehavior) {
                            var rememberCloseChoice by remember {
                                mutableStateOf(settings.get(CLOSE_BEHAVIOR_REMEMBER_CHECKED_KEY) != "false")
                            }
                            PikoDialog(
                                onDismissRequest = { askCloseBehavior = false },
                                title = { Text(stringResource(Res.string.text_close_main_window)) },
                                text = {
                                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Text(stringResource(Res.string.text_choose_what_the_close_button_does_change_this_anytime_in_appearance_settings))
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 40.dp)
                                                .toggleable(
                                                    value = rememberCloseChoice,
                                                    role = Role.Checkbox,
                                                    onValueChange = { checked ->
                                                        rememberCloseChoice = checked
                                                        settings.set(CLOSE_BEHAVIOR_REMEMBER_CHECKED_KEY, checked.toString())
                                                    },
                                                ),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Checkbox(checked = rememberCloseChoice, onCheckedChange = null)
                                            Spacer(Modifier.width(8.dp))
                                            Text(stringResource(Res.string.text_remember_my_choice), style = MaterialTheme.typography.bodyMedium)
                                        }
                                    }
                                },
                                confirmButton = {
                                    PikoDialogConfirm(
                                        label = tr("最小化到托盘", "Minimize to tray", "トレイに最小化", "트레이로 최소화", "最小化至系統匣"),
                                        onClick = {
                                            askCloseBehavior = false
                                            settings.set(CLOSE_BEHAVIOR_REMEMBER_CHECKED_KEY, rememberCloseChoice.toString())
                                            if (rememberCloseChoice) {
                                                settings.set(CLOSE_BEHAVIOR_ASKED_KEY, "true")
                                                platform.closeToTray?.set(true)
                                            }
                                            hideToTray(true)
                                        },
                                    )
                                },
                                dismissButton = {
                                    TextButton(
                                        onClick = {
                                            askCloseBehavior = false
                                            settings.set(CLOSE_BEHAVIOR_REMEMBER_CHECKED_KEY, rememberCloseChoice.toString())
                                            if (rememberCloseChoice) {
                                                settings.set(CLOSE_BEHAVIOR_ASKED_KEY, "true")
                                                platform.closeToTray?.set(false)
                                            }
                                            quitNow()
                                        },
                                    ) {
                                        Text(stringResource(Res.string.text_quit))
                                    }
                                },
                            )
                        }
                        if (showInvalidTorrentDialog) {
                            PikoDialog(
                                onDismissRequest = { showInvalidTorrentDialog = false },
                                title = {
                                    Text(
                                        tr(
                                            "无法解析种子文件",
                                            "Cannot read torrent file",
                                            "トレントファイルを読み取れません",
                                            "토렌트 파일을 읽을 수 없습니다",
                                            "無法解析種子檔案",
                                        ),
                                    )
                                },
                                text = {
                                    Text(
                                        tr(
                                            "此 .torrent 文件已损坏，或仅包含暂不支持的 BitTorrent v2 格式。",
                                            "The .torrent file is corrupted or uses a BitTorrent v2-only info dictionary that cannot be converted into a magnet link.",
                                            "この .torrent ファイルは破損しているか、マグネットリンクに変換できない BitTorrent v2 専用の形式です。",
                                            "이 .torrent 파일이 손상되었거나 마그넷 링크로 변환할 수 없는 BitTorrent v2 전용 형식입니다.",
                                            "該 .torrent 檔案已損毀，或僅包含暫不支援的 BitTorrent v2 資訊字典。",
                                        ),
                                    )
                                },
                                confirmButton = {
                                    PikoDialogConfirm(
                                        label = tr("知道了", "OK", "OK", "확인", "知道了"),
                                        onClick = { showInvalidTorrentDialog = false },
                                    )
                                },
                            )
                        }
                        // 两个对话框不叠在一起：先说数据去了哪里，关掉之后才问关联
                        val fallback = portableFallback
                        if (fallback != null) {
                            PortableFallbackNotice(fallback, settings, onDismiss = { portableFallback = null })
                        } else if (askLinkAssociation) {
                            LinkAssociationPrompt(platform.linkAssociation, settings)
                        }
                    }
                }
            }
        }

        imageViewers.forEach { request ->
            key(request) {
                ImageViewerWindow(
                    request = request,
                    services = services,
                    platform = platform,
                    settings = settings,
                    appearance = appearance,
                    icon = appIcon,
                    onLocate = request.onLocate?.let { locate ->
                        { file ->
                            isInBackground = false
                            locate(file)
                            mainWindow?.let(::bringToFront)
                        }
                    },
                    onClose = { imageViewers.remove(request) },
                )
            }
        }

        if (mpvReady) clipFeed?.let { links ->
            val windowLinks = remember(links) {
                ClipFeedLinks(
                    playFull = links.playFull,
                    // 位置在主窗口里，主窗口可能被片段窗口盖着或藏在托盘
                    locate = { file ->
                        isInBackground = false
                        links.locate(file)
                        mainWindow?.let(::bringToFront)
                    },
                    dock = {
                        links.dock()
                        isInBackground = false
                        mainWindow?.let(::bringToFront)
                    },
                    close = links.close,
                )
            }
            ClipFeedWindow(
                links = windowLinks,
                raise = clipFeedRaises,
                services = services,
                platform = platform,
                settings = settings,
                appearance = appearance,
                icon = appIcon,
                pausedByHost = players.isNotEmpty(),
            )
        }

        // 默认每个播放请求新建独立窗口；开启「打开新视频时覆盖已有播放窗口」后复用已有窗口并置前
        if (mpvReady) players.forEach { slot ->
            key(slot) {
                VideoPlayerWindow(
                    request = slot.request,
                    requestGeneration = slot.requestGeneration,
                    services = services,
                    platform = platform,
                    settings = settings,
                    appearance = appearance,
                    icon = appIcon,
                    onClose = { players.remove(slot) },
                    raise = slot.raise,
                )
            }
        }
    } }
    runBlocking {
        withTimeoutOrNull(PLAY_HISTORY_FLUSH_TIMEOUT_MILLIS) {
            services.mediaRepository.flushPlayHistory(PLAY_HISTORY_FLUSH_TIMEOUT_MILLIS)
        }
    }
    runCatching { settings.flush() }
        .onFailure { PikoLog.w("Settings", "Failed to flush desktop settings on shutdown", it) }
    // 照 application {} 的默认做法当场结束进程，否则关窗后进程还要挂一到四秒才退
    exitProcess(0)
}

private const val PLAY_HISTORY_FLUSH_TIMEOUT_MILLIS = 4_500L
private const val EXIT_WATCHDOG_GRACE_MILLIS = 5_000L
private const val EXIT_WATCHDOG_HALT_DELAY_MILLIS = 3_000L

/**
 * 退出看门狗：在应用主动退出或更新器请求重启时启动守护线程，防止残留 mpv JNI 销毁或阻塞的 shutdown hook
 * 拖死进程退出（尤其是 Windows 更新器 `WindowsUpdateApplier` 等待本进程退出时）。
 */
private fun startExitWatchdog() {
    Thread(
        {
            runCatching { Thread.sleep(EXIT_WATCHDOG_GRACE_MILLIS) }
            PikoLog.w("App", "Process did not exit within ${EXIT_WATCHDOG_GRACE_MILLIS}ms; forcing exit")
            runCatching { runBlocking { withTimeoutOrNull(300) { PikoLog.flush() } } }
            Thread(
                {
                    runCatching { Thread.sleep(EXIT_WATCHDOG_HALT_DELAY_MILLIS) }
                    Runtime.getRuntime().halt(0)
                },
                "Piko-Exit-Halt",
            ).apply {
                isDaemon = true
                start()
            }
            exitProcess(0)
        },
        "Piko-Exit-Watchdog",
    ).apply {
        isDaemon = true
        start()
    }
}

@Composable
private fun ApplicationScope.BackgroundSystemTray(
    services: PikoServices,
    hasActiveTransfers: Boolean,
    darkTheme: Boolean,
    appIcon: Painter?,
    onShow: () -> Unit,
    onOpenTransfers: () -> Unit,
    onQuit: () -> Unit,
    onUnavailable: () -> Unit,
) {
    val downloadsState = services.downloadManager.tasks.collectAsState()
    val uploadsState = services.uploadManager.tasks.collectAsState()
    val clientState = services.clientManager.currentClient.collectAsState()
    val hasActiveTransfersState = rememberUpdatedState(hasActiveTransfers)
    val traySummary by remember {
        derivedStateOf {
            val downloads = downloadsState.value.values
            val account = clientState.value?.account
            val activeAccountUploads = uploadsState.value.values.filter { it.account == account }
            val tooltip = if (hasActiveTransfersState.value) {
                backgroundTooltip(downloads, activeAccountUploads)
            } else {
                "Piko"
            }
            val canPauseAll = downloads.any { it.status.isActive } || activeAccountUploads.any { it.status.isActive }
            tooltip to canPauseAll
        }
    }
    val (rawTooltip, canPauseAll) = traySummary
    // 节流托盘提示文案更新（至少间隔 2 秒，启停切换立即刷新），避免 macOS 每帧跨 EDT -> AppKit 调 CTrayIcon.setToolTip。
    var trayTooltip by remember { mutableStateOf(rawTooltip) }
    LaunchedEffect(Unit) {
        var lastAppliedNanos = 0L
        var lastActive = hasActiveTransfersState.value
        snapshotFlow { traySummary.first to hasActiveTransfersState.value }.collect { (candidate, active) ->
            val now = System.nanoTime()
            val immediate = active != lastActive || candidate == "Piko" || trayTooltip == "Piko"
            if (candidate != trayTooltip && (immediate || now - lastAppliedNanos >= 2_000_000_000L)) {
                trayTooltip = candidate
                lastAppliedNanos = now
                lastActive = active
            }
        }
    }
    val showLabel = tr("显示 Piko", "Show Piko", "Pikoを表示", "Piko 표시", "顯示 Piko")
    val transfersLabel = tr("打开任务页", "Open tasks", "タスクを開く", "작업 열기", "開啟任務頁")
    val pauseAllText = tr("全部暂停", "Pause all", "すべて一時停止", "모두 일시 중지", "全部暫停")
    val pauseAllLabel = if (canPauseAll) pauseAllText else null
    val quitLabel = tr("立即退出", "Quit now", "今すぐ終了", "지금 종료", "立即結束")
    val pauseAllFromTray = remember(services) {
        {
            services.downloadManager.pauseAll()
            services.uploadManager.pauseAll()
        }
    }
    if (WinRTSupport.isWindows) {
        dev.piko.desktop.winrt.WindowsSystemTray(
            tooltip = trayTooltip,
            darkTheme = darkTheme,
            showLabel = showLabel,
            quitLabel = quitLabel,
            onShow = onShow,
            onQuit = onQuit,
            transfersLabel = transfersLabel,
            onOpenTransfers = onOpenTransfers,
            pauseAllLabel = pauseAllLabel,
            onPauseAll = pauseAllFromTray.takeIf { pauseAllLabel != null },
            onUnavailable = onUnavailable,
        )
    } else {
        val fallbackIcon = remember { BitmapPainter(ImageBitmap(16, 16)) }
        Tray(
            icon = appIcon ?: fallbackIcon,
            tooltip = trayTooltip,
            onAction = onShow,
            menu = {
                Item(showLabel, onClick = onShow)
                Item(transfersLabel, onClick = onOpenTransfers)
                // 保持菜单项结构静态并通过 enabled 控制可用性，避免状态切换时在 macOS 反复重建 CMenuItem。
                Item(pauseAllText, enabled = canPauseAll, onClick = pauseAllFromTray)
                Item(quitLabel, onClick = onQuit)
            },
        )
    }
}

private val DesktopCacheJson = Json { ignoreUnknownKeys = true }

// 侧栏拖宽处的悬停光标。公共代码里的 PointerIcon 没有调整大小这一种，见 LocalHorizontalResizeCursor
private val HorizontalResizeCursor = PointerIcon(java.awt.Cursor(java.awt.Cursor.E_RESIZE_CURSOR))

// 浮动面板（目录图）上下两边与四个角的悬停光标，见 FloatingPanel 的 ResizeHandles
private val VerticalResizeCursor = PointerIcon(java.awt.Cursor(java.awt.Cursor.N_RESIZE_CURSOR))
private val DiagonalResizeCursor = PointerIcon(java.awt.Cursor(java.awt.Cursor.NW_RESIZE_CURSOR))
private val AntiDiagonalResizeCursor = PointerIcon(java.awt.Cursor(java.awt.Cursor.NE_RESIZE_CURSOR))

private val DownloadStatus.isActive: Boolean
    get() = this == DownloadStatus.DOWNLOADING || this == DownloadStatus.PENDING

/**
 * 启动参数里的链接：magnet: 经注册的协议唤起时进来；分享链接没法注册成协议（https 归浏览器），
 * 但用命令行或快捷方式带着它启动时也认。交给添加链接面板，由它分辨两者。
 * 双击关联到 Piko 的 .torrent 文件时进来的是文件路径，与拖进窗口一样在本地换算成磁力链接。
 */
private fun magnetIn(args: List<String>): String? {
    args.firstOrNull { it.startsWith("magnet:", ignoreCase = true) || InstantSheetState.findShareLink(it) != null }
        ?.let { return it }
    val magnets = args.filter(::isTorrentPath).mapNotNull { TorrentMagnet.fromFile(File(it)) }
    return magnets.takeIf { it.isNotEmpty() }?.joinToString("\n")
}

private fun isTorrentPath(arg: String): Boolean = arg.endsWith(".torrent", ignoreCase = true) && File(arg).isFile

/** 日志里记的链接类别，与 [magnetIn] 认的顺序一致。 */
private fun linkKindOf(args: List<String>): String = when {
    args.any { it.startsWith("magnet:", ignoreCase = true) } -> "magnet"
    args.any { InstantSheetState.findShareLink(it) != null } -> "share"
    else -> "torrent"
}

/** 相对路径按本进程的工作目录解析，转交给主实例之前先换成绝对路径，主实例的工作目录未必相同。 */
private fun absoluteTorrentPaths(args: List<String>): List<String> =
    args.map { if (isTorrentPath(it)) File(it).absolutePath else it }

private fun backgroundTooltip(downloads: Collection<DownloadTask>, uploads: Collection<UploadTask>): String {
    val activeDownloads = downloads.filter { it.status.isActive }
    val activeUploads = uploads.filter { it.status.isActive }
    val parts = listOfNotNull(
        transferSummary(tr("下载", "Downloads", "ダウンロード", "다운로드", "下載"), activeDownloads.size, activeDownloads.sumOf { it.downloadedBytes }, activeDownloads.sumOf { it.totalBytes }),
        transferSummary(tr("上传", "Uploads", "アップロード", "업로드", "上傳"), activeUploads.size, activeUploads.sumOf { it.processedBytes }, activeUploads.sumOf { it.size }),
    )
    return "Piko：" + parts.joinToString("；").ifEmpty { tr("正在后台处理", "Working in background", "バックグラウンドで処理中", "백그라운드 작업 중", "正在背景處理") }
}

private fun transferSummary(verb: String, count: Int, doneBytes: Long, totalBytes: Long): String? = when {
    count == 0 -> null
    totalBytes <= 0 -> tr("正在${verb} $count 个文件", "$verb ${enCount(count, "file", "files")}", "$count ファイルを${verb}中", "파일 ${count}개 $verb 중", "正在${verb} $count 個檔案")
    else -> {
        val bucketedPercent = ((doneBytes * 100 / totalBytes).toInt().coerceIn(0, 100) / 5) * 5
        tr("正在${verb} $count 个文件，$bucketedPercent%", "$verb ${enCount(count, "file", "files")}, $bucketedPercent%", "$count ファイルを${verb}中、$bucketedPercent%", "파일 ${count}개 $verb 중, $bucketedPercent%", "正在${verb} $count 個檔案，$bucketedPercent%")
    }
}

/**
 * Windows 不让后台进程抢前台，toFront 通常只让任务栏图标闪烁。后来的进程转交参数前已放开
 * 前台权限（见 [SingleInstance]），这里还要先取消最小化，否则窗口在任务栏里不会弹出来。
 */
internal fun bringToFront(window: java.awt.Frame) {
    if (window.extendedState and java.awt.Frame.ICONIFIED != 0) {
        window.extendedState = window.extendedState and java.awt.Frame.ICONIFIED.inv()
    }
    window.toFront()
    window.requestFocus()
}

private fun createServices(settings: DesktopSettingsStore, preferences: DesktopPikoPreferences): PikoServices {
    // 进程级作用域，与 Android 的 appScope 对应：下载与会话刷新不随某个窗口的组合结束
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val desktopTransportBudget = (Runtime.getRuntime().maxMemory() / 8L)
        .coerceIn(64L * 1024 * 1024, 192L * 1024 * 1024)
    val clientManager = PikoClientManager(
        sessionStore = desktopSessionStore(),
        scope = appScope,
        transportMemoryBudgetBytes = PikoMemoryGovernor.Shared.policy.value.cacheBudget(desktopTransportBudget),
    )
    appScope.launch {
        PikoMemoryGovernor.Shared.policy.collect { policy ->
            clientManager.setTransportMemoryBudgetBytes(policy.cacheBudget(desktopTransportBudget))
        }
    }
    appScope.launch {
        val runtime = Runtime.getRuntime()
        while (isActive) {
            PikoMemoryGovernor.Shared.onHeapSample(runtime.totalMemory() - runtime.freeMemory(), runtime.maxMemory())
            delay(5_000)
        }
    }
    val clipCache = FileClipCache(PikoHome.root.resolve("cache/clip-cache").toFile())
    val mediaRepository = PikoMediaRepository(
        clientManager,
        preferences,
        clipCache = clipCache,
    )
    val cacheStore = FilePikoCacheStore(
        PikoHome.root.resolve("cache").toString(),
        jsonCodec = DesktopCacheJson.streamingCodec(),
    )
    val storyboardCache = dev.piko.shared.media.storyboard.FileStoryboardCache(
        PikoHome.root.resolve("cache/storyboards").toString(),
    )
    val downloadManager = PikoDownloadCoordinator(
        clientManager,
        preferences,
        DesktopPikoDownloadStorage { settings.downloadDirectory },
        appScope,
        segmentDownloader = DesktopPikoSegmentDownloader(),
        mediaRepository = mediaRepository,
        cacheStore = cacheStore,
    )
    val initialCacheSnapshot = preferences.currentSnapshot
    val cacheManager = dev.piko.shared.media.cache.createJvmCacheManager(
        scope = appScope,
        imageCacheDir = PikoHome.root.resolve("cache/images").toFile(),
        fileCachePool = downloadManager.fileCachePool,
        storyboardCache = storyboardCache,
        clipCache = clipCache,
        treeIndexDir = PikoHome.root.resolve("cache/trees").toFile(),
        initialPolicy = dev.piko.shared.media.cache.CachePolicy(
            maxTotalBytes = initialCacheSnapshot.cacheMaxBytes,
            maxAgeDays = initialCacheSnapshot.cacheMaxAgeDays,
        ),
        onClearImages = {
            val loader = coil3.SingletonImageLoader.get(coil3.PlatformContext.INSTANCE)
            loader.memoryCache?.clear()
            loader.diskCache?.clear()
        },
    )
    appScope.launch {
        combine(preferences.cacheMaxBytesFlow, preferences.cacheMaxAgeDaysFlow) { cap, days -> cap to days }
            .distinctUntilChanged()
            .drop(1)
            .collect { (cap, days) -> cacheManager.applyPolicy(cap, days) }
    }
    return PikoServices(
        platformPreferences = preferences,
        clientManager = clientManager,
        mediaRepository = mediaRepository,
        downloadManager = downloadManager,
        uploadSources = DesktopPikoUploadSources(),
        localFileAccess = { changed -> DesktopLocalFileAccess(appScope, changed) },
        cacheStore = cacheStore,
        treeDatabaseFactory = dev.piko.shared.data.DesktopPikoTreeDatabaseFactory(),
        durableDatabaseFactory = dev.piko.shared.data.DesktopPikoTreeDatabaseFactory(PikoHome.root.resolve("work").toFile()),
        storyboardCache = storyboardCache,
        cacheManager = cacheManager,
        syncCipher = JvmSyncCipher(),
        metaTubeFactory = { scopedPreferences, scope ->
            MetaTubeService(scopedPreferences, cacheStore = cacheStore, scope = scope) {
                HttpClient(OkHttp) {
                    engine {
                        config {
                            proxySelector(PikoProxySelector)
                            connectTimeout(java.time.Duration.ofSeconds(15))
                            readTimeout(java.time.Duration.ofSeconds(30))
                            writeTimeout(java.time.Duration.ofSeconds(15))
                            dispatcher(okhttp3.Dispatcher().apply {
                                maxRequests = 64
                                maxRequestsPerHost = 16
                            })
                        }
                    }
                }
            }
        },
        onlineSubtitles = OnlineSubtitleService(preferences = preferences) {
            createPikoAuxiliaryHttpClient(OkHttp) {
                engine {
                    config {
                        dispatcher(okhttp3.Dispatcher().apply {
                            maxRequests = 32
                            maxRequestsPerHost = 8
                        })
                    }
                }
            }
        },
        libraryMetadataHttp = dev.piko.shared.library.LibraryMetadataHttp {
            createPikoAuxiliaryHttpClient(OkHttp) {
                engine {
                    config {
                        proxySelector(PikoProxySelector)
                        dispatcher(okhttp3.Dispatcher().apply {
                            maxRequests = 32
                            maxRequestsPerHost = 8
                        })
                    }
                }
            }
        },
    )
}

/**
 * 下载、上传、解压、查找重复结束时发系统 Toast，汇总逻辑见 workNotices。[shouldNotify] 在发送那一刻判断：
 * 主窗口在前台时列表与 Snackbar 已经说明了。
 */
@Composable
private fun WorkNotifications(services: PikoServices, shouldNotify: () -> Boolean) {
    val currentShouldNotify by rememberUpdatedState(shouldNotify)
    LaunchedEffect(services) {
        services.workNotices().collect { notice ->
            if (!currentShouldNotify()) return@collect
            // Toast 在 WinRT 专用线程上同步等结果，最长 15 秒，不能压在界面线程上
            withContext(Dispatchers.IO) { showSystemNotification(notice.title, notice.message) }
        }
    }
}

/** 日志在数据根目录的 logs 下（PikoHome）。警告以上同时进标准错误，gradle run 时看得到；安装版的标准错误无人读，代价只是一次写入。 */
private fun installLog(isSelfTest: Boolean = false) {
    PikoLog.install(
        directory = PikoHome.root.resolve("logs").toString(),
        extraExport = DesktopAppUpdater::exportHistoryLog,
        onClear = DesktopAppUpdater::clearHistoryLog,
    ) { level, tag, message, error ->
        if (level >= LogLevel.WARN) {
            System.err.println(
                PikoLog.redact("Piko/$tag: $message" + (error?.let { "\n" + it.stackTraceToString() } ?: "")),
            )
        }
    }
    PikoHome.portableFallback?.let {
        PikoLog.w("App", "Portable data directory is not writable; falling back to user home", it.problem)
    }
    MpvLogBridge.install()
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, error ->
        PikoLog.e("Crash", "Uncaught exception on thread ${thread.name}", error)
        runBlocking { withTimeoutOrNull(1_000) { PikoLog.flush() } }
        if (javax.swing.SwingUtilities.isEventDispatchThread() || thread.name.startsWith("AWT-EventQueue")) {
            // 绕过窗口处理器时无法可靠定位出事窗口；重建全部窗口，持续失败则真正退出，不留托盘僵尸窗口。
            desktopWindowFaultCoordinator.report(error, isUiThread = true, onFatalClose = {
                showWindowFault(null) { exitProcess(1) }
            })
        }
        previous?.uncaughtException(thread, error) ?: System.err.println(PikoLog.redact(error.stackTraceToString()))
    }
    if (!isSelfTest) {
        PikoLog.i(
            "App",
            "Starting ${System.getProperty("jpackage.app-version") ?: "dev"} on ${System.getProperty("os.name")} ${System.getProperty("os.version")} (${System.getProperty("os.arch")})",
        )
        HardwareReport.logInBackground()
    }
}

private fun showSystemNotification(title: String, message: String): Boolean = when {
    isMacOs -> MacOs.showNotification(title, message)
    isLinux -> LinuxDesktop.showNotification(title, message)
    else -> WinRTSupport.showNotification(title, message)
}
