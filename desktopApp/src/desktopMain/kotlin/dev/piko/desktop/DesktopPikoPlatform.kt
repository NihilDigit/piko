package dev.piko.desktop

import dev.piko.shared.i18n.tr
import dev.piko.shared.log.PikoLog
import dev.piko.shared.state.TorrentMagnet

import dev.piko.desktop.winrt.WindowsLaunchAtStartup
import dev.piko.ui.platform.LaunchAtStartup

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import dev.piko.data.auth.AppLanguage
import dev.piko.shared.i18n.PikoLocale
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import coil3.BitmapImage
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.size.Precision
import dev.piko.ui.screens.clips.BackdropBlurKernel
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.ImageInfo
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.platform.Typeface as ComposeDesktopTypeface
import dev.piko.shared.PikoHome
import dev.piko.shared.media.player.ImportedSubtitleFontStore
import dev.piko.shared.media.player.OpenTypeFontParser
import dev.piko.ui.platform.ExportFileResult
import dev.piko.ui.platform.ImportedSubtitleFontInfo
import java.util.concurrent.ConcurrentHashMap
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.piko.desktop.media.PreviewFrameDecoder
import dev.piko.desktop.ui.player.MediampPlaybackBackend
import dev.piko.desktop.update.DesktopAppUpdater
import dev.piko.desktop.winrt.FolderPickResult
import dev.piko.desktop.winrt.FolderPicker
import dev.piko.desktop.winrt.SaveFilePicker
import dev.piko.desktop.winrt.WinRTSupport
import dev.piko.desktop.winrt.WindowsExternalPlayer
import dev.piko.desktop.winrt.WindowsLinkAssociation
import dev.piko.desktop.winrt.WindowsNetworkKind
import dev.piko.desktop.winrt.WindowsSystemStatus
import dev.piko.shared.media.player.PlaybackBackend
import dev.piko.shared.media.storyboard.StoryboardIdrDecoder
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.platform.DownloadLocationPicker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import dev.piko.ui.platform.ExternalVideoPlayer
import dev.piko.ui.platform.LinkAssociation
import dev.piko.ui.platform.LocalFileActions
import dev.piko.ui.platform.PikoPlatform
import dev.piko.ui.platform.SettingsBackupFiles
import dev.piko.ui.platform.PlayerNetworkType
import dev.piko.ui.platform.PlayerSystemStatusInfo
import dev.piko.ui.platform.PlatformToggle
import dev.piko.ui.platform.DiskSpace
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import dev.piko.ui.platform.PreviewBackend
import dev.piko.ui.platform.ShortcutModifier
import dev.piko.ui.platform.UploadPicker
import dev.piko.ui.platform.TorrentPicker
import dev.piko.ui.platform.VideoPreviewSupport
import dev.piko.ui.adaptive.FormFactor
import dev.piko.ui.theme.MotionStyle
import dev.piko.ui.theme.PikoMotionScale
import java.awt.Desktop
import java.awt.KeyboardFocusManager
import java.awt.Toolkit
import java.awt.Window
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.io.File
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.piko.desktop.ui.player.PikoMpvVideoSurface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.openani.mediamp.MediampPlayer

/** 存在 settings.properties 里的一个开关，每台设备各自的。 */
private class StoredToggle(private val settings: DesktopSettingsStore, private val key: String, default: Boolean) : PlatformToggle {
    private val state = MutableStateFlow(settings.get(key, default.toString()).toBoolean())
    override val enabled: StateFlow<Boolean> = state.asStateFlow()

    override fun set(enabled: Boolean) {
        settings.set(key, enabled.toString())
        state.value = enabled
    }
}

