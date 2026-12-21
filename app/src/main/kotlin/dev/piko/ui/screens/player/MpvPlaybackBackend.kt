package dev.piko.ui.screens.player

import dev.piko.shared.i18n.tr

import android.content.Context
import android.net.Uri
import android.os.Build
import android.view.Surface
import android.view.SurfaceView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.jdtech.mpv.MPVLib
import dev.jdtech.mpv.MPVLib.MpvEvent
import dev.jdtech.mpv.MPVLib.MpvFormat
import dev.piko.platform.AndroidSubtitleFonts
import dev.piko.shared.log.LogLevel
import dev.piko.shared.log.PikoLog
import dev.piko.shared.media.player.ExternalSubtitle
import dev.piko.shared.media.player.MediaTrack
import dev.piko.shared.media.player.PlaybackFeedbackTracker
import dev.piko.shared.media.player.PlaybackBackend
import dev.piko.shared.media.player.PlaybackBackendEvent
import dev.piko.shared.media.player.PlaybackTarget
import dev.piko.shared.media.player.PlayerAspectRatio
import dev.piko.shared.media.player.SubtitleFontPreset
import dev.piko.shared.media.player.SubtitleStylePrefs
import dev.piko.shared.media.player.VideoContentRect
import dev.piko.shared.media.player.VideoCropRegion
import dev.piko.shared.media.player.VideoZoom
import dev.piko.shared.media.player.videoContentRect
import dev.piko.shared.media.player.clampSubtitleDelayMillis
import dev.piko.shared.media.player.mpvSubtitleAddCommands
import dev.piko.shared.media.player.mpvSubtitleCodepage
import dev.piko.shared.media.player.mpvSubtitleLanguages
import dev.piko.shared.media.player.mpvSubtitleSelectCommand
import dev.piko.shared.media.player.readMpvTracks
import kotlin.math.ln
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.io.File
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * libmpv 的播放后端。
 *
 * 一个实例对应一个 mpv 句柄，互相独立，段落预览可以同时开两个。属性变化从 mpv 的
 * 事件线程回调进来，直接写 Compose State：快照系统允许跨线程写入，读取方照常重组。
 *
 * 画面挂接由 [MpvVideoSurface] 驱动：Surface 在，vo 才开；App 进后台 Surface 被销毁时
 * 先把 vo 换成 null 再解绑，回来后重新挂上并恢复 vo，与 mpv-android 的做法一致。
 *
 * [preview] 为 true 时是段落预览与随机片段：不带字幕、缓存小。[keyframeStart] 见 VideoPreviewSupport。
 * [headless] 为 true 时 vo=null，不需要 Surface 就开播，只解码不出画面，供没有可靠 GPU 的环境（模拟器冒烟）使用。
 */
