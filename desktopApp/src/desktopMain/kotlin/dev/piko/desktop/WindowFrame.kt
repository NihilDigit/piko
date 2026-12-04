package dev.piko.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CropSquare
import androidx.compose.material.icons.filled.FilterNone
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.IntSize
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.platform.Typeface
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.FrameWindowScope
import dev.piko.desktop.winrt.WinRTSupport
import dev.piko.desktop.winrt.WindowsCaption
import dev.piko.ui.platform.FramelessWindow
import dev.piko.ui.platform.LocalDesktopTitleBarInset
import dev.piko.ui.platform.LocalFramelessWindow
import dev.piko.ui.platform.LocalWindowCaption
import dev.piko.ui.platform.LocalWindowResizing
import dev.piko.ui.platform.LocalLiveWindowInfo
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateListOf
import dev.piko.ui.platform.WindowCaption
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.draw.clip
import dev.nihildigit.windowstouch.ProvideTouchViewConfiguration
import java.awt.Container
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.FontStyle
import org.jetbrains.skiko.SkiaLayer
import org.jetbrains.skiko.disableTitleBar

/** 标题栏的底色与文字颜色。主窗口跟随应用主题，播放器始终深色。 */
@Immutable
class TitleBarColors(val container: Color, val content: Color)

/**
 * 带自绘标题栏的窗口内容：标题栏在上，[content] 占满其余部分。
 *
 * Windows 上标题栏整条由 Compose 绘制，系统行为经 [WindowsCaption] 保留；macOS 上保留系统的
 * 红绿灯，内容延伸进标题栏区域，Compose 只画底色与标题。其他系统沿用系统标题栏。
 *
 * [showTitleBar] 为 false 时（全屏）不画标题栏，整个窗口交给内容。
 *
 * [onCloseInContent] 不为 null 时（Windows 上的播放窗口）不画标题栏：内容自己已有带标题的顶栏，
 * 再叠一条标题栏只是重复。窗口经 [LocalFramelessWindow] 交给内容，由它指定拖动区、放关窗按钮。
 * macOS 上仍画标题栏，红绿灯本就在那里。
 *
 * [compactCaption] 为 true 时（仅 Windows，照 Chrome）内容可以经 [LocalWindowCaption] 接管标题栏：声明之后
 * 不画标题栏这一条，内容从窗口顶上开始，贴着右上角的那一行自己画三个按钮，空白处登记为拖动区。
 * macOS 不做：拖动由 Skiko 的 disableTitleBar 接管，只认顶上那一条的高度，挪不到内容里的空白处。
 */
