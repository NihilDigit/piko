package dev.piko.platform

import dev.piko.shared.i18n.tr

import android.app.Activity
import android.content.ClipData
import android.content.pm.ActivityInfo
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.compose.ui.text.font.FontFamily
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.launch
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.piko.BuildConfig
import dev.piko.data.auth.AppLanguage
import dev.piko.data.auth.SessionManager
import dev.piko.shared.log.PikoLog
import dev.piko.shared.state.TorrentMagnet
import java.util.concurrent.ConcurrentHashMap
import dev.piko.shared.media.player.ImportedSubtitleFontStore
import dev.piko.shared.media.player.OpenTypeFontParser
import dev.piko.shared.media.player.PlaybackBackend
import dev.piko.shared.media.storyboard.StoryboardIdrDecoder
import kotlinx.coroutines.CancellationException
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.platform.BackgroundTransferAccess
import dev.piko.ui.platform.DownloadLocationPicker
import dev.piko.ui.platform.ExportFileResult
import dev.piko.ui.platform.ImportedSubtitleFontInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import dev.piko.ui.platform.ExternalVideoPlayer
import dev.piko.ui.platform.LandscapeLock
import dev.piko.ui.platform.LinkAssociation
import dev.piko.ui.platform.LocalFileActions
import dev.piko.ui.platform.PikoPlatform
import dev.piko.ui.platform.SettingsBackupFiles
import dev.piko.ui.platform.PlatformToggle
import dev.piko.ui.platform.PlayerNetworkType
import dev.piko.ui.platform.PlayerSystemStatusInfo
import dev.piko.ui.platform.PreviewBackend
import dev.piko.ui.platform.UploadPicker
import dev.piko.ui.platform.TorrentPicker
import dev.piko.ui.platform.VideoPreviewSupport
import dev.piko.ui.adaptive.FormFactor
import dev.piko.ui.theme.MotionStyle
import dev.piko.ui.theme.PikoMotionScale
import dev.piko.ui.screens.player.MpvPlaybackBackend
import dev.piko.ui.screens.player.MpvVideoSurface
import dev.piko.ui.screens.player.findActivity
import dev.piko.update.AppUpdateService
import java.io.File
import java.io.ByteArrayOutputStream
import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import coil3.BitmapImage
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.size.Precision
import dev.piko.ui.screens.clips.BackdropBlurKernel
import android.os.StatFs
import dev.piko.ui.platform.DiskSpace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 共享界面在 Android 上的平台能力。动作都从 Application 的 Context 发出，所以启动 Activity
 * 一律带 FLAG_ACTIVITY_NEW_TASK；原先在屏幕里用 Activity 的 Context，界面搬进共享模块后
 * 拿不到它。
 */
