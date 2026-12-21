package dev.piko.shared.media.player

import kotlinx.coroutines.flow.Flow

/**
 * 播放后端的最小接口：共用的 [PlayerScreenState] 只通过它控制播放器。
 *
 * Android 由 libmpv 适配层实现，Desktop 由 MediaMP 的 mpv 后端实现。控件与画面表面
 * 仍由各端自己接，这里只管取流策略需要的读数与命令。
 *
 * 读数属性要由 Compose 的 State 支撑，共用层和视图层直接读，读取粒度与重组范围才对得上。
 */
interface PlaybackBackend {
    val playbackGeneration: Long get() = 0L
    val bufferSnapshot: io.github.nihildigit.pikpak.PlaybackBufferSnapshot? get() = null
    val positionMillis: Long

    /** 后端还不知道时长时为 0。 */
    val durationMillis: Long

    /** 已缓冲区间的终点（绝对时间），不支持时为 0。 */
    val bufferedPositionMillis: Long

    /** 意图中的播放态，即 playWhenReady：缓冲中也算在播。 */
    val isPlaying: Boolean

    /** 在加载或缓冲，画面暂时不会前进。 */
    val isBuffering: Boolean

    val speed: Float

    /** 为 false 时控件隐藏倍速入口。 */
    val supportsSpeed: Boolean

    /** 当前画面比例模式，后端不支持时为 null。 */
    val aspectRatio: PlayerAspectRatio?

    /** 显示宽高比（已计入旋转），画面参数未知时为 null。 */
    val videoAspect: Float?

    /**
     * 播放器自身的软件音量，0 到 1，1 是原始响度（mpv 的 100）。不放大：超过 100 会削波。
     * 后端不支持时为 null。Android 的音量手势调的是系统媒体音量，不走这里；桌面没有那一路，只能调它。
     */
    val volume: Float?

    /** 一次性事件。错误与播放结束不能用状态表达：重连期间同一个错误会被反复读到。 */
    val events: Flow<PlaybackBackendEvent>

    /** 当前文件的音轨，含外挂的。换文件后清空，重新读到之前为空。 */
    val audioTracks: List<MediaTrack> get() = emptyList()

    /** 当前文件的字幕轨，内封与外挂都在里面。 */
    val subtitleTracks: List<MediaTrack> get() = emptyList()

    val selectedAudioTrackId: String? get() = null

    /** 为 null 表示字幕关闭。 */
    val selectedSubtitleTrackId: String? get() = null

    /**
     * [subtitles] 是随文件一起加载的外挂字幕，加载后出现在 [subtitleTracks] 里。
     * 选哪条由后端按语言偏好决定，调用方有偏好时在 Ready 之后再调 [selectSubtitleTrack]。
     */
    suspend fun open(
        target: PlaybackTarget,
        startMillis: Long,
        playWhenReady: Boolean = true,
        subtitles: List<ExternalSubtitle> = emptyList(),
    )

    fun selectAudioTrack(id: String) = Unit

    /** [id] 为 null 时关闭字幕。 */
    fun selectSubtitleTrack(id: String?) = Unit

    /** 为 false 时控件不给手动挂字幕的入口。 */
    val canAddSubtitle: Boolean get() = false

    /**
     * 给正在播的文件再挂一条外挂字幕并选中它。文件还没加载好时推迟到加载之后，
     * 与 [open] 带的那几条一样；换文件后不再保留，要留由调用方下次 open 时再带上。
     */
    fun addSubtitle(subtitle: ExternalSubtitle) = Unit

    /** 移除指定的外挂字幕轨（热替换防轨道堆积）；不支持的后端安全空实现。 */
    fun removeSubtitle(id: String) = Unit

    /** 是否支持实时自定义视频内嵌/外挂字幕外观（mpv 后端为 true，系统原生 AVPlayer 等为 false）。 */
    val supportsSubtitleStyle: Boolean get() = false

