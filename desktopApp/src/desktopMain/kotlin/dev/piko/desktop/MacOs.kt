package dev.piko.desktop

import dev.piko.shared.log.PikoLog
import dev.piko.shared.media.cache.FileCloneOutcome
import java.awt.Desktop
import java.awt.Taskbar
import java.awt.Window
import java.awt.desktop.AppReopenedListener
import java.io.File
import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.StructLayout
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandle
import java.lang.invoke.VarHandle
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.RootPaneContainer

internal val isMacOs: Boolean = System.getProperty("os.name").startsWith("Mac")

/**
 * macOS 经 Apple 事件而不是启动参数交来应用级请求，要在 main 里尽早接上：
 * - 点开 magnet: 链接时，URL 以 openURI 事件送达，无论 Piko 是刚被拉起还是已在运行。
 * - 双击或拖到 Dock 图标上的 .torrent 以 openFiles 事件送达，同样不进启动参数。
 * - Cmd+Q 与 Dock 菜单的「退出」默认直接结束进程，会绕过关窗时「传输未完藏进后台」的判断，
 *   这里先拦下，交给 [onQuit] 按关窗的规则处理。
 * - 窗口藏起来之后点 Dock 图标，系统只发 reopen 事件，不会自己把窗口叫回来。
 *
 * 回调在 AWT 的事件线程上，也就是 Compose 的界面线程，里面不做读文件这类阻塞的事，交给调用方挪到后台。
 */
internal fun installMacHandlers(
    onOpenUri: (String) -> Unit,
    onOpenFiles: (List<File>) -> Unit,
    onQuit: () -> Unit,
    onReopen: () -> Unit,
) {
    if (!isMacOs || !Desktop.isDesktopSupported()) return
    val desktop = Desktop.getDesktop()
    if (desktop.isSupported(Desktop.Action.APP_OPEN_URI)) {
        desktop.setOpenURIHandler { event -> onOpenUri(event.uri.toString()) }
    }
    if (desktop.isSupported(Desktop.Action.APP_OPEN_FILE)) {
        desktop.setOpenFileHandler { event -> onOpenFiles(event.files) }
    }
    if (desktop.isSupported(Desktop.Action.APP_QUIT_HANDLER)) {
        desktop.setQuitHandler { _, response ->
            response.cancelQuit()
            onQuit()
        }
    }
    if (desktop.isSupported(Desktop.Action.APP_EVENT_REOPENED)) {
        desktop.addAppEventListener(AppReopenedListener { onReopen() })
    }
}

/** macOS 上与 WinRTSupport 对应的系统能力。调用方先判断 [isMacOs]。 */
internal object MacOs {
    private const val TAG = "MacOS"

