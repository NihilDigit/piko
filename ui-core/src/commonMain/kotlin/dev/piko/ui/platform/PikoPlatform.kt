package dev.piko.ui.platform

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import coil3.Bitmap
import dev.piko.data.auth.AppLanguage
import dev.piko.shared.media.player.PlaybackBackend
import dev.piko.shared.media.storyboard.StoryboardIdrDecoder
import dev.piko.ui.adaptive.FormFactor
import dev.piko.ui.theme.MotionStyle
import dev.piko.ui.theme.PikoMotionScale
import dev.piko.update.AppUpdateService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * 共享界面向所在平台要的能力。各宿主端各自实现一份，按 AGENTS.md 的约定用接口而不用
 * expect/actual：实现要拿 Context、窗口与各自的播放后端，这些都是运行时对象，不是编译期的平台差异。
 */
interface PikoPlatform {
    /** 关于页显示的版本号。 */
    val appVersion: String

    /** 为 null 表示该平台没有应用内更新。 */
    val updater: AppUpdateService?

    /** 系统取色（Android 12 起的 Monet）。不支持时设置页不给这一项，外观落到第一个内置主题。 */
    val supportsDynamicColor: Boolean

    /** 只在 [supportsDynamicColor] 为 true 时调用。 */
    @Composable
    fun dynamicColorScheme(dark: Boolean): ColorScheme

    /**
     * 防窥缩略图能否真的模糊。Android 12 以下没有 RenderEffect，Modifier.blur 什么都不做，
     * 这时界面只画不透明占位，而不是露出原图。
     */
    val supportsBlur: Boolean

    /** 标题栏并进内容、窗口按钮画在界面右上角（见 WindowCaption）。为 null 表示平台没有这一项，设置页不给开关。 */
    val compactTitleBar: PlatformToggle? get() = null

    /** 当前设备的登录启动能力；开发启动器和不支持的平台不提供。 */
    val launchAtStartup: LaunchAtStartup? get() = null

    /** 仅在系统托盘可用时提供。 */
    val closeToTray: PlatformToggle? get() = null

    /** 打开新视频时复用并覆盖已有独立播放窗口（桌面端）。不支持独立多播放窗口的平台为 null，设置页隐藏该项。 */
    val replacePlayerWindow: PlatformToggle? get() = null

    /** 视频渲染兼容模式（Android）：启用 mpv 简化 GPU 渲染管线（gpu-dumb-mode=yes），绕开老旧 GPU 驱动黑屏。 */
    val videoRenderCompatMode: PlatformToggle? get() = null

    /**
     * 界面字体。汉字不在其中时由系统按系统语言挑后备字体，英文系统上会逐字混用日文与中文字体，
     * 需要的平台在这里给出一款带简体中文的字体。
     */
    val fontFamily: FontFamily get() = FontFamily.Default

    /** 将用户在字幕样式中选定的系统字体名解析为 Compose [FontFamily]；不支持或未安装时返回 null。 */
    fun resolveSubtitleFontFamily(fontName: String): FontFamily? = null

    val shortcutModifier: ShortcutModifier get() = ShortcutModifier.Ctrl

    /**
     * 密码框里刚打的那个字先明文显示一下。这是手机的习惯（软键盘容易按错）；Windows 与 macOS 的密码框直接显示圆点，
     * 桌面端照做。桌面端开着它时密码框每打一个字的出帧耗时是普通输入框的两倍（实测帧间隔 21–32ms 对 10ms）。
     */
    val revealsLastTypedPassword: Boolean get() = false

    /** 开发构建里描出目录图自动收起的打开区与保持区，角上显示状态与倒计时，用来对照时机。发布构建恒为 false。 */
    val debugFolderMapZones: Boolean get() = false

    /** 交互模型，见 [dev.piko.ui.adaptive.FormFactor]。 */
    val formFactor: FormFactor

    /** 动效的风格与转场时长，见 [MotionStyle]。 */
    val motionStyle: MotionStyle

    /** 当前平台是否支持系统侧滑预测性返回手势（Android 支持，桌面端不支持）。 */
    val supportsPredictiveBack: Boolean get() = false

    /** 入口注入到 Recomposer 的那一份动画时长缩放；主题从它读出「减少动画」。 */
    val motionScale: PikoMotionScale

    /** 导出日志时写在开头的运行环境：系统版本、机型或架构。 */
    val deviceSummary: String