/** 共享界面在 Windows、macOS 与 Linux 上的平台能力实现。 */
class DesktopPikoPlatform(
    private val settings: DesktopSettingsStore,
    /** 入口传进注入 Recomposer 的那一份（见 Main.kt）；截图与测试不注入，用一份不接系统的。 */
    override val motionScale: PikoMotionScale = PikoMotionScale(),
) : PikoPlatform {
    override val formFactor: FormFactor = FormFactor.Desktop
    override val motionStyle: MotionStyle = MotionStyle.Standard

    // jpackage 启动器写进 -Djpackage.app-version；gradle run 时没有，显示为开发版
    override val appVersion: String = System.getProperty("jpackage.app-version") ?: "dev"

    // Flatpak 里为 null：更新归 flatpak 管，自己也写不进 /app，界面据此不给检查更新的入口
    override val updater: DesktopAppUpdater? = DesktopAppUpdater.create()

    // Windows 没有 Monet 那样的整套取色，强调色只有一个值，撑不起 M3 的色调方案
    override val supportsDynamicColor: Boolean = false

    override val launchAtStartup: LaunchAtStartup? =
        if (WinRTSupport.isWindows) System.getProperty("jpackage.app-path")?.takeIf { it.isNotBlank() }
            ?.let { WindowsLaunchAtStartup(it) } else null

    override val closeToTray: PlatformToggle? =
        if (java.awt.SystemTray.isSupported()) StoredToggle(settings, "window.closeToTray", default = false) else null

    // 只在 Windows 上：macOS 的拖动区挪不进内容，见 WindowFrame
    override val compactTitleBar: PlatformToggle? =
        if (WinRTSupport.isWindows) StoredToggle(settings, "window.compactTitleBar", default = true) else null

    override val replacePlayerWindow: PlatformToggle =
        StoredToggle(settings, "player.replaceWindow", default = false)

    @Composable
    override fun dynamicColorScheme(dark: Boolean): ColorScheme =
        error("Dynamic color scheme is not supported on desktop")

    override val supportsBlur: Boolean = true

    // 开发用，经 JAVA_TOOL_OPTIONS 传 -Dpiko.debug.folder-map=true。带版本号打的包（piko.release-build）里不认
    override val debugFolderMapZones: Boolean =
        System.getProperty("piko.release-build") != "true" && System.getProperty("piko.debug.folder-map") == "true"


    /**
     * 按当前有效语言选取单个真正生效的系统主字体（禁止使用多个 FontFamily(name).fonts flatMap 拼接，
     * Compose Desktop 的 FontListFontFamily 按字重只取第一个匹配的 SystemFont，后续字体会被全部丢弃）。
     */
    @OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
    override val fontFamily: FontFamily
        get() {
            val candidates = desktopPrimaryFontCandidates(
                isMacOs = isMacOs,
                isLinux = isLinux,
                effectiveLanguage = PikoLocale.effectiveLanguage,
                systemLanguage = PikoLocale.systemLanguage,
            )
            val picked = runCatching {
                val fontMgr = FontMgr.default
                candidates.firstOrNull { name -> fontMgr.matchFamily(name).use { it.count() > 0 } }
            }.getOrNull()
            return if (picked == null) FontFamily.Default else FontFamily(picked)
        }

    private val importedFontFamilyCache = ConcurrentHashMap<String, FontFamily>()
    private val _subtitleFontsVersion = MutableStateFlow(0L)
    override val subtitleFontsVersion: StateFlow<Long> = _subtitleFontsVersion.asStateFlow()

    @OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
    override fun resolveSubtitleFontFamily(fontName: String): FontFamily? {
        val trimmed = fontName.trim()
        if (trimmed.isEmpty()) return null
        DesktopSubtitleFontStore.findEntryByFamily(trimmed)?.let { entry ->
            val file = entry.file
            val cacheKey = "${file.absolutePath}:${entry.ttcIndex}:${file.lastModified()}"
            importedFontFamilyCache[cacheKey]?.let { return it }
            // 从内存字节构造 Skia Typeface，读完即释放文件句柄，避免 Windows DirectWrite 映射锁住文件导致无法删除或覆盖重导
            val loaded = runCatching {
                val bytes = file.readBytes()
                val skiaTypeface = Data.makeFromBytes(bytes).use { data ->
                    FontMgr.default.makeFromData(data, entry.ttcIndex)
                } ?: return@runCatching null
                FontFamily(ComposeDesktopTypeface(skiaTypeface))
            }.getOrNull()
            if (loaded != null) {
                importedFontFamilyCache[cacheKey] = loaded
                return loaded
            }
        }
        val exists = runCatching {
            FontMgr.default.matchFamily(trimmed).use { it.count() > 0 }
        }.getOrDefault(false)
        return if (exists) FontFamily(trimmed) else null
    }

    override val shortcutModifier: ShortcutModifier = if (isMacOs) ShortcutModifier.Command else ShortcutModifier.Ctrl

    override val deviceSummary: String =
        "${System.getProperty("os.name")} ${System.getProperty("os.version")}，${System.getProperty("os.arch")}，Java ${System.getProperty("java.version")}"

    override fun observeSystemStatus(): Flow<PlayerSystemStatusInfo?> {
        if (!WinRTSupport.isWindows) return emptyFlow()
        return WindowsSystemStatus.observe().map { snapshot ->
            PlayerSystemStatusInfo(
                batteryPercent = snapshot.batteryPercent,
                isCharging = snapshot.isCharging,
                networkType = when (snapshot.networkKind) {
                    WindowsNetworkKind.Wifi -> PlayerNetworkType.Wifi
                    WindowsNetworkKind.Ethernet -> PlayerNetworkType.Ethernet
                    WindowsNetworkKind.Cellular -> PlayerNetworkType.Cellular
                    WindowsNetworkKind.Offline -> PlayerNetworkType.Offline
                    WindowsNetworkKind.Unknown -> null
                },
            )
        }
    }

    /**
     * 系统的保存框，默认放在下载目录。Windows 上用原生保存框，放在单独的线程上：AWT 的 FileDialog
     * 会让界面在对话框开着时停止重绘，见 SaveFilePicker。原生框不可用或 macOS / Linux 上才用 FileDialog。
     */
    override suspend fun exportLog(fileName: String, content: String): Boolean {
        val owner = activeWindow()
        val target = when (
            val picked = SaveFilePicker.pickSaveFile(owner, settings.downloadDirectory, fileName, tr("导出日志", "Export logs", "ログをエクスポート", "로그 내보내기", "匯出日誌"), tr("文本文件", "Text files", "テキストファイル", "텍스트 파일", "文字檔案"), "*.txt")
        ) {
            is FolderPickResult.Picked -> picked.folder
            FolderPickResult.Cancelled -> return true
            FolderPickResult.Unavailable -> AwtDialogs.chooseSaveFile(owner, tr("导出日志", "Export logs", "ログをエクスポート", "로그 내보내기", "匯出日誌"), settings.downloadDirectory, fileName) ?: return true
        }
        return withContext(Dispatchers.IO) {
            runCatching { target.writeText(content) }
                .onFailure { PikoLog.w("Platform", "Failed to write exported log file", it) }
                .isSuccess
        }
    }

    override suspend fun exportSubtitleFile(
        fileName: String,
        bytes: ByteArray,
        suggestedDir: String?,
    ): ExportFileResult {
        val safeName = fileName.substringAfterLast('/').substringAfterLast('\\').ifBlank { "subtitle.srt" }
        val owner = activeWindow()
        val initialDir = suggestedDir?.let { java.io.File(it) }?.takeIf { it.isDirectory } ?: settings.downloadDirectory
        val ext = safeName.substringAfterLast('.', "srt").lowercase().ifBlank { "srt" }
        val title = tr("导出字幕", "Export subtitle", "字幕をエクスポート", "자막 내보내기", "匯出字幕")
        val filterName = tr("字幕文件", "Subtitle files", "字幕ファイル", "자막 파일", "字幕檔案")
        val target = when (
            val picked = SaveFilePicker.pickSaveFile(owner, initialDir, safeName, title, filterName, "*.$ext")
        ) {
            is FolderPickResult.Picked -> picked.folder
            FolderPickResult.Cancelled -> return ExportFileResult.Cancelled
            FolderPickResult.Unavailable -> AwtDialogs.chooseSaveFile(owner, title, initialDir, safeName)
                ?: return ExportFileResult.Cancelled
        }
        return withContext(Dispatchers.IO) {
            runCatching { target.writeBytes(bytes) }
                .onFailure { PikoLog.w("Platform", "Failed to write exported subtitle file (ext=$ext)", it) }
                .fold(
                    onSuccess = { ExportFileResult.Saved },
                    onFailure = { ExportFileResult.Failed },
                )
        }
    }

    override fun openUrl(url: String) = if (isLinux) LinuxDesktop.open(url) else WinRTSupport.openUrl(url)

    @Composable
    override fun ProvideLocalizedEnvironment(
        language: AppLanguage,
        content: @Composable () -> Unit,
    ) {
        val locale = remember(language) { java.util.Locale.forLanguageTag(language.tag) }
        if (java.util.Locale.getDefault() != locale) {
            java.util.Locale.setDefault(locale)
        }
        key(language) {
            content()
        }
    }

    @Composable
    override fun isImeVisible(): Boolean = false

    override suspend fun loadPreblurredBackdrop(
        model: Any,
        containerWidthPx: Int,
        containerHeightPx: Int,
        targetBlurPx: Float,
    ): ImageBitmap? = withContext(Dispatchers.Default) {
        runCatching {
            val request = ImageRequest.Builder(PlatformContext.INSTANCE)
                .data(model)
                .size(BackdropBlurKernel.DECODE_MAX_SIDE_PX)
                .precision(Precision.INEXACT)
                .memoryCachePolicy(CachePolicy.DISABLED)
                .build()
            val skiaBitmap = (SingletonImageLoader.get(PlatformContext.INSTANCE).execute(request).image as? BitmapImage)?.bitmap
                ?: return@runCatching null
            val w = skiaBitmap.width
            val h = skiaBitmap.height
            if (w <= 0 || h <= 0) return@runCatching null
            val radius = BackdropBlurKernel.equivalentRadiusPx(w, h, containerWidthPx, containerHeightPx, targetBlurPx)
            blurCoilBitmap(skiaBitmap, radius)?.asComposeImageBitmap()
        }.getOrNull()
    }

    override suspend fun decodeVideoPreviewFrame(bytes: ByteArray, maxWidthPx: Int): ImageBitmap? =
        PreviewFrameDecoder.decodeFromBytes(bytes, maxWidthPx)

    override suspend fun decodeLocalVideoPreviewFrame(path: String, positionMillis: Long, maxWidthPx: Int): ImageBitmap? =
        PreviewFrameDecoder.decodeFromLocalFile(path, positionMillis, maxWidthPx)

    override fun createStoryboardIdrDecoder(): StoryboardIdrDecoder? =
        PreviewFrameDecoder.createPersistentHevcDecoder()

    override fun decodeEncodedImageBitmap(bytes: ByteArray): ImageBitmap? =
        PreviewFrameDecoder.decodeEncodedImage(bytes)

    @Volatile
    private var cachedSubtitleFonts: List<String>? = null

    override suspend fun listSubtitleFonts(): List<String> {
        cachedSubtitleFonts?.let { return it }
        return withContext(Dispatchers.IO) {
            cachedSubtitleFonts?.let { return@withContext it }
            val discovered = runCatching { discoverDesktopSubtitleFonts() }.getOrDefault(emptyList())
            cachedSubtitleFonts = discovered
            discovered
        }
    }

    override val canImportSubtitleFont: Boolean = true

    override suspend fun listImportedSubtitleFonts(): List<ImportedSubtitleFontInfo> = withContext(Dispatchers.IO) {
        DesktopSubtitleFontStore.listFonts().map { ImportedSubtitleFontInfo(it.familyName, it.fileName) }
    }

    @Composable
    override fun rememberSubtitleFontImportLauncher(
        onImported: (Result<ImportedSubtitleFontInfo>) -> Unit,
    ): () -> Unit {
        val scope = rememberCoroutineScope()
        val latestOnImported by rememberUpdatedState(onImported)
        return remember(scope) {
            {
                val owner = activeWindow()
                scope.launch {
                    val title = tr("导入字体文件", "Import font file", "フォントファイルを読み込む", "글꼴 파일 가져오기", "匯入字型檔案")
                    val picked = AwtDialogs.chooseFiles(
                        owner = owner,
                        title = title,
                        multiple = false,
                        pattern = "*.ttf;*.otf;*.ttc",
                        filter = { name ->
                            OpenTypeFontParser.isSupportedFontExtension(name.substringAfterLast('.', ""))
                        },
                    ).firstOrNull() ?: return@launch
                    val result = withContext(Dispatchers.IO) {
                        DesktopSubtitleFontStore.importFromFile(picked)
                            .map { ImportedSubtitleFontInfo(it.familyName, it.fileName) }
                    }
                    if (result.isSuccess) {
                        importedFontFamilyCache.clear()
                        _subtitleFontsVersion.value++
                    }
                    latestOnImported(result)
                }
            }
        }
    }

    override suspend fun deleteImportedSubtitleFont(familyName: String): Boolean = withContext(Dispatchers.IO) {
        val removed = DesktopSubtitleFontStore.deleteByFamily(familyName)
        if (removed) {
            importedFontFamilyCache.clear()
            _subtitleFontsVersion.value++
        }
        removed
    }

    override fun blurCoilBitmap(input: Bitmap, radiusPx: Int): Bitmap? {
        val w = input.width
        val h = input.height
        if (w <= 0 || h <= 0) return null
        val info = ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL)
        val rawBytes = input.readPixels(info, w * 4, 0, 0) ?: return null
        val argb = IntArray(w * h) { idx ->
            val o = idx * 4
            val b = rawBytes[o].toInt() and 0xFF
            val g = rawBytes[o + 1].toInt() and 0xFF
            val r = rawBytes[o + 2].toInt() and 0xFF
            val a = rawBytes[o + 3].toInt() and 0xFF
            (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        val blurred = BackdropBlurKernel.blurArgb(argb, w, h, radiusPx)
        val outBytes = ByteArray(w * h * 4)
        for (idx in blurred.indices) {
            val c = blurred[idx]
            val o = idx * 4
            outBytes[o] = (c and 0xFF).toByte()
            outBytes[o + 1] = ((c ushr 8) and 0xFF).toByte()
            outBytes[o + 2] = ((c ushr 16) and 0xFF).toByte()
            outBytes[o + 3] = ((c ushr 24) and 0xFF).toByte()
        }
        val outBitmap = Bitmap()
        if (!outBitmap.installPixels(info, outBytes, w * 4)) {
            outBitmap.close()
            return null
        }
        outBitmap.setImmutable()
        return outBitmap
    }

    override fun readClipboardText(): String? = runCatching {
        Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as? String
    }.getOrNull()

    override fun copyToClipboard(label: String, text: String) {
        runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null) }
    }

    override val localFiles: LocalFileActions = object : LocalFileActions {
        override fun thumbnailModel(path: String): Any? {
            if (path.isBlank()) return null
            return if (path.startsWith("file:", ignoreCase = true)) {
                runCatching { File(java.net.URI(path)) }.getOrNull()
            } else {
                File(path)
            }
        }

        override fun exists(path: String): Boolean = File(path).exists()

        override fun openExternally(path: String, isMedia: Boolean) {
            val file = File(path)
            if (isLinux) {
                if (file.exists()) LinuxDesktop.open(file.absolutePath)
            } else {
                WinRTSupport.openFile(file)
            }
        }

        override fun openContainingFolder(path: String) {
            val file = File(path)
            when {
                isLinux -> LinuxDesktop.reveal(file)
                isMacOs && file.exists() -> MacOs.revealInFinder(file)
                else -> WinRTSupport.revealInExplorer(file)
            }
        }

        // Windows 的共享面板要 WinRT 的 DataTransferManager 挂在窗口句柄上，收益不抵这套接线
        override val canShare: Boolean = false

        override fun share(path: String, isMedia: Boolean) = Unit
    }

    override val downloadLocation: DownloadLocationPicker = object : DownloadLocationPicker {
        override val description: String
            get() = tr("下载的文件将保存至此文件夹。", "Downloaded files will be saved to this folder.", "ダウンロードしたファイルはこのフォルダーに保存されます。", "다운로드한 파일은 이 폴더에 저장됩니다.", "下載的檔案將儲存至此資料夾。")

        override fun displayName(storedPath: String): String =
            storedPath.ifBlank { settings.downloadDirectory.absolutePath }

        // 下载目录可能还没建出来：往上找到第一个存在的目录，它与将来的下载目录在同一块盘上
        override fun diskSpace(storedPath: String): DiskSpace? {
            val dir = generateSequence(File(displayName(storedPath))) { it.parentFile }.firstOrNull { it.exists() } ?: return null
            return DiskSpace(freeBytes = dir.usableSpace, totalBytes = dir.totalSpace).takeIf { it.totalBytes > 0 }
        }

        @Composable
        override fun rememberLauncher(onPicked: (String) -> Unit): () -> Unit {
            val latestOnPicked by rememberUpdatedState(onPicked)
            val pick = rememberPickerLauncher { picked -> if (picked != null) latestOnPicked(picked) }
            return { pick("") }
        }

        @Composable
        override fun rememberPickerLauncher(onResult: (String?) -> Unit): (initialPath: String) -> Unit {
            val scope = rememberCoroutineScope()
            val latestOnResult by rememberUpdatedState(onResult)
            return { initialPath ->
                val owner = activeWindow()
                val initial = initialPath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }
                    ?: settings.downloadDirectory
                scope.launch {
                    val picked = try {
                        pickFolder(
                            owner,
                            initial,
                            tr("选择下载位置", "Choose download location", "ダウンロード先を選択", "다운로드 위치 선택", "選擇下載位置"),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        PikoLog.w("Platform", "Failed to open download folder picker", e)
                        null
                    }
                    latestOnResult(picked?.absolutePath)
                }
            }
        }
    }

    @Composable
    override fun rememberLocalFolderLauncher(onPicked: (String, String) -> Unit): () -> Unit {
        val scope = rememberCoroutineScope()
        return {
            val owner = activeWindow()
            scope.launch {
                pickFolder(owner, null, tr("挂载本地文件夹", "Mount local folder", "ローカルフォルダーをマウント", "로컬 폴더 마운트", "掛載本機資料夾"))?.let {
                    onPicked(it.absolutePath, it.name)
                }
            }
        }
    }

    override val uploadPicker: UploadPicker = object : UploadPicker {
        @Composable
        override fun rememberFilesLauncher(onPicked: (List<String>) -> Unit): () -> Unit {
            val scope = rememberCoroutineScope()
            return {
                val owner = activeWindow()
                scope.launch {
                    val files = AwtDialogs.chooseFiles(owner, tr("选择要上传的文件", "Choose files to upload", "アップロードするファイルを選択", "업로드할 파일 선택", "選擇要上傳的檔案"))
                    if (files.isNotEmpty()) onPicked(files.map { it.absolutePath })
                }
            }
        }

        @Composable
        override fun rememberFolderLauncher(onPicked: (String) -> Unit): () -> Unit {
            val scope = rememberCoroutineScope()
            return {
                val owner = activeWindow()
                scope.launch {
                    pickFolder(owner, null, tr("选择要上传的文件夹", "Choose folder to upload", "アップロードするフォルダーを選択", "업로드할 폴더 선택", "選擇要上傳的資料夾"))?.let { onPicked(it.absolutePath) }
                }
            }
        }
    }

    override val settingsBackupFiles: SettingsBackupFiles = object : SettingsBackupFiles {
        @Composable
        override fun rememberExportLauncher(onExported: (ExportFileResult) -> Unit): (String, ByteArray) -> Unit {
            val scope = rememberCoroutineScope()
            val latestOnExported by rememberUpdatedState(onExported)
            return remember(scope) {
                { fileName, bytes ->
                    val owner = activeWindow()
                    scope.launch {
                        val title = tr("导出设置备份", "Export settings backup", "設定バックアップをエクスポート", "설정 백업 내보내기", "匯出設定備份")
                        val target = when (
                            val picked = SaveFilePicker.pickSaveFile(
                                owner,
                                settings.downloadDirectory,
                                fileName,
                                title,
                                tr("JSON 文件", "JSON files", "JSON ファイル", "JSON 파일", "JSON 檔案"),
                                "*.json",
                            )
                        ) {
                            is FolderPickResult.Picked -> picked.folder
                            FolderPickResult.Cancelled -> null
                            FolderPickResult.Unavailable -> AwtDialogs.chooseSaveFile(owner, title, settings.downloadDirectory, fileName)
                        }
                        if (target == null) {
                            latestOnExported(ExportFileResult.Cancelled)
                            return@launch
                        }
                        val result = withContext(Dispatchers.IO) {
                            runCatching { target.writeBytes(bytes) }
                                .onFailure { PikoLog.w("Platform", "Failed to write settings backup", it) }
                                .fold({ ExportFileResult.Saved }, { ExportFileResult.Failed })
                        }
                        latestOnExported(result)
                    }
                }
            }
        }

        @Composable
        override fun rememberImportLauncher(onImported: (Result<ByteArray>) -> Unit): () -> Unit {
            val scope = rememberCoroutineScope()
            val latestOnImported by rememberUpdatedState(onImported)
            return remember(scope) {
                {
                    val owner = activeWindow()
                    scope.launch {
                        val picked = AwtDialogs.chooseFiles(
                            owner = owner,
                            title = tr("导入设置备份", "Import settings backup", "設定バックアップをインポート", "설정 백업 가져오기", "匯入設定備份"),
                            multiple = false,
                            pattern = "*.json",
                            filter = { it.endsWith(".json", ignoreCase = true) },
                        ).firstOrNull()
                        if (picked == null) return@launch
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                require(picked.length() <= 2_000_000L) { "Settings backup is too large" }
                                picked.readBytes()
                            }
                        }
                        latestOnImported(result)
                    }
                }
            }
        }
    }

    override val torrentPicker: TorrentPicker = object : TorrentPicker {
        @Composable
        override fun rememberLauncher(onPicked: (String) -> Unit, onFailure: () -> Unit): () -> Unit {
            val scope = rememberCoroutineScope()
            val latestOnPicked by rememberUpdatedState(onPicked)
            val latestOnFailure by rememberUpdatedState(onFailure)
            return {
                val owner = activeWindow()
                scope.launch {
                    val file = AwtDialogs.chooseFiles(
                        owner = owner,
                        title = tr("选择种子文件", "Choose a torrent file", "トレントファイルを選択", "토렌트 파일 선택", "選擇種子檔案"),
                        multiple = false,
                        pattern = "*.torrent",
                        filter = { name -> name.endsWith(".torrent", ignoreCase = true) },
                    ).singleOrNull()
                    if (file != null) {
                        val magnet = withContext(Dispatchers.IO) { TorrentMagnet.fromFile(file) }
                        if (magnet == null) latestOnFailure() else latestOnPicked(magnet)
                    }
                }
            }
        }
    }

    override val externalPlayer: ExternalVideoPlayer? = when {
        WinRTSupport.isWindows -> WindowsExternalPlayer
        isMacOs -> MacExternalPlayer
        else -> null
    }

    // macOS 经 NSWorkspace.setDefaultApplicationAtURL 设默认应用；开发版与便携版由 state 报 Unavailable，设置页不显示入口
    override val linkAssociation: LinkAssociation? = when {
        WinRTSupport.isWindows -> WindowsLinkAssociation
        isMacOs -> MacLinkAssociation
        isLinux -> LinuxLinkAssociation
        else -> null
    }

    init {
        // AppImage 挪过位置时把登记过的 .desktop 指到新路径，读写几个小文件，放后台
        if (isLinux) Thread(LinuxLinkAssociation::refreshIfRegistered, "Piko-Linux-Setup").apply { isDaemon = true; start() }
    }

    override val videoPreview: VideoPreviewSupport = object : VideoPreviewSupport {
        @Composable
        override fun rememberPreviewBackend(keyframeStart: Boolean): PreviewBackend {
            BundledMpvRuntime.ensure()
            val playerJob = remember { SupervisorJob() }
            val playerScope = remember(playerJob) { CoroutineScope(Dispatchers.Main.immediate + playerJob) }
            val player = remember(playerScope) { MediampPlayer(Unit, playerScope.coroutineContext) }
            val preferences = LocalPikoServices.current.preferences
            val backend = remember(player) {
                // 偏好是 StateFlow，first() 当场返回
                val hardwareDecoding = runBlocking { preferences.hardwareDecodingFlow.first() }
                MediampPreviewBackend(MediampPlaybackBackend(player, playerScope, preview = true, keyframeStart = keyframeStart, hardwareDecoding = hardwareDecoding)) {
                    playerJob.cancel()
                    CoroutineScope(Dispatchers.IO).launch {
                        runCatching { player.close() }.onFailure { PikoLog.w("Player", "Failed to close preview player", it) }
                    }
                }
            }
            return backend
        }

        @Composable
        override fun Surface(backend: PreviewBackend, modifier: Modifier) {
            PikoMpvVideoSurface((backend as MediampPreviewBackend).inner.player, modifier)
        }
    }

    @Composable
    override fun FullscreenDialog(
        onDismiss: () -> Unit,
        immersive: Boolean,
        systemBarsVisible: Boolean,
        content: @Composable () -> Unit,
    ) {
        val topInset = dev.piko.ui.platform.LocalDesktopTitleBarInset.current
        // 窗口内的一层，Esc 由 dismissOnBackPress 关闭；组合期间挂起底层紧凑标题栏拖动区与按钮命中，
        // 并在外层存在独立标题栏（Windows 非紧凑态或 macOS 红绿灯栏）时让出顶部高度。
        Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            dev.piko.ui.platform.ModalCaptionBlocker()
            androidx.compose.runtime.CompositionLocalProvider(dev.piko.ui.platform.LocalWindowCaption provides null) {
                Box(Modifier.fillMaxSize().padding(top = topInset)) {
                    content()
                }
            }
        }
    }

    @Composable
    override fun ListScrollbar(state: LazyListState, modifier: Modifier) = dev.piko.desktop.ListScrollbar(state, modifier)

    @Composable
    override fun ListScrollbar(state: LazyGridState, modifier: Modifier) =
        dev.piko.desktop.ListScrollbar(state, modifier)

    private val synthPermits = java.util.concurrent.Semaphore(4)

    override fun playSynthTone(frequencyHz: Float, durationMs: Int) {
        if (!synthPermits.tryAcquire()) return
        Thread(
            {
                try {
                    runCatching {
                        val pcm = dev.piko.ui.audio.synthesizeShineOnTonePcm16Cached(frequencyHz, durationMs)
                        val format = javax.sound.sampled.AudioFormat(44100f, 16, 1, true, false)
                        javax.sound.sampled.AudioSystem.getSourceDataLine(format).use { line ->
                            line.open(format)
                            line.start()
                            line.write(pcm, 0, pcm.size)
                            line.drain()
                            line.stop()
                        }
                    }
                } finally {
                    synthPermits.release()
                }
            },
            "piko-shine-on-synth",
        ).apply {
            isDaemon = true
            start()
        }
    }

    override fun playSynthPcm16(pcm: ByteArray, sampleRate: Int): () -> Unit {
        if (pcm.isEmpty()) return {}
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val lineRef = java.util.concurrent.atomic.AtomicReference<javax.sound.sampled.SourceDataLine?>(null)
        Thread(
            {
                runCatching {
                    if (cancelled.get()) return@runCatching
                    val format = javax.sound.sampled.AudioFormat(sampleRate.toFloat(), 16, 1, true, false)
                    javax.sound.sampled.AudioSystem.getSourceDataLine(format).use { line ->
                        lineRef.set(line)
                        if (cancelled.get()) return@use
                        line.open(format, 8192)
                        if (cancelled.get()) return@use
                        line.start()
                        var offset = 0
                        val chunkSize = 4096
                        while (offset < pcm.size && !cancelled.get()) {
                            val len = minOf(chunkSize, pcm.size - offset)
                            line.write(pcm, offset, len)
                            offset += len
                        }
                        if (!cancelled.get()) line.drain() else line.flush()
                        line.stop()
                    }
                }
                lineRef.set(null)
            },
            "piko-shine-on-score",
        ).apply {
            isDaemon = true
            start()
        }
        return {
            cancelled.set(true)
            runCatching {
                lineRef.get()?.let {
                    it.stop()
                    it.flush()
                }
            }
        }
    }

    private class MediampPreviewBackend(val inner: MediampPlaybackBackend, private val dispose: () -> Unit) : PreviewBackend, PlaybackBackend by inner {
        private var released = false
        override fun release() {
            if (released) return
            released = true
            inner.stop()
            inner.markClosing()
            dispose()
        }

        override fun setBufferAhead(seconds: Int) = inner.setBufferAhead(seconds)

        override fun bufferReport(): String? = inner.bufferReport()
    }
}

