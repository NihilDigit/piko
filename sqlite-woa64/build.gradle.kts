import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.TaskAction
import org.gradle.jvm.tasks.Jar
import org.gradle.language.jvm.tasks.ProcessResources
import org.gradle.process.ExecOperations

plugins {
    `java-library`
}

// 与 gradle/libs.versions.toml 中的 androidx.sqlite:sqlite-bundled:2.7.1 严格锁定同一组上游源码。
// 升级 androidxSqlite 时须同步核对 sqliteJni.dll 内的 SQLite 版本号、sqlite_bindings.cpp 提交与编译宏。
val sqliteVersion = "3.50.1"
val sqliteAmalgamationYear = "2025"
val sqliteAmalgamationVersion = "3500100"
val sqliteAmalgamationSha256 = "41716b44ac8777188c4c3f1f370f01c9cb9e3b6428eb5c981d086c35de2d9d3f"

val bindingSqliteVersion = "2.7.1"
val bindingCommit = "3f550ad6efc21e522bc46fe2875bf7a6e7b28170"
val bindingPath = "sqlite/sqlite-bundled/src/jvmAndAndroidMain/jni/sqlite_bindings.cpp"
val bindingSha256 = "f9f4747111a6635dffd5991126247ca0f2f6c851de1eaf4add3866a0518ac2e0"

val isWindowsHost = providers.systemProperty("os.name")
    .map { it.startsWith("Windows", ignoreCase = true) }
    .get()
val isMacHost = providers.systemProperty("os.name")
    .map { it.startsWith("Mac", ignoreCase = true) }
    .get()
val isArm64Host = providers.systemProperty("os.arch")
    .map { it.equals("aarch64", ignoreCase = true) || it.equals("arm64", ignoreCase = true) }
    .get()
val forceBuildWoa64 = providers.gradleProperty("piko.buildSqliteWoa64")
    .map { it.toBoolean() }
    .getOrElse(false)
val forceBuildMacX64 = providers.gradleProperty("piko.buildSqliteMacX64")
    .map { it.toBoolean() }
    .getOrElse(false)
val shouldBuildWoa64 = isWindowsHost && (isArm64Host || forceBuildWoa64)
val shouldBuildMacX64 = isMacHost && (!isArm64Host || forceBuildMacX64)
val msvcVcvarsArch = if (isArm64Host) "arm64" else "amd64_arm64"

/**
 * 下载并校验固定 SHA-256 的上游源码文件；支持主备 URL 及 googlesource `?format=TEXT` 的 Base64 响应。
 * 所有输入输出均由 Gradle Property 声明，兼容 Configuration Cache。
 */
abstract class DownloadVerifiedFile : DefaultTask() {
    @get:Input
    abstract val urls: ListProperty<String>

    @get:Input
    abstract val base64Encoded: ListProperty<Boolean>

    @get:Input
    abstract val expectedSha256: Property<String>

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun download() {
        val target = outputFile.get().asFile
        val expected = expectedSha256.get().lowercase()
        if (target.isFile && sha256Hex(target.readBytes()) == expected) {
            return
        }
        target.parentFile.mkdirs()
        val client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20))
            .build()
        val urlList = urls.get()
        val base64List = base64Encoded.get()
        val failures = mutableListOf<String>()
        for (index in urlList.indices) {
            val url = urlList[index]
            val decodeBase64 = base64List.getOrElse(index) { false }
            try {
                val request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(60))
                    .header("User-Agent", "Piko-Gradle-SqliteWoa64")
                    .GET()
                    .build()
                val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
                if (response.statusCode() !in 200..299) {
                    failures += "$url -> HTTP ${response.statusCode()}"
                    continue
                }
                val bytes = if (decodeBase64) {
                    Base64.getMimeDecoder().decode(response.body())
                } else {
                    response.body()
                }
                val actual = sha256Hex(bytes)
                if (actual != expected) {
                    throw GradleException("SHA-256 mismatch for $url: expected $expected, got $actual")
                }
                val temp = File(target.parentFile, "${target.name}.tmp")
                temp.writeBytes(bytes)
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                return
            } catch (error: GradleException) {
                throw error
            } catch (error: Exception) {
                failures += "$url -> ${error.javaClass.simpleName}: ${error.message}"
            }
        }
        throw GradleException("Failed to download verified file ${target.name}: ${failures.joinToString("; ")}")
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/**
 * 调用本机 Visual Studio MSVC ARM64 工具链编译 `natives/windows_arm64/sqliteJni.dll`。
 * 通过注入的 [ExecOperations] 执行外部进程，不捕获 Project 实例，完全兼容 Configuration Cache。
 */