    /**
     * 把导出的日志交给用户：移动端调起系统分享，直接发进聊天、文件或邮件；桌面端弹保存对话框。
     * 返回 false 表示写出或分享失败；用户在保存框中主动取消视为已处理，返回 true。
     */
    suspend fun exportLog(fileName: String, content: String): Boolean

    /** 导出字幕文件到本机（保存框或系统分享），区分已保存、用户取消与失败。 */
    suspend fun exportSubtitleFile(
        fileName: String,
        bytes: ByteArray,
        suggestedDir: String? = null,
    ): ExportFileResult = ExportFileResult.Failed

    fun openUrl(url: String)

    /** 软键盘是否弹出。桌面端没有软键盘，恒为 false。 */
    @Composable
    fun isImeVisible(): Boolean

    fun readClipboardText(): String?

    fun copyToClipboard(label: String, text: String)

    val localFiles: LocalFileActions

    val downloadLocation: DownloadLocationPicker

    val uploadPicker: UploadPicker

    /** Local .torrent picker that converts the selected file to a BitTorrent v1 magnet link. */
    val torrentPicker: TorrentPicker? get() = null

    /** User-controlled settings backup files. Platforms without document access leave this null. */
    val settingsBackupFiles: SettingsBackupFiles? get() = null

    /** 只读挂载选择器，返回设备路径或持久化 SAF URI 与展示名。 */
    @Composable
    fun rememberLocalFolderLauncher(onPicked: (String, String) -> Unit): (() -> Unit)? = null

    /** 为 null 表示该平台没法把视频交给其他播放器，「用外部播放器打开」随之隐藏。 */
    val externalPlayer: ExternalVideoPlayer?

    /** 为 null 表示该平台不提供片段下载的画面预览，入口随之隐藏。 */
    val videoPreview: VideoPreviewSupport?

    /**
     * 平台内嵌 HTML 查看器（Android WebView / iOS WKWebView）。
     * 返回 null 的平台（如桌面端）直接通过系统默认浏览器打开本机回环代理地址。
     */
    val htmlViewer: HtmlViewerSupport? get() = null

    /** 为 null 表示该平台不能由应用自己登记为磁力链接与种子文件的打开方式，设置页不给入口。 */
    val linkAssociation: LinkAssociation?

    /** 打开系统设置里的「默认打开」页（Android），添加支持的分享与深链域名。不支持的平台为 null。 */
    /** 跳转系统「默认打开 -> 添加链接」设置页（Android 12+），不支持的平台为 null。 */
    val openAppLinkSettings: (() -> Unit)? get() = null

    /** 后台不受限运行（Android 电池优化白名单），桌面端为 null。 */
    val backgroundTransferAccess: BackgroundTransferAccess? get() = null

    /** 应用锁、最近任务隐私遮罩与图标伪装能力（Android 端提供，其余平台为 null）。 */
    val appSecurity: AppSecurityController? get() = null

    /** 当前是否尚未在系统「默认打开」中添加 PikPak 分享与跳转域名，用于「我的」页提醒卡片。 */
    suspend fun needsAppLinkPrompt(): Boolean = false

    /** 标记用户已关闭「我的」页的深链默认打开提醒。 */
    fun dismissAppLinkPrompt() = Unit

    /**
     * 铺满窗口的对话框。Android 要关掉 decorFitsSystemWindows，内容自己按 safeDrawing 避让；
     * [immersive] 为真时（看图）系统栏图标固定浅色，并按 [systemBarsVisible] 收起系统栏，
     * 这些都是 Dialog 自己窗口上的操作。桌面端就是窗口内的一层浮层。
     */
    @Composable
    fun FullscreenDialog(
        onDismiss: () -> Unit,
        immersive: Boolean,
        systemBarsVisible: Boolean,
        content: @Composable () -> Unit,
    )

    /**
     * 在组合期间收起主窗口的系统栏，从边缘轻扫临时调出，离开组合时放回。横握手机全屏刷信息流用：
     * 状态栏与导航条在三百多 dp 的高度里各占一截。没有系统栏的平台什么也不做。
     */
    @Composable
    fun HideSystemBars() = Unit