    /**
     * 系统通知。经 osascript 发出，通知中心里署名为「脚本编辑器」：以 Piko 自己的名义发要用
     * UNUserNotificationCenter，它只认签过名的 bundle，现在的包没有签名。
     */
    fun showNotification(title: String, message: String): Boolean = runCatching {
        val script = "display notification ${appleScriptString(message)} with title ${appleScriptString(title)}"
        val process = ProcessBuilder("osascript", "-e", script)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start()
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return@runCatching false
        }
        process.exitValue() == 0
    }.onFailure { PikoLog.w(TAG, "Failed to show macOS notification via osascript", it) }
        .getOrDefault(false)

    private fun appleScriptString(text: String): String =
        "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /**
     * 阻止显示器与系统休眠，直到返回值被关闭。caffeinate 带 -w 盯着本进程，Piko 崩溃时它也跟着退出，
     * 不会留下一个一直不让睡的进程。
     */
    fun preventSleep(): AutoCloseable? = runCatching {
        val process = ProcessBuilder("caffeinate", "-d", "-i", "-w", ProcessHandle.current().pid().toString()).start()
        AutoCloseable { process.destroy() }
    }.onFailure { PikoLog.w(TAG, "Failed to start caffeinate sleep lock", it) }
        .getOrNull()

    /** 在 Finder 里打开所在文件夹并选中该文件。 */
    fun revealInFinder(file: File) {
        runCatching { ProcessBuilder("open", "-R", file.absolutePath).start() }
            .onFailure { PikoLog.w(TAG, "Failed to reveal file in Finder", it) }
    }

    /** 标题栏与窗口边框的深浅。JDK 在 macOS 上读根面板的这个属性，设成 NSAppearance 的名字。 */
    fun setWindowAppearance(window: Window, dark: Boolean) {
        val rootPane = (window as? RootPaneContainer)?.rootPane ?: return
        rootPane.putClientProperty("apple.awt.windowAppearance", if (dark) "NSAppearanceNameDarkAqua" else "NSAppearanceNameAqua")
    }

    private const val CLONE_NOFOLLOW = 1
    private const val MACOS_EXDEV = 18
    private const val MACOS_EINVAL = 22
    private const val MACOS_ENOTSUP = 45
    private const val MACOS_EOPNOTSUPP = 102

    internal fun mapCloneErrno(rc: Int): FileCloneOutcome = when (rc) {
        0 -> FileCloneOutcome.Cloned
        MACOS_EXDEV, MACOS_ENOTSUP, MACOS_EOPNOTSUPP, MACOS_EINVAL -> FileCloneOutcome.Unsupported
        else -> throw IOException("APFS clonefile failed (errno=$rc)")
    }

    private const val DOCK_UNSET = Int.MIN_VALUE

    // Dock 进度通过 AWT Taskbar 同步派发至 AppKit 主线程，放到后台单线程合并最新进度执行以防队列堆积或阻塞 Swing EDT。
    private val dockProgressExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Piko-MacDock").apply { isDaemon = true }
    }
    private val pendingDockPercent = AtomicInteger(DOCK_UNSET)
    private val dockUpdateScheduled = AtomicBoolean(false)
    @Volatile
    private var lastAppliedDockPercent = DOCK_UNSET

    private val capturedStateLayout: StructLayout by lazy { Linker.Option.captureStateLayout() }
    private val errnoHandle: VarHandle by lazy {
        capturedStateLayout.varHandle(MemoryLayout.PathElement.groupElement("errno"))
    }
    private val cloneFileHandle: MethodHandle? by lazy {
        if (!isMacOs) return@lazy null
        runCatching {
            val linker = Linker.nativeLinker()
            val symbol = linker.defaultLookup().find("clonefile").orElse(null) ?: return@runCatching null
            linker.downcallHandle(
                symbol,
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT),
                Linker.Option.captureCallState("errno"),
            )
        }.onFailure { PikoLog.w(TAG, "Failed to bind macOS clonefile via FFM", it) }
            .getOrNull()
    }

    /**
     * 通过 macOS APFS `clonefile(src, dst, CLONE_NOFOLLOW)` 执行非破坏性写时复制克隆。
     * 返回 `0` 表示克隆成功；失败时返回 POSIX `errno`（如 `EXDEV=18`、`ENOTSUP=45` 可透明回退拷贝，
     * `ENOSPC=28`、`EACCES=13` 由调用方直接上报存储错误）。
     */
    fun tryCloneFile(src: String, dst: String): Int {
        if (!isMacOs) return MACOS_ENOTSUP
        val handle = cloneFileHandle ?: return MACOS_ENOTSUP
        return runCatching {
            Arena.ofConfined().use { arena ->
                val state = arena.allocate(capturedStateLayout)
                val srcSeg = arena.allocateFrom(src)
                val dstSeg = arena.allocateFrom(dst)
                val rc = handle.invokeExact(state, srcSeg, dstSeg, CLONE_NOFOLLOW) as Int
                if (rc == 0) {
                    0
                } else {
                    (errnoHandle.get(state, 0L) as Int).takeIf { it > 0 } ?: MACOS_ENOTSUP
                }
            }
        }.onFailure { PikoLog.w(TAG, "FFM clonefile invocation failed", it) }
            .getOrDefault(MACOS_ENOTSUP)
    }

    /** Dock 图标上的进度条。[percent] 为 null 时隐藏；Dock 没有不确定进度的样式。 */
    fun setDockProgress(percent: Int?) {
        if (!isMacOs) return
        val target = percent?.coerceIn(0, 100) ?: -1
        pendingDockPercent.set(target)
        scheduleDockDrain()
    }

    private fun scheduleDockDrain() {
        if (!dockUpdateScheduled.compareAndSet(false, true)) return
        dockProgressExecutor.execute {
            try {
                while (true) {
                    val next = pendingDockPercent.getAndSet(DOCK_UNSET)
                    if (next == DOCK_UNSET) break
                    if (next == lastAppliedDockPercent) continue
                    lastAppliedDockPercent = next
                    runCatching {
                        if (!Taskbar.isTaskbarSupported()) return@runCatching
                        val taskbar = Taskbar.getTaskbar()
                        if (!taskbar.isSupported(Taskbar.Feature.PROGRESS_VALUE)) return@runCatching
                        taskbar.setProgressValue(next)
                    }
                }
            } finally {
                dockUpdateScheduled.set(false)
                val raced = pendingDockPercent.get()
                if (raced != DOCK_UNSET && raced != lastAppliedDockPercent) {
                    scheduleDockDrain()
                }
            }
        }
    }

    private var titleBarDoubleClickPatched = false

    /**
     * 修复 Skiko `disableTitleBar` 在 macOS 上双击标题栏放大后立刻缩回的缺陷：
     * Skiko 的 `WindowDragView`（挂在 `NSTitlebarView` 内的子视图）在 `-mouseUp:` 中先判断
     * `event.clickCount == 2` 主动调用 `[self.window performZoom:nil]`，紧接着又调用 `[super mouseUp:event]`
     * 将双击事件沿响应链继续派发给 `NSTitlebarView` / `NSThemeFrame`，触发 macOS 原生标题栏双击缩放/填充，
     * 导致窗口连续缩放两次（先放大、再还原）。
     *
     * 将 `WindowDragView` 的 `-mouseUp:` 替换为父类 `NSView`（即 `NSResponder`）的默认实现后，
     * 双击事件只经响应链交由 `NSThemeFrame` 处理一次，同时完整遵循 macOS 系统设置中的标题栏双击行为
     * （填充 / 缩放 / 最小化 / 无操作），且不影响 `WindowDragView` 的 `-mouseDown:` 窗口拖动。
     */
    @Synchronized
    fun patchTitleBarDoubleClick() {
        if (!isMacOs || titleBarDoubleClickPatched) return
        runCatching {
            if (MacObjc.replaceInstanceMethodWithSuperclass("WindowDragView", "NSView", "mouseUp:")) {
                titleBarDoubleClickPatched = true
            }
        }.onFailure { PikoLog.w(TAG, "Failed to patch Skiko WindowDragView mouseUp: double-zoom workaround", it) }
    }

}