abstract class CompileSqliteWoa64 @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val amalgamationDir: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val bindingSource: RegularFileProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val jdkIncludeDir: DirectoryProperty

    @get:Input
    abstract val sqliteVersion: Property<String>

    @get:Input
    abstract val vcvarsArch: Property<String>

    @get:OutputDirectory
    abstract val workDir: DirectoryProperty

    @get:OutputFile
    abstract val outputDll: RegularFileProperty

    @TaskAction
    fun compile() {
        val srcDir = amalgamationDir.get().asFile
        val expectedVersion = sqliteVersion.get()
        val headerText = srcDir.resolve("sqlite3.h").readText(Charsets.UTF_8)
        val versionRegex = Regex("""#define\s+SQLITE_VERSION\s+"${Regex.escape(expectedVersion)}"""")
        if (!versionRegex.containsMatchIn(headerText)) {
            throw GradleException("Downloaded SQLite amalgamation header does not match expected version $expectedVersion")
        }

        val vsInstall = locateVisualStudioArm64()
        val vcvars = File(vsInstall, "VC\\Auxiliary\\Build\\vcvarsall.bat")
        if (!vcvars.isFile) {
            throw GradleException("Missing MSVC vcvarsall.bat at ${vcvars.absolutePath}")
        }

        val jniInclude = jdkIncludeDir.get().asFile
        val jniWin32Include = File(jniInclude, "win32")
        if (!File(jniInclude, "jni.h").isFile || !File(jniWin32Include, "jni_md.h").isFile) {
            throw GradleException("Missing JDK JNI headers under ${jniInclude.absolutePath}")
        }

        val objDir = workDir.get().asFile.apply { mkdirs() }
        val dllFile = outputDll.get().asFile.apply { parentFile.mkdirs() }
        val sqliteObj = File(objDir, "sqlite3.obj")
        val bindingObj = File(objDir, "sqlite_bindings.obj")

        // 与 androidx/sqlite/sqlite-bundled/build.gradle (2.7.1) 及上游 windows_x64/sqliteJni.dll 保持逐项一致
        val defines = listOf(
            "HAVE_USLEEP=1",
            "SQLITE_DEFAULT_AUTOVACUUM=1",
            "SQLITE_DEFAULT_MEMSTATUS=0",
            "SQLITE_DEFAULT_WAL_SYNCHRONOUS=1",
            "SQLITE_ENABLE_COLUMN_METADATA",
            "SQLITE_ENABLE_FTS3",
            "SQLITE_ENABLE_FTS3_PARENTHESIS",
            "SQLITE_ENABLE_FTS4",
            "SQLITE_ENABLE_FTS5",
            "SQLITE_ENABLE_JSON1",
            "SQLITE_ENABLE_MATH_FUNCTIONS",
            "SQLITE_ENABLE_NORMALIZE",
            "SQLITE_ENABLE_RTREE",
            "SQLITE_ENABLE_STAT4",
            "SQLITE_HAVE_ISNAN",
            "SQLITE_MAX_MMAP_SIZE=0",
            "SQLITE_OMIT_BUILTIN_TEST",
            "SQLITE_OMIT_DEPRECATED",
            "SQLITE_OMIT_PROGRESS_CALLBACK",
            "SQLITE_OMIT_SHARED_CACHE",
            "SQLITE_SECURE_DELETE",
            "SQLITE_TEMP_STORE=3",
            "SQLITE_THREADSAFE=2",
        ).joinToString(" ") { "/D$it" }

        val script = File(objDir, "build-sqlite-woa64.cmd")
        script.writeText(
            listOf(
                "@echo off",
                "setlocal",
                "call \"${vcvars.absolutePath}\" ${vcvarsArch.get()} || exit /b 1",
                "cl.exe /nologo /O2 /Brepro /MT /utf-8 $defines /I\"${srcDir.absolutePath}\" /Fo\"${sqliteObj.absolutePath}\" /c \"${srcDir.resolve("sqlite3.c").absolutePath}\" || exit /b 1",
                "cl.exe /nologo /O2 /Brepro /MT /utf-8 /I\"${jniInclude.absolutePath}\" /I\"${jniWin32Include.absolutePath}\" /I\"${srcDir.absolutePath}\" /Fo\"${bindingObj.absolutePath}\" /c \"${bindingSource.get().asFile.absolutePath}\" || exit /b 1",
                "link.exe /nologo /Brepro /DLL /OUT:\"${dllFile.absolutePath}\" \"${sqliteObj.absolutePath}\" \"${bindingObj.absolutePath}\" || exit /b 1",
            ).joinToString("\r\n", postfix = "\r\n"),
            Charsets.UTF_8,
        )

        execOperations.exec {
            workingDir = objDir
            commandLine("cmd.exe", "/d", "/c", script.absolutePath)
        }
        if (!dllFile.isFile || dllFile.length() == 0L) {
            throw GradleException("Expected compiled sqliteJni.dll at ${dllFile.absolutePath}")
        }
    }

    private fun locateVisualStudioArm64(): String {
        val programFilesX86 = System.getenv("ProgramFiles(x86)")
            ?: throw GradleException("Environment variable ProgramFiles(x86) is not set")
        val vswhere = File(programFilesX86, "Microsoft Visual Studio\\Installer\\vswhere.exe")
        if (!vswhere.isFile) {
            throw GradleException("vswhere.exe not found at ${vswhere.absolutePath}; Visual Studio with MSVC ARM64 tools is required")
        }
        val stdout = ByteArrayOutputStream()
        execOperations.exec {
            commandLine(
                vswhere.absolutePath,
                "-latest",
                "-products", "*",
                "-requires", "Microsoft.VisualStudio.Component.VC.Tools.ARM64",
                "-property", "installationPath",
            )
            standardOutput = stdout
        }
        val path = stdout.toString(Charsets.UTF_8).lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
        if (path.isNullOrBlank()) {
            throw GradleException("No Visual Studio installation with Microsoft.VisualStudio.Component.VC.Tools.ARM64 was found")
        }
        return path
    }
}

