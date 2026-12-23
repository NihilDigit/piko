package dev.piko.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import dev.piko.shared.log.PikoLog
import java.awt.Component
import java.awt.Container
import java.awt.Frame
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import java.awt.event.WindowStateListener
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandle
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlinx.coroutines.delay
import org.jetbrains.skia.DirectContext
import org.jetbrains.skiko.FrameLimiter
import org.jetbrains.skiko.SkiaLayer

/**
 * Linux OpenGL（GLX + X11/XWayland）最小化与休眠恢复防护（Issue #106）。
 *
 * 覆盖三条相互独立的黑屏链路：
 * 1. **Skiko `0.156.1` `SKIKO-1237` 渲染管线永久锁死**：Arch Linux 默认自带无版本号 `/usr/lib/libXrandr.so`，
 *    当显示器 DPMS 熄屏、锁屏或 XWayland 重建输出时，Skiko `display.cc` 返回 `0.0 Hz` 且 `Display.kt`
 *    Linux 分支未做下限钳制，导致 `FrameLimiter` 计算 `(1000 / 0.0).toLong() == Long.MAX_VALUE` 并进入永不退出的
 *    `preciseDelay` 死循环，进而锁死全局单例 `LinuxGLFrameBatch`。通过包装 `FrameLimiter.frameMillis` 将异常间隔
 *    钳制为 16ms（同时保留原 lambda 的刷新率采样）从源头阻断死锁。
 * 2. **XWayland / Mesa DRI3 恢复时序竞态与陈旧渲染目标**：窗口恢复时宽高未变，`AbstractOpenGLRenderer.initSurface()`
 *    不重建 `Surface`，且 XWayland `Expose` 可能早于合成器挂载 `wl_surface`。在 EDT 可重入 JAWT 表面锁内重置
 *    GL 状态、释放旧 `Surface` 并在 `0ms / 120ms / 280ms` 补帧重绘。
 * 3. **休眠显存清退与上下文重置**：检测墙钟相对单调时钟跳变（系统挂起/休眠）并在恢复时临时将 Skia
 *    `DirectContext.resourceCacheLimit` 置零再恢复以驱逐失效纹理与字形缓存；若 `glGetGraphicsResetStatus`
 *    返回非 0，则通过 [GpuDeviceWatch] 递增窗口代次彻底重建 GLX 上下文。
 */
@Composable
internal fun LinuxWindowRecoveryEffect(window: Window) {
    if (!isLinux) return

    val triggerState = androidx.compose.runtime.remember(window) { LinuxRecoveryTriggerState() }
    val suspendDetector = androidx.compose.runtime.remember(window) { SuspendClockDetector() }

    DisposableEffect(window) {
        val controller = LinuxWindowRecoveryController(window, triggerState)
        controller.install()
        onDispose { controller.dispose() }
    }

    LaunchedEffect(window) {
        while (true) {
            delay(SUSPEND_POLL_INTERVAL_MS)
            if (suspendDetector.sample(System.currentTimeMillis(), System.nanoTime())) {
                PikoLog.i(TAG, "Detected wall-clock jump on Linux (possible system suspend/resume); scheduling GL cache purge")
                SwingUtilities.invokeLater {
                    val req = triggerState.onSuspendDetected()
                    if (req != null && window.isDisplayable && window.isShowing && !isWindowIconified(window)) {
                        LinuxGlRecovery.scheduleRecovery(window, req)
                    }
                }
            }
        }
    }
}

internal data class LinuxRecoveryRequest(
    val purgeGpuCache: Boolean,
    val reason: String,
)

/**
 * 判断是否需要触发 Linux GL 表面刷新与缓存驱逐的纯状态机。
 * 覆盖最小化恢复、组件重新显示、长静置（切工作区/锁屏）后重获焦点以及系统休眠唤醒。
 */