@Composable
fun FrameWindowScope.WindowFrame(
    title: String,
    icon: Painter?,
    colors: TitleBarColors,
    showTitleBar: Boolean = true,
    onCloseInContent: (() -> Unit)? = null,
    compactCaption: Boolean = false,
    immersiveFullscreen: Boolean = false,
    content: @Composable () -> Unit,
) {
    when {
        WinRTSupport.isWindows -> {
            // 在组合时就接管：此时窗口已有 HWND 而尚未显示，首帧就是去掉系统标题栏后的布局。
            // 接管失败时（拿不到 HWND 或 FFM 调用出错）系统标题栏还在，不再画第二条
            val caption = remember(window) { WindowsCaption(window).takeIf { it.install() } }
            if (onCloseInContent != null && caption != null) {
                // 直接设在 AWT 窗口上：Compose 的 Window 参数 alwaysOnTop 只在它自己的值变化时才下发，
                // 调用方不传它，不会把这里的设置盖回去。全屏或顶层模态弹层打开时经 setDragEnabled(false)
                // 或 ModalBlocker 立即撤销 HTCAPTION 拖动区，避免 Win32 WM_NCHITTEST 劫持浮层顶部点击。
                val frameless = remember(caption, window) {
                    CaptionFramelessWindow(
                        window = window,
                        caption = caption,
                        initialDragEnabled = showTitleBar,
                        initialAlwaysOnTop = window.isAlwaysOnTop,
                        onClose = onCloseInContent,
                    )
                }
                SideEffect {
                    frameless.onClose = onCloseInContent
                    frameless.setDragEnabled(showTitleBar)
                }
                DisposableEffect(frameless) { onDispose { caption.clearLayout() } }
                CompositionLocalProvider(
                    LocalFramelessWindow provides frameless,
                    LocalDesktopTitleBarInset provides 0.dp,
                ) {
                    SettledWindowInfo(caption) { ProvideTouchViewConfiguration(content) }
                }
                return
            }
            val compact = remember(caption, compactCaption) { caption?.takeIf { compactCaption }?.let(::CompactCaption) }
            // 界面声明了由它放按钮与拖动区（WindowCaption.Host）才收起标题栏。内容始终在同一个位置组合，
            // 标题栏收起与出现时内容的状态不丢
            val hosted = showTitleBar && compact?.hosted == true
            val hasOuterTitleBar = showTitleBar && caption != null && !hosted
            LaunchedEffect(hosted) { if (hosted) compact.publish() }
            Column(Modifier.fillMaxSize()) {
                if (hasOuterTitleBar) WindowsTitleBar(caption, title, icon, colors)
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    CompositionLocalProvider(
                        LocalWindowCaption provides compact,
                        LocalDesktopTitleBarInset provides if (hasOuterTitleBar) TitleBarHeight else 0.dp,
                    ) {
                        SettledWindowInfo(caption) { ProvideTouchViewConfiguration(content) }
                    }
                    // 兜底：声明了却一时没有哪一行贴着右上角来画按钮，且当前无模态弹层遮挡时，浮在角上画一组
                    if (hosted && !compact.hasActiveButtonBounds && !compact.isModalBlocked) {
                        Box(Modifier.align(Alignment.TopEnd).padding(8.dp)) { compact.ButtonRow(countAsRow = false) }
                    }
                }
            }
        }
        isMacOs -> {
            MacTitleBarEffect()
            val macTitleInset = if (!immersiveFullscreen && (showTitleBar || onCloseInContent != null)) TitleBarHeight else 0.dp
            Column(Modifier.fillMaxSize()) {
                if (showTitleBar) MacTitleBar(title, colors)
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    CompositionLocalProvider(LocalDesktopTitleBarInset provides macTitleInset) {
                        content()
                    }
                }
            }
        }
        else -> content()
    }
}

internal class CaptionFramelessWindow(
    private val window: java.awt.Window?,
    private val caption: WindowsCaption,
    initialDragEnabled: Boolean,
    initialAlwaysOnTop: Boolean,
    onClose: () -> Unit,
) : FramelessWindow {
    // 顶栏上按钮两边的空白各是一块
    private val areas = HashMap<Any, Rect>()
    private val exclusions = HashMap<Any, Rect>()
    private var dragEnabled: Boolean = initialDragEnabled
    private var modalBlockers: Int = 0
    var onClose: () -> Unit = onClose

    private var _isAlwaysOnTop by mutableStateOf(initialAlwaysOnTop)
    override val isAlwaysOnTop: Boolean get() = _isAlwaysOnTop

    fun setDragEnabled(enabled: Boolean) {
        if (dragEnabled == enabled) return
        dragEnabled = enabled
        publish()
    }

    internal fun setModalBlocked(blocked: Boolean) {
        modalBlockers = (modalBlockers + if (blocked) 1 else -1).coerceAtLeast(0)
        publish()
    }

    @Composable
    override fun ModalBlocker() {
        DisposableEffect(this) {
            setModalBlocked(true)
            onDispose { setModalBlocked(false) }
        }
    }

    private fun publish() {
        if (dragEnabled && modalBlockers == 0 && areas.isNotEmpty()) {
            caption.updateLayout(
                dragAreas = areas.values.toList(),
                buttons = emptyMap(),
                exclusions = exclusions.values.toList(),
            )
        } else {
            caption.clearLayout()
        }
    }

    override fun updateDragArea(key: Any, bounds: Rect?) {
        val normalized = bounds?.takeUnless { it.isEmpty }
        if (areas[key] == normalized) return
        if (normalized == null) areas.remove(key) else areas[key] = normalized
        publish()
    }

    override fun updateExclusion(key: Any, bounds: Rect?) {
        val normalized = bounds?.takeUnless { it.isEmpty }
        if (exclusions[key] == normalized) return
        if (normalized == null) exclusions.remove(key) else exclusions[key] = normalized
        publish()
    }

    override fun close() = onClose()

    override fun setAlwaysOnTop(onTop: Boolean) {
        window?.isAlwaysOnTop = onTop
        _isAlwaysOnTop = onTop
    }
}