class AndroidPikoPlatform(
    private val context: Context,
    updater: () -> AppUpdateService,
    override val motionScale: PikoMotionScale,
) : PikoPlatform {
    override val appVersion: String = BuildConfig.VERSION_NAME

    override val formFactor: FormFactor = FormFactor.Mobile
    override val motionStyle: MotionStyle = MotionStyle.Expressive
    override val supportsPredictiveBack: Boolean = true

    override val revealsLastTypedPassword: Boolean = true

    // 开屏检查时才建，不挡 Application.onCreate
    private val lazyUpdater by lazy(updater)
    override val updater: AppUpdateService get() = lazyUpdater

    override val supportsDynamicColor: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    /**
     * 按 context 与深浅记住：dynamic*ColorScheme 每次调用都新建对象，而 ColorScheme 不覆写
     * equals，不记住的话每次重组都像是换了一套配色，过渡动画反复重启。
     */
    @Composable
    override fun dynamicColorScheme(dark: Boolean): ColorScheme {
        val context = LocalContext.current
        return remember(context, dark) {
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
    }

    override val supportsBlur: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    // 默认关闭并由用户按需在设置页手动开启；不在启动阶段建离屏 EGL 或读取 Build.FINGERPRINT 探测 GPU，
    // 该组合与反沙箱指纹采集特征高度重合，会触发 Google Play Protect 误报。
    override val videoRenderCompatMode: PlatformToggle by lazy {
        object : PlatformToggle {
            private val prefs = context.getSharedPreferences(PLAYER_COMPAT_PREFS, Context.MODE_PRIVATE)
            private val state = MutableStateFlow(prefs.getBoolean(KEY_VIDEO_RENDER_COMPAT_MODE, false))

            override val enabled: StateFlow<Boolean> = state.asStateFlow()

            override fun set(enabled: Boolean) {
                state.value = enabled
                prefs.edit().putBoolean(KEY_VIDEO_RENDER_COMPAT_MODE, enabled).apply()
            }
        }
    }

    override val appSecurity: AndroidAppSecurity = AndroidAppSecurity(context)

    override fun observeSystemStatus(): Flow<PlayerSystemStatusInfo?> =
        AndroidSystemStatus.observe(context).map { snapshot ->
            PlayerSystemStatusInfo(
                batteryPercent = snapshot.batteryPercent,
                isCharging = snapshot.isCharging,
                networkType = when (snapshot.networkKind) {
                    AndroidNetworkKind.Wifi -> PlayerNetworkType.Wifi
                    AndroidNetworkKind.Ethernet -> PlayerNetworkType.Ethernet
                    AndroidNetworkKind.Cellular -> PlayerNetworkType.Cellular
                    AndroidNetworkKind.Offline -> PlayerNetworkType.Offline
                    AndroidNetworkKind.Unknown -> null
                },
            )
        }

    override fun openUrl(url: String) {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun isImeVisible(): Boolean = WindowInsets.isImeVisible

    private val clipboard get() = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    override fun readClipboardText(): String? = clipboard.primaryClip?.getItemAt(0)?.text?.toString()

    override fun copyToClipboard(label: String, text: String) {
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private val subtitleFontFamilyCache = ConcurrentHashMap<String, FontFamily>()
    private val _subtitleFontsVersion = MutableStateFlow(0L)
    override val subtitleFontsVersion: StateFlow<Long> = _subtitleFontsVersion.asStateFlow()

    override fun resolveSubtitleFontFamily(fontName: String): FontFamily? {
        val trimmed = fontName.trim()
        if (trimmed.isEmpty()) return null
        val (file, ttcIndex) = AndroidSubtitleFonts.importedStore(context).findEntryByFamily(trimmed)
            ?.let { it.file to it.ttcIndex }
            ?: AndroidSubtitleFonts.findSystemFontFile(trimmed)
            ?: return null
        val cacheKey = "${file.absolutePath}:$ttcIndex:${file.lastModified()}"
        subtitleFontFamilyCache[cacheKey]?.let { return it }
        val loaded = runCatching {
            val typeface = Typeface.Builder(file).setTtcIndex(ttcIndex).build()
                ?: Typeface.createFromFile(file)
            FontFamily(typeface)
        }.getOrNull() ?: return null
        subtitleFontFamilyCache[cacheKey] = loaded
        return loaded
    }

    override suspend fun listSubtitleFonts(): List<String> = withContext(Dispatchers.IO) {
        AndroidSubtitleFonts.discoverFontFamilies()
    }

    override val canImportSubtitleFont: Boolean = true

    override suspend fun listImportedSubtitleFonts(): List<ImportedSubtitleFontInfo> = withContext(Dispatchers.IO) {
        AndroidSubtitleFonts.importedStore(context).listFonts()
            .map { ImportedSubtitleFontInfo(it.familyName, it.fileName) }
    }

    @Composable
    override fun rememberSubtitleFontImportLauncher(
        onImported: (Result<ImportedSubtitleFontInfo>) -> Unit,
    ): () -> Unit {
        val scope = rememberCoroutineScope()
        val latestOnImported by rememberUpdatedState(onImported)
        val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val displayName = context.contentResolver.query(
                            uri,
                            arrayOf(OpenableColumns.DISPLAY_NAME),
                            null,
                            null,
                            null,
                        )?.use { cursor ->
                            if (cursor.moveToFirst()) cursor.getString(0) else null
                        }.orEmpty()
                        context.contentResolver.openInputStream(uri)?.use { stream ->
                            AndroidSubtitleFonts.importedStore(context)
                                .importFromStream(displayName, stream)
                                .getOrThrow()
                                .let { ImportedSubtitleFontInfo(it.familyName, it.fileName) }
                        } ?: error("Unable to open selected font file")
                    }
                }
                if (result.isSuccess) {
                    subtitleFontFamilyCache.clear()
                    _subtitleFontsVersion.value++
                }
                latestOnImported(result)
            }
        }
        return remember(launcher) {
            {
                launcher.launch(
                    arrayOf(
                        "font/ttf",
                        "font/otf",
                        "font/collection",
                        "application/x-font-ttf",
                        "application/x-font-otf",
                        "application/octet-stream",
                        "*/*",
                    ),
                )
            }
        }
    }

    override suspend fun deleteImportedSubtitleFont(familyName: String): Boolean = withContext(Dispatchers.IO) {
        val removed = AndroidSubtitleFonts.importedStore(context).deleteByFamily(familyName)
        if (removed) {
            subtitleFontFamilyCache.clear()
            _subtitleFontsVersion.value++
        }
        removed
    }

    override val localFiles: LocalFileActions = AndroidLocalFiles()

    override val downloadLocation: DownloadLocationPicker = AndroidDownloadLocation()

    override val uploadPicker: UploadPicker = AndroidUploadPicker()

    override val torrentPicker: TorrentPicker = AndroidTorrentPicker()

    override val settingsBackupFiles: SettingsBackupFiles = AndroidSettingsBackupFiles()

    @Composable
    override fun rememberLocalFolderLauncher(onPicked: (String, String) -> Unit): () -> Unit {
        val scope = rememberCoroutineScope()
        val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                scope.launch {
                    val picked = withContext(Dispatchers.IO) {
                        try {
                            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            val document = android.provider.DocumentsContract.buildDocumentUriUsingTree(uri, android.provider.DocumentsContract.getTreeDocumentId(uri))
                            val name = context.contentResolver.query(document, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
                                if (it.moveToFirst()) it.getString(0) else null
                            } ?: tr("本地文件夹", "Local folder", "ローカルフォルダー", "로컬 폴더", "本機資料夾")
                            uri.toString() to name
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (e: Exception) {
                            PikoLog.w(TAG, "Failed to persist permission or query local folder tree (authority=${uri.authority})", e)
                            null
                        }
                    }
                    picked?.let { onPicked(it.first, it.second) }
                }
            }
        }
        return { launcher.launch(null) }
    }

    override val videoPreview: VideoPreviewSupport = MpvPreviewSupport()

    override val htmlViewer: dev.piko.ui.platform.HtmlViewerSupport = AndroidHtmlViewerSupport()

    // 清单里的 intent-filter 已让 Piko 出现在磁力链接与种子文件的选择器里，默认由用户在选择器里点「始终」。
    // 应用没有接口替用户设定：RoleManager 只管浏览器、电话、短信这类角色，「默认打开」页只管验证过的 http 链接
    override val linkAssociation: LinkAssociation? = null

    override val backgroundTransferAccess: BackgroundTransferAccess = object : BackgroundTransferAccess {
        override fun isUnrestricted(): Boolean {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return true
            return pm.isIgnoringBatteryOptimizations(context.packageName)
        }

        override fun requestUnrestricted() {
            val packageUri = Uri.parse("package:${context.packageName}")
            val opened = runCatching {
                context.startActivity(
                    Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.isSuccess
            if (!opened) {
                startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    override val openAppLinkSettings: (() -> Unit) = {
        val packageUri = Uri.parse("package:${context.packageName}")
        val opened = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                context.startActivity(
                    Intent(android.provider.Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, packageUri)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.isSuccess
        } else {
            false
        }
        if (!opened) {
            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri))
        }
    }

    override suspend fun needsAppLinkPrompt(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val prefs = context.getSharedPreferences("piko_app_links", Context.MODE_PRIVATE)
        if (prefs.getBoolean("prompt_dismissed", false)) return false
        return try {
            val manager = context.getSystemService(android.content.pm.verify.domain.DomainVerificationManager::class.java)
                ?: return false
            val userState = manager.getDomainVerificationUserState(context.packageName) ?: return false
            if (!userState.isLinkHandlingAllowed) return true
            val hostStates = userState.hostToStateMap
            // 只要用户还没有在「默认打开」里把核心分享域名（mypikpak.com）勾上，就提示
            val mainState = hostStates["mypikpak.com"]
            mainState != android.content.pm.verify.domain.DomainVerificationUserState.DOMAIN_STATE_SELECTED &&
                mainState != android.content.pm.verify.domain.DomainVerificationUserState.DOMAIN_STATE_VERIFIED
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            PikoLog.w(TAG, "Failed to query domain verification state", e)
            false
        }
    }

    private val previewDecodeSemaphore = Semaphore(2)

    override suspend fun decodeVideoPreviewFrame(bytes: ByteArray, maxWidthPx: Int): ImageBitmap? {
        if (bytes.size < 376) return null
        return previewDecodeSemaphore.withPermit {
            withContext(Dispatchers.IO) {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(object : MediaDataSource() {
                        override fun getSize(): Long = bytes.size.toLong()
                        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                            if (position < 0L || position >= bytes.size) return -1
                            val start = position.toInt()
                            val count = minOf(size, bytes.size - start)
                            bytes.copyInto(buffer, destinationOffset = offset, startIndex = start, endIndex = start + count)
                            return count
                        }
                        override fun close() = Unit
                    })
                    extractScaledFrame(retriever, timeUs = 0L, maxWidthPx = maxWidthPx)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    null
                } finally {
                    runCatching { retriever.release() }
                }
            }
        }
    }

    override suspend fun decodeLocalVideoPreviewFrame(path: String, positionMillis: Long, maxWidthPx: Int): ImageBitmap? {
        if (path.isBlank()) return null
        return previewDecodeSemaphore.withPermit {
            withContext(Dispatchers.IO) {
                val retriever = MediaMetadataRetriever()
                try {
                    if (path.startsWith("content://")) {
                        retriever.setDataSource(context, Uri.parse(path))
                    } else {
                        retriever.setDataSource(path)
                    }
                    extractScaledFrame(retriever, timeUs = positionMillis.coerceAtLeast(0L) * 1_000L, maxWidthPx = maxWidthPx)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Throwable) {
                    null
                } finally {
                    runCatching { retriever.release() }
                }
            }
        }
    }

    override fun createStoryboardIdrDecoder(): StoryboardIdrDecoder = AndroidStoryboardIdrDecoder()

    override fun decodeEncodedImageBitmap(bytes: ByteArray): ImageBitmap? =
        AndroidStoryboardIdrDecoder.decodeEncodedImage(bytes)

    private fun extractScaledFrame(retriever: MediaMetadataRetriever, timeUs: Long, maxWidthPx: Int): ImageBitmap? {
        val targetMax = maxWidthPx.coerceIn(64, 640)
        val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, targetMax, targetMax)
                ?: retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST, targetMax, targetMax)
        } else {
            retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
        } ?: return null
        val maxSide = maxOf(raw.width, raw.height)
        val finalBitmap = if (maxSide > targetMax && maxSide > 0) {
            val scale = targetMax.toFloat() / maxSide
            val w = (raw.width * scale).toInt().coerceAtLeast(2)
            val h = (raw.height * scale).toInt().coerceAtLeast(2)
            val scaled = Bitmap.createScaledBitmap(raw, w, h, true)
            if (scaled !== raw) raw.recycle()
            scaled
        } else {
            raw
        }
        return finalBitmap.asImageBitmap()
    }

    override fun dismissAppLinkPrompt() {
        context.getSharedPreferences("piko_app_links", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("prompt_dismissed", true)
            .apply()
    }

    /**
     * 回环地址在 Android 上各应用共用，别的播放器连得上 Piko 的代理。每次都弹选择器：
     * 用户多半就是想换一个播放器，替他记住默认反而多一步去改。
     * 标题同时放在 EXTRA_TITLE 与 "title"：前者是系统常量，VLC 与 MX Player 读的是后者。
     */
    override val externalPlayer: ExternalVideoPlayer = ExternalVideoPlayer { url, fileName ->
        val extension = fileName.substringAfterLast('.', "").lowercase()
        val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?.takeIf { it.startsWith("video/") }
            ?: "video/*"
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(Uri.parse(url), mimeType)
            .putExtra(Intent.EXTRA_TITLE, fileName)
            .putExtra("title", fileName)
        runCatching {
            context.startActivity(Intent.createChooser(view, tr("选择播放器", "Choose player", "プレーヤーを選択", "플레이어 선택", "選擇播放器")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { e ->
            PikoLog.w("ExternalPlayer", "Failed to launch external video player chooser (mimeType=$mimeType)", e)
        }.isSuccess
    }

    @Composable
    override fun FullscreenDialog(
        onDismiss: () -> Unit,
        immersive: Boolean,
        systemBarsVisible: Boolean,
        content: @Composable () -> Unit,
    ) {
        Dialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
        ) {
            if (immersive) ImmersiveSystemBars(visible = systemBarsVisible)
            content()
        }
    }

    private val synthPermits = java.util.concurrent.Semaphore(4)

    override fun playSynthTone(frequencyHz: Float, durationMs: Int) {
        if (!synthPermits.tryAcquire()) return
        Thread(
            {
                var track: android.media.AudioTrack? = null
                try {
                    runCatching {
                        val sampleRate = 44100
                        val clampedMs = durationMs.coerceIn(200, 4000)
                        val pcm = dev.piko.ui.audio.synthesizeShineOnTonePcm16Cached(frequencyHz, clampedMs, sampleRate)
                        val audioTrack = android.media.AudioTrack.Builder()
                            .setAudioAttributes(
                                android.media.AudioAttributes.Builder()
                                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build(),
                            )
                            .setAudioFormat(
                                android.media.AudioFormat.Builder()
                                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                                    .setSampleRate(sampleRate)
                                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                                    .build(),
                            )
                            .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                            .setBufferSizeInBytes(pcm.size)
                            .build()
                        track = audioTrack
                        audioTrack.write(pcm, 0, pcm.size)
                        audioTrack.play()
                        Thread.sleep(clampedMs.toLong() + 120L)
                        audioTrack.stop()
                    }
                } finally {
                    runCatching { track?.release() }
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
        val trackRef = java.util.concurrent.atomic.AtomicReference<android.media.AudioTrack?>(null)
        Thread(
            {
                var track: android.media.AudioTrack? = null
                try {
                    runCatching {
                        if (cancelled.get()) return@runCatching
                        val minBuf = android.media.AudioTrack.getMinBufferSize(
                            sampleRate,
                            android.media.AudioFormat.CHANNEL_OUT_MONO,
                            android.media.AudioFormat.ENCODING_PCM_16BIT,
                        ).coerceAtLeast(8192)
                        val audioTrack = android.media.AudioTrack.Builder()
                            .setAudioAttributes(
                                android.media.AudioAttributes.Builder()
                                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build(),
                            )
                            .setAudioFormat(
                                android.media.AudioFormat.Builder()
                                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                                    .setSampleRate(sampleRate)
                                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                                    .build(),
                            )
                            .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                            .setBufferSizeInBytes(minBuf)
                            .build()
                        track = audioTrack
                        trackRef.set(audioTrack)
                        if (cancelled.get()) return@runCatching
                        audioTrack.play()
                        var offset = 0
                        val chunkSize = 4096
                        while (offset < pcm.size && !cancelled.get()) {
                            val len = minOf(chunkSize, pcm.size - offset)
                            val written = audioTrack.write(pcm, offset, len)
                            if (written <= 0) break
                            offset += written
                        }
                        if (!cancelled.get()) {
                            Thread.sleep(150L)
                            audioTrack.stop()
                        } else {
                            audioTrack.pause()
                            audioTrack.flush()
                        }
                    }
                } finally {
                    trackRef.set(null)
                    runCatching { track?.release() }
                }
            },
            "piko-shine-on-score",
        ).apply {
            isDaemon = true
            start()
        }
        return {
            cancelled.set(true)
            runCatching {
                trackRef.get()?.let {
                    it.pause()
                    it.flush()
                }
            }
        }
    }

    @Composable
    override fun HideSystemBars() {
        val window = LocalContext.current.findActivity()?.window ?: return
        DisposableEffect(window) {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            onDispose { controller.show(WindowInsetsCompat.Type.systemBars()) }
        }
    }

    @Composable
    override fun rememberLandscapeLock(): LandscapeLock? {
        val activity = LocalContext.current.findActivity() ?: return null
        val lock = remember(activity) { ActivityLandscapeLock(activity) }
        DisposableEffect(lock) { onDispose(lock::release) }
        return lock
    }

    private class ActivityLandscapeLock(private val activity: Activity) : LandscapeLock {
        private var before: Int? = null

        override fun lock() {
            if (before == null) before = activity.requestedOrientation
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }

        override fun release() {
            val original = before ?: return
            before = null
            activity.requestedOrientation = original
        }
    }

    @Composable
    override fun ProvideLocalizedEnvironment(
        language: AppLanguage,
        content: @Composable () -> Unit,
    ) {
        val locale = remember(language) { java.util.Locale.forLanguageTag(language.tag) }
        if (java.util.Locale.getDefault() != locale) {
            java.util.Locale.setDefault(locale)
        }
        val baseConfig = LocalConfiguration.current
        val localizedConfig = remember(baseConfig, locale) {
            Configuration(baseConfig).apply { setLocale(locale) }
        }
        val currentContext = LocalContext.current
        @Suppress("DEPRECATION")
        if (currentContext.resources.configuration.locales.get(0) != locale) {
            currentContext.resources.updateConfiguration(localizedConfig, currentContext.resources.displayMetrics)
            currentContext.applicationContext.resources.updateConfiguration(
                localizedConfig,
                currentContext.applicationContext.resources.displayMetrics,
            )
        }
        CompositionLocalProvider(LocalConfiguration provides localizedConfig) {
            key(language) {
                content()
            }
        }
    }

    @Composable
    override fun ListScrollbar(state: LazyListState, modifier: Modifier) = Unit

    @Composable
    override fun ListScrollbar(state: LazyGridState, modifier: Modifier) = Unit

    override suspend fun loadPreblurredBackdrop(
        model: Any,
        containerWidthPx: Int,
        containerHeightPx: Int,
        targetBlurPx: Float,
    ): ImageBitmap? = withContext(Dispatchers.Default) {
        try {
            val request = ImageRequest.Builder(context)
                .data(model)
                .size(BackdropBlurKernel.DECODE_MAX_SIDE_PX)
                .precision(Precision.INEXACT)
                .allowHardware(false)
                .memoryCachePolicy(CachePolicy.DISABLED)
                .build()
            val rawBitmap = (SingletonImageLoader.get(context).execute(request).image as? BitmapImage)?.bitmap
                ?: return@withContext null
            val readable = if (rawBitmap.config == Bitmap.Config.ARGB_8888) {
                rawBitmap
            } else {
                rawBitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return@withContext null
            }
            val w = readable.width
            val h = readable.height
            if (w <= 0 || h <= 0) return@withContext null
            val pixels = IntArray(w * h)
            readable.getPixels(pixels, 0, w, 0, 0, w, h)
            if (readable !== rawBitmap) readable.recycle()
            val radius = BackdropBlurKernel.equivalentRadiusPx(w, h, containerWidthPx, containerHeightPx, targetBlurPx)
            val blurred = BackdropBlurKernel.blurArgb(pixels, w, h, radius)
            Bitmap.createBitmap(blurred, w, h, Bitmap.Config.ARGB_8888).asImageBitmap()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    override fun blurCoilBitmap(input: Bitmap, radiusPx: Int): Bitmap? {
        val w = input.width
        val h = input.height
        if (w <= 0 || h <= 0) return null
        val readable = if (input.config == Bitmap.Config.ARGB_8888) {
            input
        } else {
            input.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        }
        return try {
            val pixels = IntArray(w * h)
            readable.getPixels(pixels, 0, w, 0, 0, w, h)
            val blurred = BackdropBlurKernel.blurArgb(pixels, w, h, radiusPx)
            Bitmap.createBitmap(blurred, w, h, Bitmap.Config.ARGB_8888)
        } finally {
            if (readable !== input) readable.recycle()
        }
    }

    override val deviceSummary: String =
        "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}, ${Build.SUPPORTED_ABIS.firstOrNull()}"

    override suspend fun exportLog(fileName: String, content: String): Boolean = try {
        // 放在缓存目录的 logs 下，由 file_paths.xml 单独授权给 FileProvider；每次导出前先清理旧的 .txt 导出副本，避免堆积
        val file = withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "logs").apply { mkdirs() }
            dir.listFiles { existing -> existing.isFile && existing.extension.equals("txt", ignoreCase = true) }
                ?.forEach { it.delete() }
            dir.resolve(fileName).apply { writeText(content) }
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            // 选择器经 ClipData 把读权限转给最终选中的应用
            clipData = ClipData.newRawUri(fileName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, tr("导出日志", "Export logs", "ログをエクスポート", "로그 내보내기", "匯出日誌")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (e: Exception) {
        PikoLog.w(TAG, "Failed to export logs ($fileName)", e)
        false
    }

    override suspend fun exportSubtitleFile(
        fileName: String,
        bytes: ByteArray,
        suggestedDir: String?,
    ): ExportFileResult = try {
        val safeName = fileName.substringAfterLast('/').substringAfterLast('\\').ifBlank { "subtitle.srt" }
        val file = withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "exports").apply { mkdirs() }
            dir.listFiles { existing -> existing.isFile }?.forEach { it.delete() }
            dir.resolve(safeName).apply { writeBytes(bytes) }
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(safeName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            Intent.createChooser(
                send,
                tr("导出字幕", "Export subtitle", "字幕をエクスポート", "자막 내보내기", "匯出字幕"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        ExportFileResult.HandedOff
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (e: Exception) {
        val ext = fileName.substringAfterLast('.', "unknown").lowercase()
        PikoLog.w(TAG, "Failed to export subtitle file (ext=$ext)", e)
        ExportFileResult.Failed
    }

    private fun startActivity(intent: Intent) {
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { PikoLog.w(TAG, "Failed to start Activity (action=${intent.action})", it) }
    }

    private inner class AndroidLocalFiles : LocalFileActions {
        override fun thumbnailModel(path: String): Any? = when {
            path.startsWith("content:") -> path.takeIf(::exists)
            path.startsWith("file:", ignoreCase = true) -> runCatching { File(java.net.URI(path)) }.getOrNull()?.takeIf { it.exists() }
            File(path).exists() -> File(path)
            else -> null
        }

        override fun exists(path: String): Boolean = isAndroidLocalPathPresent(context, path)

        override fun openExternally(path: String, isMedia: Boolean) {
            // 文件夹下载的「打开文件夹」传进来的是文件夹，交给文件管理器；按文件的 MIME 发出去没有应用接
            if (isDirectory(path)) return openDirectory(path)
            val uri = downloadUri(path) ?: return
            startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, mimeType(isMedia))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
        }

        override val canShare: Boolean = true

        override fun share(path: String, isMedia: Boolean) {
            val uri = downloadUri(path) ?: return
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mimeType(isMedia)
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, tr("分享文件", "Share file", "ファイルを共有", "파일 공유", "分享檔案")))
        }

        override fun openContainingFolder(path: String) {
            val uri = if (path.startsWith("content:")) {
                val fileUri = Uri.parse(path)
                val authority = fileUri.authority ?: return
                val documentId = runCatching { DocumentsContract.getDocumentId(fileUri) }
                    .onFailure { PikoLog.w(TAG, "Failed to resolve SAF document ID for containing folder (authority=$authority)", it) }
                    .getOrNull() ?: return
                val parentId = documentId.substringBeforeLast('/', documentId)
                runCatching { DocumentsContract.buildTreeDocumentUri(authority, parentId) }
                    .onFailure { PikoLog.w(TAG, "Failed to build SAF tree URI for containing folder (authority=$authority)", it) }
                    .getOrNull() ?: return
            } else {
                val file = File(path)
                if (!file.exists()) return
                val authority = "${context.packageName}.fileprovider"
                val parent = file.parentFile ?: file
                runCatching { FileProvider.getUriForFile(context, authority, parent) }
                    .recoverCatching { FileProvider.getUriForFile(context, authority, file) }
                    .onFailure { PikoLog.w(TAG, "Failed to build FileProvider URI for containing folder", it) }
                    .getOrNull() ?: return
            }
            startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "vnd.android.document/directory")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
        }

        private fun isDirectory(path: String): Boolean =
            if (path.startsWith("content:")) {
                runCatching {
                    val uri = Uri.parse(path)
                    context.contentResolver.query(
                        uri,
                        arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE),
                        null,
                        null,
                        null,
                    )?.use { cursor ->
                        cursor.moveToFirst() && !cursor.isNull(0) &&
                            cursor.getString(0) == DocumentsContract.Document.MIME_TYPE_DIR
                    } == true
                }.getOrDefault(false)
            } else {
                File(path).isDirectory
            }

        private fun openDirectory(path: String) {
            val uri = if (path.startsWith("content:")) {
                val folderUri = Uri.parse(path)
                val authority = folderUri.authority ?: return
                val documentId = runCatching { DocumentsContract.getDocumentId(folderUri) }
                    .onFailure { PikoLog.w(TAG, "Failed to resolve SAF directory document ID (authority=$authority)", it) }
                    .getOrNull() ?: return
                DocumentsContract.buildTreeDocumentUri(authority, documentId)
            } else {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(path))
            }
            startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "vnd.android.document/directory")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
        }

        private fun mimeType(isMedia: Boolean) = if (isMedia) "video/*" else "*/*"

        private fun downloadUri(path: String): Uri? {
            if (path.startsWith("content:")) return Uri.parse(path)
            val file = File(path)
            if (!file.exists()) return null
            return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }
    }

    /** 下载位置是 SAF 目录树，选中后持久化授权，偏好里存 content: URI。 */
    private inner class AndroidDownloadLocation : DownloadLocationPicker {
        private val cachedDisplayNames = ConcurrentHashMap<String, String>()

        override val description: String
            get() = tr("默认保存至应用私有目录。选择公共目录后，文件将保存至已授权的文件夹。", "Saved to app-private storage by default. Choose a public folder to save to an authorized location.", "既定ではアプリ専用領域に保存されます。共有フォルダーを選択すると、許可した場所に保存されます。", "기본적으로 앱 전용 폴더에 저장됩니다. 공용 폴더를 선택하면 권한을 허용한 폴더에 저장됩니다.", "預設儲存至應用程式專用目錄。選擇共用目錄後，檔案將儲存至已授權的資料夾。")

        override fun displayName(storedPath: String): String {
            if (storedPath.startsWith("content:")) {
                cachedDisplayNames[storedPath]?.let { return it }
                val resolved = runCatching {
                    val tree = Uri.parse(storedPath)
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                    context.contentResolver.query(
                        docUri,
                        arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                        null,
                        null,
                        null,
                    )?.use { cursor ->
                        if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
                    }
                }.getOrNull()
                if (!resolved.isNullOrEmpty()) {
                    cachedDisplayNames[storedPath] = resolved
                    return resolved
                }
                return tr("已选择的文件夹", "Selected folder", "選択したフォルダー", "선택한 폴더", "已選擇的資料夾")
            }
            return storedPath.ifBlank {
                context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.absolutePath
                    ?: context.filesDir.resolve("Piko").absolutePath
            }
        }

        // 授权的文件夹只有在内置存储（文档 ID 以 primary: 开头）上才找得到对应的路径；SD 卡上的查不出，不画
        override fun diskSpace(storedPath: String): DiskSpace? = runCatching {
            val dir = if (storedPath.startsWith("content:")) {
                val documentId = DocumentsContract.getTreeDocumentId(Uri.parse(storedPath))
                if (!documentId.startsWith("primary:")) return null
                Environment.getExternalStorageDirectory()
            } else {
                File(displayName(storedPath))
            }
            val existing = generateSequence(dir) { it.parentFile }.firstOrNull { it.exists() } ?: return null
            val stat = StatFs(existing.path)
            DiskSpace(freeBytes = stat.availableBytes, totalBytes = stat.totalBytes)
        }.getOrNull()

        @Composable
        override fun rememberLauncher(onPicked: (String) -> Unit): () -> Unit {
            val latestOnPicked by rememberUpdatedState(onPicked)
            val pick = rememberPickerLauncher { picked -> if (picked != null) latestOnPicked(picked) }
            return { pick("") }
        }

        @Composable
        override fun rememberPickerLauncher(onResult: (String?) -> Unit): (initialPath: String) -> Unit {
            val latestOnResult by rememberUpdatedState(onResult)
            val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                val selected = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
                if (selected == null) {
                    latestOnResult(null)
                    return@rememberLauncherForActivityResult
                }
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                runCatching { context.contentResolver.takePersistableUriPermission(selected, flags) }
                    .onFailure { PikoLog.w(TAG, "Failed to persist download folder URI permission (authority=${selected.authority})", it) }
                val serialized = selected.toString()
                cachedDisplayNames.remove(serialized)
                latestOnResult(serialized)
            }
            return { initialPath ->
                val initialUri = initialPath.takeIf { it.startsWith("content:") }?.let { raw ->
                    runCatching {
                        val tree = Uri.parse(raw)
                        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                    }.getOrNull()
                } ?: DocumentsContract.buildTreeDocumentUri(
                    "com.android.externalstorage.documents",
                    "primary:Download/Piko",
                )
                runCatching {
                    launcher.launch(
                        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                            putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri)
                            addFlags(
                                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
                            )
                        },
                    )
                }.onFailure {
                    PikoLog.w(TAG, "Failed to launch download folder picker", it)
                    latestOnResult(null)
                }
            }
        }
    }

    /** 选中后持久化读授权：任务表里存的是 URI，进程被杀后续传还要凭它读文件。 */
    private inner class AndroidUploadPicker : UploadPicker {
        @Composable
        override fun rememberFilesLauncher(onPicked: (List<String>) -> Unit): () -> Unit {
            val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
                if (uris.isEmpty()) return@rememberLauncherForActivityResult
                uris.forEach(::persistReadPermission)
                onPicked(uris.map(Uri::toString))
            }
            return { launcher.launch(arrayOf("*/*")) }
        }

        @Composable
        override fun rememberFolderLauncher(onPicked: (String) -> Unit): () -> Unit {
            val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                if (uri == null) return@rememberLauncherForActivityResult
                persistReadPermission(uri)
                onPicked(uri.toString())
            }
            return { launcher.launch(null) }
        }

        private fun persistReadPermission(uri: Uri) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                .onFailure { PikoLog.w(TAG, "Failed to persist upload read URI permission (authority=${uri.authority})", it) }
        }
    }

    private inner class AndroidTorrentPicker : TorrentPicker {
        @Composable
        override fun rememberLauncher(onPicked: (String) -> Unit, onFailure: () -> Unit): () -> Unit {
            val scope = rememberCoroutineScope()
            val latestOnPicked by rememberUpdatedState(onPicked)
            val latestOnFailure by rememberUpdatedState(onFailure)
            val launcher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                if (uri == null) return@rememberLauncherForActivityResult
                if (!uri.scheme.equals("content", ignoreCase = true) || uri.authority.isNullOrBlank()) {
                    PikoLog.w(TAG, "Torrent picker returned a URI outside the content:// scheme")
                    latestOnFailure()
                    return@rememberLauncherForActivityResult
                }
                scope.launch {
                    val magnet = try {
                        val bytes = withContext(Dispatchers.IO) {
                            context.contentResolver.openInputStream(uri)?.use { stream ->
                                TorrentMagnet.readBoundedBytes(stream, TorrentMagnet.MAX_TORRENT_BYTES)
                            }
                        }
                        bytes?.let(TorrentMagnet::fromBytes)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        null
                    }
                    if (magnet == null) latestOnFailure() else latestOnPicked(magnet)
                }
            }
            return { launcher.launch("*/*") }
        }
    }

    private inner class AndroidSettingsBackupFiles : SettingsBackupFiles {
        @Composable
        override fun rememberExportLauncher(onExported: (ExportFileResult) -> Unit): (String, ByteArray) -> Unit {
            val scope = rememberCoroutineScope()
            val latestOnExported by rememberUpdatedState(onExported)
            val pendingBytes = remember { mutableStateOf<ByteArray?>(null) }
            val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
                val bytes = pendingBytes.value
                pendingBytes.value = null
                if (uri == null || bytes == null) {
                    latestOnExported(ExportFileResult.Cancelled)
                    return@rememberLauncherForActivityResult
                }
                scope.launch {
                    val saved = withContext(Dispatchers.IO) {
                        runCatching {
                            context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                                ?: error("Unable to open the selected backup destination")
                        }.isSuccess
                    }
                    latestOnExported(if (saved) ExportFileResult.Saved else ExportFileResult.Failed)
                }
            }
            return remember(launcher) {
                { fileName, bytes ->
                    pendingBytes.value = bytes
                    launcher.launch(fileName)
                }
            }
        }

        @Composable
        override fun rememberImportLauncher(onImported: (Result<ByteArray>) -> Unit): () -> Unit {
            val scope = rememberCoroutineScope()
            val latestOnImported by rememberUpdatedState(onImported)
            val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri == null) return@rememberLauncherForActivityResult
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            context.contentResolver.openInputStream(uri)?.use { input ->
                                val output = ByteArrayOutputStream()
                                val buffer = ByteArray(8 * 1024)
                                var total = 0
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    total += count
                                    require(total <= 2_000_000) { "Settings backup is too large" }
                                    output.write(buffer, 0, count)
                                }
                                output.toByteArray()
                            }
                                ?: error("Unable to read the selected backup")
                        }
                    }
                    latestOnImported(result)
                }
            }
            return remember(launcher) {
                { launcher.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
            }
        }
    }

    /** 片段预览用段落模式的 libmpv：缓存小；画面走 TextureView，能随面板圆角裁切。 */
    private inner class MpvPreviewSupport : VideoPreviewSupport {
        @Composable
        override fun rememberPreviewBackend(keyframeStart: Boolean): PreviewBackend {
            val preferences = LocalPikoServices.current.preferences
            return remember {
                // 启动时已预加载主偏好内存快照，优先零阻塞直取，仅非标准实现时回退协程首帧读取
                val hardwareDecoding = (preferences as? SessionManager)?.currentHardwareDecoding()
                    ?: runBlocking { preferences.hardwareDecodingFlow.first() }
                MpvPreviewBackend(
                    MpvPlaybackBackend(
                        context,
                        preview = true,
                        keyframeStart = keyframeStart,
                        hardwareDecoding = hardwareDecoding,
                        gpuCompatMode = videoRenderCompatMode.enabled.value,
                    ),
                )
            }
        }

        @Composable
        override fun Surface(backend: PreviewBackend, modifier: Modifier) {
            MpvVideoSurface((backend as MpvPreviewBackend).mpv, modifier, useTextureView = true)
        }
    }

    private class MpvPreviewBackend(val mpv: MpvPlaybackBackend) : PreviewBackend, PlaybackBackend by mpv {
        override fun release() = mpv.release()

        override fun setBufferAhead(seconds: Int) = mpv.setBufferAhead(seconds)

        override fun bufferReport(): String? = mpv.bufferReport()
    }

    private companion object {
        const val TAG = "Platform"
        const val PLAYER_COMPAT_PREFS = "piko_android_player_compat"
        const val KEY_VIDEO_RENDER_COMPAT_MODE = "video_render_compat_mode"
    }
}