internal class LinuxRecoveryTriggerState(
    private val idleFocusThresholdMs: Long = IDLE_FOCUS_THRESHOLD_MS,
) {
    private var minimized: Boolean = false
    private var unfocusedSinceMs: Long? = null
    private var pendingSuspendPurge: Boolean = false

    fun onMinimizedChanged(isMinimized: Boolean, nowMs: Long): LinuxRecoveryRequest? {
        val wasMinimized = minimized
        minimized = isMinimized
        if (isMinimized) {
            if (unfocusedSinceMs == null) unfocusedSinceMs = nowMs
            return null
        }
        if (!wasMinimized) return null
        unfocusedSinceMs = null
        val purge = consumeSuspendPurge()
        return LinuxRecoveryRequest(purgeGpuCache = purge, reason = "deiconified")
    }

    fun onShown(): LinuxRecoveryRequest? {
        if (minimized) return null
        unfocusedSinceMs = null
        val purge = consumeSuspendPurge()
        return LinuxRecoveryRequest(purgeGpuCache = purge, reason = "shown")
    }

    fun onFocusChanged(focused: Boolean, nowMs: Long): LinuxRecoveryRequest? {
        if (!focused) {
            if (unfocusedSinceMs == null) unfocusedSinceMs = nowMs
            return null
        }
        val lostAt = unfocusedSinceMs
        unfocusedSinceMs = null
        val purge = consumeSuspendPurge()
        val longIdle = lostAt != null && (nowMs - lostAt) >= idleFocusThresholdMs
        if (!purge && !longIdle) return null
        val reason = if (purge) "focus-after-suspend" else "focus-after-idle"
        return LinuxRecoveryRequest(purgeGpuCache = purge, reason = reason)
    }

    fun onSuspendDetected(): LinuxRecoveryRequest? {
        pendingSuspendPurge = true
        if (minimized) return null
        pendingSuspendPurge = false
        return LinuxRecoveryRequest(purgeGpuCache = true, reason = "suspend-resume")
    }

    private fun consumeSuspendPurge(): Boolean {
        val had = pendingSuspendPurge
        pendingSuspendPurge = false
        return had
    }
}

/** 通过对比墙钟与单调时钟差值识别系统挂起/休眠唤醒（墙钟推进明显快于单调时钟）。 */
internal class SuspendClockDetector(
    private val thresholdMs: Long = SUSPEND_JUMP_THRESHOLD_MS,
) {
    private var lastWallMs: Long = Long.MIN_VALUE
    private var lastMonoNanos: Long = 0L

    fun sample(wallMs: Long, monoNanos: Long): Boolean {
        if (lastWallMs == Long.MIN_VALUE) {
            lastWallMs = wallMs
            lastMonoNanos = monoNanos
            return false
        }
        val wallDeltaMs = wallMs - lastWallMs
        val monoDeltaMs = (monoNanos - lastMonoNanos) / 1_000_000L
        lastWallMs = wallMs
        lastMonoNanos = monoNanos
        // 仅正向大跨度跳变视为休眠唤醒，忽略 NTP 回调或正常调度抖动
        return wallDeltaMs > 0L && monoDeltaMs >= 0L && (wallDeltaMs - monoDeltaMs) >= thresholdMs
    }
}

/** 钳制 Skiko `FrameLimiter.frameMillis` 的返回值，阻断 `0.0 Hz -> Long.MAX_VALUE` 死锁。 */
internal fun clampLinuxFrameMillis(raw: Long): Long =
    if (raw in MIN_FRAME_MILLIS..MAX_FRAME_MILLIS) raw else FALLBACK_FRAME_MILLIS