/**
 * 拖着边框改尺寸期间，内容看到的窗口尺寸停在拖动前，松手才换成新的。界面按宽度换形态（侧边栏、面板停在哪、
 * 几栏）都读 LocalWindowInfo 的尺寸（Material 的 currentWindowAdaptiveInfo 也读它），这里换掉它一处即可：
 * - 拖动中不在断点处来回换形态，画面不抽搐，也不必每挪一个像素就整页重组；
 * - 改尺寸时 Compose 不等下一帧、当场测量一次，把挂着的重组一并做掉。这时若有弹层随形态变化离开组合，
 *   就是在测量途中被销毁，整个窗口抛 RootNodeOwner is already disposed（见 PikoWindow 的 isDisposedLayerRace）。
 *   形态等到松手再换，这类重组落在拖动之外。
 * 窗口内容本身照旧跟着真实尺寸排布，只是按宽度的判断延后。最大化与贴靠不走拖动循环，当场生效。
 * macOS 的 AWT 没有开始与结束缩放的事件，仍是实时的。
 */
@Composable
private fun SettledWindowInfo(caption: WindowsCaption?, content: @Composable () -> Unit) {
    if (caption == null) {
        content()
        return
    }
    val live = LocalWindowInfo.current
    val settled = remember(live) { mutableStateOf(live.containerSize) }
    LaunchedEffect(live, caption) {
        snapshotFlow { if (caption.isSizing) null else live.containerSize }
            .collect { size -> if (size != null) settled.value = size }
    }
    val info = remember(live) { SettledSizeWindowInfo(live, settled) }
    CompositionLocalProvider(
        LocalLiveWindowInfo provides live,
        LocalWindowInfo provides info,
        LocalWindowResizing provides caption.isSizing,
    ) { content() }
}

private class SettledSizeWindowInfo(base: WindowInfo, private val size: State<IntSize>) : WindowInfo by base {
    override val containerSize: IntSize get() = size.value
}

/** 与 Windows 11 标题栏按钮（46×32 epx）同高。 */
private val TitleBarHeight = 32.dp
private val CaptionButtonWidth = 46.dp

@Composable
private fun FrameWindowScope.WindowsTitleBar(
    caption: WindowsCaption,
    title: String,
    icon: Painter?,
    colors: TitleBarColors,
) {
    // 各部分在根坐标系里的位置，每次变化都汇总成一份交给窗口过程做命中测试。只在布局回调里读写，
    // 不参与重组，所以不用 State
    val bounds = remember { CaptionBounds() }
    fun publish() = caption.updateLayout(listOf(bounds.bar), bounds.buttons.toMap())
    DisposableEffect(caption) {
        onDispose { caption.clearLayout() }
    }

    // Windows 11 的非活动窗口标题与按钮图标变灰
    val contentColor = if (caption.isActive) colors.content else colors.content.copy(alpha = 0.45f)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .height(TitleBarHeight)
            .background(colors.container)
            .onGloballyPositioned { coordinates ->
                if (!coordinates.isAttached) return@onGloballyPositioned
                val next = coordinates.boundsInWindow()
                if (bounds.bar != next) {
                    bounds.bar = next
                    publish()
                }
            },
    ) {
        Spacer(Modifier.width(16.dp))
        if (icon != null) {
            Image(icon, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(12.dp))
        }
        Text(
            text = title,
            color = contentColor,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        for (button in WindowsCaption.Button.entries) {
            CaptionButton(
                button = button,
                isMaximized = caption.isMaximized,
                hovered = caption.hovered == button,
                pressed = caption.pressed == button && caption.hovered == button,
                contentColor = contentColor,
                modifier = Modifier.onGloballyPositioned { coordinates ->
                    if (!coordinates.isAttached) return@onGloballyPositioned
                    val next = coordinates.boundsInWindow()
                    if (bounds.buttons[button] != next) {
                        bounds.buttons[button] = next
                        publish()
                    }
                },
            )
        }
    }
}