/** 点击发生在哪个窗口，对话框就模态于哪个窗口。要在点击的当下取，launch 之后焦点可能已经变了。 */
private fun activeWindow(): Window? = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow

/** 系统目录框。Windows 用原生框，不可用或 macOS / Linux 上走 [AwtDialogs]。取消时为 null。 */
private suspend fun pickFolder(owner: Window?, initial: File?, title: String): File? {
    if (isMacOs) return AwtDialogs.chooseDirectory(owner, initial, title)
    return when (val result = FolderPicker.pickFolder(owner, initial, title)) {
        is FolderPickResult.Picked -> result.folder
        FolderPickResult.Cancelled -> null
        FolderPickResult.Unavailable -> AwtDialogs.chooseDirectory(owner, initial, title)
    }
}

private fun desktopPrimaryFontCandidates(
    isMacOs: Boolean,
    isLinux: Boolean,
    effectiveLanguage: AppLanguage,
    systemLanguage: AppLanguage,
): List<String> = when {
    isLinux -> LinuxDesktop.cjkFontCandidatesFor(effectiveLanguage, systemLanguage)
    isMacOs -> when (effectiveLanguage) {
        AppLanguage.ZH_HANT -> listOf("PingFang TC", "PingFang HK", "PingFang SC")
        AppLanguage.JA -> listOf("Hiragino Sans", "PingFang SC")
        AppLanguage.KO -> listOf("Apple SD Gothic Neo", "PingFang SC")
        AppLanguage.EN, AppLanguage.SYSTEM -> when (systemLanguage) {
            AppLanguage.ZH_HANT -> listOf("PingFang TC", "PingFang HK", "PingFang SC")
            AppLanguage.JA -> listOf("Hiragino Sans", "PingFang SC")
            AppLanguage.KO -> listOf("Apple SD Gothic Neo", "PingFang SC")
            else -> listOf("PingFang SC")
        }
        AppLanguage.ZH_CN -> listOf("PingFang SC")
    }
    // Windows：雅黑与正黑的 ASCII 0x5C 本就是标准 '\'，直接作为主字体可保证汉字 100% 统一不混排；
    // 英文下跟随系统原始简繁偏好（非繁中默认雅黑），既保持 Segoe UI 西文度量又避免中文文件名退化成 SimSun 宋体；
    // 日文与韩文用 Segoe UI 防止 Yu Gothic UI / Malgun Gothic 把 0x5C 画成 ¥ / ₩，结合显式 LocaleList 确定性回退。
    else -> when (effectiveLanguage) {
        AppLanguage.ZH_CN -> listOf("Microsoft YaHei UI", "Microsoft YaHei")
        AppLanguage.ZH_HANT -> listOf("Microsoft JhengHei UI", "Microsoft JhengHei", "Microsoft YaHei UI")
        AppLanguage.JA, AppLanguage.KO -> listOf("Segoe UI")
        AppLanguage.EN, AppLanguage.SYSTEM -> if (systemLanguage == AppLanguage.ZH_HANT) {
            listOf("Microsoft JhengHei UI", "Microsoft JhengHei", "Microsoft YaHei UI", "Microsoft YaHei")
        } else {
            listOf("Microsoft YaHei UI", "Microsoft YaHei")
        }
    }
}

