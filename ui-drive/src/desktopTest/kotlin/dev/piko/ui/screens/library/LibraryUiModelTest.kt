package dev.piko.ui.screens.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LibraryUiModelTest {
    private val forbiddenDots = listOf('·', '•', '・', '∙', '‧')

    private val sampleWorks = listOf(
        LibraryWorkCardItem(
            workKey = "tmdb:movie:1",
            title = "星际穿越",
            originalTitle = "Interstellar",
            category = LibraryCategory.MOVIE_TV,
            year = "2014",
            studio = "Paramount",
            versionCount = 2,
        ),
        LibraryWorkCardItem(
            workKey = "bgm:subject:2",
            title = "葬送的芙莉莲",
            originalTitle = "葬送のフリーレン",
            category = LibraryCategory.ANIME,
            year = "2023",
            episodeCount = 28,
        ),
        LibraryWorkCardItem(
            workKey = "metatube:SSIS-001",
            title = "SSIS-001",
            category = LibraryCategory.CODED,
            year = "2024",
            studio = "S1",
        ),
        LibraryWorkCardItem(
            workKey = "folder:col-1",
            title = "旅行摄影合集",
            category = LibraryCategory.COLLECTION,
            isUnscrapedCollection = true,
            videoCount = 12,
            imageCount = 48,
        ),
    )

    @Test
    fun filterLibraryWorksByCategoryAndQuery() {
        assertEquals(4, filterLibraryWorks(sampleWorks, LibraryCategory.ALL, "").size)
        assertEquals(
            listOf("bgm:subject:2"),
            filterLibraryWorks(sampleWorks, LibraryCategory.ANIME, "").map { it.workKey },
        )
        assertEquals(
            listOf("tmdb:movie:1"),
            filterLibraryWorks(sampleWorks, LibraryCategory.ALL, "interstellar").map { it.workKey },
        )
        assertEquals(
            listOf("metatube:SSIS-001"),
            filterLibraryWorks(sampleWorks, LibraryCategory.CODED, "S1").map { it.workKey },
        )
    }

    @Test
    fun primaryPlayTargetSwitchesBetweenPlayAndResume() {
        val v4k = LibraryWorkVersionItem(
            versionId = "v1",
            fileId = "f1",
            fileName = "Interstellar.2160p.mkv",
            versionAttrs = listOf("4K", "HDR"),
            isRecommended = true,
        )
        val v1080 = LibraryWorkVersionItem(
            versionId = "v2",
            fileId = "f2",
            fileName = "Interstellar.1080p.CHS.mkv",
            versionAttrs = listOf("1080P", "中字"),
            watchProgress = 0.42f,
        )
        val freshDetail = LibraryWorkDetail(
            workKey = "tmdb:movie:1",
            title = "星际穿越",
            category = LibraryCategory.MOVIE_TV,
            versions = listOf(v4k, v1080.copy(watchProgress = 0f)),
        )
        val freshTarget = resolvePrimaryPlayTarget(freshDetail, selectedUnitKey = null, selectedVersionId = null)
        assertFalse(freshTarget.isResume)
        assertEquals("v1", freshTarget.version?.versionId)
        assertEquals("立即播放", freshTarget.label)

        val resumedDetail = freshDetail.copy(versions = listOf(v4k, v1080), resumeVersionId = "v2")
        val resumedTarget = resolvePrimaryPlayTarget(resumedDetail, selectedUnitKey = null, selectedVersionId = "v2")
        assertTrue(resumedTarget.isResume)
        assertEquals("v2", resumedTarget.version?.versionId)
        assertEquals("继续观看", resumedTarget.label)
    }

    @Test
    fun seasonsAndUnitVersionsResolveDeterministically() {
        val ep1v1 = LibraryWorkVersionItem("u1-v1", "f-ep1", "EP01.1080p.mkv", unitKey = "s1e1", versionAttrs = listOf("1080P"))
        val ep2v1 = LibraryWorkVersionItem("u2-v1", "f-ep2", "EP02.4K.mkv", unitKey = "s2e1", versionAttrs = listOf("4K"))
        val detail = LibraryWorkDetail(
            workKey = "bgm:subject:2",
            title = "葬送的芙莉莲",
            category = LibraryCategory.ANIME,
            units = listOf(
                LibraryWorkUnitItem("s2e1", seasonNumber = 2, episodeNumber = 1, title = "新旅程", versions = listOf(ep2v1)),
                LibraryWorkUnitItem("s1e1", seasonNumber = 1, episodeNumber = 1, title = "冒险的终点", versions = listOf(ep1v1)),
            ),
        )
        assertEquals(listOf(1, 2), resolveWorkSeasons(detail.units))
        assertEquals(listOf("s1e1"), resolveUnitsForSeason(detail.units, 1).map { it.unitKey })
        assertEquals(listOf("u2-v1"), resolveVersionsForSelection(detail, "s2e1").map { it.versionId })
    }

    @Test
    fun versionBadgeIsNeverShownForUnscrapedCollections() {
        val unscrapedWithManyFiles = LibraryWorkCardItem(
            workKey = "folder:col-22",
            title = "旅行摄影",
            category = LibraryCategory.COLLECTION,
            isUnscrapedCollection = true,
            imageCount = 22,
            versionCount = 22,
        )
        val scrapedSingleVersion = LibraryWorkCardItem(
            workKey = "tmdb:movie:1",
            title = "星际穿越",
            category = LibraryCategory.MOVIE_TV,
            isUnscrapedCollection = false,
            versionCount = 1,
        )
        val scrapedMultiVersion = scrapedSingleVersion.copy(versionCount = 3)

        assertFalse(shouldShowVersionBadge(unscrapedWithManyFiles))
        assertFalse(shouldShowVersionBadge(scrapedSingleVersion))
        assertTrue(shouldShowVersionBadge(scrapedMultiVersion))
    }

    @Test
    fun formattedMetadataContainsNoMiddleDots() {
        val allStrings = buildList {
            LibraryCategory.entries.forEach { add(it.label) }
            LibraryVersionRole.entries.forEach { add(it.label) }
            sampleWorks.forEach { addAll(formatWorkCardMetaParts(it)) }
            addAll(formatCollectionMediaParts(5, 19))
            add(formatSeasonLabel(1))
            add(formatUnitBadge(LibraryWorkUnitItem("u1", episodeNumber = 3, title = "测试")))
            add(formatUnitBadge(LibraryWorkUnitItem("u2", partIndex = 2, title = "测试")))
        }
        allStrings.forEach { text ->
            forbiddenDots.forEach { dot ->
                assertFalse(text.contains(dot), "UI text must not contain '$dot': $text")
            }
        }
    }

    @Test
    fun unitDisplayTitleAvoidsDuplicateBadgeText() {
        val dupE01 = LibraryWorkUnitItem(unitKey = "E01", title = "E01")
        assertEquals("E01", formatUnitBadge(dupE01))
        assertEquals(null, resolveUnitDisplayTitle(dupE01))

        val dupCaseInsensitive = LibraryWorkUnitItem(unitKey = "E01", title = "e01")
        assertEquals(null, resolveUnitDisplayTitle(dupCaseInsensitive, badge = "E01"))

        val blankTitle = LibraryWorkUnitItem(unitKey = "S01E01", episodeNumber = 1, title = "   ")
        assertEquals(null, resolveUnitDisplayTitle(blankTitle))

        val namedEpisode = LibraryWorkUnitItem(unitKey = "S01E01", episodeNumber = 1, title = "冒险的终点")
        assertEquals("冒险的终点", resolveUnitDisplayTitle(namedEpisode))
    }

    @Test
    fun detailMetadataChipsDeduplicateReleaseYearAndTagsCaseInsensitively() {
        val detail = LibraryWorkDetail(
            workKey = "bgm:38162",
            title = "胜者即是正义",
            category = LibraryCategory.MOVIE_TV,
            releaseYear = "2015",
            studio = "Fuji TV",
            tags = listOf("2015", "日剧", "fuji tv", "喜剧", "律政", "2015"),
        )
        val chips = buildDetailMetadataChipLabels(detail)
        assertEquals(listOf("2015", "Fuji TV", "日剧", "喜剧", "律政"), chips)
    }
}