private class LinuxWindowRecoveryController(
    private val window: Window,
    private val triggerState: LinuxRecoveryTriggerState,
) {
    private var installed = false
    private val pendingTimers = mutableListOf<Timer>()

    private val windowListener = object : WindowAdapter() {
        override fun windowIconified(e: WindowEvent?) {
            triggerState.onMinimizedChanged(isMinimized = true, nowMs = System.currentTimeMillis())
        }

        override fun windowDeiconified(e: WindowEvent?) {
            triggerState.onMinimizedChanged(isMinimized = false, nowMs = System.currentTimeMillis())
                ?.let { dispatchRecovery(it) }
        }

        override fun windowActivated(e: WindowEvent?) {
            if (!isWindowIconified(window)) {
                triggerState.onFocusChanged(focused = true, nowMs = System.currentTimeMillis())
                    ?.let { dispatchRecovery(it) }
            }
        }
    }

    private val stateListener = WindowStateListener { e ->
        val isMin = (e.newState and Frame.ICONIFIED) != 0
        triggerState.onMinimizedChanged(isMinimized = isMin, nowMs = System.currentTimeMillis())
            ?.let { dispatchRecovery(it) }
    }

    private val focusListener = object : WindowFocusListener {
        override fun windowGainedFocus(e: WindowEvent?) {
            if (!isWindowIconified(window)) {
                triggerState.onFocusChanged(focused = true, nowMs = System.currentTimeMillis())
                    ?.let { dispatchRecovery(it) }
            }
        }

        override fun windowLostFocus(e: WindowEvent?) {
            triggerState.onFocusChanged(focused = false, nowMs = System.currentTimeMillis())
        }
    }

    private val componentListener = object : ComponentAdapter() {
        override fun componentShown(e: ComponentEvent?) {
            guardLayer()
            triggerState.onShown()?.let { dispatchRecovery(it) }
        }
    }

    fun install() {
        if (installed) return
        installed = true
        window.addWindowListener(windowListener)
        window.addWindowStateListener(stateListener)
        window.addWindowFocusListener(focusListener)
        window.addComponentListener(componentListener)
        SwingUtilities.invokeLater {
            if (!installed || !window.isDisplayable) return@invokeLater
            val layer = findWindowSkiaLayer(window) ?: return@invokeLater
            LinuxGlRecovery.guardFrameLimiter(layer)
            layer.onStateChanged(SkiaLayer.PropertyKind.Renderer) { updated ->
                SwingUtilities.invokeLater {
                    if (installed && window.isDisplayable && updated.isDisplayable) {
                        LinuxGlRecovery.guardFrameLimiter(updated)
                    }
                }
            }
        }
    }

    fun dispose() {
        if (!installed) return
        installed = false
        clearTimers()
        window.removeWindowListener(windowListener)
        window.removeWindowStateListener(stateListener)
        window.removeWindowFocusListener(focusListener)
        window.removeComponentListener(componentListener)
    }

    private fun guardLayer() {
        if (!installed || !window.isDisplayable) return
        findWindowSkiaLayer(window)?.let { LinuxGlRecovery.guardFrameLimiter(it) }
    }

    private fun dispatchRecovery(request: LinuxRecoveryRequest) {
        if (!installed || !window.isDisplayable) return
        clearTimers()
        LinuxGlRecovery.performRecovery(window, request)
        // XWayland 恢复时 Expose 与首次重绘可能早于合成器完成 wl_surface 绑定，延迟补帧两次兜底
        for (delayMs in FOLLOW_UP_REDRAW_DELAYS_MS) {
            val timer = Timer(delayMs) {
                if (!installed || !window.isDisplayable || !window.isShowing || isWindowIconified(window)) return@Timer
                LinuxGlRecovery.requestRedrawOnly(window)
            }.apply {
                isRepeats = false
                start()
            }
            pendingTimers.add(timer)
        }
    }

    private fun clearTimers() {
        for (t in pendingTimers) t.stop()
        pendingTimers.clear()
    }
}

internal object LinuxGlRecovery {
    private val envLogged = AtomicBoolean(false)
    private val lastClampLogMs = AtomicLong(0L)