    /** 实时更新字幕外观（底色、字体、字号、纵向位置与 ASS 覆盖），播放期间即时生效。 */
    fun setSubtitleStyle(style: SubtitleStylePrefs) = Unit

    /** 是否支持实时调节字幕时间偏移。 */
    val supportsSubtitleDelay: Boolean get() = false

    /**
     * 设置字幕时间偏移（毫秒）。正值表示字幕延后显示，负值表示提前显示；0 表示原始同步。
     */
    fun setSubtitleDelay(delayMillis: Long) = Unit

    /** 为 false 时控件不给旋转入口。 */
    val supportsRotation: Boolean get() = false

    /**
     * 画面顺时针旋转 [degrees] 度（0、90、180、270），叠加在文件自带的旋转元数据之上，换文件后仍然生效。
     * [videoAspect] 随之按旋转后的画面更新。
     */
    fun setRotation(degrees: Int) = Unit

    /** 自定义画面裁剪选区（归一化坐标 0..1），仅在 [PlayerAspectRatio.RegionCrop] 下生效。 */
    val cropRegion: VideoCropRegion? get() = null
    fun setCropRegion(region: VideoCropRegion?) = Unit

    /** 为 false 时手势层不接受双指缩放，控件也不显示缩放还原入口。 */
    val supportsVideoZoom: Boolean get() = false

    /** 当前双指缩放状态，后端不支持时始终为原始画面。 */
    val videoZoom: VideoZoom get() = VideoZoom()

    /** 是否已偏离原始画面。界面只订阅这一个粗粒度状态，避免逐帧手势刷新整块控件。 */
    val isVideoZoomed: Boolean get() = false

    /**
     * 缩放是否作用在已经裁切过的画面上（Android 13+ 的 SurfaceControl 路径）。
     * 为 true 时 Crop / RegionCrop 的平移边界按 1×1 视口计算，避免把画面拖出屏幕露黑底。
     */
    val videoZoomUsesCroppedSurface: Boolean get() = false

    /** 应用双指缩放；缩放与平移按当前画面比例模式换算到后端。 */
    fun setVideoZoom(zoom: VideoZoom) = Unit

    /**
     * 读一个 mpv 属性的字符串值，播放详细信息面板用，见 readPlaybackStats。两端都是 libmpv，属性名通用；
     * 读不到（还没加载、后端不是 mpv、已释放）时为 null。
     */
    fun mpvProperty(name: String): String? = null

    fun stop()

    /** 在后端所属的主调度器上下达停止指令（早于撤回传输层阻塞读），可安全从后台清理协程调用。 */
    suspend fun beginStop() {
        stop()
    }

    /**
     * [stop] 是否在独立播放线程上异步卸载输入（如 libmpv）。
     * 为 true 时，非挂起的释放路径需在后台等待 [stopAndAwaitIdle] 排空后再关闭本机代理会话，
     * 防止 demuxer 尚未收到 stop 就读到代理断流并触发 1ms 后的重连 404。
     */
    val requiresAsyncStopDrain: Boolean get() = false

    /** 停止当前播放并等待后端释放正在读取的输入流。 */
    suspend fun stopAndAwaitIdle() {
        stop()
    }

    fun play()

    fun pause()

    fun seekTo(positionMillis: Long)

    fun setSpeed(speed: Float)

    fun setAspectRatio(mode: PlayerAspectRatio)

    fun setVolume(volume: Float)
}

/**
 * 一条音轨或字幕轨。[id] 是后端内部的编号，只在同一个文件内有效，换集后要按语言与标题重新找。
 * [title] 与 [language] 是容器里写的原文，可能为空，也可能是「jpn」这类代码；显示名见 [trackDisplayName]。
 */
data class MediaTrack(
    val id: String,
    val title: String?,
    val language: String?,
    val isExternal: Boolean = false,
    val externalFilename: String? = null,
    val codec: String? = null,
    val isImage: Boolean = false,
    val streamIndex: Int? = null,
)

