# Piko 桌面端 release 的 ProGuard 规则。只做裁剪，不混淆：体积主要来自没用到的图标与
# Compose 组件，混淆只再省几个百分点，却让崩溃栈难读、反射查找更易出错。
-dontobfuscate

# JNA 按接口方法名反射绑定 native 函数，结构体按字段名映射内存布局。
# mediamp 用它调 kernel32 的 SetDllDirectoryW，mpv 绑定也走 JNA
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.Library { *; }
-keep class * implements com.sun.jna.Callback { *; }
-keep class * extends com.sun.jna.Structure { *; }
-dontwarn com.sun.jna.**

# mediamp：mpv 的 JNI 回调按类名与方法签名从 native 侧查找，播放器工厂与画面表面经 ServiceLoader 装载
-keep class org.openani.mediamp.** { *; }
-dontwarn org.openani.mediamp.**

# 自绘标题栏的窗口过程按名字经 MethodHandles.findVirtual 取出、交给 FFM 做 upcall，
# 代码里没有直接调用，不保留就被当作无用方法裁掉，release 包退回系统标题栏
-keepclassmembers class dev.piko.desktop.winrt.WindowsCaption {
    long frameProc(java.lang.foreign.MemorySegment, int, long, long);
    long childProc(java.lang.foreign.MemorySegment, int, long, long);
}

# 转封装读源的 AVIO 回调，同样经 findVirtual 按名字取出交给 FFM，不保留的话 release 包里片段与转码档下载全部失败
-keepclassmembers class dev.piko.desktop.media.AvioReader {
    int read(java.lang.foreign.MemorySegment, java.lang.foreign.MemorySegment, int);
    long seek(java.lang.foreign.MemorySegment, long, int);
}

# Windows SMTC 按键回调（ITypedEventHandler<SMTC, SMTCButtonPressedEventArgs>）经 findVirtual 绑定 FFM upcall，
# 不保留的话 release 包里媒体键与任务栏暂停按钮回调方法会被裁剪
-keepclassmembers class dev.piko.desktop.winrt.SmtcButtonPressedCallback {
    int queryInterface(java.lang.foreign.MemorySegment, java.lang.foreign.MemorySegment, java.lang.foreign.MemorySegment);
    int addRef(java.lang.foreign.MemorySegment);
    int release(java.lang.foreign.MemorySegment);
    int invoke(java.lang.foreign.MemorySegment, java.lang.foreign.MemorySegment, java.lang.foreign.MemorySegment);
}

# FFM 下调句柄的 MethodHandle.invokeExact 与捕获状态读取的 VarHandle.get 均属签名多态（@PolymorphicSignature），
# ProGuard 逐字核对库方法签名时会报找不到。
-dontwarn java.lang.invoke.MethodHandle
-dontwarn java.lang.invoke.VarHandle

# 触摸桥（compose-windows-touch）经反射取 Compose Desktop 的内部入口，注入 WM_POINTER 的触摸。
# 取不到时静默退回鼠标路径，release 里看不出来，所以这些成员要显式保留。
# 桥对每一层取的是 getClass() 上声明的成员，这几个类都是 final，类名照 CMP 1.13.0-rc01 的 ui-desktop 写准：
# ComposeWindow.composePanel → ComposeWindowPanel._composeContainer → ComposeContainer 的 mediator 与内容组件
# → ComposeSceneMediator 里的 scene 与场景范围。升级 CMP 后用 javap 核对这些成员是否还在原来的类上
-keepclassmembers class androidx.compose.ui.awt.ComposeWindow {
    *** composePanel;
}
-keepclassmembers class androidx.compose.ui.awt.ComposeWindowPanel {
    *** _composeContainer;
}
-keepclassmembers class androidx.compose.ui.scene.ComposeContainer {
    *** mediator;
    *** getContentComponent();
}
-keepclassmembers class androidx.compose.ui.scene.ComposeSceneMediator {
    *** scene$delegate;
    *** getSceneBoundsInPx();
    static *** access$getScene(androidx.compose.ui.scene.ComposeSceneMediator);
}
# 注入走 sendPointerEvent 的多指针重载（参数带 List）。Compose 自己的 AWT 路径只调单指针那个，
# 不写这两条的话接口与实现上的这个重载都被裁掉，release 里触摸一直退回鼠标路径。名字里的后缀是值类参数的改名摘要，随 CMP 版本变
-keepclassmembers class androidx.compose.ui.scene.ComposeScene {
    *** sendPointerEvent-UGFwazM(...);
}
-keepclassmembers class androidx.compose.ui.scene.BaseComposeScene {
    *** sendPointerEvent-UGFwazM(...);
}