    private val getFrameDriver: Method? by lazy {
        runCatching { SkiaLayer::class.java.getMethod("getFrameDriver\$org_jetbrains_skiko_skiko") }.getOrNull()
    }
    private val getBackedLayer: Method? by lazy {
        runCatching { SkiaLayer::class.java.getMethod("getBackedLayer\$org_jetbrains_skiko_skiko") }.getOrNull()
    }
    private val getRenderer: Method? by lazy {
        runCatching {
            Class.forName(FRAME_DRIVER_CLASS).getDeclaredMethod("getRenderer").apply { isAccessible = true }
        }.getOrNull()
    }
    private val isDisposedMethod: Method? by lazy {
        runCatching {
            Class.forName(AWT_RENDERER_CLASS).getMethod("isDisposed\$org_jetbrains_skiko_skiko")
        }.getOrNull()
    }
    private val glContextField: Field? by lazy {
        runCatching {
            Class.forName(ABSTRACT_OPENGL_RENDERER_CLASS).getDeclaredField("glContext").apply { isAccessible = true }
        }.getOrNull()
    }
    private val disposeSurfaceMethod: Method? by lazy {
        runCatching {
            Class.forName(ABSTRACT_OPENGL_RENDERER_CLASS).getDeclaredMethod("disposeSurface").apply { isAccessible = true }
        }.getOrNull()
    }
    private val linuxContextField: Field? by lazy {
        runCatching {
            Class.forName(LINUX_OPENGL_RENDERER_CLASS).getDeclaredField("context").apply { isAccessible = true }
        }.getOrNull()
    }
    private val linuxLockedSurfaceField: Field? by lazy {
        runCatching {
            Class.forName(LINUX_OPENGL_RENDERER_CLASS).getDeclaredField("lockedDrawingSurface").apply { isAccessible = true }
        }.getOrNull()
    }
    private val linuxLockDrawingSurfaceMethod: Method? by lazy {
        runCatching {
            Class.forName(LINUX_OPENGL_RENDERER_CLASS).getMethod("lockDrawingSurface\$org_jetbrains_skiko_skiko")
        }.getOrNull()
    }
    private val linuxUnlockDrawingSurfaceMethod: Method? by lazy {
        runCatching {
            Class.forName(LINUX_OPENGL_RENDERER_CLASS).getMethod("unlockDrawingSurface\$org_jetbrains_skiko_skiko")
        }.getOrNull()
    }
    private val linuxMakeCurrentMethod: Method? by lazy {
        runCatching {
            Class.forName(LINUX_OPENGL_RENDERER_CLASS).getMethod("makeCurrent\$org_jetbrains_skiko_skiko")
        }.getOrNull()
    }
    private val linuxFrameLimiterField: Field? by lazy {
        runCatching {
            Class.forName(LINUX_OPENGL_RENDERER_CLASS).getDeclaredField("frameLimiter").apply { isAccessible = true }
        }.getOrNull()
    }
    private val linuxFrameLimitField: Field? by lazy {
        runCatching {
            Class.forName(LINUX_OPENGL_RENDERER_CLASS).getDeclaredField("frameLimit").apply { isAccessible = true }
        }.getOrNull()
    }
    private val frameLimiterMillisField: Field? by lazy {
        runCatching {
            FrameLimiter::class.java.getDeclaredField("frameMillis").apply { isAccessible = true }
        }.getOrNull()
    }

    /** 为 [FrameLimiter] 的 `frameMillis` 安装区间钳制包装（幂等），用于单测与运行期复用。 */
    internal fun installFrameMillisGuard(
        limiter: FrameLimiter,
        onClamped: (raw: Long, clamped: Long) -> Unit = ::logClampedFrameMillis,
    ): Boolean {
        val field = frameLimiterMillisField ?: return false
        return runCatching {
            val current = field.get(limiter)
            if (current is ClampedFrameMillis) return@runCatching true
            @Suppress("UNCHECKED_CAST")
            val original = current as? Function0<Long> ?: return@runCatching false
            field.set(limiter, ClampedFrameMillis(original, onClamped))
            true
        }.onFailure {
            PikoLog.w(TAG, "Failed to install Linux FrameLimiter guard", it)
        }.getOrDefault(false)
    }

