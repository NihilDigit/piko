package dev.piko.ui.screens.settings

import dev.piko.data.auth.AppLanguage
import dev.piko.shared.data.DetailField
import dev.piko.shared.data.FolderStyle
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.i18n.PikoLocale
import dev.piko.shared.media.cache.CacheCategory
import dev.piko.shared.media.cache.CacheCategoryStats
import dev.piko.shared.media.cache.CachePolicy
import dev.piko.shared.media.cache.CacheSummary
import dev.piko.ui.components.detailLineParts
import dev.piko.ui.components.formatTreeIndexProgressLabel
import dev.piko.ui.components.resolveEffectiveFolderStyle
import dev.piko.ui.theme.PikoMotionScale
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EInkAndCacheUiTest {
    @Test
    fun eInkModeDrivesMotionScaleAndMinimalFolderStyle() {
        val motion = PikoMotionScale()
        assertFalse(motion.reduced)
        motion.einkReduced = true
        assertTrue(motion.reduced)
        assertEquals(0f, motion.scaleFactor)
        motion.einkReduced = false
        assertFalse(motion.reduced)

        assertEquals(FolderStyle.MINIMAL_ICON, resolveEffectiveFolderStyle(FolderStyle.SKEUOMORPHIC, isEInk = true))
        assertEquals(FolderStyle.SKEUOMORPHIC, resolveEffectiveFolderStyle(FolderStyle.SKEUOMORPHIC, isEInk = false))
    }

    @Test
    fun storyboardCategoryUsesUserFriendlyWordingWithoutDevJargon() {
        val label = cacheCategoryLabel(CacheCategory.STORYBOARD)
        assertTrue(label.isNotBlank())
        assertFalse(label.contains("雪碧图"))
        assertFalse(label.contains("雪碧圖"))
        assertFalse(label.contains("Storyboard", ignoreCase = true))
        assertFalse(label.contains("Sprite", ignoreCase = true))
    }

    @Test
    fun cacheSpaceLineFormatsRemainingQuotaAndDeviceFreeSpace() {
        val gib = 1024L * 1024L * 1024L
        val capped = CacheSummary(
            totalBytes = 256L * 1024L * 1024L,
            clearableBytes = 128L * 1024L * 1024L,
            deviceFreeBytes = 128L * gib,
            policy = CachePolicy(maxTotalBytes = 2L * gib),
        )
        val cappedLine = formatCacheSpaceLine(capped)
        assertTrue(cappedLine.contains("1.88 GB") || cappedLine.contains("1.9 GB") || cappedLine.contains("1.87 GB"), cappedLine)
        assertTrue(cappedLine.contains("128"), cappedLine)

        val unlimited = CacheSummary(
            totalBytes = 256L * 1024L * 1024L,
            clearableBytes = 128L * 1024L * 1024L,
            deviceFreeBytes = 64L * gib,
            policy = CachePolicy(maxTotalBytes = 0L),
        )
        val unlimitedLine = formatCacheSpaceLine(unlimited)
        assertTrue(unlimitedLine.contains("64"), unlimitedLine)
        assertFalse(unlimitedLine.contains("·"))

        val unknown = CacheSummary(
            deviceFreeBytes = 0L,
            policy = CachePolicy(maxTotalBytes = 0L),
        )
        assertEquals("", formatCacheSpaceLine(unknown))
    }

    @Test
    fun uiFormattersContainZeroMiddleDotsAcrossAllLocales() {
        val forbidden = charArrayOf('·', '•', '・', '∙', '‧')
        fun assertZeroMiddleDots(label: String, value: String) {
            for (dot in forbidden) {
                assertFalse(
                    dot in value,
                    "$label must not contain middle-dot '$dot', got: $value",
                )
            }
        }

        val previous = PikoLocale.preference
        val gib = 1024L * 1024L * 1024L
        val capped = CacheSummary(
            totalBytes = 256L * 1024L * 1024L,
            clearableBytes = 128L * 1024L * 1024L,
            deviceFreeBytes = 128L * gib,
            policy = CachePolicy(maxTotalBytes = 2L * gib),
        )
        val file = FileStat(kind = FileKind.FILE, id = "v1", name = "Episode01.mkv", size = "104857600")
        try {
            val locales = listOf(AppLanguage.ZH_CN, AppLanguage.ZH_HANT, AppLanguage.EN, AppLanguage.JA, AppLanguage.KO)
            for (lang in locales) {
                PikoLocale.apply(lang)
                assertZeroMiddleDots("formatCacheSpaceLine[$lang]", formatCacheSpaceLine(capped))
                assertZeroMiddleDots("formatCacheClearableSubtitle[$lang]", formatCacheClearableSubtitle(capped.clearableBytes))
                assertZeroMiddleDots("replacePlayerWindowTitle[$lang]", replacePlayerWindowTitle())
                assertZeroMiddleDots("replacePlayerWindowSupporting[$lang]", replacePlayerWindowSupporting())
                assertZeroMiddleDots("videoRenderCompatModeTitle[$lang]", videoRenderCompatModeTitle())
                assertZeroMiddleDots("videoRenderCompatModeSupporting[$lang]", videoRenderCompatModeSupporting())
                for (category in CacheCategory.entries) {
                    assertZeroMiddleDots("cacheCategoryLabel($category)[$lang]", cacheCategoryLabel(category))
                    val populated = CacheCategoryStats(category = category, bytes = 64L * 1024L * 1024L, fileCount = 12)
                    val emptyCount = CacheCategoryStats(category = category, bytes = 0L, fileCount = 0)
                    assertZeroMiddleDots("formatCacheCategorySupporting($category, populated)[$lang]", formatCacheCategorySupporting(category, populated))
                    assertZeroMiddleDots("formatCacheCategorySupporting($category, empty)[$lang]", formatCacheCategorySupporting(category, emptyCount))
                }
                val treeCounts = PikoDriveRepository.TreeBuildProgress(
                    isBuilding = true,
                    foldersRead = 12,
                    filesRead = 345,
                )
                val treeManifests = treeCounts.copy(manifestsRead = 3, manifestsTotal = 8)
                assertZeroMiddleDots("formatTreeIndexProgressLabel(counts)[$lang]", formatTreeIndexProgressLabel(treeCounts))
                assertZeroMiddleDots("formatTreeIndexProgressLabel(manifests)[$lang]", formatTreeIndexProgressLabel(treeManifests))

                val detailParts = file.detailLineParts(
                    fields = listOf(DetailField.SIZE, DetailField.PARSED_TAGS, DetailField.EXTENSION),
                    tags = listOf("1080P", "HEVC", "FLAC"),
                )
                assertEquals(listOf("1080P", "HEVC", "MKV"), detailParts.drop(1))
                detailParts.forEach { part ->
                    assertZeroMiddleDots("detailLineParts[$lang]", part)
                }
            }
        } finally {
            PikoLocale.apply(previous)
        }
    }

    @Test
    fun replacePlayerWindowSearchMatchesKeywordsAcrossLocales() {
        assertTrue(matchesReplacePlayerWindowQuery(""))
        assertTrue(matchesReplacePlayerWindowQuery("覆盖"))
        assertTrue(matchesReplacePlayerWindowQuery("播放窗口"))
        assertTrue(matchesReplacePlayerWindowQuery("单窗口"))
        assertTrue(matchesReplacePlayerWindowQuery("多窗口"))
        assertTrue(matchesReplacePlayerWindowQuery("single window"))
        assertTrue(matchesReplacePlayerWindowQuery("reuse"))
        assertTrue(matchesReplacePlayerWindowQuery("プレーヤーウィンドウ"))
        assertTrue(matchesReplacePlayerWindowQuery("플레이어 창"))
        assertTrue(matchesReplacePlayerWindowQuery("播放視窗"))
        assertFalse(matchesReplacePlayerWindowQuery("WebDAV"))
    }

    @Test
    fun videoRenderCompatModeSearchMatchesKeywordsAcrossLocales() {
        assertTrue(matchesVideoRenderCompatModeQuery(""))
        assertTrue(matchesVideoRenderCompatModeQuery("渲染兼容"))
        assertTrue(matchesVideoRenderCompatModeQuery("黑屏"))
        assertTrue(matchesVideoRenderCompatModeQuery("Mali"))
        assertTrue(matchesVideoRenderCompatModeQuery("black screen"))
        assertTrue(matchesVideoRenderCompatModeQuery("gpu-dumb-mode"))
        assertTrue(matchesVideoRenderCompatModeQuery("真っ黒"))
        assertTrue(matchesVideoRenderCompatModeQuery("렌더링 호환"))
        assertTrue(matchesVideoRenderCompatModeQuery("算繪相容"))
        assertFalse(matchesVideoRenderCompatModeQuery("WebDAV"))
    }
}