internal class MpvPlaybackBackend(
    private val context: Context,
    private val preview: Boolean = false,
    private val keyframeStart: Boolean = false,
    private val headless: Boolean = false,
    /** 设置里的「硬件解码」，见 PikoUserPreferences.hardwareDecodingFlow。 */
    private val hardwareDecoding: Boolean = true,
    /** 设置里的「视频渲染兼容模式」，开启时下发 gpu-dumb-mode=yes。 */
    private val gpuCompatMode: Boolean = false,
    initialSubtitleStyle: SubtitleStylePrefs = SubtitleStylePrefs.DEFAULT,
) : PlaybackBackend, MPVLib.EventObserver, MPVLib.LogObserver {

    private val mpv: MPVLib = MPVLib.create(context) ?: error(tr("libmpv 初始化失败", "libmpv initialization failed", "libmpvの初期化に失敗しました", "libmpv 초기화 실패", "libmpv 初始化失敗"))

    private val feedback = PlaybackFeedbackTracker()
    override val playbackGeneration: Long get() = feedback.generation
    override val bufferSnapshot get() = feedback.snapshot

    override var positionMillis by mutableLongStateOf(0L)
        private set
    override var durationMillis by mutableLongStateOf(0L)
        private set
    override var bufferedPositionMillis by mutableLongStateOf(0L)
        private set
    override var isPlaying by mutableStateOf(false)
        private set
    override val isBuffering: Boolean get() = isLoadingFile || isSeeking || isPausedForCache
    // 不能写成 private set 的属性：生成的 setter 与接口的 setSpeed/setAspectRatio 签名相撞
    private var currentSpeed by mutableFloatStateOf(1f)
    override val speed: Float get() = currentSpeed
    override val supportsSpeed: Boolean = true
    private var currentAspectRatio by mutableStateOf(PlayerAspectRatio.Fit)
    override val aspectRatio: PlayerAspectRatio get() = currentAspectRatio
    private var currentCropRegion by mutableStateOf<VideoCropRegion?>(null)
    override val cropRegion: VideoCropRegion? get() = currentCropRegion
    private var currentVideoZoom = VideoZoom.Reset
    override val videoZoom: VideoZoom get() = currentVideoZoom
    private var videoZoomed by mutableStateOf(false)
    override val isVideoZoomed: Boolean get() = videoZoomed
    override val supportsVideoZoom: Boolean = true
    // Android 13+ 把双指缩放交给 SurfaceControl 合成，脱离视频帧率；旧系统仍由 mpv 属性实现
    private val surfaceZoomTransform: VideoZoomSurfaceTransform? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) VideoZoomSurfaceTransform() else null
    private var surfaceZoomReady by mutableStateOf(false)
    override val videoZoomUsesCroppedSurface: Boolean get() = surfaceZoomReady
    // 逐帧双指手势只更新普通字段与待写几何，不写 Compose 状态，避免每帧重组整块播放控件
    private val geometryLock = Any()
    private var pendingGeometry: VideoGeometry? = null
    private var geometryQueued = false
    // 只在 mpv 线程读写：与上一次真正写进 mpv 的值比较，未变的属性不重复下发
    private var lastWrittenGeometry: VideoGeometry? = null
    // 画面表面尺寸，双指缩放用它换算平移边界；在 Surface 回调与布局回调里更新
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    override var videoAspect by mutableStateOf<Float?>(null)
        private set
    private var currentVolume by mutableFloatStateOf(1f)
    override val volume: Float get() = currentVolume

    override var audioTracks by mutableStateOf<List<MediaTrack>>(emptyList())
        private set
    override var subtitleTracks by mutableStateOf<List<MediaTrack>>(emptyList())
        private set
    override var selectedAudioTrackId by mutableStateOf<String?>(null)
        private set
    override var selectedSubtitleTrackId by mutableStateOf<String?>(null)
        private set

    // 当前文件的外挂字幕，等 FILE_LOADED 再挂：loadfile 之前 sub-add 会挂到上一个文件上
    @Volatile private var pendingSubtitles: List<ExternalSubtitle> = emptyList()
    @Volatile private var currentSubtitleDelayMillis: Long = 0L

    // 最近一次 loadfile 已到 FILE_LOADED。手动挂的字幕据此决定立即 sub-add 还是排进上面那一批
    @Volatile var fileLoaded = false
        private set

    private var isLoadingFile by mutableStateOf(false)
    private var isSeeking by mutableStateOf(false)
    private var isPausedForCache by mutableStateOf(false)

    private val _events = MutableSharedFlow<PlaybackBackendEvent>(extraBufferCapacity = 16)
    override val events: Flow<PlaybackBackendEvent> = _events.asSharedFlow()

    // 以下字段只在主线程读写
    private var surfaceAttached = false
    private var attachedSurface: Surface? = null
    private var videoOutputDisabled = false
    @Volatile private var audioOnlyMode = false
    private var pendingLoad: Array<String>? = null
    // 以下两个字段只在单线程 mpv-calls 上读写：记录切后台解绑前的视频轨并在新 Surface 尺寸就位后补绘暂停帧
    private var vidBeforeDetach: String = "auto"
    private var needsPausedRedrawOnResize = false
    @Volatile private var released = false
    private val destroyCompleted = CompletableDeferred<Unit>()
    private var observing = false

    private val redrawGate = SurfaceRedrawGate(dropCount = { voDropCount() }, arm = ::armRedrawGate)

    // mpv 每个 loadfile 恰好对应一个 END_FILE，且按提交顺序到达。换片或停止前记下
    // 已提交的数量，此前的 END_FILE 都是我们自己替换掉的；超出部分才是当前文件异常结束。
    // keep-open=yes 时自然放完不发 END_FILE，只把 eof-reached 置真，所以这里不会误判
    @Volatile private var issuedLoads = 0
    @Volatile private var supersededLoads = 0
    @Volatile private var receivedEnds = 0

    @Volatile private var lastErrorLog: String? = null
    @Volatile private var readySent = false

    @Volatile private var loggedAudioOutput = false
    @Volatile private var lastLoggedDecoderKey: String? = null
    @Volatile private var surfaceGeneration = 0
    @Volatile private var rotateDegrees = 0L
    @Volatile private var rawAspect: Double? = null

    @Volatile private var stopping = false
    private var transcodeProbeTightened = false
    @Volatile private var currentSubtitleStyle: SubtitleStylePrefs = initialSubtitleStyle.sanitize()
    @Volatile private var appliedImportedFontsVersion: Long = -1L
    private val appContext: Context = context.applicationContext ?: context
    private val hwdecFallback = AndroidHwdecFallbackState(hardwareDecoding)
    @Volatile private var lastLoadTarget: PlaybackTarget? = null
    @Volatile private var lastLoadPlayWhenReady: Boolean = true
    @Volatile private var lastLoadSubtitles: List<ExternalSubtitle> = emptyList()
    @Volatile private var targetSpeed: Float = 1f
    private val speedWriteSeq = AtomicLong(0L)
    @Volatile private var speedAppliedSeq: Long = 0L
    @Volatile private var speedSettleDeadlineNanos: Long = 0L

    init {
        val configDir = MpvConfig.prepare(context)
        // 读取 config-dir 下的 fonts.conf 需要 config=yes；目录里没有 mpv.conf，不会读到别的配置
        mpv.setOptionString("config", "yes")
        mpv.setOptionString("config-dir", configDir.absolutePath)
        mpv.setOptionString("vo", if (headless) "null" else VIDEO_OUTPUT)
        mpv.setOptionString("gpu-context", "android")
        mpv.setOptionString("opengl-es", "yes")
        // Android OpenGL ES 软解默认开启 Direct Rendering 会在 Mali/Exynos 驱动上导致零报错黑屏（mpv-android #508），
        // 关闭后改走常规纹理上传；硬解路径不受此项影响
        mpv.setOptionString("vd-lavc-dr", "no")
        if (gpuCompatMode && !headless) {
            // 跳过 FBO 与复杂着色器直接绘至默认帧缓冲，规避 Android 10 及以下 Mali 驱动黑屏（mpv-android #292）
            mpv.setOptionString("gpu-dumb-mode", "yes")
        }
        if (loggedDeviceRenderConfig.compareAndSet(false, true)) {
            PikoLog.d(
                "Player",
                "mpv render config (sdk=${Build.VERSION.SDK_INT}, hw=${Build.HARDWARE}, board=${Build.BOARD}, " +
                    "vd-lavc-dr=no, gpu-dumb-mode=${if (gpuCompatMode && !headless) "yes" else "no"})",
            )
        }
        // 零拷贝的 mediacodec 走 AImageReader 与 vo=gpu 互通；老旧 AVI/MPEG-4 等编码自动走软解，
        // H.264/HEVC/VP8/VP9/AV1 保持硬件解码，运行期 MediaCodec 异常时亦会自动回退软解
        mpv.setOptionString("hwdec", if (hardwareDecoding) ANDROID_HWDEC_VALUE else "no")
        mpv.setOptionString("hwdec-codecs", ANDROID_HWDEC_CODECS)
        mpv.setOptionString("ao", "audiotrack,opensles")
        mpv.setOptionString("idle", "yes")
        mpv.setOptionString("keep-open", "yes")
        mpv.setOptionString("force-window", "no")
        mpv.setOptionString("osc", "no")
        mpv.setOptionString("ytdl", "no")
        mpv.setOptionString("load-scripts", "no")
        mpv.setOptionString("input-default-bindings", "no")
        mpv.setOptionString("input-vo-keyboard", "no")
        mpv.setOptionString("save-position-on-quit", "no")
        mpv.setOptionString("sub-font-provider", "fontconfig")
        mpv.setOptionString("slang", mpvSubtitleLanguages())
        mpv.setOptionString("sub-codepage", mpvSubtitleCodepage())
        // 纯文本字幕（SRT/VTT）默认 sub-scale-with-window=yes 会按整个 SurfaceView 窗口高度缩放：
        // 手机竖屏（如 1080x2400）播放 16:9 视频（1080x607）时字号会被窗口高度放大近 4 倍并掉进底部黑边；
        // 统一改为按实际视频画面尺寸缩放、贴合画面下沿，并同步应用用户保存的字幕样式
        mpv.setOptionString("sub-scale-with-window", "no")
        mpv.setOptionString("sub-use-margins", "no")
        if (!preview) {
            // init runs synchronously on the Android main thread during composition; avoid blocking disk font scans
            // here and let the follow-up LaunchedEffect -> setSubtitleStyle() on the mpv worker thread resolve Custom fonts.
            currentSubtitleStyle.toMpvProperties(
                platformDefaultFont = ANDROID_DEFAULT_SUBTITLE_FONT,
                resolveFontFamily = { resolveAndroidSubtitleFont(it, allowDiskScan = false) },
            ).forEach { (key, value) ->
                mpv.setOptionString(key, value)
            }
        }
        mpv.setOptionString("network-timeout", "30")
        // 仅向 JNI 与 logcat 输出警告及错误，阻断 C 层每秒上千条 verbose 字符串跨界回调拖慢主线程与 GC
        mpv.setOptionString("msg-level", "all=warn")
        // 代理背后的 SDK reader 已经预读 32 MiB，mpv 这层不必再囤太多
        mpv.setOptionString("cache", "yes")
        if (preview) {
            // 打开时少探测，尽量只读预取好的那几秒开头。FFmpeg 默认往后探到 5 MB，低码率的片段五秒不到两 MB，
            // 一探就读到冷的那截：冷门视频的 CDN 边缘没缓存，一段取好了开头，装进播放器却等了 10.9 秒（2026-09-28）
            mpv.setOptionString("demuxer-lavf-probesize", "$PREVIEW_PROBE_BYTES")
            mpv.setOptionString("demuxer-lavf-analyzeduration", "$PREVIEW_ANALYZE_SECONDS")
            mpv.setOptionString("sid", "no")
            if (keyframeStart) mpv.setOptionString("hr-seek", "no")
            // 字节上限对低码率的流不够：720P 转码约 120 KB/s，8 MiB 是一分多钟。预渲染的播放器暂停着
            // 也会读满它，把下一段的预取挤慢，所以再按时长卡一道
            mpv.setOptionString("cache-secs", "8")
            mpv.setOptionString("demuxer-max-bytes", "${8 * MIB}")
            mpv.setOptionString("demuxer-max-back-bytes", "${4 * MIB}")
        } else {
            mpv.setOptionString("demuxer-max-bytes", "${48 * MIB}")
            mpv.setOptionString("demuxer-max-back-bytes", "${16 * MIB}")
        }
        mpv.addObserver(this)
        mpv.addLogObserver(this)
        mpv.init()
    }

    /**
     * 属性订阅推迟到第一次 open，不放在构造函数里。
     *
     * 后端通常在 remember 里构造，此时处于组合的快照中，下面这些 Compose state 是在这个尚未提交的
     * 快照里创建的。订阅一注册，mpv 线程马上回报初始值（pause=false），写进的是全局快照；
     * 等组合快照提交，它那份新建时的初值更新，把 mpv 写的值盖掉。pause 的初始值只报这一次，
     * isPlaying 于是一直是 false，播放键点下去调的是 play()，看起来就是暂停不了。
     * open 在协程里调用，那时组合早已提交。
     */
    private fun observePropertiesOnce() {
        if (observing) return
        observing = true
        onMpv {
            mpv.observeProperty("time-pos", MpvFormat.MPV_FORMAT_DOUBLE)
            mpv.observeProperty("duration", MpvFormat.MPV_FORMAT_DOUBLE)
            mpv.observeProperty("demuxer-cache-time", MpvFormat.MPV_FORMAT_DOUBLE)
            mpv.observeProperty("demuxer-cache-duration", MpvFormat.MPV_FORMAT_DOUBLE)
            mpv.observeProperty("pause", MpvFormat.MPV_FORMAT_FLAG)
            mpv.observeProperty("paused-for-cache", MpvFormat.MPV_FORMAT_FLAG)
            mpv.observeProperty("eof-reached", MpvFormat.MPV_FORMAT_FLAG)
            mpv.observeProperty("speed", MpvFormat.MPV_FORMAT_DOUBLE)
            mpv.observeProperty("volume", MpvFormat.MPV_FORMAT_DOUBLE)
            mpv.observeProperty("video-params/aspect", MpvFormat.MPV_FORMAT_DOUBLE)
            mpv.observeProperty("video-params/rotate", MpvFormat.MPV_FORMAT_INT64)
            // 轨道增减（含 sub-add）改 count，切换改 aid、sid；任何一个变了都整份重读
            mpv.observeProperty("track-list/count", MpvFormat.MPV_FORMAT_INT64)
            mpv.observeProperty("aid", MpvFormat.MPV_FORMAT_STRING)
            mpv.observeProperty("sid", MpvFormat.MPV_FORMAT_STRING)
            mpv.observeProperty("hwdec-current", MpvFormat.MPV_FORMAT_STRING)
        }
    }

    override suspend fun open(
        target: PlaybackTarget,
        startMillis: Long,
        playWhenReady: Boolean,
        subtitles: List<ExternalSubtitle>,
    ) {
        if (released) return
        feedback.invalidate()
        fileLoaded = false
        // 新文件从原始画面开始；mpv 的 video-zoom / video-pan-* 是运行时设置，不随 loadfile 复位
        currentVideoZoom = VideoZoom.Reset
        updateVideoZoomed(false)
        // 上一部片可能还排着几何写入，先丢掉；open 末尾的复位会清掉 mpv 侧的实际值
        synchronized(geometryLock) { pendingGeometry = null }
        surfaceZoomTransform?.apply(VideoZoom.Reset)
        // 段落预览与信息流片段仅关闭字幕轨（sid=no，音轨仍保留），无需挂载外挂字幕
        pendingSubtitles = if (preview) emptyList() else subtitles
        val rawTargetLocator = when (target) {
            is PlaybackTarget.LocalFile -> target.path
            is PlaybackTarget.Url -> target.url
        }
        val targetHwdec = hwdecFallback.onOpen(rawTargetLocator)
        if (hardwareDecoding && hwdecFallback.proactiveReason != null) {
            PikoLog.i("Player", "Auto software decode enabled for legacy stream (reason=${hwdecFallback.proactiveReason})")
        }
        val uri = when (target) {
            is PlaybackTarget.LocalFile -> localUri(target.path) ?: run {
                isLoadingFile = false
                _events.tryEmit(PlaybackBackendEvent.Error("Failed to open local content URI descriptor"))
                return
            }
            is PlaybackTarget.Url -> target.url
        }
        lastLoadTarget = target
        lastLoadPlayWhenReady = playWhenReady
        lastLoadSubtitles = pendingSubtitles
        observePropertiesOnce()
        val start = String.format(Locale.US, "%.3f", startMillis.coerceAtLeast(0L) / 1000.0)
        stopping = false
        val isMpegTsTranscode = target is PlaybackTarget.Url && target.isMpegTsTranscode
        val slang = mpvSubtitleLanguages()
        val subCodepage = mpvSubtitleCodepage()
        val subDelaySec = currentSubtitleDelayMillis / 1000.0
        onMpv {
            mpv.setPropertyString("hwdec", targetHwdec)
            if (!preview) {
                mpv.setPropertyString("slang", slang)
                mpv.setPropertyString("sub-codepage", subCodepage)
                mpv.setPropertyDouble("sub-delay", subDelaySec)
                if (isMpegTsTranscode) {
                    mpv.setPropertyString("demuxer-lavf-probesize", "$MPEGTS_TRANSCODE_PROBE_BYTES")
                    mpv.setPropertyString("demuxer-lavf-analyzeduration", "$MPEGTS_TRANSCODE_ANALYZE_SECONDS")
                    transcodeProbeTightened = true
                } else if (transcodeProbeTightened) {
                    mpv.setPropertyString("demuxer-lavf-probesize", "$DEFAULT_LAVF_PROBE_BYTES")
                    mpv.setPropertyString("demuxer-lavf-analyzeduration", "0")
                    transcodeProbeTightened = false
                }
            }
            mpv.setPropertyBoolean("pause", !playWhenReady)
            // 直接复位而不是走 applyVideoGeometry：换片时可能还排着上一部片的几何写入，
            // 这里同时清掉比较基线，保证新文件第一帧就是原始画面
            lastWrittenGeometry = null
            mpv.setPropertyDouble("video-zoom", 0.0)
            mpv.setPropertyDouble("video-pan-x", 0.0)
            mpv.setPropertyDouble("video-pan-y", 0.0)
        }
        positionMillis = startMillis.coerceAtLeast(0L)
        durationMillis = 0L
        bufferedPositionMillis = 0L
        // mpv 0.38 起 loadfile 的第三个参数是插入位置，逐文件选项放在第四个；
        // hwdec 值含逗号（mediacodec,mediacodec-copy），已在上方经 setPropertyString 原样写入，
        // 避免放入 loadfile 逗号分隔选项串触发 mpv 选项解析报错。
        val command = arrayOf("loadfile", uri, "replace", "-1", "start=$start")
        if (surfaceAttached || headless || audioOnlyMode) {
            issueLoad(command)
        } else {
            // 没有 Surface 时 vo 初始化失败，mpv 会把视频轨整条关掉只放声音，得等画面挂上
            pendingLoad = command
            isLoadingFile = true
        }
    }

    /**
     * 纯音频文件或「听视频」模式不挂载 SurfaceView：显式关闭视频输出（`vid=no`、`vo=null`）并允许直接加载/切曲，
     * 待切回视频界面挂载 Surface 时再由 [attachSurface] 恢复视频输出。
     */
    fun setAudioOnlyMode(audioOnly: Boolean) {
        if (released || audioOnlyMode == audioOnly) return
        audioOnlyMode = audioOnly
        if (audioOnly && !surfaceAttached) {
            videoOutputDisabled = true
            onMpv {
                mpv.setPropertyString("vid", "no")
                mpv.setPropertyString("vo", "null")
                mpv.setOptionString("force-window", "no")
            }
            pendingLoad?.let {
                pendingLoad = null
                issueLoad(it)
            }
        }
    }

    /**
     * SAF 目录里的文件是 content: URI，mpv 读不了。按 mpv-android 的做法由 ContentResolver
     * 打开描述符交给 mpv，fdclose:// 表示描述符归 mpv，播完由它关闭。打不开时返回 null。
     */
    private fun localUri(path: String): String? {
        if (!path.startsWith("content:")) return path
        val parsed = Uri.parse(path)
        val descriptor = runCatching { context.contentResolver.openFileDescriptor(parsed, "r") }
            .onFailure { e ->
                PikoLog.w("Player", "Failed to open local content URI descriptor (authority=${parsed.authority})", e)
            }
            .getOrElse { return null }
        if (descriptor == null) {
            PikoLog.w("Player", "ContentResolver returned null descriptor for local content URI (authority=${parsed.authority})")
            return null
        }
        return "fdclose://${descriptor.detachFd()}"
    }

    override fun stop() {
        if (released) return
        stopping = true
        feedback.invalidate()
        pendingLoad = null
        supersededLoads = issuedLoads
        onMpv { mpv.command(arrayOf("stop")) }
        isLoadingFile = false
    }

    override suspend fun beginStop() = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
        stop()
    }

    override val requiresAsyncStopDrain: Boolean get() = true

    private suspend fun <T> callOnMpv(block: () -> T?): Result<T?> {
        if (released) return Result.success(null)
        val done = CompletableDeferred<Result<T?>>()
        calls.execute {
            val result = if (destroyed) Result.success(null) else runCatching(block)
            done.complete(result)
        }
        return done.await()
    }

    override suspend fun stopAndAwaitIdle() {
        if (released) {
            destroyCompleted.await()
            return
        }
        feedback.invalidate()
        pendingLoad = null
        supersededLoads = issuedLoads
        isLoadingFile = false
        callOnMpv { mpv.command(arrayOf("stop")) }
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STOP_IDLE_TIMEOUT_MILLIS)
        while (true) {
            if (released) {
                destroyCompleted.await()
                return
            }
            val idleResult = callOnMpv { mpv.getPropertyString("idle-active") }
            if (destroyed) return
            val error = idleResult.exceptionOrNull()
            if (error != null) {
                PikoLog.w("Player", "Failed to query mpv idle-active while stopping", error)
                return
            }
            val idle = idleResult.getOrNull()
            if (idle == "yes") return
            if (idle == null) {
                if (!released && !destroyed) {
                    PikoLog.w("Player", "mpv idle-active returned null while stopping; aborting idle wait")
                }
                return
            }
            if (System.nanoTime() >= deadlineNanos) {
                PikoLog.w("Player", "Timed out waiting for mpv idle-active after ${STOP_IDLE_TIMEOUT_MILLIS}ms (last=$idle)")
                return
            }
            delay(15L)
        }
    }

    override fun play() {
        onMpv { mpv.setPropertyBoolean("pause", false) }
    }

    override fun pause() {
        onMpv { mpv.setPropertyBoolean("pause", true) }
    }

    override fun seekTo(positionMillis: Long) {
        if (released) return
        feedback.invalidate()
        isSeeking = true
        val seconds = String.format(Locale.US, "%.3f", positionMillis.coerceAtLeast(0L) / 1000.0)
        this.positionMillis = positionMillis.coerceAtLeast(0L)
        onMpv { mpv.command(arrayOf("seek", seconds, "absolute")) }
    }

    override fun setSpeed(speed: Float) {
        if (released) return
        val clamped = speed.coerceAtLeast(0.1f)
        targetSpeed = clamped
        currentSpeed = clamped
        val seq = speedWriteSeq.incrementAndGet()
        speedSettleDeadlineNanos = System.nanoTime() + SPEED_SETTLE_NANOS
        onMpv {
            mpv.setPropertyDouble("speed", clamped.toDouble())
            speedAppliedSeq = seq
            speedSettleDeadlineNanos = System.nanoTime() + SPEED_SETTLE_NANOS
        }
    }

    override fun setAspectRatio(mode: PlayerAspectRatio) {
        if (released) return
        if (mode != currentAspectRatio) {
            if (mode == PlayerAspectRatio.RegionCrop && currentCropRegion == null) {
                currentCropRegion = VideoCropRegion()
            }
            // 换画面比例时回到原始画面：不同比例的裁切基准不同，沿用旧缩放会看起来像凭空放大
            currentVideoZoom = VideoZoom.Reset
            updateVideoZoomed(false)
        }
        currentAspectRatio = mode
        applyVideoGeometry()
    }

    override fun setCropRegion(region: VideoCropRegion?) {
        if (released) return
        currentCropRegion = region
        if (region != null) {
            setAspectRatio(PlayerAspectRatio.RegionCrop)
            // 重新框选后内容矩形变了，旧的放大/平移可能已经越界
            reclampVideoZoom()
        } else if (currentAspectRatio == PlayerAspectRatio.RegionCrop) {
            setAspectRatio(PlayerAspectRatio.Fit)
        }
    }

    override fun setVideoZoom(zoom: VideoZoom) {
        if (released) return
        val clamped = zoom.clampedTo(currentContentRect())
        if (currentVideoZoom == clamped) return
        currentVideoZoom = clamped
        updateVideoZoomed(clamped.isZoomed)
        applyVideoGeometry()
    }

    private fun updateVideoZoomed(zoomed: Boolean) {
        if (videoZoomed != zoomed) videoZoomed = zoomed
    }

    fun attachZoomSurface(view: SurfaceView) {
        val transform = surfaceZoomTransform ?: return
        transform.attach(view)
        surfaceZoomReady = true
        applyVideoGeometry()
    }

    fun detachZoomSurface() {
        val transform = surfaceZoomTransform ?: return
        transform.detach()
        surfaceZoomReady = false
        applyVideoGeometry()
    }

    private fun currentContentRect(): VideoContentRect? {
        val rect = videoContentRect(
            aspectRatio = currentAspectRatio,
            videoAspect = videoAspect,
            viewportWidth = surfaceWidth.toFloat(),
            viewportHeight = surfaceHeight.toFloat(),
            cropRegion = currentCropRegion,
        ) ?: return null
        // SurfaceControl 变换的是裁切后的画面，Crop / RegionCrop 超出视口的部分已经不在缓冲区里
        return if (surfaceZoomReady) rect.clampedToViewport() else rect
    }

    /** 画面比例、旋转或裁剪区变化后，把旧的缩放与平移按新边界重新收敛。 */
    private fun reclampVideoZoom() {
        val clamped = currentVideoZoom.clampedTo(currentContentRect())
        if (clamped == currentVideoZoom) return
        currentVideoZoom = clamped
        updateVideoZoomed(clamped.isZoomed)
        applyVideoGeometry()
    }

    /**
     * 把画面比例模式与双指缩放一起换算成 mpv 的 `keepaspect` / `panscan` / `video-zoom` / `video-pan-*`。
     *
     * mpv 的 `video-pan-*` 以缩放后的画面尺寸为 1，而 [VideoZoom] 的平移量以视口为 1，
     * 因此按「画面基础比例 × 缩放倍数」换算。`Stretch` 下 mpv 不做缩放平移，直接回到原始画面。
     *
     * 手势每帧都会调用这里：只把最新几何留在待写槽位，mpv 线程来不及消费的中间帧直接覆盖，
     * 不会在调用队列里堆出几十帧延迟。
     */
    private fun applyVideoGeometry() {
        if (released) return
        val mode = currentAspectRatio
        val region = if (mode == PlayerAspectRatio.RegionCrop) currentCropRegion else null
        val zoom = currentVideoZoom
        val content = currentContentRect()
        val baseZoom = region?.let(::regionZoom) ?: 0.0
        val basePanX = region?.let { (0.5f - it.centerX).toDouble() } ?: 0.0
        val basePanY = region?.let { (0.5f - it.centerY).toDouble() } ?: 0.0
        val userScale = if (mode == PlayerAspectRatio.Stretch) VideoZoom.MIN_SCALE else zoom.scale
        // 有 SurfaceControl 时用户缩放交给系统合成器，mpv 只负责画面比例与区域裁剪，避免两层缩放叠加
        val surfaceTransform = surfaceZoomTransform?.takeIf { surfaceZoomReady }
        val scale = if (surfaceTransform != null) VideoZoom.MIN_SCALE else userScale
        val scaledZoom = baseZoom + ln(scale.toDouble()) / ln(2.0)
        val panX = if (surfaceTransform == null && content != null && content.widthFraction > 0f) {
            basePanX + zoom.panX / (content.widthFraction * scale)
        } else {
            basePanX
        }
        val panY = if (surfaceTransform == null && content != null && content.heightFraction > 0f) {
            basePanY + zoom.panY / (content.heightFraction * scale)
        } else {
            basePanY
        }
        queueVideoGeometry(
            VideoGeometry(
                keepAspect = mode != PlayerAspectRatio.Stretch,
                panscan = if (mode == PlayerAspectRatio.Crop) 1.0 else 0.0,
                zoom = scaledZoom,
                panX = panX,
                panY = panY,
            ),
        )
        surfaceZoomTransform?.apply(
            if (surfaceTransform != null && mode != PlayerAspectRatio.Stretch) {
                VideoZoom(scale = userScale, panX = zoom.panX, panY = zoom.panY)
            } else {
                VideoZoom.Reset
            },
        )
    }

    private fun queueVideoGeometry(geometry: VideoGeometry) {
        synchronized(geometryLock) {
            pendingGeometry = geometry
            if (geometryQueued) return
            geometryQueued = true
        }
        onMpv {
            val latest = synchronized(geometryLock) {
                val next = pendingGeometry
                pendingGeometry = null
                geometryQueued = false
                next
            } ?: return@onMpv
            writeVideoGeometry(latest)
        }
    }

    private fun writeVideoGeometry(geometry: VideoGeometry) {
        val previous = lastWrittenGeometry
        lastWrittenGeometry = geometry
        if (previous == null || previous.keepAspect != geometry.keepAspect) {
            mpv.setPropertyString("keepaspect", if (geometry.keepAspect) "yes" else "no")
        }
        if (previous == null || previous.panscan != geometry.panscan) {
            mpv.setPropertyDouble("panscan", geometry.panscan)
        }
        if (previous == null || previous.zoom != geometry.zoom) {
            mpv.setPropertyDouble("video-zoom", geometry.zoom)
        }
        if (previous == null || previous.panX != geometry.panX) {
            mpv.setPropertyDouble("video-pan-x", geometry.panX)
        }
        if (previous == null || previous.panY != geometry.panY) {
            mpv.setPropertyDouble("video-pan-y", geometry.panY)
        }
    }

    private data class VideoGeometry(
        val keepAspect: Boolean,
        val panscan: Double,
        val zoom: Double,
        val panX: Double,
        val panY: Double,
    )

    private fun regionZoom(region: VideoCropRegion): Double {
        val vAspect = videoAspect?.takeIf { it.isFinite() && it > 0f } ?: (16f / 9f)
        val cAspect = region.safeContainerAspect.takeIf { it > 0f } ?: vAspect
        val fitW = if (cAspect > vAspect) vAspect / cAspect else 1f
        val fitH = if (cAspect > vAspect) 1f else cAspect / vAspect
        val scale = maxOf(1f / (fitW * region.width), 1f / (fitH * region.height))
        return ln(scale.toDouble()) / ln(2.0)
    }

    override fun setVolume(volume: Float) {
        onMpv { mpv.setPropertyDouble("volume", volume.coerceIn(0f, 1f) * 100.0) }
    }

    /** 见 PreviewBackend.setBufferAhead。mpv 的缓存选项改了下一轮读即生效，不必重开文件。 */
    fun setBufferAhead(seconds: Int) {
        onMpv { mpv.setPropertyString("cache-secs", "$seconds") }
    }

    fun bufferReport(): String? =
        if (released) null else "cache-secs=${mpv.getPropertyString("cache-secs")}, cached=${mpv.getPropertyString("demuxer-cache-duration")}s"

    override fun selectAudioTrack(id: String) {
        onMpv { mpv.setPropertyString("aid", id) }
    }

    override fun selectSubtitleTrack(id: String?) {
        onMpv { mpv.setPropertyString("sid", id ?: "no") }
    }

    override val canAddSubtitle: Boolean get() = !preview

    override fun addSubtitle(subtitle: ExternalSubtitle) {
        if (released || preview) return
        // 文件还没加载好时 sub-add 会挂到上一个文件上或直接失败，排进 FILE_LOADED 时的那一批
        if (!fileLoaded) {
            pendingSubtitles = pendingSubtitles + subtitle
            return
        }
        lastLoadSubtitles = lastLoadSubtitles + subtitle
        onMpv { mpv.command(mpvSubtitleSelectCommand(subtitle)) }
    }

    override fun removeSubtitle(id: String) {
        if (released || preview || !fileLoaded) return
        val removedTrack = subtitleTracks.firstOrNull { it.id == id }
        val removedFilename = removedTrack?.externalFilename
        if (removedFilename != null) {
            lastLoadSubtitles = lastLoadSubtitles.filterNot { it.url == removedFilename }
        }
        onMpv { mpv.command(arrayOf("sub-remove", id)) }
    }

    override val supportsSubtitleStyle: Boolean get() = !preview

    override fun setSubtitleStyle(style: SubtitleStylePrefs) {
        if (released || preview) return
        val sanitized = style.sanitize()
        currentSubtitleStyle = sanitized
        onMpv {
            syncImportedFontsDir()
            sanitized.toMpvProperties(
                platformDefaultFont = ANDROID_DEFAULT_SUBTITLE_FONT,
                resolveFontFamily = { resolveAndroidSubtitleFont(it, allowDiskScan = true) },
            ).forEach { (key, value) ->
                runCatching { mpv.setPropertyString(key, value) }
            }
        }
    }

    private fun syncImportedFontsDir() {
        val store = AndroidSubtitleFonts.importedStore(appContext)
        val version = store.version
        if (version == appliedImportedFontsVersion) return
        val importedFonts = store.listFonts()
        val updatedVersion = store.version
        if (importedFonts.isNotEmpty()) {
            if (appliedImportedFontsVersion >= 0L) {
                runCatching { mpv.setPropertyString("sub-fonts-dir", "") }
            }
            runCatching { mpv.setPropertyString("sub-fonts-dir", store.dir.absolutePath) }
        } else if (appliedImportedFontsVersion >= 0L) {
            runCatching { mpv.setPropertyString("sub-fonts-dir", "") }
        }
        appliedImportedFontsVersion = updatedVersion
    }

    override val supportsSubtitleDelay: Boolean get() = !preview

    override fun setSubtitleDelay(delayMillis: Long) {
        if (released || preview) return
        val clamped = clampSubtitleDelayMillis(delayMillis)
        currentSubtitleDelayMillis = clamped
        onMpv { mpv.setPropertyDouble("sub-delay", clamped / 1000.0) }
    }

    private fun resolveAndroidSubtitleFont(style: SubtitleStylePrefs, allowDiskScan: Boolean): String = when (style.fontPreset) {
        SubtitleFontPreset.Default -> ANDROID_DEFAULT_SUBTITLE_FONT
        SubtitleFontPreset.Serif -> "serif"
        SubtitleFontPreset.Monospace -> "monospace"
        SubtitleFontPreset.Custom -> style.customFontFamily?.let { requested ->
            (if (allowDiskScan) AndroidSubtitleFonts.importedStore(appContext).findFamily(requested) else null)
                ?: (if (allowDiskScan) AndroidSubtitleFonts.findInstalledFamily(requested) else AndroidSubtitleFonts.findCachedFamily(requested))
        } ?: ANDROID_DEFAULT_SUBTITLE_FONT
    }

    override val supportsRotation: Boolean = true

    // video-rotate 会加进 video-params/rotate，画面比例经那里的观察自动换过来，这里不必另算
    override fun setRotation(degrees: Int) {
        onMpv { mpv.setPropertyString("video-rotate", "$degrees") }
    }

    private fun refreshTracks() {
        if (released) return
        val snapshot = readMpvTracks { mpv.getPropertyString(it) }
        audioTracks = snapshot.audio
        subtitleTracks = snapshot.subtitles
        selectedAudioTrackId = snapshot.selectedAudioId
        selectedSubtitleTrackId = snapshot.selectedSubtitleId
    }

    private fun attachPendingSubtitles() {
        val subtitles = pendingSubtitles
        pendingSubtitles = emptyList()
        if (subtitles.isEmpty() || released) return
        val hasSelected = readMpvTracks { mpv.getPropertyString(it) }.selectedSubtitleId != null
        mpvSubtitleAddCommands(subtitles, hasSelected).forEach { mpv.command(it) }
    }

    fun attachSurface(surface: Surface, initialWidth: Int = 0, initialHeight: Int = 0) {
        if (released) return
        attachedSurface = surface
        if (initialWidth > 0 && initialHeight > 0) {
            surfaceWidth = initialWidth
            surfaceHeight = initialHeight
        }
        val restoreVideoOutput = videoOutputDisabled
        surfaceAttached = true
        videoOutputDisabled = false
        surfaceGeneration += 1
        onMpv {
            mpv.attachSurface(surface)
            if (initialWidth > 0 && initialHeight > 0) {
                mpv.setPropertyString("android-surface-size", "${initialWidth}x$initialHeight")
            }
            mpv.setOptionString("force-window", "yes")
            if (restoreVideoOutput && !headless) {
                mpv.setPropertyString("vo", VIDEO_OUTPUT)
                mpv.setPropertyString("hwdec", hwdecFallback.effectiveHwdec())
                val targetVid = vidBeforeDetach.ifBlank { "auto" }
                mpv.setPropertyString("vid", targetVid)
                needsPausedRedrawOnResize = true
            }
        }
        pendingLoad?.let {
            pendingLoad = null
            issueLoad(it)
        }
    }

    fun setSurfaceSize(width: Int, height: Int) {
        if (released || !surfaceAttached) return
        val resized = width != surfaceWidth || height != surfaceHeight
        surfaceWidth = width
        surfaceHeight = height
        onMpv {
            mpv.setPropertyString("android-surface-size", "${width}x$height")
            if (needsPausedRedrawOnResize) {
                needsPausedRedrawOnResize = false
                // 切后台时 ON_STOP 会把播放器暂停，新建的 Surface 尚未收到任何渲染帧；尺寸设好后主动原位重绘一帧，消除切回黑屏
                if (fileLoaded && mpv.getPropertyBoolean("pause") == true) {
                    mpv.command(arrayOf("seek", "0", "relative+exact"))
                }
            }
        }
        // 视口比例变了，平移上限与 mpv 的平移单位一起变，按新尺寸重新钳制并下发
        if (resized && currentVideoZoom.isZoomed) {
            currentVideoZoom = currentVideoZoom.clampedTo(currentContentRect())
            applyVideoGeometry()
        }
    }

    /** 在 [setSurfaceSize] 之后调用：等 mpv 按新尺寸交出一帧，再在主线程调用 [onShown]。见 [SurfaceRedrawGate]。 */
    fun awaitFrameAtNewSize(onShown: () -> Unit) {
        if (released || !surfaceAttached || !fileLoaded) {
            onShown()
            return
        }
        redrawGate.await(onShown)
    }

    // 排在 setSurfaceSize 投递的设置之后：执行到这里时 vo 已经换成新尺寸，起点从这里取。
    // 重设时状态没变就不动，免得慢帧率的片子永远数不满，或暂停时 seek 未完又发一次
    private fun armRedrawGate(waiter: SurfaceRedrawGate.Waiter): Unit = onMpv {
        if (!fileLoaded) {
            redrawGate.releaseAll()
            return@onMpv
        }
        val paused = mpv.getPropertyBoolean("pause") == true
        if (paused && !waiter.awaitingRestart) {
            waiter.awaitRestart()
            mpv.command(arrayOf("script-message", REDRAW_MARKER))
            mpv.command(arrayOf("seek", "0", "relative+exact"))
        } else if (!paused && !waiter.awaitingFrames) {
            waiter.awaitFrames(mpv.getPropertyDouble("time-pos"), voDropCount())
        }
    }

    // 属性在没有视频输出时不可用，当作没有丢帧
    private fun voDropCount(): Long = runCatching { mpv.getPropertyInt("frame-drop-count") }.getOrNull()?.toLong() ?: 0L

    /**
     * 让 mpv 放开画面。[afterDetached] 为 null 时等它做完才返回：SurfaceView 的销毁回调一返回画面就没了，
     * vo 还握着它就会崩。给了 [afterDetached] 就在 mpv 线程上放手之后调它，这里立即返回：
     * TextureView 可以先不释放，由调用方在回调里释放。
     */
    fun detachSurface(surface: Surface, afterDetached: (() -> Unit)? = null) {
        // 转屏或预览复用时，新 Surface 可能先挂上，旧视图随后才销毁。旧回调不能解绑新画面。
        if (attachedSurface !== surface) {
            if (afterDetached != null) calls.execute { afterDetached() }
            return
        }
        attachedSurface = null
        redrawGate.releaseAll()
        if (!surfaceAttached) {
            afterDetached?.invoke()
            return
        }
        surfaceAttached = false
        videoOutputDisabled = true
        val detach = Runnable {
            if (!destroyed) {
                needsPausedRedrawOnResize = false
                val currentVid = mpv.getPropertyString("vid")?.takeIf { it.isNotBlank() && it != "no" }
                if (currentVid != null) {
                    vidBeforeDetach = currentVid
                }
                // 先关闭视频轨让 MediaCodec 在 Surface 释放前干净停机，避免 Both surface and native_window are NULL 导致解码器卡死黑屏
                mpv.setPropertyString("vid", "no")
                mpv.setPropertyString("vo", "null")
                mpv.setOptionString("force-window", "no")
                mpv.detachSurface()
            }
            afterDetached?.invoke()
        }
        if (afterDetached == null) calls.submit(detach).get() else calls.execute(detach)
    }

    /**
     * mpv 的写调用都在这条线程上按投递的先后执行，界面线程投递了就走。mpv 的属性读写要拿内核的锁，
     * 那个播放器正忙（开文件、拆建视频输出）时要等：手机上信息流快翻时，一次挂上或摘下画面在主线程上等
     * 80 到 300 毫秒，开文件、播放、改缓冲各几十毫秒，一翻页界面线程就被堵三四百毫秒（2026-09-28）。
     * 空闲一会儿线程自己退出，不必随播放器关掉。
     */
    private val calls = ThreadPoolExecutor(0, 1, CALL_THREAD_IDLE_SECONDS, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread(task, "mpv-calls").apply { isDaemon = true }
    }

    // 只在 mpv 线程上读写：销毁之后排着的调用不再碰 mpv
    private var destroyed = false

    private fun onMpv(block: () -> Unit) {
        if (released) return
        calls.execute { if (!destroyed) block() }
    }

    /**
     * 销毁 mpv。mpv_terminate_destroy 会等播放线程退出，读网络时可能要一会儿，
     * 所以放到后台线程，不堵主线程。
     */
    fun release() {
        redrawGate.releaseAll()
        if (released) return
        released = true
        surfaceZoomTransform?.detach()
        surfaceZoomReady = false
        mpv.removeObserver(this)
        mpv.removeLogObserver(this)
        // 排在已投递的调用之后：它们还要用这个句柄
        calls.execute {
            try {
                destroyed = true
                mpv.destroy()
            } finally {
                destroyCompleted.complete(Unit)
            }
        }
    }

    /** 直接读 mpv 属性。播放冒烟用它确认解码出的画面尺寸、音轨与当前 vo。 */
    fun readStringProperty(name: String): String? = if (released) null else mpv.getPropertyString(name)

    fun readIntProperty(name: String): Int? = if (released) null else mpv.getPropertyInt(name)

    // 属性在当前文件上不存在时（例如没有音轨）当作读不到，不让面板因一项读失败整个出错
    override fun mpvProperty(name: String): String? = runCatching { readStringProperty(name) }.getOrNull()

    private fun issueLoad(command: Array<String>) {
        supersededLoads = issuedLoads
        issuedLoads += 1
        readySent = false
        lastErrorLog = null
        synchronized(recentMpvLines) { recentMpvLines.clear() }
        isLoadingFile = true
        val hasSurfaceNow = surfaceAttached || headless
        onMpv {
            vidBeforeDetach = "auto"
            needsPausedRedrawOnResize = false
            if (hasSurfaceNow && !videoOutputDisabled) {
                val curVid = mpv.getPropertyString("vid")
                if (curVid == "no") mpv.setPropertyString("vid", "auto")
            } else if (!hasSurfaceNow) {
                mpv.setPropertyString("vid", "no")
                mpv.setPropertyString("vo", "null")
                mpv.setOptionString("force-window", "no")
            }
            mpv.command(command)
        }
    }

    override fun eventProperty(property: String) {
        // 属性暂不可用（空闲、换片途中）
        when (property) {
            "demuxer-cache-duration" -> feedback.sample(playbackGeneration, null, speed)
            "duration" -> durationMillis = 0L
            "demuxer-cache-time" -> bufferedPositionMillis = 0L
            "video-params/aspect" -> {
                rawAspect = null
                videoAspect = null
            }
        }
    }

    override fun eventProperty(property: String, value: Long) {
        when (property) {
            "video-params/rotate" -> {
                rotateDegrees = value
                updateVideoAspect()
            }
            "track-list/count" -> refreshTracks()
        }
    }

    override fun eventProperty(property: String, value: Double) {
        when (property) {
            "time-pos" -> {
                redrawGate.positionChanged(value)
                val millis = (value * 1000).toLong().coerceAtLeast(0L)
                // time-pos 每帧都报，控件只需要四分之一秒的精度，省掉多余的重组
                if (abs(millis - positionMillis) >= POSITION_GRANULARITY_MILLIS) positionMillis = millis
            }

            "demuxer-cache-duration" -> feedback.sample(playbackGeneration, value, speed)
            "duration" -> durationMillis = (value * 1000).toLong().coerceAtLeast(0L)
            "demuxer-cache-time" -> {
                val millis = (value * 1000).toLong().coerceAtLeast(0L)
                if (millis == 0L || abs(millis - bufferedPositionMillis) >= POSITION_GRANULARITY_MILLIS) {
                    bufferedPositionMillis = millis
                }
            }
            "speed" -> {
                val observed = value.toFloat()
                val stillPending = speedAppliedSeq < speedWriteSeq.get()
                val inSettleWindow = System.nanoTime() < speedSettleDeadlineNanos
                if ((!stillPending && !inSettleWindow) || abs(observed - targetSpeed) <= 0.005f) {
                    currentSpeed = observed
                }
            }
            "volume" -> currentVolume = (value / 100).toFloat().coerceIn(0f, 1f)
            "video-params/aspect" -> {
                rawAspect = value
                updateVideoAspect()
            }
        }
    }

    override fun eventProperty(property: String, value: Boolean) {
        when (property) {
            "pause" -> isPlaying = !value
            "paused-for-cache" -> isPausedForCache = value
            "eof-reached" -> if (value) _events.tryEmit(PlaybackBackendEvent.Ended)
        }
    }

    override fun eventProperty(property: String, value: String) {
        if (property == "aid" || property == "sid") refreshTracks()
        else if (property == "hwdec-current" && fileLoaded) logDecoderState("hwdec-change")
    }

    private fun logDecoderState(trigger: String) {
        if (released || destroyed) return
        val hwdec = mpv.getPropertyString("hwdec-current").orEmpty().ifEmpty { "no" }
        val vo = mpv.getPropertyString("current-vo").orEmpty()
        val codec = mpv.getPropertyString("video-codec").orEmpty()
        val w = runCatching { mpv.getPropertyInt("video-params/w") }.getOrNull() ?: 0
        val h = runCatching { mpv.getPropertyInt("video-params/h") }.getOrNull() ?: 0
        val key = "$issuedLoads|$surfaceGeneration|$hwdec|$vo|$codec|${w}x$h"
        if (key == lastLoggedDecoderKey) return
        lastLoggedDecoderKey = key
        if (!loggedAudioOutput) {
            loggedAudioOutput = true
            PikoLog.d("Player", "mpv audio output: ${mpv.getPropertyString("current-ao").orEmpty().ifEmpty { "none" }}, hwdec: $hwdec")
        }
        val summary = "mpv decoder state (preview=$preview, load=#$issuedLoads, surface=#$surfaceGeneration, trigger=$trigger): " +
            "codec=${codec.ifEmpty { "unknown" }}, ${w}x$h, vo=${vo.ifEmpty { "none" }}, hwdec=$hwdec, dumb=${if (gpuCompatMode) "yes" else "no"}"
        if (hardwareDecoding && !hwdecFallback.forcedSoftwareForCurrentFile && !headless && (hwdec == "no" || hwdec == "none") && codec.isNotEmpty()) {
            PikoLog.w("Player", summary)
        } else {
            PikoLog.d("Player", summary)
        }
    }

    override fun event(eventId: Int) {
        redrawGate.eventReceived(eventId)
        when (eventId) {
            MpvEvent.MPV_EVENT_START_FILE -> isLoadingFile = true
            MpvEvent.MPV_EVENT_FILE_LOADED -> {
                fileLoaded = true
                hwdecFallback.onFileLoaded()
                val codec = runCatching { mpv.getPropertyString("video-codec") }.getOrNull()
                val activeHwdec = runCatching { mpv.getPropertyString("hwdec-current") }.getOrNull()
                if (hwdecFallback.shouldSwitchToSoftwareOnCodecLoaded(codec, activeHwdec)) {
                    PikoLog.i("Player", "Auto-switching legacy codec (${codec ?: "unknown"}) from $activeHwdec to software decode (hwdec=no)")
                    onMpv { mpv.setPropertyString("hwdec", "no") }
                }
                attachPendingSubtitles()
            }
            MpvEvent.MPV_EVENT_SEEK -> isSeeking = true
            MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                hwdecFallback.onPlaybackReady()
                feedback.restarted(playbackGeneration)
                feedback.sample(playbackGeneration, mpv.getPropertyDouble("demuxer-cache-duration"), speed)
                isLoadingFile = false
                isSeeking = false
                if (!readySent) {
                    readySent = true
                    _events.tryEmit(PlaybackBackendEvent.Ready)
                }
                if (fileLoaded) logDecoderState("restart")
            }

            MpvEvent.MPV_EVENT_END_FILE -> {
                receivedEnds += 1
                if (receivedEnds > supersededLoads) {
                    val retryTarget = lastLoadTarget
                    if (!stopping && !released && retryTarget != null &&
                        hwdecFallback.shouldRetryWithSoftwareOnEndFileError(headless = headless, audioOnly = audioOnlyMode)
                    ) {
                        // SAF content:// 本地文件必须通过 ContentResolver 重新打开全新 detached FD，严禁复用已由 fdclose:// 关闭的旧 FD
                        val retryUri = when (retryTarget) {
                            is PlaybackTarget.LocalFile -> localUri(retryTarget.path)
                            is PlaybackTarget.Url -> retryTarget.url
                        }
                        if (retryUri != null) {
                            val resumeSeconds = String.format(Locale.US, "%.3f", positionMillis.coerceAtLeast(0L) / 1000.0)
                            PikoLog.w(
                                "Player",
                                "Hardware decode failed; retrying stream with software decode (hwdec=no, start=${resumeSeconds}s, detail=${lastErrorLog ?: "none"})",
                            )
                            pendingSubtitles = if (preview) emptyList() else lastLoadSubtitles
                            onMpv {
                                mpv.setPropertyString("hwdec", "no")
                                mpv.setPropertyBoolean("pause", !lastLoadPlayWhenReady)
                            }
                            issueLoad(arrayOf("loadfile", retryUri, "replace", "-1", "start=$resumeSeconds"))
                            return
                        }
                    }
                    isLoadingFile = false
                    isSeeking = false
                    _events.tryEmit(PlaybackBackendEvent.Error(lastErrorLog))
                }
            }
        }
    }

    override fun logMessage(prefix: String, level: Int, text: String) {
        if ((stopping || released) && prefix.startsWith("ffmpeg")) return
        hwdecFallback.onLogMessage(prefix, level <= MPV_LOG_LEVEL_WARN, text)
        // 回调里是 v 级别的全量日志，只留错误作为失败原因
        if (level <= MPV_LOG_LEVEL_ERROR) lastErrorLog = "$prefix: ${text.trim()}"
        // 警告以上进应用日志。坏流会逐包刷同几句，最近记过的不再记，免得挤掉日志里别的内容。
        // 只比上一句不够：从切片开头解到第一个关键帧前，HEVC 解码器每个包交替报「PPS id out of range」
        // 与「Skipping invalid undecodable NALU」，一段就是几百行
        if (level <= MPV_LOG_LEVEL_WARN) {
            val trimmed = text.trim()
            val line = "$prefix: $trimmed"
            val dedupKey = if (prefix.startsWith("ffmpeg")) {
                "$prefix: ${FFMPEG_NUMBER_PATTERN.replace(trimmed, "#")}"
            } else {
                line
            }
            val shouldLog = synchronized(recentMpvLines) {
                val added = recentMpvLines.add(dedupKey)
                if (added && recentMpvLines.size > RECENT_MPV_LINES) {
                    recentMpvLines.remove(recentMpvLines.first())
                }
                added
            }
            if (shouldLog) {
                PikoLog.log(if (level <= MPV_LOG_LEVEL_ERROR) LogLevel.ERROR else LogLevel.WARN, "Mpv", line, null)
            }
        }
    }

    // mpv 日志线程与切集线程均会访问，经 synchronized(recentMpvLines) 串行化；换片时清空，避免前一部视频的重复报错压掉后一部视频的首条报错
    private val recentMpvLines = LinkedHashSet<String>()

    private fun updateVideoAspect() {
        val aspect = rawAspect?.takeIf { it > 0.0 } ?: return
        videoAspect = if (rotateDegrees % 180L == 0L) aspect.toFloat() else (1.0 / aspect).toFloat()
        // 画面宽高比变了，裁切基准与平移换算都要跟着重算；旧的放大/平移按新边界重新收敛
        val clamped = currentVideoZoom.clampedTo(currentContentRect())
        if (clamped != currentVideoZoom) {
            currentVideoZoom = clamped
            updateVideoZoomed(clamped.isZoomed)
        }
        applyVideoGeometry()
    }

    private companion object {
        const val VIDEO_OUTPUT = "gpu"

        // SurfaceRedrawGate 的顺序标记。事件只带编号不带内容，没有加载脚本，收到的 client-message 只会是它
        const val REDRAW_MARKER = "piko-redraw"

        const val MIB = 1024 * 1024
        const val CALL_THREAD_IDLE_SECONDS = 5L
        const val STOP_IDLE_TIMEOUT_MILLIS = 2_000L
        const val PREVIEW_PROBE_BYTES = 1024 * 1024
        const val PREVIEW_ANALYZE_SECONDS = 1
        const val DEFAULT_LAVF_PROBE_BYTES = 5_000_000
        // 1080P HEVC MPEG-TS 转码流单个 GOP 常为 2–5 秒；512 KiB / 1s 过紧会导致 avformat_find_stream_info
        // 漏采 VPS/SPS/PPS 与首个 IDR，引发中途拖动 seek 反复报错 PPS id out of range 并停顿 7s+。
        // 放宽至 2 MiB / 3s（仍较 FFmpeg 默认 5 MiB / 5s 削减 60%），同时不影响原画 MKV/MP4 起播。
        const val MPEGTS_TRANSCODE_PROBE_BYTES = 2 * MIB
        const val MPEGTS_TRANSCODE_ANALYZE_SECONDS = 3
        const val ANDROID_DEFAULT_SUBTITLE_FONT = "sans-serif"
        const val POSITION_GRANULARITY_MILLIS = 250L
        val FFMPEG_NUMBER_PATTERN = Regex("-?[0-9]+")

        // mpv_log_level 的 MPV_LOG_LEVEL_ERROR。1.0.0 的构件没带 MpvLogLevel 常量类
        const val MPV_LOG_LEVEL_ERROR = 20
        const val MPV_LOG_LEVEL_WARN = 30

        // 够盖住一组交替刷的句子，又不至于把隔了很久再出现的同一个问题也吞掉
        const val RECENT_MPV_LINES = 16
        const val SPEED_SETTLE_NANOS = 400_000_000L
        val loggedDeviceRenderConfig = AtomicBoolean(false)
    }
}

