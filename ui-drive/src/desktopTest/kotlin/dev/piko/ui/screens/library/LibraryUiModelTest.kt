package dev.piko.ui.screens.library

import dev.piko.shared.library.LibrarySection
import dev.piko.shared.library.LibrarySectionFolder
import dev.piko.shared.library.LibrarySectionKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryUiModelTest {
    private val forbiddenDots = listOf('·', '•', '・', '∙', '‧')

    private val sampleSections = listOf(
        LibrarySection(
            id = "sec-movies",
            name = "影视",
            folders = listOf(LibrarySectionFolder("dir-movies", "Movies")),
            kind = LibrarySectionKind.MOVIE_TV,
        ),
        LibrarySection(
            id = "sec-anime",
            name = "动漫",
            folders = listOf(LibrarySectionFolder("dir-anime", "Anime")),
            kind = LibrarySectionKind.ANIME,
        ),
        LibrarySection(
            id = "sec-coded",
            name = "编号作品",
            folders = listOf(LibrarySectionFolder("dir-coded", "Coded")),
            kind = LibrarySectionKind.CODED,
        ),
    )

    private val sampleWorks = listOf(
        LibraryWorkCardItem(
            workKey = "tmdb:movie:1",
            title = "星际穿越",
            originalTitle = "Interstellar",
            category = LibraryCategory.MOVIE_TV,
            year = "2014",
            studio = "Paramount",
            posterUrl = "https://img.example/interstellar-poster.jpg",
            backdropUrl = "https://img.example/interstellar-backdrop.jpg",
            versionCount = 2,
            sectionIds = setOf("sec-movies"),
            providerId = "tmdb",
        ),
        LibraryWorkCardItem(
            workKey = "bgm:subject:2",
            title = "葬送的芙莉莲",
            originalTitle = "葬送のフリーレン",
            category = LibraryCategory.ANIME,
            year = "2023",
            episodeCount = 28,
            posterUrl = "https://img.example/frieren-poster.jpg",
            sectionIds = setOf("sec-anime"),
            providerId = "bgm",
        ),
        LibraryWorkCardItem(
            workKey = "av:SSIS-001",
            title = "SSIS-001",
            category = LibraryCategory.CODED,
            year = "2024",
            studio = "S1",
            posterUrl = "https://img.example/ssis-poster.jpg",
            backdropUrl = "https://img.example/ssis-backdrop.jpg",
            sectionIds = setOf("sec-coded"),
            providerId = "metatube",
        ),
        LibraryWorkCardItem(
            workKey = "av:FC2-PPV-4567890",
            title = "FC2-PPV-4567890 示例",
            category = LibraryCategory.CODED,
            year = "2025",
            posterUrl = "https://img.example/fc2-poster.jpg",
            backdropUrl = "https://img.example/fc2-backdrop.jpg",
            sectionIds = setOf("sec-coded"),
            providerId = "metatube",
        ),
        LibraryWorkCardItem(
            workKey = "folder:col-1",
            title = "旅行摄影合集",
            category = LibraryCategory.COLLECTION,
            isUnscrapedCollection = true,
            videoCount = 12,
            imageCount = 48,
            sectionIds = setOf("sec-movies"),
        ),
    )

    @Test
    fun activeSectionResolvesPreferredOrFallsBackToFirst() {
        assertEquals("sec-anime", resolveActiveSection(sampleSections, "sec-anime")?.id)
        assertEquals("sec-movies", resolveActiveSection(sampleSections, "missing-id")?.id)
        assertEquals("sec-movies", resolveActiveSection(sampleSections, null)?.id)
        assertNull(resolveActiveSection(emptyList(), "sec-movies"))
    }

    @Test
    fun filterLibraryWorksEnforcesStrictPerSectionIsolationAndSearchScope() {
        // Default view strictly isolates to active section, never mixing all sections.
        assertEquals(
            listOf("tmdb:movie:1", "folder:col-1"),
            filterLibraryWorksBySection(sampleWorks, activeSectionId = "sec-movies", query = "").map { it.workKey },
        )
        assertEquals(
            listOf("bgm:subject:2"),
            filterLibraryWorksBySection(sampleWorks, activeSectionId = "sec-anime", query = "").map { it.workKey },
        )
        assertEquals(
            emptyList(),
            filterLibraryWorksBySection(sampleWorks, activeSectionId = null, query = "").map { it.workKey },
        )

        // Search defaults to active section.
        assertEquals(
            emptyList(),
            filterLibraryWorksBySection(
                sampleWorks,
                activeSectionId = "sec-anime",
                query = "interstellar",
                searchAllSections = false,
            ).map { it.workKey },
        )

        // Search expands across all sections when explicitly toggled.
        assertEquals(
            listOf("tmdb:movie:1"),
            filterLibraryWorksBySection(
                sampleWorks,
                activeSectionId = "sec-anime",
                query = "interstellar",
                searchAllSections = true,
            ).map { it.workKey },
        )
    }

    @Test
    fun isFc2WorkDetectsFc2IdentifiersCaseInsensitively() {
        assertTrue(isFc2Work("av:FC2-PPV-1234567"))
        assertTrue(isFc2Work("av:fc2-1234567"))
        assertTrue(isFc2Work("metatube:fc2_ppv_987654"))
        assertTrue(isFc2Work("local:1", title = "fc2-ppv-4567890 sample"))
        assertTrue(isFc2Work("local:2", title = "Sample", originalTitle = "FC2 PPV 7654321"))
        assertFalse(isFc2Work("av:SSIS-001", title = "SSIS-001"))
        assertFalse(isFc2Work("tmdb:movie:1", title = "Interstellar"))
    }

    @Test
    fun artworkSpecAdaptsAspectRatioAndImagePriorityBySource() {
        // FC2: 4:3 landscape, prefers backdrop then poster
        val fc2Spec = resolveLibraryArtworkSpec(
            workKey = "av:FC2-PPV-4567890",
            title = "FC2-PPV-4567890",
            originalTitle = null,
            providerId = "metatube",
            posterUrl = "https://img.example/fc2-poster.jpg",
            backdropUrl = "https://img.example/fc2-backdrop.jpg",
            isUnscrapedCollection = false,
        )
        assertEquals(1f, fc2Spec.aspectRatio)
        assertTrue(fc2Spec.isLandscape)
        assertTrue(fc2Spec.adaptToDecodedAspectRatio)
        assertEquals("https://img.example/fc2-backdrop.jpg", fc2Spec.primaryUrl)
        assertEquals("https://img.example/fc2-poster.jpg", fc2Spec.fallbackUrl)

        // Landscape-native uncensored studios (Tokyo-Hot / Caribbeancom / 1Pondo / HEYZO): 16:9 backdrop, adaptive
        val tokyoHotSpec = resolveLibraryArtworkSpec(
            workKey = "av:N0512",
            title = "鬼畜五十人",
            originalTitle = null,
            providerId = "metatube",
            posterUrl = "http://107.174.92.187:8088/v1/images/primary/JavBus/N0512",
            backdropUrl = "http://107.174.92.187:8088/v1/images/backdrop/JavBus/N0512",
            isUnscrapedCollection = false,
        )
        assertEquals(16f / 9f, tokyoHotSpec.aspectRatio)
        assertTrue(tokyoHotSpec.isLandscape)
        assertTrue(tokyoHotSpec.adaptToDecodedAspectRatio)
        assertEquals("http://107.174.92.187:8088/v1/images/backdrop/JavBus/N0512", tokyoHotSpec.primaryUrl)

        // Standard MetaTube (DVD right-half portrait): 2:3 portrait, prefers poster then backdrop
        val javSpec = resolveLibraryArtworkSpec(
            workKey = "av:SSIS-001",
            title = "SSIS-001",
            originalTitle = null,
            providerId = "metatube",
            posterUrl = "https://img.example/ssis-poster.jpg",
            backdropUrl = "https://img.example/ssis-backdrop.jpg",
            isUnscrapedCollection = false,
        )
        assertEquals(2f / 3f, javSpec.aspectRatio)
        assertFalse(javSpec.isLandscape)
        assertFalse(javSpec.adaptToDecodedAspectRatio)
        assertEquals("https://img.example/ssis-poster.jpg", javSpec.primaryUrl)
        assertEquals("https://img.example/ssis-backdrop.jpg", javSpec.fallbackUrl)

        // TMDB / Bangumi: 2:3 portrait, prefers poster then backdrop
        val tmdbSpec = sampleWorks[0].resolveArtworkSpec()
        assertEquals(2f / 3f, tmdbSpec.aspectRatio)
        assertFalse(tmdbSpec.isLandscape)
        assertEquals("https://img.example/interstellar-poster.jpg", tmdbSpec.primaryUrl)
        assertEquals("https://img.example/interstellar-backdrop.jpg", tmdbSpec.fallbackUrl)

        val bgmSpec = sampleWorks[1].resolveArtworkSpec()
        assertEquals(2f / 3f, bgmSpec.aspectRatio)
        assertEquals("https://img.example/frieren-poster.jpg", bgmSpec.primaryUrl)

        // Unscraped collection without poster: compact folder-proportioned collage (1.15f)
        val unscrapedNoPoster = sampleWorks[4].resolveArtworkSpec()
        assertEquals(1.15f, unscrapedNoPoster.aspectRatio)
        assertFalse(unscrapedNoPoster.isLandscape)
        assertFalse(unscrapedNoPoster.adaptToDecodedAspectRatio)
        assertNull(unscrapedNoPoster.primaryUrl)

        // Unscraped collection with thumbnail: compact folder-proportioned card (1.15f)
        val unscrapedWithPoster = sampleWorks[4].copy(posterUrl = "https://img.example/col.jpg").resolveArtworkSpec()
        assertEquals(1.15f, unscrapedWithPoster.aspectRatio)
        assertFalse(unscrapedWithPoster.isLandscape)
        assertFalse(unscrapedWithPoster.adaptToDecodedAspectRatio)
        assertEquals("https://img.example/col.jpg", unscrapedWithPoster.primaryUrl)

        // Digital amateur (SIRO / shirohame): uses uncropped original artwork adaptive
        val siroSpec = resolveLibraryArtworkSpec(
            workKey = "av:SIRO-4500",
            title = "SIRO-4500",
            originalTitle = null,
            providerId = "metatube",
            posterUrl = "http://107.174.92.187:8088/v1/images/primary/JAV321/siro-4500",
            backdropUrl = "http://107.174.92.187:8088/v1/images/backdrop/JAV321/siro-4500",
            isUnscrapedCollection = false,
        )
        assertTrue(siroSpec.isLandscape)
        assertTrue(siroSpec.adaptToDecodedAspectRatio)
        assertEquals("http://107.174.92.187:8088/v1/images/backdrop/JAV321/siro-4500", siroSpec.primaryUrl)
    }

    @Test
    fun featuredCarouselSelectsOnlyWorksWithArtwork() {
        val featured = selectFeaturedCarouselWorks(sampleWorks)
        assertEquals(
            listOf("tmdb:movie:1", "bgm:subject:2", "av:SSIS-001", "av:FC2-PPV-4567890"),
            featured.map { it.workKey },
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