private val DESKTOP_PRIORITY_SUBTITLE_FONTS = listOf(
    "Microsoft YaHei",
    "Microsoft JhengHei",
    "PingFang SC",
    "PingFang TC",
    "Noto Sans CJK SC",
    "Noto Sans CJK TC",
    "Noto Sans SC",
    "Source Han Sans SC",
    "Source Han Sans CN",
    "LXGW WenKai",
    "LXGW WenKai Screen",
    "Sarasa Gothic SC",
    "Sarasa Mono SC",
    "SimHei",
    "SimSun",
    "KaiTi",
    "FangSong",
    "Songti SC",
    "Songti TC",
    "Hiragino Sans",
    "Hiragino Mincho ProN",
    "Yu Gothic",
    "Malgun Gothic",
    "Noto Serif CJK SC",
    "Source Han Serif SC",
    "Segoe UI",
    "SF Pro Text",
    "Arial",
    "Georgia",
    "Consolas",
)

private val DESKTOP_EXCLUDED_SUBTITLE_FONTS = setOf(
    "marlett",
    "symbol",
    "webdings",
    "wingdings",
    "wingdings 2",
    "wingdings 3",
    "segoe mdl2 assets",
    "segoe fluent icons",
    "hololens mdl2 assets",
    "segoe ui emoji",
    "segoe ui symbol",
    "apple color emoji",
    "noto color emoji",
)

internal val DesktopSubtitleFontStore: ImportedSubtitleFontStore by lazy {
    ImportedSubtitleFontStore(PikoHome.root.resolve("subtitle-fonts").toFile())
}

private fun discoverDesktopSubtitleFonts(): List<String> {
    val fontMgr = FontMgr.default
    val seen = LinkedHashMap<String, String>()
    for (i in 0 until fontMgr.familiesCount) {
        val raw = fontMgr.getFamilyName(i).trim()
        if (raw.isEmpty() || raw.startsWith("@") || raw.startsWith(".")) continue
        val key = raw.lowercase()
        if (key in DESKTOP_EXCLUDED_SUBTITLE_FONTS) continue
        if ("emoji" in key || "icon" in key || "wingding" in key || "webding" in key) continue
        seen.putIfAbsent(key, raw)
    }
    val priorityOrder = DESKTOP_PRIORITY_SUBTITLE_FONTS.withIndex().associate { it.value.lowercase() to it.index }
    return seen.values.sortedWith(
        compareBy<String>({ priorityOrder[it.lowercase()] ?: Int.MAX_VALUE }, { it.lowercase() }),
    )
}