    /**
     * 把屏幕转成横屏的开关，信息流的横屏按钮用；转不了方向的平台为 null。离开组合时自动 release。
     * 系统锁定了自动旋转时，横握手机靠这个才转得过来。
     */
    @Composable
    fun rememberLandscapeLock(): LandscapeLock? = null

    /**
     * 列表右侧可拖动的滚动条，放在列表所在的 Box 里靠右对齐。鼠标没有甩动，几百项的目录只靠滚轮
     * 走不到底，也看不出当前位置。Android 不画：触屏靠甩动，系统也没有这个惯例。
     */
    @Composable
    fun ListScrollbar(state: LazyListState, modifier: Modifier)

    @Composable
    fun ListScrollbar(state: LazyGridState, modifier: Modifier)

    /**
     * 将当前有效语言同步注入平台的资源环境（Android 的 LocalConfiguration、JVM 的 Locale.getDefault），
     * 确保 Compose Multiplatform 的 stringResource 与内存 tr() 在同一帧内完全一致，不出现双语混排。
     */
    @Composable
    fun ProvideLocalizedEnvironment(
        language: AppLanguage,
        content: @Composable () -> Unit,
    ) {
        content()
    }

    /**
     * 在后台解码小尺寸缩略图并按目标容器放大倍率执行一次性边缘钳位预模糊，返回可直接静态绘制的 [ImageBitmap]。
     * 返回 null 时由界面回退常规图片加载。
     */
    suspend fun loadPreblurredBackdrop(
        model: Any,
        containerWidthPx: Int,
        containerHeightPx: Int,
        targetBlurPx: Float,
    ): ImageBitmap? = null

    /**
     * 对 Coil 后台解码出的位图执行一次性边缘钳位预模糊（供防窥缩略图在解码阶段完成模糊并写入 MemoryCache）。
     * 失败或未实现时返回 null，由调用方按隐私兜底策略拒绝展示未模糊原图。
     */
    fun blurCoilBitmap(input: Bitmap, radiusPx: Int): Bitmap? = null

    /**
     * 监听播放器全屏期间的系统状态（电量、充电与网络类型）。仅在全屏组合期间收集，非全屏零开销；
     * 默认返回空流，由各平台按需提供原生实现。
     */
    fun observeSystemStatus(): Flow<PlayerSystemStatusInfo?> = emptyFlow()

    /**
     * 从内存媒体片段（如低清 MPEG-TS 关键帧分块）解码一张缩略预览帧，宽度不超过 [maxWidthPx]。
     * 供进度条悬停、拖动与 `∞` 粗剪速览共用；平台未提供解码器时返回 null。
     */
    suspend fun decodeVideoPreviewFrame(bytes: ByteArray, maxWidthPx: Int = 320): ImageBitmap? = null

    /**
     * 从本机视频文件指定时间点 [positionMillis] 解码一张缩略预览帧，宽度不超过 [maxWidthPx]。
     */
    suspend fun decodeLocalVideoPreviewFrame(path: String, positionMillis: Long, maxWidthPx: Int = 320): ImageBitmap? = null

    /**
     * 创建持久化单解码器 HEVC IDR 雪碧图解码器（每视频复用单个解码器实例，退出确定性关闭）；
     * 不支持的平台返回 `null`。
     */
    fun createStoryboardIdrDecoder(): StoryboardIdrDecoder? = null

    /**
     * 将紧凑雪碧图 JPEG/WebP 字节直接解码为 Compose [ImageBitmap]（用于磁盘缓存命中 `< 0.5ms` 展示）。
     */
    fun decodeEncodedImageBitmap(bytes: ByteArray): ImageBitmap? = null

    /**
     * 枚举本机已安装且可供 libmpv / libass 渲染字幕的系统字体族名称，按常用度与字母序去重排序。
     * 不支持枚举的平台返回空列表。
     */
    suspend fun listSubtitleFonts(): List<String> = emptyList()

    /** 当前平台是否支持导入本地字体文件（`.ttf` / `.otf` / `.ttc`）供字幕渲染。 */
    val canImportSubtitleFont: Boolean get() = false

    /** 列出用户已导入到应用持久化目录的本地字幕字体。 */
    suspend fun listImportedSubtitleFonts(): List<ImportedSubtitleFontInfo> = emptyList()

    /**
     * 记住一个调起系统文件选择器导入本地字幕字体的启动器；导入完成或失败后通过 [onImported] 回调结果，
     * 用户主动取消时不触发回调。
     */
    @Composable
    fun rememberSubtitleFontImportLauncher(
        onImported: (Result<ImportedSubtitleFontInfo>) -> Unit,
    ): () -> Unit = { {} }