    /** 仅在 EDT 调用：为当前 `LinuxOpenGLRenderer` 的 `FrameLimiter` 安装防 0.0 Hz 死锁钳制。 */
    fun guardFrameLimiter(layer: SkiaLayer) {
        if (!isLinux || !SwingUtilities.isEventDispatchThread() || !layer.isDisplayable) return
        logLinuxEnvironmentOnce(layer)
        val renderer = resolveLinuxRenderer(layer) ?: return
        val limiter = runCatching { linuxFrameLimiterField?.get(renderer) as? FrameLimiter }.getOrNull() ?: return
        installFrameMillisGuard(limiter)
        val currentLimit = runCatching { linuxFrameLimitField?.getDouble(renderer) ?: 60.0 }.getOrDefault(60.0)
        if (currentLimit <= 0.0) {
            PikoLog.w(TAG, "LinuxOpenGLRenderer reported non-positive frameLimit ($currentLimit Hz); guarded by FrameLimiter clamp")
        }
    }

    fun scheduleRecovery(window: Window, request: LinuxRecoveryRequest) {
        if (!isLinux) return
        val run = {
            if (window.isDisplayable && window.isShowing && !isWindowIconified(window)) {
                performRecovery(window, request)
            }
        }
        if (SwingUtilities.isEventDispatchThread()) run() else SwingUtilities.invokeLater(run)
    }

    /** 仅触发重绘，用于延迟补帧阶段。 */
    fun requestRedrawOnly(window: Window) {
        if (!isLinux || !SwingUtilities.isEventDispatchThread()) return
        if (!window.isDisplayable || !window.isShowing || isWindowIconified(window)) return
        val layer = findWindowSkiaLayer(window) ?: return
        if (!layer.isDisplayable || !layer.isShowing) return
        val backedLayer = resolveBackedLayer(layer)
        backedLayer?.repaint()
        runCatching { layer.needRender(throttledToVsync = false) }
    }

    fun performRecovery(window: Window, request: LinuxRecoveryRequest) {
        if (!isLinux || !SwingUtilities.isEventDispatchThread()) return
        if (!window.isDisplayable || !window.isShowing || isWindowIconified(window)) return
        val layer = findWindowSkiaLayer(window) ?: return
        if (!layer.isDisplayable || !layer.isShowing) return
        val backedLayer = resolveBackedLayer(layer) ?: return
        if (!backedLayer.isDisplayable) return

        guardFrameLimiter(layer)

        val renderer = resolveLinuxRenderer(layer)
        if (renderer == null) {
            // 软件渲染（如 --disable-gpu）或尚未初始化：直接触发重绘即可
            backedLayer.repaint()
            runCatching { layer.needRender(throttledToVsync = false) }
            return
        }

        val directContext = runCatching { glContextField?.get(renderer) as? DirectContext }.getOrNull()
        if (directContext == null || directContext.isClosed) {
            backedLayer.repaint()
            runCatching { layer.needRender(throttledToVsync = false) }
            return
        }

        val lockField = linuxLockedSurfaceField ?: return
        val lockMethod = linuxLockDrawingSurfaceMethod ?: return
        val unlockMethod = linuxUnlockDrawingSurfaceMethod ?: return
        val makeCurrentMethod = linuxMakeCurrentMethod ?: return
        val liveCtx = runCatching { linuxContextField?.getLong(renderer) ?: 0L }.getOrDefault(0L)
        if (liveCtx == 0L) return

        val alreadyLocked = runCatching { lockField.get(renderer) != null }.getOrDefault(false)
        var lockedHere = false
        var contextLostStatus = 0
        try {
            if (!alreadyLocked) {
                if (lockMethod.invoke(renderer) == null) return
                lockedHere = true
            }
            makeCurrentMethod.invoke(renderer)

            val resetStatus = LinuxGlResetNative.getGraphicsResetStatus()
            if (resetStatus != 0) {
                contextLostStatus = resetStatus
            } else {
                LinuxGlResetNative.bindDefaultFramebuffer()
                if (!directContext.isClosed) {
                    directContext.resetGLAll()
                    if (request.purgeGpuCache) {
                        val savedLimit = directContext.resourceCacheLimit
                        directContext.resourceCacheLimit = 0L
                        directContext.resourceCacheLimit = savedLimit
                        PikoLog.i(TAG, "Purged Skia GL resource cache after ${request.reason}")
                    }
                    // 必须在当前窗口 makeCurrent() 生效期内释放旧 Surface，避免多窗口误触其他 GLXContext
                    runCatching { disposeSurfaceMethod?.invoke(renderer) }
                        .onFailure { PikoLog.w(TAG, "Failed to dispose stale Linux GL surface on ${request.reason}", it) }
                }
            }
        } catch (e: Throwable) {
            PikoLog.w(TAG, "Linux GL recovery failed on ${request.reason}", e)
        } finally {
            if (lockedHere) {
                runCatching { unlockMethod.invoke(renderer) }
            }
        }

        if (contextLostStatus != 0) {
            GpuDeviceWatch.reportLinuxContextReset(contextLostStatus, request.reason)
            return
        }

        backedLayer.repaint()
        runCatching { layer.needRender(throttledToVsync = false) }
    }