internal fun isAndroidLocalPathPresent(context: Context, path: String): Boolean {
    if (path.isBlank()) return false
    if (path.startsWith("content:")) {
        val uri = Uri.parse(path)
        val resolver = context.contentResolver
        if (DocumentsContract.isDocumentUri(context, uri)) {
            return runCatching {
                resolver.query(
                    uri,
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                    null,
                    null,
                    null,
                )?.use { cursor -> cursor.moveToFirst() } == true
            }.getOrDefault(false)
        }
        if (DocumentsContract.isTreeUri(uri)) {
            return runCatching {
                val docUri = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
                resolver.query(
                    docUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                    null,
                    null,
                    null,
                )?.use { cursor -> cursor.moveToFirst() } == true
            }.getOrDefault(false)
        }
        return runCatching {
            resolver.openAssetFileDescriptor(uri, "r")?.use { true } == true
        }.getOrDefault(false)
    }
    if (path.startsWith("file:", ignoreCase = true)) {
        return runCatching { File(java.net.URI(path)).exists() }.getOrDefault(false)
    }
    return File(path).exists()
}

/**
 * 界面隐藏时一并收起系统栏，看图不被状态栏与导航条压住；从边缘滑动可临时唤出。
 * Dialog 有自己的窗口，要从 DialogWindowProvider 取，改 Activity 的窗口不起作用。
 * 状态栏图标固定为浅色：背景总是黑的，跟随应用浅色主题会是黑字压黑底。
 */