    /** 已导入或可用字幕字体发生增删变化时递增的版本号，供 Compose 预览与画面 AI 字幕浮层即时重载字体。 */
    val subtitleFontsVersion: StateFlow<Long> get() = StaticZeroVersionFlow

    /** 删除已导入的本地字幕字体，成功移除至少一个文件时返回 true。 */
    suspend fun deleteImportedSubtitleFont(familyName: String): Boolean = false

    /**
     * 异步播放一段纯波形合成的泛音（用于彩蛋交互）；不支持或无音频设备的平台为空实现。
     */
    fun playSynthTone(frequencyHz: Float, durationMs: Int = 2200) = Unit

    /**
     * 异步播放一整段已混音的 16-bit 小端单声道 PCM 音频，返回可随时中止播放的取消回调。
     */
    fun playSynthPcm16(pcm: ByteArray, sampleRate: Int = 44100): () -> Unit = {}
}

/** 播放器全屏状态栏的电池与网络快照，由各平台实现经 [PikoPlatform.observeSystemStatus] 推送。 */
@Immutable
data class PlayerSystemStatusInfo(
    /** 电池电量百分比（0..100），台式机无电池或无法读取时为 null。 */
    val batteryPercent: Int? = null,
    /** 是否正在充电。 */
    val isCharging: Boolean = false,
    /** 网络类型（Wi-Fi / 蜂窝 / 以太网 / 离线），无法读取或无需展示时为 null。 */
    val networkType: PlayerNetworkType? = null,
)

enum class PlayerNetworkType { Wifi, Cellular, Ethernet, Offline }

/** 用户已导入的本地字幕字体元信息。 */
@Immutable
data class ImportedSubtitleFontInfo(
    val familyName: String,
    val fileName: String,
)

/** 本地文件导出结果：移动端拉起系统分享面板后无法得知最终去向，返回 [HandedOff]（不弹虚假「已保存」提示）。 */
enum class ExportFileResult {
    Saved,
    HandedOff,
    Cancelled,
    Failed,
}

private val StaticZeroVersionFlow: StateFlow<Long> = kotlinx.coroutines.flow.MutableStateFlow(0L)

/** 已下载到本机的文件的外部动作。路径可能是普通路径，也可能是 Android SAF 的 content: URI。 */
interface LocalFileActions {
    /** Coil 能加载的本地缩略图来源；文件不存在时为 null。 */
    fun thumbnailModel(path: String): Any?

    fun exists(path: String): Boolean

    fun openExternally(path: String, isMedia: Boolean)

    fun openContainingFolder(path: String)

    /** 系统分享面板。桌面端没有对应物时为 false，界面不显示「分享」。 */
    val canShare: Boolean

    fun share(path: String, isMedia: Boolean)
}

/** 下载位置的展示与选择。Android 选的是 SAF 目录树，桌面端是系统的目录选择框。 */
interface DownloadLocationPicker {
    /** 当前平台是否支持用户自行选择下载文件夹（iOS 沙盒固定落在文稿目录，为 false）。 */
    val canChoose: Boolean get() = true

    /** 选择对话框里的说明文字。 */
    val description: String

    /** 把偏好里存的值（路径或 content: URI）换成给人看的名字，空值时给出默认位置。 */
    fun displayName(storedPath: String): String

    /**
     * 下载位置所在磁盘的空间，传输页据此看排队的下载放不放得下。查不出时为 null
     * （Android 上授权的 SD 卡文件夹没有可查的路径），界面不画这一项。
     */
    fun diskSpace(storedPath: String): DiskSpace?

    /**
     * 返回一个启动选择器的函数。选中后以要写入偏好的值回调 [onPicked]。
     * 做成 Composable 是因为 Android 要在组合里注册 ActivityResult 启动器。
     */
    @Composable
    fun rememberLauncher(onPicked: (String) -> Unit): () -> Unit