    private fun resolveLinuxRenderer(layer: SkiaLayer): Any? {
        val driver = runCatching { getFrameDriver?.invoke(layer) }.getOrNull() ?: return null
        val renderer = runCatching { getRenderer?.invoke(driver) }.getOrNull() ?: return null
        if (renderer.javaClass.name != LINUX_OPENGL_RENDERER_CLASS) return null
        val disposed = runCatching { isDisposedMethod?.invoke(renderer) as? Boolean ?: true }.getOrDefault(true)
        if (disposed) return null
        return renderer
    }

    private fun resolveBackedLayer(layer: SkiaLayer): Component? =
        runCatching { getBackedLayer?.invoke(layer) as? Component }.getOrNull()

    private fun logLinuxEnvironmentOnce(layer: SkiaLayer) {
        if (!envLogged.compareAndSet(false, true)) return
        val session = System.getenv("XDG_SESSION_TYPE")?.ifBlank { "unknown" } ?: "unknown"
        val desktop = System.getenv("XDG_CURRENT_DESKTOP")?.ifBlank { "unknown" } ?: "unknown"
        PikoLog.i(TAG, "Linux renderer initialized: api=${layer.renderApi}, session=$session, desktop=$desktop")
    }

    private fun logClampedFrameMillis(raw: Long, clamped: Long) {
        val now = System.currentTimeMillis()
        val prev = lastClampLogMs.get()
        if (now - prev >= CLAMP_LOG_DEBOUNCE_MS && lastClampLogMs.compareAndSet(prev, now)) {
            PikoLog.w(TAG, "Clamped abnormal Linux FrameLimiter interval (${raw}ms -> ${clamped}ms); prevented SKIKO-1237 stall")
        }
    }
}

private class ClampedFrameMillis(
    private val delegate: Function0<Long>,
    private val onClamped: (raw: Long, clamped: Long) -> Unit,
) : Function0<Long> {
    override fun invoke(): Long {
        val raw = delegate.invoke()
        val clamped = clampLinuxFrameMillis(raw)
        if (clamped != raw) onClamped(raw, clamped)
        return clamped
    }
}

private object LinuxGlResetNative {
    private const val GL_FRAMEBUFFER = 0x8D40

    private val libGl: SymbolLookup? by lazy {
        if (!isLinux) return@lazy null
        runCatching { SymbolLookup.libraryLookup("libGL.so.1", Arena.global()) }.getOrNull()
    }

    private val glxGetProcAddress: MethodHandle? by lazy {
        val lookup = libGl ?: return@lazy null
        val sym = lookup.find("glXGetProcAddressARB").or { lookup.find("glXGetProcAddress") }.orElse(null)
            ?: return@lazy null
        Linker.nativeLinker().downcallHandle(sym, FunctionDescriptor.of(ADDRESS, ADDRESS))
    }

