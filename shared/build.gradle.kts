plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

val enableAndroid: Boolean = providers.gradleProperty("piko.enableAndroid").map { it.toBoolean() }.orNull
    ?: providers.gradleProperty("piko.desktopOnly").map { !it.toBoolean() }.orNull
    ?: (
        (
            providers.environmentVariable("CI").orNull.equals("true", ignoreCase = true) &&
                (!providers.environmentVariable("ANDROID_HOME").orNull.isNullOrBlank() ||
                    !providers.environmentVariable("ANDROID_SDK_ROOT").orNull.isNullOrBlank())
        ) ||
            providers.gradleProperty("android.injected.invoked.from.ide").orNull.equals("true", ignoreCase = true) ||
            gradle.startParameter.taskNames.any {
                it.startsWith(":app:") || it == ":app" ||
                    it.contains("Android", ignoreCase = true) ||
                    it.contains("Debug", ignoreCase = true) ||
                    it.contains("assembleRelease", ignoreCase = true) ||
                    it.contains("bundleRelease", ignoreCase = true)
            }
        )
if (enableAndroid) {
    pluginManager.apply("com.android.kotlin.multiplatform.library")
}
val enableIosTargets = providers.gradleProperty("piko.enableIos")
    .map { it.toBoolean() }
    .orElse(providers.systemProperty("os.name").map { it.startsWith("Mac", ignoreCase = true) })
    .get()
val isWindowsArm64 = providers.systemProperty("os.name").map { it.startsWith("Windows", ignoreCase = true) }.get() &&
    providers.systemProperty("os.arch").map { it.equals("aarch64", ignoreCase = true) || it.equals("arm64", ignoreCase = true) }.get()
val isMacOsX64 = providers.systemProperty("os.name").map { it.startsWith("Mac", ignoreCase = true) }.get() &&
    (
        providers.systemProperty("os.arch").map { !it.equals("aarch64", ignoreCase = true) && !it.equals("arm64", ignoreCase = true) }.get() ||
            providers.gradleProperty("piko.buildSqliteMacX64").map { it.toBoolean() }.getOrElse(false)
        )

kotlin {
    if (enableAndroid) {
        (this as org.gradle.api.plugins.ExtensionAware).extensions.configure<com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget>("android") {
            namespace = "dev.piko.shared"
            compileSdk {
                version = release(37) { minorApiLevel = 1 }
            }
            minSdk = 26
        }
    }
    jvm("desktop") {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        }
    }
    if (enableIosTargets) {
        listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
            target.binaries.configureEach {
                freeCompilerArgs += "-Xoverride-konan-properties=minVersion.ios=15.0"
            }
        }
    }

    // Android 与 Desktop 都是 JVM：用得到 java.net 的代码（代理选择）放在 jvmShared，只写一份
    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            group("jvmShared") {
                withCompilations {
                    it.platformType == org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.jvm ||
                        it.platformType == org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.androidJvm
                }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            // 下载任务表以 JSON 存入偏好。SDK 以 implementation 声明它，不会传递过来
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlinx.io.core)
            // PikPakClient 的构造参数里有 HttpClient，SDK 却只把 Ktor 声明为 runtime 依赖
            implementation(libs.ktor.client.core)
            // state holder 的公开 API 直接暴露 Compose 的 State，消费方要拿得到这些类型
            api(libs.cmp.runtime)
            api(libs.pikpak.kotlin)
            // 本机回环代理的服务端：只需 GET/HEAD 加 Range，原始 socket 足够
            implementation(libs.ktor.network)
            // 纯 Kotlin Multiplatform Markdown AST 解析器（GFM 表格、删除线、任务列表、自动链接）
            implementation(libs.jetbrains.markdown)
            // 全平台统一使用 AndroidX sqlite-bundled（Android、Desktop、iOS 共享现代 SQLite 3.50.1 引擎）
            implementation(libs.androidx.sqlite.bundled)
        }
        getByName("jvmSharedMain").dependencies {
            implementation(libs.anitomyj)
        }
        getByName("desktopMain").dependencies {
            if (isWindowsArm64 || isMacOsX64) {
                runtimeOnly(project(":sqlite-woa64"))
            }
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.ktor.client.mock)
        }
        if (enableIosTargets) {
            iosMain.dependencies {
                implementation(libs.ktor.client.darwin)
            }
        }
        // 冒烟测试用 MockEngine 顶替 PikPak 的 API 与 CDN，SDK 的请求、鉴权与解析仍走真实代码
        getByName("desktopTest").dependencies {
            implementation(libs.ktor.client.mock)
            implementation(libs.kotlinx.serialization.json)
            // 只给本机手动跑的 MetaTube 联调（MetaTubeLiveProbe）用，与两端传入的引擎相同
            implementation(libs.ktor.client.okhttp)
        }
    }
}

val lowHeapTest = providers.gradleProperty("pikoTestLowHeap").isPresent
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    // 短生命周期单元测试关闭 C2 JIT，并按半数逻辑核并行（8cx Gen 3 上为 4，正好吃满 4 颗性能大核）
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
    jvmArgs("-XX:TieredStopAtLevel=1", "-XX:+UseParallelGC", "--enable-native-access=ALL-UNNAMED")
    if (lowHeapTest) {
        maxHeapSize = "256m"
        systemProperty("piko.test.lowheap", "true")
    } else {
        maxHeapSize = "512m"
    }
}