@Composable
private fun ImmersiveSystemBars(visible: Boolean) {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: return
    LaunchedEffect(window, visible) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (visible) {
            controller.show(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }
}

/**
 * 扫描 Android 系统字体目录（与 `MpvConfig.fontsConfig` 交给 libass fontconfig 的目录完全一致）
 * 并直接解析 OpenType `name` 表（Name ID 16 优先，回退 Name ID 1），确保返回的每个字体族名都能被 libass 精确命中。
 */
internal object AndroidSubtitleFonts {
    @Volatile
    private var cachedFamilies: List<String>? = null

    @Volatile
    private var cachedFilesByFamily: Map<String, Pair<File, Int>> = emptyMap()

    @Volatile
    private var cachedImportedStore: ImportedSubtitleFontStore? = null

    private val FONT_DIRS = listOf("/system/fonts", "/product/fonts")
    private val PRIORITY_FONTS = listOf(
        "Noto Sans CJK SC",
        "Noto Sans CJK TC",
        "Noto Sans CJK JP",
        "Noto Sans CJK KR",
        "Noto Serif CJK SC",
        "Noto Serif CJK TC",
        "MiSans",
        "HarmonyOS Sans SC",
        "HarmonyOS Sans",
        "OPPO Sans",
        "Roboto",
        "Noto Sans",
        "Noto Serif",
        "Droid Sans Mono",
        "Roboto Mono",
    )

    fun importedStore(context: Context): ImportedSubtitleFontStore {
        cachedImportedStore?.let { return it }
        return synchronized(this) {
            cachedImportedStore?.let { return@synchronized it }
            val appContext = context.applicationContext ?: context
            ImportedSubtitleFontStore(File(appContext.filesDir, "subtitle-fonts")).also {
                cachedImportedStore = it
            }
        }
    }

    fun discoverFontFamilies(): List<String> {
        cachedFamilies?.let { return it }
        return synchronized(this) {
            cachedFamilies?.let { return@synchronized it }
            val seen = LinkedHashMap<String, String>()
            val fileMap = LinkedHashMap<String, Pair<File, Int>>()
            for (dirPath in FONT_DIRS) {
                val dir = File(dirPath)
                val files = dir.listFiles() ?: continue
                for (file in files) {
                    if (!file.isFile) continue
                    if (!OpenTypeFontParser.isSupportedFontExtension(file.extension)) continue
                    OpenTypeFontParser.extractFontFaces(file).forEach { face ->
                        val name = face.familyName.trim()
                        val key = name.lowercase()
                        if (name.isEmpty() || name.startsWith(".")) return@forEach
                        if ("emoji" in key || "clock" in key || "symbol" in key || "signwriting" in key || "math" in key) return@forEach
                        seen.putIfAbsent(key, name)
                        fileMap.putIfAbsent(key, file to face.ttcIndex)
                        face.aliases.forEach { alias ->
                            val aliasKey = alias.trim().lowercase()
                            if (aliasKey.isNotEmpty()) fileMap.putIfAbsent(aliasKey, file to face.ttcIndex)
                        }
                    }
                }
            }
            val priority = PRIORITY_FONTS.withIndex().associate { it.value.lowercase() to it.index }
            val sorted = seen.values.sortedWith(
                compareBy<String>({ priority[it.lowercase()] ?: Int.MAX_VALUE }, { it.lowercase() }),
            )
            cachedFilesByFamily = fileMap
            cachedFamilies = sorted
            sorted
        }
    }

    fun findCachedFamily(requested: String): String? {
        val target = requested.trim()
        if (target.isEmpty()) return null
        return cachedFamilies?.firstOrNull { it.equals(target, ignoreCase = true) }
    }

    fun findInstalledFamily(requested: String): String? {
        val target = requested.trim()
        if (target.isEmpty()) return null
        return discoverFontFamilies().firstOrNull { it.equals(target, ignoreCase = true) }
    }

    fun findSystemFontFile(requested: String): Pair<File, Int>? {
        val target = requested.trim().lowercase()
        if (target.isEmpty()) return null
        cachedFilesByFamily[target]?.takeIf { it.first.isFile }?.let { return it }
        discoverFontFamilies()
        return cachedFilesByFamily[target]?.takeIf { it.first.isFile }
    }
}
