package dev.piko.desktop.winrt

import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT

private const val KF_FLAG_DONT_VERIFY = 0x4000
private val getKnownFolderPath by lazy {
    Linker.nativeLinker().downcallHandle(
        SymbolLookup.libraryLookup("shell32", Arena.global()).find("SHGetKnownFolderPath").orElseThrow(),
        FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS),
    )
}

/** 只查当前位置，不探测重定向的网络盘，也不要求下载文件夹已经存在。 */
internal fun windowsDownloadsDirectory(): File? {
    if (!WinRTSupport.isWindows) return null
    return runCatching {
        Arena.ofConfined().use { arena ->
            val downloads = ComInterop.guid("374DE290-123F-4565-9164-39C4925E467B") // FOLDERID_Downloads
            val out = arena.allocate(ADDRESS)
            val hr = ComInterop.hresult(
                getKnownFolderPath, arena.allocateFrom(JAVA_BYTE, *downloads), KF_FLAG_DONT_VERIFY, MemorySegment.NULL, out,
            )
            val path = out.get(ADDRESS, 0)
            try {
                if (hr < 0 || path.address() == 0L) return@use null
                File(path.reinterpret(Long.MAX_VALUE).getString(0, Charsets.UTF_16LE)).takeIf { it.isAbsolute }
            } finally {
                ComInterop.taskMemFree(path)
            }
        }
    }.getOrNull()
}