val downloadSqliteAmalgamation = tasks.register<DownloadVerifiedFile>("downloadSqliteAmalgamation") {
    description = "Downloads and verifies SQLite $sqliteVersion amalgamation archive"
    urls.set(listOf("https://www.sqlite.org/$sqliteAmalgamationYear/sqlite-amalgamation-$sqliteAmalgamationVersion.zip"))
    base64Encoded.set(listOf(false))
    expectedSha256.set(sqliteAmalgamationSha256)
    outputFile.set(layout.buildDirectory.file("sqlite-woa64/sqlite-amalgamation-$sqliteAmalgamationVersion.zip"))
}

val unzipSqliteAmalgamation = tasks.register<Sync>("unzipSqliteAmalgamation") {
    description = "Unpacks SQLite $sqliteVersion amalgamation sources"
    from(zipTree(downloadSqliteAmalgamation.flatMap { it.outputFile })) {
        eachFile {
            val segments = relativePath.segments
            if (segments.size > 1) {
                relativePath = org.gradle.api.file.RelativePath(true, *segments.drop(1).toTypedArray())
            }
        }
        includeEmptyDirs = false
    }
    into(layout.buildDirectory.dir("sqlite-woa64/amalgamation"))
}

val downloadSqliteBinding = tasks.register<DownloadVerifiedFile>("downloadSqliteBinding") {
    description = "Downloads and verifies AndroidX sqlite_bindings.cpp ($bindingSqliteVersion)"
    urls.set(
        listOf(
            "https://raw.githubusercontent.com/androidx/androidx/$bindingCommit/$bindingPath",
            "https://android.googlesource.com/platform/frameworks/support/+/$bindingCommit/$bindingPath?format=TEXT",
        ),
    )
    base64Encoded.set(listOf(false, true))
    expectedSha256.set(bindingSha256)
    outputFile.set(layout.buildDirectory.file("sqlite-woa64/sqlite_bindings.cpp"))
}

