package dev.piko.ui.screens.library

import dev.piko.shared.library.BindingRole
import dev.piko.shared.library.BindingSource
import dev.piko.shared.library.LibraryFileInput
import dev.piko.shared.library.LibraryScanSummary
import dev.piko.shared.library.LibrarySectionKind
import dev.piko.shared.library.WorkBinding
import dev.piko.shared.library.WorkKind
import dev.piko.shared.library.WorkMetadata
import dev.piko.shared.library.WorkUnit
import dev.piko.shared.library.projectLibrary
import io.github.nihildigit.pikpak.FileStat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MediaLibraryRouteMappingTest {
    private val forbiddenDots = listOf('·', '•', '・', '∙', '‧')

    @Test
    fun mapsDomainProjectionToUiCardsDetailsAndCategoryCounts() {
        val files = listOf(
            LibraryFileInput(
                fileId = "f-ep1-4k",
                parentId = "dir-anime",
                name = "Frieren.S01E01.2160p.mkv",
                gcid = "GCID_EP1_4K",
                sizeBytes = 2_000_000_000L,
                isVideo = true,
            ),
            LibraryFileInput(
                fileId = "f-ep1-1080",
                parentId = "dir-anime",
                name = "Frieren.S01E01.1080p.CHS.mkv",
                gcid = "GCID_EP1_1080",
                sizeBytes = 900_000_000L,
                isVideo = true,
            ),
            LibraryFileInput(
                fileId = "f-ep2",
                parentId = "dir-anime",
                name = "Frieren.S01E02.1080p.mkv",
                gcid = "GCID_EP2",
                sizeBytes = 850_000_000L,
                isVideo = true,
            ),
            LibraryFileInput(
                fileId = "dir-trip",
                parentId = "",
                name = "旅行记录",
                isFolder = true,
            ),
            LibraryFileInput(
                fileId = "f-trip-v1",
                parentId = "dir-trip",
                name = "day1.mp4",
                sizeBytes = 300_000_000L,
                isVideo = true,
                thumbnailUrl = "https://example.com/thumb1.jpg",
            ),
            LibraryFileInput(
                fileId = "f-trip-p1",
                parentId = "dir-trip",
                name = "photo1.jpg",
                sizeBytes = 4_000_000L,
                isImage = true,
                thumbnailUrl = "https://example.com/thumb2.jpg",
            ),
        )
        val metadata = mapOf(
            "bgm:400602" to WorkMetadata(
                canonicalKey = "bgm:400602",
                title = "葬送的芙莉莲",
                originalTitle = "葬送のフリーレン",
                releaseDate = "2023-09-29",
                studio = "MADHOUSE",
                kind = WorkKind.ANIME,
                providerId = "bgm",
                updatedAt = 100L,
            ),
        )
        val units = mapOf(
            "bgm:400602" to listOf(
                WorkUnit("S01E01", "bgm:400602", seasonNumber = 1, episodeNumber = 1, title = "冒险的终点"),
                WorkUnit("S01E02", "bgm:400602", seasonNumber = 1, episodeNumber = 2, title = "没必要是魔法"),
            ),
        )
        val bindings = listOf(
            WorkBinding(
                gcid = "GCID_EP1_4K",
                fallbackFileId = "f-ep1-4k",
                workKey = "bgm:400602",
                unitKey = "S01E01",
                role = BindingRole.MAIN,
                versionAttrs = setOf("4K"),
                source = BindingSource.AUTO,
            ),
            WorkBinding(
                gcid = "GCID_EP1_1080",
                fallbackFileId = "f-ep1-1080",
                workKey = "bgm:400602",
                unitKey = "S01E01",
                role = BindingRole.MAIN,
                versionAttrs = setOf("1080P", "中字"),
                source = BindingSource.MANUAL,
            ),
            WorkBinding(
                gcid = "GCID_EP2",
                fallbackFileId = "f-ep2",
                workKey = "bgm:400602",
                unitKey = "S01E02",
                role = BindingRole.MAIN,
                versionAttrs = setOf("1080P"),
                source = BindingSource.AUTO,
            ),
        )

        val projection = projectLibrary(files, metadata, units, bindings)
        val uiWorks = projection.works.map { it.toUiWorkCard() }
        val counts = projection.toUiCategoryCounts()

        assertEquals(2, uiWorks.size)
        assertEquals(2, counts[LibraryCategory.ALL])
        assertEquals(1, counts[LibraryCategory.ANIME])
        assertEquals(1, counts[LibraryCategory.COLLECTION])

        val animeDetail = projection.detailFor("bgm:400602")?.toUiWorkDetail(
            sectionIds = uiWorks.first { it.workKey == "bgm:400602" }.sectionIds,
        )
        assertNotNull(animeDetail)
        assertEquals("2023", animeDetail.releaseYear)
        assertEquals("bgm", animeDetail.providerId)
        assertEquals(2, animeDetail.units.size)
        assertEquals(2, animeDetail.units.first().versions.size)
        assertEquals(LibraryBindingOrigin.MANUAL, animeDetail.units.first().versions.first().origin)

        val collectionDetail = projection.detailFor("folder:dir-trip")?.toUiWorkDetail()
        assertNotNull(collectionDetail)
        assertTrue(collectionDetail.isUnscrapedCollection)
        assertEquals(1, collectionDetail.videoCount)
        assertEquals(1, collectionDetail.imageCount)
        assertEquals("f-trip-v1", collectionDetail.locateFileId)
    }

    @Test
    fun rematchIdentitiesStayAlignedAndDeduplicated() {
        val files = listOf(
            LibraryFileInput("f1", "p1", "movie.cd1.mp4", gcid = "G1", sizeBytes = 50_000_000L, isVideo = true),
            LibraryFileInput("f2", "p1", "movie.cd2.mp4", gcid = "G2", sizeBytes = 50_000_000L, isVideo = true),
            LibraryFileInput("f3", "p1", "movie.srt", gcid = null, sizeBytes = 10_000L, isVideo = false),
        )
        val metadata = mapOf(
            "av:SSIS-001" to WorkMetadata("av:SSIS-001", "SSIS-001", kind = WorkKind.AV, providerId = "metatube"),
        )
        val bindings = listOf(
            WorkBinding("G1", "f1", "av:SSIS-001", partIndex = 1, role = BindingRole.MAIN),
            WorkBinding("G2", "f2", "av:SSIS-001", partIndex = 2, role = BindingRole.MAIN),
            WorkBinding(null, "f3", "av:SSIS-001", role = BindingRole.SUBTITLE),
        )

        val projection = projectLibrary(files, metadata, emptyMap(), bindings)
        val detail = projection.detailFor("av:SSIS-001")
        assertNotNull(detail)

        val (gcids, fileIds) = collectRematchTargetIdentities(detail)
        assertEquals(listOf("G1", "G2", ""), gcids)
        assertEquals(listOf("f1", "f2", "f3"), fileIds)

        val uiDetail = detail.toUiWorkDetail()
        assertEquals(2, uiDetail.units.size)
        assertEquals("CD1", uiDetail.units[0].title)
        assertEquals("CD2", uiDetail.units[1].title)

        val (chosen, playlist) = buildLibraryPlaybackTarget(
            detail = detail,
            chosenVersion = uiDetail.units[1].versions.first(),
            lookupFile = { id ->
                if (id == "f2") FileStat(id = "f2", name = "movie.cd2.mp4", parentId = "p1", size = "50000000") else null
            },
        )
        assertEquals("f2", chosen.id)
        assertEquals(listOf("f1", "f2"), playlist.map { it.id })
    }

    @Test
    fun providerAndKindLabelsContainNoMiddleDots() {
        val labels = buildList {
            listOf("tmdb", "bgm", "bangumi", "metatube", "nfo").forEach {
                add(formatProviderDisplayName(it))
            }
            WorkKind.entries.forEach { add(formatWorkKindLabel(it)) }
            LibrarySectionKind.entries.forEach { add(formatSectionKindLabel(it)) }
        }
        labels.forEach { text ->
            forbiddenDots.forEach { dot ->
                assertFalse(text.contains(dot), "Label must not contain '$dot': $text")
            }
        }
    }

    @Test
    fun scanSummaryFeedbackCoversSuccessErrorsAndMissingProvidersWithoutMiddleDots() {
        val matched = formatLibraryScanSummary(LibraryScanSummary(scannedWorks = 12, matchedWorks = 12))
        assertFalse(matched.isError)
        assertTrue(matched.message.contains("12"))

        val failed = formatLibraryScanSummary(
            LibraryScanSummary(scannedWorks = 5, matchedWorks = 2, failedWorks = 3, lastError = "tmdb: HTTP 401"),
        )
        assertTrue(failed.isError)
        assertTrue(failed.message.contains("tmdb: HTTP 401"))

        val noProvider = formatLibraryScanSummary(LibraryScanSummary(skippedNoProvider = 4))
        assertTrue(noProvider.isError)
        assertTrue(noProvider.message.contains("TMDB"))

        val noMatch = formatLibraryScanSummary(LibraryScanSummary(scannedWorks = 3, matchedWorks = 0))
        assertFalse(noMatch.isError)

        val empty = formatLibraryScanSummary(LibraryScanSummary())
        assertFalse(empty.isError)

        listOf(matched, failed, noProvider, noMatch, empty).forEach { feedback ->
            forbiddenDots.forEach { dot ->
                assertFalse(feedback.message.contains(dot), "Feedback must not contain '$dot': ${feedback.message}")
            }
        }
    }
}