/**
 * 并进内容的标题栏：收集内容登记的拖动区与各处按钮的位置，合成一份交给窗口过程。只在界面线程上读写。
 * 没有谁声明 [Host] 时什么也不交：那时画着单独的标题栏，布局归它。
 */
internal class CompactCaption(private val caption: WindowsCaption) : WindowCaption {
    private var hosts by mutableIntStateOf(0)
    val hosted: Boolean get() = hosts > 0

    private var modalBlockers by mutableIntStateOf(0)
    val isModalBlocked: Boolean get() = modalBlockers > 0

    private val activeRows = mutableStateListOf<Any>()
    val hasActiveButtonBounds: Boolean get() = activeButtonBounds() != null

    // 转场期间可能同时保留两行，始终由最后注册且有完整边界的一行接管，兜底组不能覆盖它。
    private fun activeButtonBounds(): Map<WindowsCaption.Button, Rect>? =
        activeRows.asReversed().firstNotNullOfOrNull { key ->
            buttons[key]?.takeIf { bounds ->
                WindowsCaption.Button.entries.all { button -> bounds[button]?.isEmpty == false }
            }
        }

    private val dragAreas = HashMap<Any, Rect>()
    private val exclusions = HashMap<Any, Rect>()
    // 按画按钮的那一处分开记：一处离开组合时只撤它自己的，另一处的位置不会跟着丢
    private val buttons = mutableStateMapOf<Any, Map<WindowsCaption.Button, Rect>>()

    @Composable
    override fun Host() {
        DisposableEffect(this) {
            hosts++
            onDispose {
                hosts--
                if (hosts <= 0) caption.clearLayout()
            }
        }
    }

    internal fun setHostedForTest(active: Boolean) {
        hosts = (hosts + if (active) 1 else -1).coerceAtLeast(0)
        if (hosts <= 0) caption.clearLayout() else publish()
    }

    internal fun setModalBlocked(blocked: Boolean) {
        modalBlockers = (modalBlockers + if (blocked) 1 else -1).coerceAtLeast(0)
        publish()
    }

    @Composable
    override fun ModalBlocker() {
        DisposableEffect(this) {
            setModalBlocked(true)
            onDispose { setModalBlocked(false) }
        }
    }

    @Composable
    override fun Buttons() = ButtonRow(countAsRow = true)

    @Composable
    override fun Buttons(tint: Color) = ButtonRow(countAsRow = true, explicitTint = tint)

    @Composable
    fun ButtonRow(countAsRow: Boolean, explicitTint: Color = Color.Unspecified) {
        val key = remember { Any() }
        DisposableEffect(this) {
            if (countAsRow) activeRows.add(key)
            onDispose {
                activeRows.remove(key)
                buttons.remove(key)
                publish()
            }
        }
        // 非活动窗口的按钮变灰，与系统标题栏一致
        val baseColor = if (explicitTint != Color.Unspecified) explicitTint else MaterialTheme.colorScheme.onSurfaceVariant
        val color = if (caption.isActive) baseColor else baseColor.copy(alpha = 0.45f)
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
            for (button in WindowsCaption.Button.entries) {
                RoundCaptionButton(
                    button = button,
                    isMaximized = caption.isMaximized,
                    hovered = caption.hovered == button,
                    pressed = caption.pressed == button && caption.hovered == button,
                    contentColor = color,
                    modifier = Modifier.onGloballyPositioned { coordinates ->
                        if (!coordinates.isAttached) return@onGloballyPositioned
                        val next = coordinates.boundsInWindow()
                        val current = buttons[key]
                        if (current?.get(button) != next) {
                            buttons[key] = (current ?: emptyMap()) + (button to next)
                            publish()
                        }
                    },
                )
            }
        }
    }

    override fun setDragArea(key: Any, bounds: Rect?) {
        val normalized = bounds?.takeUnless { it.isEmpty }
        if (dragAreas[key] == normalized) return
        if (normalized == null) dragAreas.remove(key) else dragAreas[key] = normalized
        publish()
    }

    override fun setExclusion(key: Any, bounds: Rect?) {
        val normalized = bounds?.takeUnless { it.isEmpty }
        if (exclusions[key] == normalized) return
        if (normalized == null) exclusions.remove(key) else exclusions[key] = normalized
        publish()
    }

    fun publish() {
        if (!hosted) return
        if (modalBlockers > 0) {
            caption.clearLayout()
            return
        }
        val buttonBounds = activeButtonBounds()
            ?: buttons.entries.firstOrNull { it.key !in activeRows }?.value.orEmpty()
        caption.updateLayout(
            dragAreas = dragAreas.values.toList(),
            buttons = buttonBounds.filterValues { !it.isEmpty },
            exclusions = exclusions.values.toList(),
        )
    }
}

