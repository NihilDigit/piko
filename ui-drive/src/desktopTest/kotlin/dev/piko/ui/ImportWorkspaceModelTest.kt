package dev.piko.ui

import dev.piko.shared.presentation.ImportTreeSource
import dev.piko.shared.presentation.importSourceForest
import dev.piko.ui.screens.instant.ImportFileCategory
import dev.piko.ui.screens.instant.ImportFlatEntry
import dev.piko.ui.screens.instant.ImportSortMode
import dev.piko.ui.screens.instant.filterAndSortImportEntries
import dev.piko.ui.screens.instant.filterImportTreeSources
import dev.piko.ui.screens.instant.importFileCategory
import dev.piko.ui.screens.instant.label
import dev.piko.ui.screens.instant.presentImportCategories
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ImportWorkspaceModelTest {

    private fun entry(index: Int, path: String, size: Long): ImportFlatEntry {
        val name = path.substringAfterLast('/')
        val dir = path.substringBeforeLast('/', "")
        return ImportFlatEntry(
            sourceKey = "s1",
            index = index,
            name = name,
            relativeDir = dir,
            path = path,
            size = size,
            gcid = "GCID$index",
            thumbnailUrl = null,
            isInstantReady = true,
            category = name.importFileCategory(),
            exclusionReason = null,
        )
    }

    @Test
    fun presentCategoriesOnlyIncludesActualCategoriesInCanonicalOrder() {
        val entries = listOf(
            entry(0, "movie.mkv", 2_000_000_000L),
            entry(1, "sub.ass", 50_000L),
            entry(2, "readme.txt", 1_000L),
        )
        assertEquals(
            listOf(
                ImportFileCategory.VIDEO to 1,
                ImportFileCategory.SUBTITLE to 1,
                ImportFileCategory.OTHER to 1,
            ),
            presentImportCategories(entries),
        )
    }

    @Test
    fun flatListDefaultsToSizeDescendingSoMainFilesFloatToTop() {
        val entries = listOf(
            entry(0, "ad.url", 256L),
            entry(1, "ep02.mkv", 1_500_000_000L),
            entry(2, "ep10.mkv", 2_200_000_000L),
            entry(3, "cover.jpg", 400_000L),
        )
        val bySize = filterAndSortImportEntries(entries, emptySet(), "", ImportSortMode.SIZE_DESC)
        assertEquals(listOf("ep10.mkv", "ep02.mkv", "cover.jpg", "ad.url"), bySize.map { it.name })

        val byName = filterAndSortImportEntries(entries, emptySet(), "", ImportSortMode.NAME)
        assertEquals(listOf("ad.url", "cover.jpg", "ep02.mkv", "ep10.mkv"), byName.map { it.name })

        val onlyVideo = filterAndSortImportEntries(entries, setOf(ImportFileCategory.VIDEO), "", ImportSortMode.SIZE_DESC)
        assertEquals(listOf("ep10.mkv", "ep02.mkv"), onlyVideo.map { it.name })
    }

    @Test
    fun treeFilteringKeepsAncestorsForMatchingCategory() {
        val paths = listOf("Pack/Video/ep01.mkv", "Pack/Subs/ep01.srt", "Pack/info.txt")
        val forest = importSourceForest(listOf(ImportTreeSource("s1", paths)))
        val catByFile = paths.mapIndexed { idx, p -> ("s1" to idx) to p.substringAfterLast('/').importFileCategory() }.toMap()
        val filtered = filterImportTreeSources(
            nodes = forest,
            expanded = emptySet(),
            query = "",
            activeCategories = setOf(ImportFileCategory.SUBTITLE),
            categoryByFile = catByFile,
        )
        assertEquals(listOf("Pack", "Subs", "ep01.srt"), filtered.map { it.node.name })
    }

    @Test
    fun labelsNeverContainMiddleDot() {
        ImportFileCategory.entries.forEach { assertFalse("·" in it.label || "•" in it.label) }
        ImportSortMode.entries.forEach { assertFalse("·" in it.label || "•" in it.label) }
    }
}
