package dev.piko.desktop

import dev.piko.shared.log.PikoLog
import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.openani.mediamp.mpv.MpvMediampPlayer

private const val LINUX_RTLD_NOW_GLOBAL = 0x0002 or 0x0100

@Volatile
private var preloadedLinuxSqliteHandle: MemorySegment? = null

private val bundledResources: File?
    get() = System.getProperty("compose.application.resources.dir")?.let(::File)

/**
 * JNA 的 jnidispatch 默认每次启动都从 jar 解压到 `%TEMP%\jna-*` 再载入（mediamp 准备 mpv 时经它调 SetDllDirectoryW）。
 * 安装包把同一个 jar 里的那份放在资源目录的 jna 下（见 build.gradle.kts 的 bundledAppResources），这里指过去并禁止解压。
 * 在代码里设而不写进 jvmArgs：jvmArgs 也给 `:desktopApp:run`，那里没有 $APPDIR 可展开，禁了解压 JNA 就整个载不起来。
 * 必须赶在任何 JNA 类初始化之前：Native 在静态初始化时读这两个属性。资源目录里没有时（开发版、测试）沿用默认行为。
 */
internal fun useBundledJnaDispatch() {
    val dir = bundledResources?.resolve("jna") ?: return
    if (!dir.resolve(System.mapLibraryName("jnidispatch")).isFile) return
    System.setProperty("jna.boot.library.path", dir.absolutePath)
    System.setProperty("jna.nounpack", "true")
}

/**
 * 安装包在构建期将当前架构的 `androidx.sqlite:sqlite-bundled` 原生库预提取至单一规范路径
 * `resources/sqlite/<sqliteJni>`，启动时指向该规范文件以跳过运行期临时目录解压。
 * Linux 下赶在 AWT/Skiko/libmpv 与驱动初始化前经 Java 25 FFM 以 `RTLD_NOW | RTLD_GLOBAL`
 * 预加载同一规范路径，防止宿主其他原生库引入的系统 `libsqlite3.so` 劫持 PLT 符号导致段错误。
 */
internal fun useBundledSqlite() {
    val dir = bundledResources?.resolve("sqlite") ?: return
    val libName = System.mapLibraryName("sqliteJni")
    val candidate = dir.resolve(libName)
    if (!candidate.isFile) return
    val canonicalFile = runCatching { candidate.canonicalFile }.getOrElse { candidate.absoluteFile }
    System.setProperty("androidx.sqlite.driver.bundled.path", canonicalFile.parentFile.absolutePath)
    System.setProperty("androidx.sqlite.driver.bundled.name", canonicalFile.name)
    if (isLinux) {
        preloadLinuxSqliteLibrary(canonicalFile.absolutePath)
    }
}

private fun preloadLinuxSqliteLibrary(canonicalPath: String) {
    if (preloadedLinuxSqliteHandle != null) return
    runCatching {
        val linker = Linker.nativeLinker()
        val lookup = linker.defaultLookup()
        val dlopenSym = lookup.find("dlopen").orElse(null) ?: run {
            PikoLog.w("SQLite", "POSIX dlopen symbol unavailable; skipping RTLD_NOW|RTLD_GLOBAL preload")
            return
        }
        val dlerrorSym = lookup.find("dlerror").orElse(null)
        val dlopen = linker.downcallHandle(dlopenSym, FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT))
        val dlerror = dlerrorSym?.let { linker.downcallHandle(it, FunctionDescriptor.of(ADDRESS)) }
        Arena.ofConfined().use { arena ->
            val pathSeg = arena.allocateFrom(canonicalPath)
            val handle = dlopen.invokeExact(pathSeg, LINUX_RTLD_NOW_GLOBAL) as MemorySegment
            if (handle == MemorySegment.NULL) {
                val errMsg = dlerror?.let {
                    val ptr = it.invokeExact() as MemorySegment
                    if (ptr == MemorySegment.NULL) null else ptr.reinterpret(4096).getString(0)
                }
                PikoLog.w("SQLite", "Failed to preload $canonicalPath via dlopen(RTLD_NOW|RTLD_GLOBAL): ${errMsg ?: "unknown error"}")
            } else {
                preloadedLinuxSqliteHandle = handle
            }
        }
    }.onFailure { err ->
        PikoLog.w("SQLite", "Exception while preloading bundled SQLite library $canonicalPath on Linux", err)
    }
}

/**
 * 安装包把 mpv 与 FFmpeg 的原生库放在资源目录的 mpv 子目录里，指给 mediamp，免得它把库从 jar 解压到新的临时目录。
 *
 * 指过去时 mediamp 会校验并加载封装层，连带 mpv 与 FFmpeg 一串依赖，实测约 100 至 150 毫秒，所以启动时放后台线程做，
 * 不挡首帧；建播放器之前再经 [ensure] 等它做完。不等的话，后台还没做完时建出的播放器找不到运行库：
 * 安装包的类路径里没有 mpv 运行库的 jar，mediamp 退不到解压那条路，直接报错。
 */
object BundledMpvRuntime {
    private val started = AtomicBoolean(false)
    private val done = CountDownLatch(1)

    fun prepareInBackground() {
        if (!started.compareAndSet(false, true)) return
        Thread({
            try {
                prepare()
            } finally {
                done.countDown()
            }
        }, "Piko-Mpv-Setup").apply { isDaemon = true; start() }
    }

    private fun prepare() {
        // 赶在 libmediampv / libmpv / libavutil 加载前预载宿主 libva，避免与随包旧版 libva 产生 VA-API 驱动 ABI 冲突
        LinuxDesktop.preloadHostLibva()
        val dir = bundledResources?.resolve("mpv") ?: return
        // Windows 上是 mediampv.dll，macOS 上是 libmediampv.dylib，Linux 上是 libmediampv.so
        if (!dir.resolve(System.mapLibraryName("mediampv")).isFile) return
        runCatching { MpvMediampPlayer.prepareLibraries(dir.absolutePath, false) }
            .onFailure { PikoLog.w("Player", "Failed to prepare bundled mpv native libraries from ${dir.absolutePath}", it) }
    }

    /**
     * 等到运行库准备好（或确认没有捆绑的运行库）。会在组合期间的界面线程上调：通常早已做完、当场返回；
     * 限时等待是怕磁盘或杀毒扫描把加载拖得很久，超时就照常建播放器，由 mediamp 按原来的错误报出来，而不是卡住界面。
     */
    fun ensure(timeoutMillis: Long = 3_000) {
        prepareInBackground()
        if (!done.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
            PikoLog.w("Player", "Timed out waiting ${timeoutMillis}ms for bundled mpv native libraries to prepare")
        }
    }

    val isPrepared: Boolean get() = done.count == 0L
}