/** 随视频一起加载的外挂字幕。[url] 是后端能直接读的地址，[title] 用来在列表里区分。 */
data class ExternalSubtitle(val url: String, val title: String, val language: String?)

sealed interface PlaybackTarget {
    /** 本机文件的绝对路径。 */
    data class LocalFile(val path: String) : PlaybackTarget

    /**
     * [isMpegTsTranscode] 为 true 时目标为服务端 MPEG-TS 转码流（仅单视频轨 + 单音轨，无内封字幕轨），
     * 完整播放器可收紧 lavf 探测预算以消除无索引 TS 的多 MiB 前置扫描。
     */
    data class Url(val url: String, val isMpegTsTranscode: Boolean = false) : PlaybackTarget
}

sealed interface PlaybackBackendEvent {
    /** 后端已恢复输出；不等同于屏幕已经呈现首帧。 */
    data object Ready : PlaybackBackendEvent

    data object Ended : PlaybackBackendEvent

    /** 当前文件被迫中止。[detail] 是后端给出的原因，可能是英文。 */
    data class Error(val detail: String?) : PlaybackBackendEvent
}

enum class PlayerAspectRatio { Fit, Crop, Stretch, RegionCrop }

/** 归一化（0f..1f）的画面区域选择框，用于区域裁剪铺满窗口。 */
data class VideoCropRegion(
    val left: Float = 0.1f,
    val top: Float = 0.1f,
    val right: Float = 0.9f,
    val bottom: Float = 0.9f,
    val containerAspect: Float = 0f,
) {
    private val safeLeft: Float get() = if (left.isFinite()) left.coerceIn(0f, 0.95f) else 0.1f
    private val safeTop: Float get() = if (top.isFinite()) top.coerceIn(0f, 0.95f) else 0.1f
    private val safeRight: Float get() = if (right.isFinite()) right.coerceIn(safeLeft + 0.05f, 1f) else 0.9f
    private val safeBottom: Float get() = if (bottom.isFinite()) bottom.coerceIn(safeTop + 0.05f, 1f) else 0.9f
    val safeContainerAspect: Float get() = if (containerAspect.isFinite() && containerAspect > 0f) containerAspect else 0f

    val width: Float get() = (safeRight - safeLeft).coerceIn(0.05f, 1f)
    val height: Float get() = (safeBottom - safeTop).coerceIn(0.05f, 1f)
    val centerX: Float get() = ((safeLeft + safeRight) * 0.5f).coerceIn(0f, 1f)
    val centerY: Float get() = ((safeTop + safeBottom) * 0.5f).coerceIn(0f, 1f)
}

const val SUBTITLE_DELAY_MIN_MILLIS: Long = -600_000L
const val SUBTITLE_DELAY_MAX_MILLIS: Long = 600_000L

fun clampSubtitleDelayMillis(delayMillis: Long): Long =
    delayMillis.coerceIn(SUBTITLE_DELAY_MIN_MILLIS, SUBTITLE_DELAY_MAX_MILLIS)

fun formatMpvSubtitleDelaySeconds(delayMillis: Long): String {
    val clamped = clampSubtitleDelayMillis(delayMillis)
    if (clamped == 0L) return "0"
    val sign = if (clamped < 0L) "-" else ""
    val absMs = kotlin.math.abs(clamped)
    val sec = absMs / 1000L
    val ms = (absMs % 1000L).toString().padStart(3, '0')
    return "$sign$sec.$ms"
}

fun formatSubtitleDelayDisplay(delayMillis: Long): String {
    val clamped = clampSubtitleDelayMillis(delayMillis)
    val tenths = if (clamped >= 0L) {
        (clamped + 50L) / 100L
    } else {
        -((kotlin.math.abs(clamped) + 50L) / 100L)
    }
    if (tenths == 0L) return "0.0 s"
    val sign = if (tenths > 0L) "+" else "-"
    val absTenths = kotlin.math.abs(tenths)
    return "$sign${absTenths / 10L}.${absTenths % 10L} s"
}