# 显卡设备失效检测（GpuDeviceWatch）与桌面视频表面（PikoMpvVideoSurface）经反射取 Skiko 0.156.1 的
# FrameDriver、FrameProducer、Direct3DRenderer / MetalRenderer / LinuxOpenGLRenderer 及原生句柄与 DirectContext。
# 升级 Skiko 时同步核对这些成员仍在。
-keepclassmembers class org.jetbrains.skiko.SkiaLayer {
    *** getFrameDriver$org_jetbrains_skiko_skiko();
    *** getBackedLayer$org_jetbrains_skiko_skiko();
    *** getContentHandle();
    *** getWindowHandle();
}
-keepclassmembers class org.jetbrains.skiko.renderer.FrameDriver {
    *** getRenderer();
    static *** access$getRenderer(org.jetbrains.skiko.renderer.FrameDriver);
}
-keepclassmembers class org.jetbrains.skiko.renderer.FrameProducer {
    *** renderer;
    *** getRenderer$org_jetbrains_skiko_skiko();
}
-keepclassmembers class org.jetbrains.skiko.renderer.Direct3DRenderer {
    *** device;
    *** context;
    *** drawLock;
}
-keepclassmembers class org.jetbrains.skiko.renderer.MetalRenderer {
    *** adapter;
    *** context;
    *** drawLock;
}
-keepclassmembers class org.jetbrains.skiko.MetalAdapter {
    *** getPtr();
}
-keepclassmembers class org.jetbrains.skiko.renderer.AwtRenderer {
    *** isDisposed$org_jetbrains_skiko_skiko();
}
-keepclassmembers class org.jetbrains.skiko.renderer.AbstractOpenGLRenderer {
    *** glContext;
    *** disposeSurface();
}
-keepclassmembers class org.jetbrains.skiko.renderer.LinuxOpenGLRenderer {
    *** context;
    *** lockedDrawingSurface;
    *** frameLimiter;
    *** frameLimit;
    *** lockDrawingSurface$org_jetbrains_skiko_skiko();
    *** unlockDrawingSurface$org_jetbrains_skiko_skiko();
    *** makeCurrent$org_jetbrains_skiko_skiko();
}
-keepclassmembers class org.jetbrains.skiko.FrameLimiter {
    *** frameMillis;
}
-keep class org.jetbrains.skiko.OpenGLLibrary_jvmKt {
    public static void loadOpenGLLibrary();
}
-keep class org.jetbrains.skiko.AWTLinuxDrawingSurfaceKt {
    public static *** lockLinuxDrawingSurface(...);
    public static void unlockLinuxDrawingSurface(...);
}
-keep class org.jetbrains.skiko.renderer.LinuxOpenGLRendererKt {
    public static long access$createContext(...);
    public static void access$destroyContext(...);
}

# androidx.sqlite:sqlite-bundled：桌面 ProGuard 不自动读取 JAR 内 META-INF/proguard，须保留 JNI 注册目标类与 native 方法
-keep class androidx.sqlite.driver.bundled.** { *; }

# ServiceLoader 装载的实现类。ProGuard 不像 R8 那样自动保留 META-INF/services 里列出的类
-keep class coil3.network.okhttp.internal.OkHttpNetworkFetcherServiceLoaderTarget { *; }
-keep class io.ktor.client.engine.okhttp.OkHttpEngineContainer { *; }
-keep class io.ktor.serialization.kotlinx.json.KotlinxSerializationJsonExtensionProvider { *; }
-keep class org.slf4j.simple.SimpleServiceProvider { *; }

# kotlinx.serialization：生成的 serializer 经伴生对象的 serializer() 查找
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-keepclassmembers class * {
    *** Companion;
}
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class **$$serializer { *; }

# Ktor 与 OkHttp 引用了桌面 JVM 上不存在的可选依赖
-dontwarn io.ktor.**
-dontwarn okhttp3.internal.platform.**
-dontwarn okhttp3.internal.graal.**
-dontwarn org.graalvm.**
-dontwarn com.oracle.svm.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn org.slf4j.**
-dontwarn kotlinx.coroutines.debug.**
-dontwarn javax.annotation.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn org.jetbrains.annotations.**

# Playback event forwarding preserves the MediaMP listener.
-keepclassmembers class org.openani.mediamp.mpv.MPVHandle {
    long getPtr*(...);
    org.openani.mediamp.mpv.EventListener eventListener;
}