/**
 * mpv 的配置目录。
 *
 * libass 用 fontconfig 找字体，而预编译包里 fontconfig 的默认配置路径指向构建机，
 * 在设备上不存在，结果是一个字体也找不到、字幕整片空白。mpv 会把 config-dir 下的
 * fonts.conf 交给 libass，这里写一份指向系统字体目录的配置，中文靠系统自带的
 * Noto Sans CJK 覆盖，不必在 APK 里再塞一套几十 MB 的字体。
 */
internal object MpvConfig {
    @Volatile
    private var preparedDir: File? = null

    fun prepare(context: Context): File {
        preparedDir?.let { return it }
        return synchronized(this) {
            preparedDir?.let { return@synchronized it }
            val appContext = context.applicationContext ?: context
            val dir = File(appContext.filesDir, "mpv").apply { mkdirs() }
            val cacheDir = File(appContext.cacheDir, "fontconfig").apply { mkdirs() }
            val customFontsDir = AndroidSubtitleFonts.importedStore(appContext).dir.apply { mkdirs() }
            val fontsConf = File(dir, "fonts.conf")
            val content = fontsConfig(cacheDir, customFontsDir)
            if (!fontsConf.exists() || fontsConf.readText() != content) fontsConf.writeText(content)
            dir.also { preparedDir = it }
        }
    }