    /**
     * 返回一个启动单次下载位置选择器的函数。选中后以要保存的目标目录（桌面路径或持久化授权的 Android SAF
     * `content:` URI）回调 [onResult]；用户取消选择或平台不支持时回调 `null`（调用方据此静默中止入队）。
     * [initialPath] 为预填起始目录（通常为当前默认下载目录），空串表示由平台自行决定。
     */
    @Composable
    fun rememberPickerLauncher(onResult: (String?) -> Unit): (initialPath: String) -> Unit {
        val fallback = rememberLauncher { onResult(it) }
        return { _ -> if (canChoose) fallback() else onResult(null) }
    }
}

/**
 * 选要上传的本机文件与文件夹。回调给的是 PikoUploadSources 认得的 uri，取消时不回调。
 * 做成 Composable 的理由同 [DownloadLocationPicker.rememberLauncher]。
 */
interface UploadPicker {
    /** 可多选。 */
    @Composable
    fun rememberFilesLauncher(onPicked: (List<String>) -> Unit): () -> Unit

    @Composable
    fun rememberFolderLauncher(onPicked: (String) -> Unit): () -> Unit
}

/** Pick a local .torrent file and return its magnet link. Unsupported platforms leave this null. */
interface TorrentPicker {
    @Composable
    fun rememberLauncher(onPicked: (String) -> Unit, onFailure: () -> Unit): () -> Unit
}

/** Import and export a portable JSON settings backup through the platform's document UI. */
interface SettingsBackupFiles {
    @Composable
    fun rememberExportLauncher(onExported: (ExportFileResult) -> Unit): (fileName: String, bytes: ByteArray) -> Unit

    @Composable
    fun rememberImportLauncher(onImported: (Result<ByteArray>) -> Unit): () -> Unit
}

/**
 * 把网盘视频交给系统里的其他播放器。[url] 是本机回环代理的地址，不是会过期的直链；
 * [fileName] 是网盘上的原名，用作标题与判断类型。返回 false 表示没能交出去。
 */
/** 一块磁盘还能写多少、一共多少，字节。 */
data class DiskSpace(val freeBytes: Long, val totalBytes: Long)

/** 登录启动项以系统登记为准，不另外存一份偏好；写入失败返回 false。 */
interface LaunchAtStartup {
    suspend fun isEnabled(): Boolean
    suspend fun setEnabled(enabled: Boolean): Boolean
}

/**
 * 平台自有的一个开关，值存在该平台自己的设置里，不跨设备同步。只有一个平台有的项走这里，
 * 不进 PikoUserPreferences：那边每加一项，没有这项的平台也得跟着实现一份存储。
 */
interface PlatformToggle {
    val enabled: StateFlow<Boolean>
    fun set(enabled: Boolean)
}

/**
 * 横屏请求。命令式而不是「在组合期间生效」：要能在离开组合之前当场放开，
 * 理由见 ClipFeedScreen 里看完整之前的 release。
 */
interface LandscapeLock {
    /** 转成横屏，随传感器在两个横向间转。头一次调用时记下原来的方向，重复调用不改记下的值。 */
    fun lock()

    /** 恢复 [lock] 之前的方向；没锁着时什么也不做。 */
    fun release()
}

interface BackgroundTransferAccess {
    fun isUnrestricted(): Boolean
    fun requestUnrestricted()
}

fun interface ExternalVideoPlayer {
    /** A player outside this process cannot rely on a suspended local proxy. */
    val requiresDirectUrl: Boolean get() = false
    suspend fun open(url: String, fileName: String): Boolean
}

/** 片段下载面板与随机片段里的画面预览：一个缓存小、不自动播放的播放后端，加上它的画面表面。 */
interface VideoPreviewSupport {
    /**
     * 返回的后端由调用方在离开组合时 release。
     *
     * [keyframeStart] 为 true 时从起点之前最近的关键帧起播，不精确定位：精确定位要从关键帧一路解码到起点，
     * 多读多解几秒。随机片段不在乎从哪一帧起；片段下载要按所选时刻预览，保持精确。
     */
    @Composable
    fun rememberPreviewBackend(keyframeStart: Boolean = false): PreviewBackend

    @Composable
    fun Surface(backend: PreviewBackend, modifier: Modifier)
}

/**
 * 平台原生沙箱 HTML 查看器（Android `WebView` / iOS `WKWebView`）。
 * 严禁暴露 JS Bridge、严禁访问 `file://` 或 `content://`，并严格限定回环请求仅在 [allowedUrlPrefix] 内。
 */
