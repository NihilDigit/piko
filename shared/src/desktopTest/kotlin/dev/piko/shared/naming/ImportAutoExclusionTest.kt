package dev.piko.shared.naming

import dev.piko.shared.state.ImportStructureMode
import dev.piko.shared.state.commonSingleWrapperDir
import dev.piko.shared.state.transformPathForStructure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImportAutoExclusionTest {

    @Test
    fun selectsNormalFilesAndExcludesHighConfidenceJunkOnly() {
        val paths = listOf(
            "Movie/Main.mkv",
            "Movie/PV/PV01.mkv",
            "Movie/Scans/booklet.jpg",
            "Movie/README.txt",
            "Movie/最新地址发布页.txt",
            "Movie/点击访问.url",
            "Movie/客户端.apk",
            "Movie/安装器.exe",
            "Movie/主页.html",
            "Movie/快捷方式.lnk",
        )
        val excluded = autoExcludedImportFiles(paths)
        assertEquals(
            mapOf(
                4 to ImportExclusionReason.AD_KEYWORD,
                5 to ImportExclusionReason.JUNK_EXTENSION,
                6 to ImportExclusionReason.JUNK_EXTENSION,
                7 to ImportExclusionReason.JUNK_EXTENSION,
                8 to ImportExclusionReason.JUNK_EXTENSION,
                9 to ImportExclusionReason.JUNK_EXTENSION,
            ),
            excluded,
        )
    }

    @Test
    fun neverAutoExcludesTxtFilesWhenBatchContainsAnyArchive() {
        val paths = listOf(
            "Pack/archive.7z",
            "Pack/解压密码.txt",
            "Pack/最新地址与解压密码.txt",
            "Pack/发布页.TXT",
            "Pack/广告链接.url",
            "Pack/推广主页.html",
        )
        val excluded = autoExcludedImportFiles(paths)
        assertTrue(1 !in excluded, "普通 txt 不排除")
        assertTrue(2 !in excluded, "含压缩包时即使 txt 含广告词也绝不自动排除，保护解压密码")
        assertTrue(3 !in excluded, "大写 .TXT 同样受保护")
        assertEquals(ImportExclusionReason.JUNK_EXTENSION, excluded[4])
        assertEquals(ImportExclusionReason.JUNK_EXTENSION, excluded[5])
    }

    @Test
    fun archiveProtectionAppliesToZipAndRarAsWell() {
        for (archive in listOf("data.zip", "data.rar", "data.7z")) {
            val excluded = autoExcludedImportFiles(listOf(archive, "最新网址+密码.txt"))
            assertTrue(excluded.isEmpty(), "$archive 存在时不排除 txt")
        }
    }

    @Test
    fun doesNotExcludeDomainPrefixedAvVideo() {
        val paths = listOf(
            "kcf9.com-ABC-123.mp4",
            "最新地址.url",
        )
        val excluded = autoExcludedImportFiles(paths)
        assertEquals(mapOf(1 to ImportExclusionReason.JUNK_EXTENSION), excluded)
    }

    @Test
    fun singleFileOrAllJunkBatchKeepsEverythingSelected() {
        assertTrue(autoExcludedImportFiles(listOf("app.apk")).isEmpty())
        assertTrue(autoExcludedImportFiles(listOf("a.exe", "b.url")).isEmpty())
    }

    @Test
    fun structureModeTransformsPathsCorrectly() {
        val wrapped = listOf("RootDir/CD1/part1.mkv", "RootDir/CD2/part2.mkv")
        val wrapper = commonSingleWrapperDir(wrapped)
        assertEquals("RootDir", wrapper)
        assertEquals("RootDir/CD1/part1.mkv", transformPathForStructure(wrapped[0], ImportStructureMode.KEEP_STRUCTURE, wrapper))
        assertEquals("CD1/part1.mkv", transformPathForStructure(wrapped[0], ImportStructureMode.STRIP_SINGLE_WRAPPER, wrapper))
        assertEquals("part1.mkv", transformPathForStructure(wrapped[0], ImportStructureMode.FLATTEN, wrapper))

        val mixed = listOf("DirA/a.mkv", "DirB/b.mkv")
        assertNull(commonSingleWrapperDir(mixed))
        assertEquals("DirA/a.mkv", transformPathForStructure(mixed[0], ImportStructureMode.STRIP_SINGLE_WRAPPER, null))
    }
}