/**
 * 并进内容时的窗口按钮，照 M3 的图标按钮画成 40dp 的圆，与所在那一行的其他图标按钮同一个样子、同一条中线。
 * 字形仍取系统的图标字体；关闭悬停是红底白字，与系统一致。悬停与按下来自窗口过程，见 [CaptionButton]。
 */
@Composable
private fun RoundCaptionButton(
    button: WindowsCaption.Button,
    isMaximized: Boolean,
    hovered: Boolean,
    pressed: Boolean,
    contentColor: Color,
    modifier: Modifier = Modifier,
) {
    val isClose = button == WindowsCaption.Button.CLOSE
    val background = when {
        isClose && (hovered || pressed) -> CloseRed.copy(alpha = if (pressed) 0.9f else 1f)
        pressed -> contentColor.copy(alpha = 0.12f)
        hovered -> contentColor.copy(alpha = 0.08f)
        else -> Color.Transparent
    }
    val glyphColor = if (isClose && (hovered || pressed)) Color.White else contentColor
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(40.dp).clip(CircleShape).background(background),
    ) {
        CaptionGlyphText(button, isMaximized, glyphColor)
    }
}

private class CaptionBounds {
    var bar: Rect = Rect.Zero
    val buttons = mutableMapOf<WindowsCaption.Button, Rect>()
}

/**
 * 标题栏按钮。悬停与按下状态来自窗口过程而不是 Compose 的指针事件：这三块区域在系统看来是
 * 非客户区，鼠标消息不发给画布，见 [WindowsCaption]。配色取 Windows 11 的标题栏按钮：
 * 普通按钮悬停与按下各叠一层 6% 与 4% 的前景色，关闭按钮悬停为红底白字。
 */
@Composable
private fun CaptionButton(
    button: WindowsCaption.Button,
    isMaximized: Boolean,
    hovered: Boolean,
    pressed: Boolean,
    contentColor: Color,
    modifier: Modifier = Modifier,
) {
    val isClose = button == WindowsCaption.Button.CLOSE
    val background = when {
        isClose && pressed -> CloseRed.copy(alpha = 0.9f)
        isClose && hovered -> CloseRed
        pressed -> contentColor.copy(alpha = 0.04f)
        hovered -> contentColor.copy(alpha = 0.06f)
        else -> Color.Transparent
    }
    val glyphColor = when {
        isClose && pressed -> Color.White.copy(alpha = 0.7f)
        isClose && hovered -> Color.White
        pressed -> contentColor.copy(alpha = contentColor.alpha * 0.6f)
        else -> contentColor
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(CaptionButtonWidth, TitleBarHeight).background(background),
    ) {
        CaptionGlyphText(button, isMaximized, glyphColor)
    }
}

@Composable
private fun CaptionGlyphText(button: WindowsCaption.Button, isMaximized: Boolean, color: Color) {
    val glyph = when (button) {
        WindowsCaption.Button.MINIMIZE -> CaptionGlyph.Minimize
        WindowsCaption.Button.MAXIMIZE -> if (isMaximized) CaptionGlyph.Restore else CaptionGlyph.Maximize
        WindowsCaption.Button.CLOSE -> CaptionGlyph.Close
    }
    val iconFont = CaptionIconFont
    if (iconFont != null) {
        Text(glyph.char.toString(), color = color, fontFamily = iconFont, fontSize = 10.sp)
    } else {
        Icon(glyph.fallback, contentDescription = null, tint = color, modifier = Modifier.size(14.dp))
    }
}