interface HtmlViewerSupport {
    @Composable
    fun Content(
        url: String,
        allowedUrlPrefix: String,
        javascriptEnabled: Boolean,
        darkTheme: Boolean,
        isEInk: Boolean,
        reloadTrigger: Int,
        onCanGoBackChanged: (Boolean) -> Unit,
        onTitleChanged: (String?) -> Unit,
        onLoadingChanged: (Boolean) -> Unit,
        onOpenExternalUrl: (String) -> Unit,
        goBackEvents: Flow<Unit>,
        modifier: Modifier,
    )
}

/**
 * 把 magnet: 链接与 .torrent 文件交给 Piko 打开。Windows 不许应用自己改默认打开方式，
 * 分两步：应用登记成可选项，再由用户在系统设置里选定；macOS 由 LaunchServices 直接改。
 */
interface LinkAssociation {
    /** 读系统眼下的选择。读注册表或问 LaunchServices，调用方放在后台协程里。 */
    suspend fun state(): LinkAssociationState

    /**
     * 设为默认打开方式。[needsSystemConfirmation] 时只是登记成可选项并打开系统的默认应用设置，
     * 由用户在那里选定。返回 false 表示没办成（登记失败、设置页也没打开）。
     */
    suspend fun register(): Boolean

    /**
     * 取消关联：删掉 Piko 写的登记，系统回头让用户另选。只在 [canUnregister] 时有意义。
     * 返回 false 表示没办成。
     */
    suspend fun unregister(): Boolean

    /**
     * 能不能取消关联。macOS 没有「不设默认」这一说，只能把默认改给另一个应用，那是替用户挑应用，
     * 不做；换回去在那个应用里设为默认即可，界面据此不给取消的按钮。
     */
    val canUnregister: Boolean

    /** 还要用户在系统设置里确认一次（Windows）。界面据此决定说明怎么写。 */
    val needsSystemConfirmation: Boolean
}

enum class LinkAssociationState {
    /** 这份构建不能登记，例如开发版：登记的是开发工具的进程，不是 Piko。 */
    Unavailable,
    NotDefault,

    /**
     * 登记过、但系统眼下不由它打开（Windows：用户在系统设置里没选 Piko，或选了又换回去），可以取消关联。
     * 不能取消的平台不报这一态。
     */
    Registered,
    /** 磁力链接与种子文件都已由 Piko 打开。 */
    Default,
}

interface PreviewBackend : PlaybackBackend {
    fun release()

    /**
     * 播放器自己往后缓冲多少秒。它的缓冲读到代理那里都是「播放器卡在这一块上」的最高档，
     * 压过一切预取，所以还没真看起来的段要压低，见信息流的升档。播放中途改，下一次读即生效。
     */
    fun setBufferAhead(seconds: Int)

    /** 缓冲的设定与眼下缓存着的时长，只供日志核对 [setBufferAhead] 生效没有；取不到为 null。 */
    fun bufferReport(): String?
}

@Immutable
/**
 * 移动端（Android）本地应用锁与最近任务隐私保护能力。
 */
interface AppSecurityController {
    val appLockEnabled: StateFlow<Boolean>
    val lockOnScreenOffOnly: StateFlow<Boolean>
    val hideInRecents: StateFlow<Boolean>

    fun canUseDeviceLock(): Boolean
    fun setAppLockEnabled(enabled: Boolean): Boolean
    fun setLockOnScreenOffOnly(enabled: Boolean)
    fun setHideInRecents(enabled: Boolean)
}

val LocalPikoPlatform = staticCompositionLocalOf<PikoPlatform> {
    error("PikoPlatform 未提供，入口要用 PikoApp 包一层")
}

/**
 * 将字符串缩略图地址转换为 Coil 在当前平台最稳妥的数据模型：
 * 远程 http(s) 与 Android SAF content: URI 保持字符串，本机路径与 file: URI 转为平台本地文件对象，
 * 避免 Windows 盘符、单斜杠 `file:/C:/...` 或文件名含 `#`、`?` 时被 URI 解析器截断失败。
 */
fun PikoPlatform.resolveCoilModel(model: Any): Any {
    if (model !is String || model.isEmpty()) return model
    if (model.startsWith("http://", ignoreCase = true) ||
        model.startsWith("https://", ignoreCase = true) ||
        model.startsWith("content:", ignoreCase = true)
    ) {
        return model
    }
    return localFiles.thumbnailModel(model) ?: model
}