    private fun fontsConfig(cacheDir: File, customFontsDir: File) = """
        <?xml version="1.0"?>
        <!DOCTYPE fontconfig SYSTEM "fonts.dtd">
        <fontconfig>
          <dir>/system/fonts</dir>
          <dir>/product/fonts</dir>
          <dir>${customFontsDir.absolutePath}</dir>
          <cachedir>${cacheDir.absolutePath}</cachedir>
          <alias>
            <family>sans-serif</family>
            <prefer>
              <family>Roboto</family>
              <family>Noto Sans CJK SC</family>
              <family>Noto Sans CJK TC</family>
              <family>Noto Sans CJK JP</family>
              <family>Noto Sans CJK KR</family>
              <family>Noto Sans SC</family>
              <family>Noto Sans TC</family>
              <family>Droid Sans Fallback</family>
            </prefer>
          </alias>
          <alias>
            <family>serif</family>
            <prefer>
              <family>Noto Serif</family>
              <family>Noto Serif CJK SC</family>
              <family>Noto Serif CJK TC</family>
              <family>Noto Serif CJK JP</family>
              <family>Noto Serif CJK KR</family>
              <family>Noto Serif SC</family>
              <family>Noto Serif TC</family>
              <family>Droid Serif</family>
              <family>Noto Sans CJK SC</family>
              <family>Droid Sans Fallback</family>
            </prefer>
          </alias>
          <alias>
            <family>monospace</family>
            <prefer>
              <family>Droid Sans Mono</family>
              <family>Roboto Mono</family>
              <family>Noto Sans Mono CJK SC</family>
              <family>Noto Sans Mono CJK TC</family>
              <family>Cutive Mono</family>
              <family>Noto Sans CJK SC</family>
              <family>Droid Sans Fallback</family>
            </prefer>
          </alias>
        </fontconfig>
    """.trimIndent()
}