private val CloseRed = Color(0xFFC42B1C)

/** 码位在 Segoe Fluent Icons（Windows 11）与 Segoe MDL2 Assets（Windows 10）里相同。 */
private enum class CaptionGlyph(val char: Char, val fallback: ImageVector) {
    Minimize(Char(0xE921), Icons.Filled.Remove),
    Maximize(Char(0xE922), Icons.Filled.CropSquare),
    Restore(Char(0xE923), Icons.Filled.FilterNone),
    Close(Char(0xE8BB), Icons.Filled.Close),
}

/**
 * 系统标题栏按钮用的图标字体，与系统按钮的字形一致。两个都没有时用 Material 图标代替。
 * 按名字直接查 FontMgr：Compose 的 FontFamily(名字) 找不到字体时静默换成默认字体，私用区码位会画成方框。
 */
private val CaptionIconFont: FontFamily? by lazy {
    listOf("Segoe Fluent Icons", "Segoe MDL2 Assets").firstNotNullOfOrNull { name ->
        runCatching { FontMgr.default.matchFamilyStyle(name, FontStyle.NORMAL) }.getOrNull()
            ?.let { FontFamily(Typeface(it)) }
    }
}

/**
 * macOS：内容铺进标题栏，标题栏透明且不显示系统标题，红绿灯保留。这几个根面板属性由 JDK
 * 读取，窗口显示前设好即可。
 *
 * 光靠这些属性，拖动区只有系统默认的 28pt 高，且 Compose 的画布盖在上面。Skiko 的
 * disableTitleBar 把系统标题栏视图拉到 [TitleBarHeight]，在其中放一层接管拖动与双击缩放的视图，
 * 并让红绿灯在这个高度里垂直居中；进出全屏时它自己撤下与恢复这些改动。代价是标题栏这一条
 * 收不到 Compose 的点击，这里本来也只放标题文字。
 */
@Composable
private fun FrameWindowScope.MacTitleBarEffect() {
    DisposableEffect(window) {
        window.rootPane.putClientProperty("apple.awt.fullWindowContent", true)
        window.rootPane.putClientProperty("apple.awt.transparentTitleBar", true)
        window.rootPane.putClientProperty("apple.awt.windowTitleVisible", false)
        onDispose {}
    }
    // 只调一次：每调一次 Skiko 就多挂一层拖动视图与一组全屏通知的监听。它按画布找原生窗口，
    // 画布的原生层在窗口显示时才建好，之前调用什么也不做，所以先等窗口显示出来
    LaunchedEffect(window) {
        while (!window.isShowing) delay(16)
        // Skiko 在原生侧 dispatch_sync 到主队列；若在 EDT 上调用，而主线程恰好在
        // LWCToolkit.invokeAndWait 的嵌套 run loop（javaRunLoopMode，不处理主队列）里等 EDT，
        // 两边互等即死锁（#69）。放到后台线程调用，只阻塞该后台线程。
        val layer = findSkiaLayer(window)
        if (layer != null) withContext(Dispatchers.IO) { layer.disableTitleBar(TitleBarHeight.value) }
        MacOs.patchTitleBarDoubleClick()
    }
}

internal fun findSkiaLayer(container: Container): SkiaLayer? {
    for (component in container.components) {
        if (component is SkiaLayer) return component
        if (component is Container) findSkiaLayer(component)?.let { return it }
    }
    return null
}

/** 红绿灯占去左端约 70pt（Skiko 把三个按钮排在 16pt 起、间隔 20pt 的位置），标题照系统习惯居中。 */
@Composable
private fun MacTitleBar(title: String, colors: TitleBarColors) {
    val active = LocalWindowInfo.current.isWindowFocused
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .height(TitleBarHeight)
            .background(colors.container)
            .padding(horizontal = 76.dp),
    ) {
        Text(
            text = title,
            color = if (active) colors.content else colors.content.copy(alpha = 0.45f),
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