val jniIncludeDirProvider = javaToolchains.launcherFor {
    languageVersion.set(JavaLanguageVersion.of(25))
}.map { it.metadata.installationPath.dir("include") }
val expectedSqliteVersion = sqliteVersion

val compileSqliteWoa64 = tasks.register<CompileSqliteWoa64>("compileSqliteWoa64") {
    description = "Compiles natives/windows_arm64/sqliteJni.dll for androidx.sqlite:sqlite-bundled:$bindingSqliteVersion"
    amalgamationDir.set(layout.dir(unzipSqliteAmalgamation.map { it.destinationDir }))
    bindingSource.set(downloadSqliteBinding.flatMap { it.outputFile })
    jdkIncludeDir.set(jniIncludeDirProvider)
    sqliteVersion.set(expectedSqliteVersion)
    vcvarsArch.set(msvcVcvarsArch)
    workDir.set(layout.buildDirectory.dir("sqlite-woa64/obj"))
    outputDll.set(layout.buildDirectory.file("sqlite-woa64/out/sqliteJni.dll"))
}

abstract class CompileSqliteMacOsX64 : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val amalgamationDir: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val bindingSource: RegularFileProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val jdkIncludeDir: DirectoryProperty

    @get:Input
    abstract val sqliteVersion: Property<String>

    @get:OutputDirectory
    abstract val workDir: DirectoryProperty

    @get:OutputFile
    abstract val outputDylib: RegularFileProperty

    @get:Inject
    abstract val execOperations: ExecOperations

    @TaskAction
    fun compile() {
        val amalgDir = amalgamationDir.get().asFile
        val sqliteC = File(amalgDir, "sqlite3.c")
        val sqliteH = File(amalgDir, "sqlite3.h")
        val bindingCpp = bindingSource.get().asFile
        val jniInclude = jdkIncludeDir.get().asFile
        val jniDarwin = File(jniInclude, "darwin")
        val outDir = workDir.get().asFile.apply { mkdirs() }
        val dylibFile = outputDylib.get().asFile.apply { parentFile.mkdirs() }

        require(sqliteC.isFile && sqliteH.isFile) { "Missing sqlite3.c / sqlite3.h in $amalgDir" }
        require(bindingCpp.isFile) { "Missing sqlite_bindings.cpp at $bindingCpp" }
        require(File(jniInclude, "jni.h").isFile && File(jniDarwin, "jni_md.h").isFile) {
            "JDK JNI headers not found under $jniInclude"
        }
        val expectedVersion = sqliteVersion.get()
        val headerText = sqliteH.readText(Charsets.UTF_8)
        val versionRegex = Regex("""#define\s+SQLITE_VERSION\s+"${Regex.escape(expectedVersion)}"""")
        if (!versionRegex.containsMatchIn(headerText)) {
            throw GradleException("Downloaded SQLite amalgamation header does not match expected version $expectedVersion")
        }

        val sqliteObj = File(outDir, "sqlite3.o")
        val bindingObj = File(outDir, "sqlite_bindings.o")
        // 与 androidx/sqlite/sqlite-bundled/build.gradle (2.7.1) 及上游 osx_arm64/libsqliteJni.dylib 保持逐项一致
        val commonDefs = listOf(
            "-DHAVE_USLEEP=1",
            "-DSQLITE_DEFAULT_AUTOVACUUM=1",
            "-DSQLITE_DEFAULT_MEMSTATUS=0",
            "-DSQLITE_DEFAULT_WAL_SYNCHRONOUS=1",
            "-DSQLITE_ENABLE_COLUMN_METADATA",
            "-DSQLITE_ENABLE_FTS3",
            "-DSQLITE_ENABLE_FTS3_PARENTHESIS",
            "-DSQLITE_ENABLE_FTS4",
            "-DSQLITE_ENABLE_FTS5",
            "-DSQLITE_ENABLE_JSON1",
            "-DSQLITE_ENABLE_MATH_FUNCTIONS",
            "-DSQLITE_ENABLE_NORMALIZE",
            "-DSQLITE_ENABLE_RTREE",
            "-DSQLITE_ENABLE_STAT4",
            "-DSQLITE_HAVE_ISNAN",
            "-DSQLITE_MAX_MMAP_SIZE=0",
            "-DSQLITE_OMIT_BUILTIN_TEST",
            "-DSQLITE_OMIT_DEPRECATED",
            "-DSQLITE_OMIT_PROGRESS_CALLBACK",
            "-DSQLITE_OMIT_SHARED_CACHE",
            "-DSQLITE_SECURE_DELETE",
            "-DSQLITE_TEMP_STORE=3",
            "-DSQLITE_THREADSAFE=2",
        )
        execOperations.exec {
            commandLine(
                listOf("clang", "-arch", "x86_64", "-mmacosx-version-min=12.0", "-O2", "-fPIC", "-fvisibility=hidden", "-c") +
                    commonDefs +
                    listOf("-I${amalgDir.absolutePath}", sqliteC.absolutePath, "-o", sqliteObj.absolutePath),
            )
        }
        execOperations.exec {
            commandLine(
                listOf("clang++", "-arch", "x86_64", "-mmacosx-version-min=12.0", "-std=c++17", "-O2", "-fPIC", "-fvisibility=hidden", "-c") +
                    commonDefs +
                    listOf(
                        "-I${amalgDir.absolutePath}",
                        "-I${jniInclude.absolutePath}",
                        "-I${jniDarwin.absolutePath}",
                        bindingCpp.absolutePath,
                        "-o",
                        bindingObj.absolutePath,
                    ),
            )
        }
        execOperations.exec {
            commandLine(
                "clang++",
                "-arch", "x86_64",
                "-mmacosx-version-min=12.0",
                "-dynamiclib",
                "-Wl,-install_name,@rpath/libsqliteJni.dylib",
                sqliteObj.absolutePath,
                bindingObj.absolutePath,
                "-o", dylibFile.absolutePath,
            )
        }
        if (!dylibFile.isFile || dylibFile.length() == 0L) {
            throw GradleException("Expected compiled dylib at $dylibFile")
        }
    }
}

val compileSqliteMacOsX64 = tasks.register<CompileSqliteMacOsX64>("compileSqliteMacOsX64") {
    description = "Compiles natives/osx_x64/libsqliteJni.dylib for androidx.sqlite:sqlite-bundled:$bindingSqliteVersion"
    amalgamationDir.set(layout.dir(unzipSqliteAmalgamation.map { it.destinationDir }))
    bindingSource.set(downloadSqliteBinding.flatMap { it.outputFile })
    jdkIncludeDir.set(jniIncludeDirProvider)
    sqliteVersion.set(expectedSqliteVersion)
    workDir.set(layout.buildDirectory.dir("sqlite-macos-x64/obj"))
    outputDylib.set(layout.buildDirectory.file("sqlite-macos-x64/out/libsqliteJni.dylib"))
}

if (shouldBuildWoa64) {
    tasks.named<ProcessResources>("processResources") {
        from(compileSqliteWoa64.flatMap { it.outputDll }) {
            into("natives/windows_arm64")
        }
    }
}
if (shouldBuildMacX64) {
    tasks.named<ProcessResources>("processResources") {
        from(compileSqliteMacOsX64.flatMap { it.outputDylib }) {
            into("natives/osx_x64")
        }
    }
}

tasks.withType<Jar>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