    private fun resolveGlSymbol(name: String): MemorySegment {
        val lookup = libGl ?: return MemorySegment.NULL
        val viaProc = runCatching {
            val getProc = glxGetProcAddress ?: return@runCatching MemorySegment.NULL
            Arena.ofConfined().use { arena ->
                getProc.invokeExact(arena.allocateFrom(name)) as MemorySegment
            }
        }.getOrDefault(MemorySegment.NULL)
        if (viaProc != MemorySegment.NULL) return viaProc
        return lookup.find(name).orElse(MemorySegment.NULL)
    }

    private val glBindFramebufferHandle: MethodHandle? by lazy {
        val addr = resolveGlSymbol("glBindFramebuffer")
            .takeIf { it != MemorySegment.NULL }
            ?: resolveGlSymbol("glBindFramebufferEXT")
        if (addr == MemorySegment.NULL) null
        else Linker.nativeLinker().downcallHandle(addr, FunctionDescriptor.ofVoid(JAVA_INT, JAVA_INT))
    }

    private val glGetGraphicsResetStatusHandle: MethodHandle? by lazy {
        val addr = resolveGlSymbol("glGetGraphicsResetStatusARB")
            .takeIf { it != MemorySegment.NULL }
            ?: resolveGlSymbol("glGetGraphicsResetStatus").takeIf { it != MemorySegment.NULL }
            ?: resolveGlSymbol("glGetGraphicsResetStatusKHR")
        if (addr == MemorySegment.NULL) null
        else Linker.nativeLinker().downcallHandle(addr, FunctionDescriptor.of(JAVA_INT))
    }

    fun bindDefaultFramebuffer(): Boolean {
        val handle = glBindFramebufferHandle ?: return false
        return runCatching {
            handle.invokeExact(GL_FRAMEBUFFER, 0)
            true
        }.getOrDefault(false)
    }

    /** 必须在当前 GLX 上下文 `makeCurrent()` 生效期内调用；返回 `0` 表示 `GL_NO_ERROR` 或驱动不支持查询。 */
    fun getGraphicsResetStatus(): Int {
        val handle = glGetGraphicsResetStatusHandle ?: return 0
        return runCatching { handle.invokeExact() as Int }.getOrDefault(0)
    }
}

private fun isWindowIconified(window: Window): Boolean =
    window is Frame && (window.extendedState and Frame.ICONIFIED) != 0

private fun findWindowSkiaLayer(container: Container): SkiaLayer? {
    for (child in container.components) {
        if (child is SkiaLayer) return child
        if (child is Container) findWindowSkiaLayer(child)?.let { return it }
    }
    return null
}

private const val TAG = "Gpu"
private const val FRAME_DRIVER_CLASS = "org.jetbrains.skiko.renderer.FrameDriver"
private const val AWT_RENDERER_CLASS = "org.jetbrains.skiko.renderer.AwtRenderer"
private const val ABSTRACT_OPENGL_RENDERER_CLASS = "org.jetbrains.skiko.renderer.AbstractOpenGLRenderer"
private const val LINUX_OPENGL_RENDERER_CLASS = "org.jetbrains.skiko.renderer.LinuxOpenGLRenderer"
private const val MIN_FRAME_MILLIS = 1L
private const val MAX_FRAME_MILLIS = 250L
private const val FALLBACK_FRAME_MILLIS = 16L
private const val IDLE_FOCUS_THRESHOLD_MS = 10_000L
private const val SUSPEND_POLL_INTERVAL_MS = 5_000L
private const val SUSPEND_JUMP_THRESHOLD_MS = 10_000L
private const val CLAMP_LOG_DEBOUNCE_MS = 30_000L
private val FOLLOW_UP_REDRAW_DELAYS_MS = intArrayOf(120, 280)
