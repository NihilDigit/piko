package dev.piko.shared.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryProjectionTest {

    @Test
    fun `M to N gcid bindings support shared gcid across works and multi-part plus multi-version within a work`() {
        val files = listOf(
            LibraryFileInput(
                fileId = "f1",
                parentId = "dir1",
                name = "SSIS-123-CD1-4K.mp4",
                gcid = "GCID_CD1_4K",
                sizeBytes = 4_000_000_000L,
                isVideo = true,
                thumbnailUrl = "https://img/cd1.jpg",
            ),
            LibraryFileInput(
                fileId = "f2",
                parentId = "dir1",
                name = "SSIS-123-CD2-4K.mp4",
                gcid = "GCID_CD2_4K",
                sizeBytes = 3_800_000_000L,
                isVideo = true,
            ),
            LibraryFileInput(
                fileId = "f3",
                parentId = "dir1",
                name = "SSIS-123-CD1-1080p-中字.mp4",
                gcid = "GCID_CD1_SUB",
                sizeBytes = 2_100_000_000L,
                isVideo = true,
            ),
            LibraryFileInput(
                fileId = "f4",
                parentId = "dir1",
                name = "SSIS-123.srt",
                gcid = "GCID_SUB_SMALL",
                sizeBytes = 12_000L, // small file -> gcid blacklisted, falls back to fileId
            ),
            LibraryFileInput(
                fileId = "f5",
                parentId = "dir2",
                name = "Omnibus.mp4",
                gcid = "GCID_SHARED",
                sizeBytes = 5_000_000_000L,
                isVideo = true,
            ),
        )

        val metadata = mapOf(
            "av:SSIS-123" to WorkMetadata(
                canonicalKey = "av:SSIS-123",
                title = "Sample AV Title",
                kind = WorkKind.AV,
                providerId = "metatube",
                updatedAt = 200L,
            ),
            "tmdb:movie:999" to WorkMetadata(
                canonicalKey = "tmdb:movie:999",
                title = "Anthology Part A",
                kind = WorkKind.MOVIE,
                providerId = "tmdb",
                updatedAt = 100L,
            ),
        )

        val bindings = listOf(
            WorkBinding(gcid = "GCID_CD1_4K", fallbackFileId = "f1", workKey = "av:SSIS-123", partIndex = 1, versionAttrs = setOf("4K")),
            WorkBinding(gcid = "GCID_CD2_4K", fallbackFileId = "f2", workKey = "av:SSIS-123", partIndex = 2, versionAttrs = setOf("4K")),
            WorkBinding(gcid = "GCID_CD1_SUB", fallbackFileId = "f3", workKey = "av:SSIS-123", partIndex = 1, versionAttrs = setOf("1080P", "中字")),
            WorkBinding(gcid = "GCID_SUB_SMALL", fallbackFileId = "f4", workKey = "av:SSIS-123", role = BindingRole.SUBTITLE),
            // M:N: same GCID_SHARED bound to two different works
            WorkBinding(gcid = "GCID_SHARED", fallbackFileId = "f5", workKey = "av:SSIS-123", role = BindingRole.EXTRA),
            WorkBinding(gcid = "GCID_SHARED", fallbackFileId = "f5", workKey = "tmdb:movie:999", role = BindingRole.MAIN),
        )

        val projection = projectLibrary(files = files, metadataByKey = metadata, bindings = bindings)

        assertEquals(2, projection.works.size)
        val avDetail = assertNotNull(projection.detailFor("av:SSIS-123"))
        assertEquals(3, avDetail.parts.size)
        assertEquals(listOf(1, 1, 2), avDetail.parts.map { it.partIndex })
        assertEquals(1, avDetail.subtitles.size)
        assertEquals("f4", avDetail.subtitles.first().fileId)
        assertEquals(1, avDetail.extras.size)
        assertEquals("f5", avDetail.extras.first().fileId)

        val movieDetail = assertNotNull(projection.detailFor("tmdb:movie:999"))
        assertEquals(1, movieDetail.mainVersions.versionCount)
        assertEquals("f5", movieDetail.primaryFileId)

        // Multi-version group exists for SSIS-123 (two versions of part 1) and is strictly read-only.
        assertEquals(1, projection.multiVersionGroups.size)
        assertTrue(projection.multiVersionGroups.first().isReadOnly)
    }

    @Test
    fun `manual override binding is immune to automatic re-extraction`() {
        val existing = listOf(
            WorkBinding(
                gcid = "GCID_A",
                fallbackFileId = "f1",
                workKey = "tmdb:movie:100",
                source = BindingSource.MANUAL,
                confidence = 1.0f,
                extractorVersion = 1,
            ),
            WorkBinding(
                gcid = "GCID_B",
                fallbackFileId = "f2",
                workKey = "tmdb:movie:200",
                source = BindingSource.AUTO,
                confidence = 0.6f,
                extractorVersion = 1,
            ),
        )

        val incomingAuto = listOf(
            // Newer extractor tries to overwrite manually-bound GCID_A -> must be ignored!
            WorkBinding(
                gcid = "GCID_A",
                fallbackFileId = "f1",
                workKey = "tmdb:movie:999",
                source = BindingSource.AUTO,
                confidence = 0.99f,
                extractorVersion = 5,
            ),
            // Newer extractor updates auto-bound GCID_B -> allowed!
            WorkBinding(
                gcid = "GCID_B",
                fallbackFileId = "f2",
                workKey = "tmdb:movie:200",
                source = BindingSource.AUTO,
                confidence = 0.95f,
                extractorVersion = 2,
                versionAttrs = setOf("4K"),
            ),
        )

        val merged = WorkBindingMerger.merge(existing = existing, incoming = incomingAuto)
        val aBindings = merged.filter { it.normalizedGcid == "GCID_A" }
        assertEquals(1, aBindings.size)
        assertEquals("tmdb:movie:100", aBindings.single().workKey)
        assertEquals(BindingSource.MANUAL, aBindings.single().source)

        val bBindings = merged.filter { it.normalizedGcid == "GCID_B" }
        assertEquals(1, bBindings.size)
        assertEquals(2, bBindings.single().extractorVersion)
        assertEquals(setOf("4K"), bBindings.single().versionAttrs)

        // Incoming MANUAL supersedes existing AUTO for GCID_B.
        val afterManual = WorkBindingMerger.merge(
            existing = merged,
            incoming = listOf(
                WorkBinding(
                    gcid = "GCID_B",
                    fallbackFileId = "f2",
                    workKey = "tmdb:movie:777",
                    source = BindingSource.MANUAL,
                ),
            ),
        )
        val bManual = afterManual.filter { it.normalizedGcid == "GCID_B" }
        assertEquals(1, bManual.size)
        assertEquals("tmdb:movie:777", bManual.single().workKey)
        assertEquals(BindingSource.MANUAL, bManual.single().source)
    }

    @Test
    fun `high-frequency and small-file gcid blacklist guard prevents false cross-file bindings`() {
        val files = (1..6).map { idx ->
            LibraryFileInput(
                fileId = "promo-$idx",
                parentId = "dir-$idx",
                name = "promo-$idx.mp4",
                gcid = "GCID_PROMO_DUP",
                sizeBytes = 10_000_000L,
                isVideo = true,
            )
        } + LibraryFileInput(
            fileId = "tiny-1",
            parentId = "dir-tiny",
            name = "readme.txt",
            gcid = "GCID_TINY",
            sizeBytes = 512L,
        )

        val blacklisted = GcidGuard.detectBlacklistedGcids(files, maxFrequency = 5)
        assertTrue("GCID_PROMO_DUP" in blacklisted)
        assertTrue("GCID_TINY" in blacklisted)

        // Binding with blacklisted gcid and fallbackFileId strips gcid and binds only to fallbackFileId.
        val bindingWithFallback = WorkBinding(gcid = "GCID_PROMO_DUP", fallbackFileId = "promo-1", workKey = "tmdb:movie:1")
        val sanitized = assertNotNull(GcidGuard.sanitizeBinding(bindingWithFallback, blacklistedGcids = blacklisted))
        assertNull(sanitized.gcid)
        assertEquals("promo-1", sanitized.fallbackFileId)

        // Binding with blacklisted gcid and NO fallbackFileId is dropped completely.
        val bindingWithoutFallback = WorkBinding(gcid = "GCID_PROMO_DUP", fallbackFileId = null, workKey = "tmdb:movie:1")
        assertNull(GcidGuard.sanitizeBinding(bindingWithoutFallback, blacklistedGcids = blacklisted))
    }

    @Test
    fun `cross-provider WorkKeyAlias merges tmdb and bgm metadata and bindings cleanly with cycle safety`() {
        val files = listOf(
            LibraryFileInput(
                fileId = "ep1-a",
                parentId = "anime-dir",
                name = "Frieren - 01 [1080p].mkv",
                gcid = "GCID_EP1_A",
                sizeBytes = 900_000_000L,
                isVideo = true,
            ),
            LibraryFileInput(
                fileId = "ep1-b",
                parentId = "anime-dir",
                name = "Frieren - 01 [4K HDR].mkv",
                gcid = "GCID_EP1_B",
                sizeBytes = 2_400_000_000L,
                isVideo = true,
            ),
        )
        val metadata = mapOf(
            "tmdb:tv:209867" to WorkMetadata(
                canonicalKey = "tmdb:tv:209867",
                title = "葬送的芙莉莲",
                posterUrl = "https://tmdb/poster.jpg",
                kind = WorkKind.ANIME,
                providerId = "tmdb",
                updatedAt = 200L,
            ),
            "bgm:400602" to WorkMetadata(
                canonicalKey = "bgm:400602",
                title = "葬送的芙莉莲",
                studio = "MADHOUSE",
                tags = listOf("奇幻", "冒险"),
                kind = WorkKind.ANIME,
                providerId = "bangumi",
                updatedAt = 150L,
            ),
        )
        val units = mapOf(
            "bgm:400602" to listOf(
                WorkUnit(unitKey = "S01E01", workKey = "bgm:400602", seasonNumber = 1, episodeNumber = 1, title = "冒险的终点"),
            ),
        )
        val bindings = listOf(
            WorkBinding(gcid = "GCID_EP1_A", fallbackFileId = "ep1-a", workKey = "tmdb:tv:209867", unitKey = "S01E01", versionAttrs = setOf("1080P")),
            WorkBinding(gcid = "GCID_EP1_B", fallbackFileId = "ep1-b", workKey = "bgm:400602", unitKey = "S01E01", versionAttrs = setOf("4K", "HDR")),
        )
        val aliases = listOf(
            WorkKeyAlias(aliasKey = "bgm:400602", canonicalKey = "tmdb:tv:209867", providerId = "bangumi"),
        )

        val projection = projectLibrary(
            files = files,
            metadataByKey = metadata,
            unitsByWorkKey = units,
            bindings = bindings,
            aliases = aliases,
        )

        assertEquals(1, projection.works.size)
        val card = projection.works.single()
        assertEquals("tmdb:tv:209867", card.canonicalKey)
        assertEquals("MADHOUSE", card.studio)
        assertEquals(listOf("奇幻", "冒险"), card.tags)
        assertEquals(2, card.versionCount)
        assertEquals(1, card.unitCount)

        val detail = assertNotNull(projection.detailFor("tmdb:tv:209867"))
        assertEquals(1, detail.units.size)
        assertEquals("冒险的终点", detail.units.single().title)
        assertEquals(2, detail.units.single().versions.versionCount)

        // Cycle protection check
        val cyclicResolver = WorkKeyAliasResolver(
            listOf(
                WorkKeyAlias("a:1", "b:2"),
                WorkKeyAlias("b:2", "a:1"),
            ),
        )
        assertEquals("a:1", cyclicResolver.resolve("b:2"))
    }

    @Test
    fun `unscraped folder projects on the fly with V and P counts and collage thumbnails`() {
        val files = listOf(
            LibraryFileInput(fileId = "folder-99", parentId = "root", name = "2026 旅行素材合集", isFolder = true, modifiedAt = 500L),
            LibraryFileInput(fileId = "v1", parentId = "folder-99", name = "clip1.mp4", isVideo = true, sizeBytes = 50_000_000L, thumbnailUrl = "https://t/1.jpg", modifiedAt = 501L),
            LibraryFileInput(fileId = "v2", parentId = "folder-99", name = "clip2.mp4", isVideo = true, sizeBytes = 60_000_000L, thumbnailUrl = "https://t/2.jpg", modifiedAt = 502L),
            LibraryFileInput(fileId = "p1", parentId = "folder-99", name = "photo1.jpg", isImage = true, sizeBytes = 3_000_000L, thumbnailUrl = "https://t/3.jpg", modifiedAt = 503L),
            LibraryFileInput(fileId = "p2", parentId = "folder-99", name = "photo2.jpg", isImage = true, sizeBytes = 2_000_000L, thumbnailUrl = "https://t/4.jpg", modifiedAt = 504L),
            LibraryFileInput(fileId = "p3", parentId = "folder-99", name = "photo3.jpg", isImage = true, sizeBytes = 2_000_000L, thumbnailUrl = "https://t/5.jpg", modifiedAt = 505L),
        )

        val projection = projectLibrary(files = files, metadataByKey = emptyMap(), bindings = emptyList())
        assertEquals(1, projection.works.size)
        val card = projection.works.single()
        assertTrue(card.isUnscrapedCollection)
        assertEquals("folder:folder-99", card.canonicalKey)
        assertEquals("2026 旅行素材合集", card.title)
        assertEquals(LibraryCategory.COLLECTION, card.category)
        assertEquals(2, card.videoCount)
        assertEquals(3, card.imageCount)
        assertEquals(listOf("https://t/1.jpg", "https://t/2.jpg", "https://t/3.jpg", "https://t/4.jpg"), card.collageThumbnails)
        assertEquals("v1", card.primaryFileId)
        assertEquals("folder-99", card.primaryParentId)
        assertEquals(1, card.versionCount)
        assertEquals(1, projection.categoryCounts[LibraryCategory.COLLECTION])
        assertEquals(1, projection.filterByCategory(LibraryCategory.COLLECTION).size)
        assertFalse(projection.works.isEmpty())
    }

    @Test
    fun `auxiliary subfolders and pure-image folders in non-COLLECTION sections are excluded while COLLECTION keeps photo folders`() {
        assertTrue(isAuxiliaryMediaFolder("Scans"))
        assertTrue(isAuxiliaryMediaFolder("Booklet"))
        assertTrue(isAuxiliaryMediaFolder("CDs (FLAC)"))
        assertTrue(isAuxiliaryMediaFolder("[VCB-Studio] Fonts"))
        assertTrue(isAuxiliaryMediaFolder("SPs & Extras"))
        assertTrue(isAuxiliaryMediaFolder("扫图"))
        assertTrue(isAuxiliaryMediaFolder("特典"))
        assertTrue(isAuxiliaryMediaFolder("字体"))
        assertTrue(isAuxiliaryMediaFolder("字幕"))
        assertTrue(isAuxiliaryMediaFolder("音乐"))
        assertTrue(isAuxiliaryMediaFolder("原声"))
        assertFalse(isAuxiliaryMediaFolder("葬送的芙莉莲"))
        assertFalse(isAuxiliaryMediaFolder("Dune Part Two (2024)"))
        assertFalse(isAuxiliaryMediaFolder("CD 1"))
        assertFalse(isAuxiliaryMediaFolder("旅行摄影"))

        val files = buildList {
            // ANIME section with main work folder + auxiliary BD subfolders + pure-image subfolder
            add(LibraryFileInput("anime-root", "", "Anime", isFolder = true, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))
            add(LibraryFileInput("frieren", "anime-root", "Frieren", isFolder = true, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))
            add(LibraryFileInput("ep1", "frieren", "Frieren - 01.mkv", isVideo = true, sizeBytes = 900_000_000L, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))
            add(LibraryFileInput("ep2", "frieren", "Frieren - 02.mkv", isVideo = true, sizeBytes = 900_000_000L, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))

            add(LibraryFileInput("scans", "frieren", "Scans", isFolder = true, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))
            add(LibraryFileInput("scan-img", "scans", "page01.jpg", isImage = true, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))
            add(LibraryFileInput("scans-sub", "scans", "Vol1", isFolder = true, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))
            add(LibraryFileInput("scan-sub-img", "scans-sub", "page02.jpg", isImage = true, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))

            add(LibraryFileInput("booklet", "frieren", "Booklet", isFolder = true, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))
            add(LibraryFileInput("bk-img", "booklet", "bk01.png", isImage = true, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))

            add(LibraryFileInput("cds", "frieren", "CDs", isFolder = true, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))
            add(LibraryFileInput("cd-cover", "cds", "cover.jpg", isImage = true, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))

            add(LibraryFileInput("sps", "frieren", "SPs", isFolder = true, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))
            add(LibraryFileInput("sp-vid", "sps", "NCOP.mkv", isVideo = true, sizeBytes = 100_000_000L, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))

            add(LibraryFileInput("zh-scans", "frieren", "扫图", isFolder = true, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))
            add(LibraryFileInput("zh-img", "zh-scans", "01.jpg", isImage = true, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))

            // Pure-image non-auxiliary folder inside ANIME/MOVIE_TV/AUTO must NOT become a poster card
            add(LibraryFileInput("pure-img-anime", "anime-root", "Wallpapers", isFolder = true, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))
            add(LibraryFileInput("wp1", "pure-img-anime", "wall1.jpg", isImage = true, sectionId = "sec-anime", sectionKind = LibrarySectionKind.ANIME))
            add(LibraryFileInput("pure-img-movie", "", "MovieStills", isFolder = true, sectionId = "sec-movie", sectionKind = LibrarySectionKind.MOVIE_TV))
            add(LibraryFileInput("still1", "pure-img-movie", "still1.jpg", isImage = true, sectionId = "sec-movie", sectionKind = LibrarySectionKind.MOVIE_TV))
            add(LibraryFileInput("pure-img-auto", "", "RandomPics", isFolder = true, sectionId = "sec-auto", sectionKind = LibrarySectionKind.AUTO))
            add(LibraryFileInput("pic1", "pure-img-auto", "pic1.jpg", isImage = true, sectionId = "sec-auto", sectionKind = LibrarySectionKind.AUTO))

            // COLLECTION section: photo-only folder IS projected with versionCount == 1, while auxiliary subfolders are still excluded
            add(LibraryFileInput("col-root", "", "Collections", isFolder = true, sectionId = "sec-col", sectionKind = LibrarySectionKind.COLLECTION))
            add(LibraryFileInput("trip-photos", "col-root", "旅行摄影", isFolder = true, sectionId = "sec-col", sectionKind = LibrarySectionKind.COLLECTION))
            for (i in 1..22) {
                add(
                    LibraryFileInput(
                        fileId = "trip-$i",
                        parentId = "trip-photos",
                        name = "IMG_$i.jpg",
                        isImage = true,
                        sectionId = "sec-col",
                        sectionKind = LibrarySectionKind.COLLECTION,
                    ),
                )
            }
            add(LibraryFileInput("col-scans", "col-root", "Scans", isFolder = true, sectionId = "sec-col", sectionKind = LibrarySectionKind.COLLECTION))
            add(LibraryFileInput("col-scan-img", "col-scans", "s1.jpg", isImage = true, sectionId = "sec-col", sectionKind = LibrarySectionKind.COLLECTION))
        }

        val projection = projectLibrary(files = files, metadataByKey = emptyMap(), bindings = emptyList())
        val keys = projection.works.map { it.canonicalKey }.toSet()
        assertEquals(setOf("folder:frieren", "folder:trip-photos"), keys)

        val frierenCard = projection.works.first { it.canonicalKey == "folder:frieren" }
        assertTrue(frierenCard.isUnscrapedCollection)
        assertEquals(2, frierenCard.videoCount)
        assertEquals(1, frierenCard.versionCount)

        val tripCard = projection.works.first { it.canonicalKey == "folder:trip-photos" }
        assertTrue(tripCard.isUnscrapedCollection)
        assertEquals(0, tripCard.videoCount)
        assertEquals(22, tripCard.imageCount)
        assertEquals(1, tripCard.versionCount)
    }

    @Test
    fun `deduplicates identical fileId and identical gcid copies within a unit while keeping distinct versions`() {
        val files = listOf(
            LibraryFileInput("root", "", "Dramas", isFolder = true),
            LibraryFileInput("dir-orig", "root", "[DBD-Raws][命运石之门][MKV]", isFolder = true),
            LibraryFileInput("dir-copy", "root", "[DBD-Raws][命运石之门][MKV](1)", isFolder = true),
            LibraryFileInput(
                fileId = "ep1-copy",
                parentId = "dir-copy",
                name = "[DBD-Raws][Steins;Gate][01][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                gcid = "cf4df44ea3c6e05f4f7dda89b64e03156e95e9f0",
                sizeBytes = 583_534_467L,
                isVideo = true,
            ),
            LibraryFileInput(
                fileId = "ep1-orig",
                parentId = "dir-orig",
                name = "[DBD-Raws][Steins;Gate][01][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                gcid = "CF4DF44EA3C6E05F4F7DDA89B64E03156E95E9F0",
                sizeBytes = 583_534_467L,
                isVideo = true,
            ),
            LibraryFileInput(
                fileId = "ep23-normal",
                parentId = "dir-orig",
                name = "[DBD-Raws][Steins;Gate][23][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                gcid = "51E5F42B3B2D0271D21E248564F4E30AF695F221",
                sizeBytes = 719_738_729L,
                isVideo = true,
            ),
            LibraryFileInput(
                fileId = "ep23-beta",
                parentId = "dir-orig",
                name = "[DBD-Raws][Steins;Gate][23][Beta.Ver][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                gcid = "69C1B3DAF8E72AAC4F5C5C1424833B0CD8A04DFA",
                sizeBytes = 503_513_033L,
                isVideo = true,
            ),
        )

        val metadata = mapOf(
            "bgm:10380" to WorkMetadata(
                canonicalKey = "bgm:10380",
                title = "命运石之门",
                kind = WorkKind.ANIME,
                providerId = "bangumi",
                updatedAt = 300L,
            ),
        )

        val bindings = listOf(
            // Duplicate binding for the same fileId with different partIndex/confidence + identical gcid across two folders
            WorkBinding(
                gcid = "CF4DF44EA3C6E05F4F7DDA89B64E03156E95E9F0",
                fallbackFileId = "ep1-orig",
                workKey = "bgm:10380",
                unitKey = "E01",
                role = BindingRole.MAIN,
                versionAttrs = setOf("1080p", "HEVC", "10bit", "BDRip"),
                source = BindingSource.AUTO,
                confidence = 0.85f,
            ),
            WorkBinding(
                gcid = null,
                fallbackFileId = "ep1-orig",
                workKey = "bgm:10380",
                unitKey = "E01",
                partIndex = 1,
                role = BindingRole.MAIN,
                versionAttrs = setOf("1080p"),
                source = BindingSource.AUTO,
                confidence = 0.5f,
            ),
            WorkBinding(
                gcid = "51E5F42B3B2D0271D21E248564F4E30AF695F221",
                fallbackFileId = "ep23-normal",
                workKey = "bgm:10380",
                unitKey = "E23",
                role = BindingRole.MAIN,
                versionAttrs = setOf("1080p"),
            ),
            WorkBinding(
                gcid = "69C1B3DAF8E72AAC4F5C5C1424833B0CD8A04DFA",
                fallbackFileId = "ep23-beta",
                workKey = "bgm:10380",
                unitKey = "E23",
                role = BindingRole.MAIN,
                versionAttrs = setOf("1080p"),
            ),
        )

        val projection = projectLibrary(files = files, metadataByKey = metadata, bindings = bindings)

        // Duplicate folder copy must NOT spawn an unscraped collection card.
        assertEquals(1, projection.works.size)
        val detail = assertNotNull(projection.detailFor("bgm:10380"))
        val ep01 = detail.units.first { it.unitKey == "E01" }
        assertEquals(1, ep01.versions.versionCount)
        // Shorter-path original folder copy wins over the "(1)" duplicate folder copy.
        assertEquals("ep1-orig", ep01.versions.versions.single().fileId)

        // Distinct gcid versions for Episode 23 (normal + Beta.Ver) remain intact.
        val ep23 = detail.units.first { it.unitKey == "E23" }
        assertEquals(2, ep23.versions.versionCount)
        assertEquals(setOf("ep23-normal", "ep23-beta"), ep23.versions.versions.map { it.fileId }.toSet())
    }

    @Test
    fun `duplicate pack folders with unbound spin-off videos never spawn duplicate raw-folder cards and attach untitled leftovers to dominant work extras`() {
        val packName = "[DBD-Raws][命运石之门][01-24TV全集+SP+剧场版+特典映像][1080P][BDRip][HEVC-10bit][简繁日双语外挂][FLAC][MKV]"
        val files = buildList {
            add(LibraryFileInput("root", "", "Anime", isFolder = true, sectionKind = LibrarySectionKind.ANIME))
            add(LibraryFileInput("dir-copy", "root", "$packName(1)", isFolder = true, sectionKind = LibrarySectionKind.ANIME))
            add(LibraryFileInput("dir-orig", "root", packName, isFolder = true, sectionKind = LibrarySectionKind.ANIME))

            // 6 main episodes bound to 命运石之门 in both duplicate pack folders
            for (ep in 1..6) {
                val epStr = ep.toString().padStart(2, '0')
                val gcid = "GCID_MAIN_$epStr"
                add(
                    LibraryFileInput(
                        fileId = "main-copy-$epStr",
                        parentId = "dir-copy",
                        name = "[DBD-Raws][Steins;Gate][$epStr][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                        gcid = gcid,
                        sizeBytes = 600_000_000L,
                        isVideo = true,
                        sectionKind = LibrarySectionKind.ANIME,
                    ),
                )
                add(
                    LibraryFileInput(
                        fileId = "main-orig-$epStr",
                        parentId = "dir-orig",
                        name = "[DBD-Raws][Steins;Gate][$epStr][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                        gcid = gcid,
                        sizeBytes = 600_000_000L,
                        isVideo = true,
                        sectionKind = LibrarySectionKind.ANIME,
                    ),
                )
            }

            // 4 unbound spin-off videos with identical gcids across both duplicate pack folders
            for (ep in 1..4) {
                val epStr = ep.toString().padStart(2, '0')
                val gcid = "GCID_SPINOFF_$epStr"
                add(
                    LibraryFileInput(
                        fileId = "spinoff-copy-$epStr",
                        parentId = "dir-copy",
                        name = "[DBD-Raws][Steins;Gate][Soumei Eichi no Cognitive Computing][$epStr][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                        gcid = gcid,
                        sizeBytes = 120_000_000L,
                        isVideo = true,
                        sectionKind = LibrarySectionKind.ANIME,
                    ),
                )
                add(
                    LibraryFileInput(
                        fileId = "spinoff-orig-$epStr",
                        parentId = "dir-orig",
                        name = "[DBD-Raws][Steins;Gate][Soumei Eichi no Cognitive Computing][$epStr][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                        gcid = gcid,
                        sizeBytes = 120_000_000L,
                        isVideo = true,
                        sectionKind = LibrarySectionKind.ANIME,
                    ),
                )
            }

            // 1 untitled leftover video in the pack folder -> must attach under dominant work's extras
            add(
                LibraryFileInput(
                    fileId = "leftover-sp",
                    parentId = "dir-orig",
                    name = "SP01.mkv",
                    gcid = "GCID_LEFTOVER_SP01",
                    sizeBytes = 80_000_000L,
                    isVideo = true,
                    sectionKind = LibrarySectionKind.ANIME,
                ),
            )
        }

        val metadata = mapOf(
            "bgm:10380" to WorkMetadata(
                canonicalKey = "bgm:10380",
                title = "命运石之门",
                originalTitle = "Steins;Gate",
                kind = WorkKind.ANIME,
                providerId = "bangumi",
                updatedAt = 500L,
            ),
        )
        val bindings = (1..6).map { ep ->
            val epStr = ep.toString().padStart(2, '0')
            WorkBinding(
                gcid = "GCID_MAIN_$epStr",
                fallbackFileId = "main-orig-$epStr",
                workKey = "bgm:10380",
                unitKey = "E$epStr",
                role = BindingRole.MAIN,
            )
        }

        val projection = projectLibrary(files = files, metadataByKey = metadata, bindings = bindings)

        // Exactly 2 cards: 1 scraped 命运石之门 + 1 clean unscraped spin-off card (never 2 raw pack-folder cards).
        assertEquals(2, projection.works.size)
        assertTrue(projection.works.none { it.title.contains("[DBD-Raws]") })

        val unscraped = projection.works.single { it.isUnscrapedCollection }
        assertEquals("Steins;Gate Soumei Eichi no Cognitive Computing", unscraped.title)
        assertEquals(4, unscraped.videoCount)
        assertEquals("dir-orig", unscraped.primaryParentId)

        val mainDetail = assertNotNull(projection.detailFor("bgm:10380"))
        assertEquals(listOf("leftover-sp"), mainDetail.extras.map { it.fileId })
        assertEquals(7, mainDetail.videoCount)
    }

    @Test
    fun `deduplicates unbound files by gcid across duplicate unscraped folders in non-COLLECTION sections`() {
        val files = listOf(
            LibraryFileInput("root", "", "Anime", isFolder = true, sectionKind = LibrarySectionKind.ANIME),
            LibraryFileInput("dir-copy", "root", "SomeShow (1)", isFolder = true, sectionKind = LibrarySectionKind.ANIME),
            LibraryFileInput("dir-orig", "root", "SomeShow", isFolder = true, sectionKind = LibrarySectionKind.ANIME),
            LibraryFileInput("v1-copy", "dir-copy", "ep01.mkv", gcid = "GCID_UNSCRAPED_1", sizeBytes = 500_000_000L, isVideo = true, sectionKind = LibrarySectionKind.ANIME),
            LibraryFileInput("v2-copy", "dir-copy", "ep02.mkv", gcid = "GCID_UNSCRAPED_2", sizeBytes = 500_000_000L, isVideo = true, sectionKind = LibrarySectionKind.ANIME),
            LibraryFileInput("v1-orig", "dir-orig", "ep01.mkv", gcid = "GCID_UNSCRAPED_1", sizeBytes = 500_000_000L, isVideo = true, sectionKind = LibrarySectionKind.ANIME),
            LibraryFileInput("v2-orig", "dir-orig", "ep02.mkv", gcid = "GCID_UNSCRAPED_2", sizeBytes = 500_000_000L, isVideo = true, sectionKind = LibrarySectionKind.ANIME),
        )

        val projection = projectLibrary(files = files, metadataByKey = emptyMap(), bindings = emptyList())
        assertEquals(1, projection.works.size)
        val card = projection.works.single()
        assertEquals("folder:dir-orig", card.canonicalKey)
        assertEquals("SomeShow", card.title)
        assertEquals(2, card.videoCount)
    }

    @Test
    fun `MultiVersionGroup enforces read-only invariant`() {
        assertFailsWith<IllegalArgumentException> {
            MultiVersionGroup(workKey = "tmdb:movie:1", versions = emptyList(), isReadOnly = false)
        }
    }

    @Test
    fun `multi-folder sections isolate sectionIds per section and propagate providerId`() {
        val moviesSection = LibrarySection(
            id = "sec-movies",
            name = "影视",
            folders = listOf(
                LibrarySectionFolder("m-root-1", "Movies A"),
                LibrarySectionFolder("m-root-2", "Movies B"),
            ),
            kind = LibrarySectionKind.MOVIE_TV,
        )
        val animeSection = LibrarySection(
            id = "sec-anime",
            name = "动漫",
            folders = listOf(LibrarySectionFolder("a-root", "Anime")),
            kind = LibrarySectionKind.ANIME,
        )
        val sections = listOf(moviesSection, animeSection)

        val files = listOf(
            // Section 1: two separate root folders merged into sec-movies
            LibraryFileInput("m-root-1", "", "Movies A", isFolder = true),
            LibraryFileInput("m-sub-1", "m-root-1", "Dune (2021)", isFolder = true),
            LibraryFileInput("f-dune", "m-sub-1", "Dune.2021.mkv", gcid = "GCID_DUNE", sizeBytes = 4_000_000_000L, isVideo = true),
            LibraryFileInput("m-root-2", "", "Movies B", isFolder = true),
            LibraryFileInput("f-inception", "m-root-2", "Inception.2010.mkv", gcid = "GCID_INCEPTION", sizeBytes = 3_500_000_000L, isVideo = true),
            // Section 2: isolated anime section
            LibraryFileInput("a-root", "", "Anime", isFolder = true),
            LibraryFileInput("a-sub-1", "a-root", "Frieren", isFolder = true),
            LibraryFileInput("f-frieren", "a-sub-1", "Frieren - 01.mkv", gcid = "GCID_FRIEREN", sizeBytes = 1_200_000_000L, isVideo = true),
            // Unscraped folder inside anime section
            LibraryFileInput("a-unscraped", "a-root", "Unscraped OVA", isFolder = true),
            LibraryFileInput("f-ova", "a-unscraped", "ova.mkv", gcid = "GCID_OVA", sizeBytes = 800_000_000L, isVideo = true),
            // Work spanning BOTH sections (same workKey bound to files in both sections)
            LibraryFileInput("f-crossover-m", "m-root-1", "Your Name.2016.mkv", gcid = "GCID_CROSS_M", sizeBytes = 2_000_000_000L, isVideo = true),
            LibraryFileInput("f-crossover-a", "a-root", "Kimi no Na wa.mkv", gcid = "GCID_CROSS_A", sizeBytes = 2_100_000_000L, isVideo = true),
        )

        val metadata = mapOf(
            "tmdb:movie:438631" to WorkMetadata(
                canonicalKey = "tmdb:movie:438631",
                title = "Dune",
                kind = WorkKind.MOVIE,
                providerId = "tmdb",
                updatedAt = 300L,
            ),
            "tmdb:movie:27205" to WorkMetadata(
                canonicalKey = "tmdb:movie:27205",
                title = "Inception",
                kind = WorkKind.MOVIE,
                providerId = "tmdb",
                updatedAt = 250L,
            ),
            "bgm:400602" to WorkMetadata(
                canonicalKey = "bgm:400602",
                title = "Frieren",
                kind = WorkKind.ANIME,
                providerId = "bangumi",
                updatedAt = 200L,
            ),
            "tmdb:movie:372058" to WorkMetadata(
                canonicalKey = "tmdb:movie:372058",
                title = "Your Name",
                kind = WorkKind.ANIME,
                providerId = "tmdb",
                updatedAt = 150L,
            ),
        )

        val bindings = listOf(
            WorkBinding(gcid = "GCID_DUNE", fallbackFileId = "f-dune", workKey = "tmdb:movie:438631"),
            WorkBinding(gcid = "GCID_INCEPTION", fallbackFileId = "f-inception", workKey = "tmdb:movie:27205"),
            WorkBinding(gcid = "GCID_FRIEREN", fallbackFileId = "f-frieren", workKey = "bgm:400602"),
            WorkBinding(gcid = "GCID_CROSS_M", fallbackFileId = "f-crossover-m", workKey = "tmdb:movie:372058"),
            WorkBinding(gcid = "GCID_CROSS_A", fallbackFileId = "f-crossover-a", workKey = "tmdb:movie:372058"),
        )

        val projection = projectLibrary(
            files = files,
            metadataByKey = metadata,
            bindings = bindings,
            sections = sections,
        )

        val byKey = projection.works.associateBy { it.canonicalKey }

        // Both folders of sec-movies map to sec-movies only, with providerId propagated.
        val dune = assertNotNull(byKey["tmdb:movie:438631"])
        assertEquals(setOf("sec-movies"), dune.sectionIds)
        assertEquals("tmdb", dune.providerId)

        val inception = assertNotNull(byKey["tmdb:movie:27205"])
        assertEquals(setOf("sec-movies"), inception.sectionIds)
        assertEquals("tmdb", inception.providerId)

        // Anime work is strictly in sec-anime with bangumi providerId.
        val frieren = assertNotNull(byKey["bgm:400602"])
        assertEquals(setOf("sec-anime"), frieren.sectionIds)
        assertEquals("bangumi", frieren.providerId)

        // Unscraped collection belongs to sec-anime and has null providerId.
        val ova = assertNotNull(byKey["folder:a-unscraped"])
        assertTrue(ova.isUnscrapedCollection)
        assertEquals(setOf("sec-anime"), ova.sectionIds)
        assertNull(ova.providerId)

        // Cross-section work carries BOTH sectionIds.
        val crossover = assertNotNull(byKey["tmdb:movie:372058"])
        assertEquals(setOf("sec-movies", "sec-anime"), crossover.sectionIds)
        assertEquals("tmdb", crossover.providerId)

        // filterBySection partitions cleanly.
        assertEquals(
            setOf("tmdb:movie:438631", "tmdb:movie:27205", "tmdb:movie:372058"),
            projection.filterBySection("sec-movies").map { it.canonicalKey }.toSet(),
        )
        assertEquals(
            setOf("bgm:400602", "folder:a-unscraped", "tmdb:movie:372058"),
            projection.filterBySection("sec-anime").map { it.canonicalKey }.toSet(),
        )
    }

    @Test
    fun `rule B collapses leaf actress folder and CD01-03 split folder while preserving unrelated movie category folder`() {
        val codedSection = LibrarySection(
            id = "sec-coded",
            name = "合集",
            folders = listOf(LibrarySectionFolder("coded-root", "FC2(女优)")),
            kind = LibrarySectionKind.CODED,
        )
        val dramaSection = LibrarySection(
            id = "sec-dramas",
            name = "Dramas",
            folders = listOf(LibrarySectionFolder("dramas-root", "Dramas")),
            kind = LibrarySectionKind.MOVIE_TV,
        )

        val files = listOf(
            // 1. Leaf actress folder with 2 FC2 works wrapped in single-work subfolders -> still collapses into 1 card titled "某女优"
            LibraryFileInput("coded-root", "", "FC2(女优)", isFolder = true),
            LibraryFileInput("actress-dir", "coded-root", "某女优", isFolder = true),
            LibraryFileInput("fc2-wrap-1", "actress-dir", "FC2-PPV-1111111", isFolder = true),
            LibraryFileInput("fc2-wrap-2", "actress-dir", "FC2-PPV-2222222", isFolder = true),
            LibraryFileInput("fc2-1", "fc2-wrap-1", "FC2-PPV-1111111.mp4", gcid = "GCID_FC2_1", sizeBytes = 1_500_000_000L, isVideo = true),
            LibraryFileInput("fc2-2", "fc2-wrap-2", "FC2-PPV-2222222.mp4", gcid = "GCID_FC2_2", sizeBytes = 1_600_000_000L, isVideo = true),

            // 2. Folder containing CD01~03 internal subfolder + loose single video -> should collapse into 1 card
            LibraryFileInput("pack-dir", "coded-root", "特别收录合集", isFolder = true),
            LibraryFileInput("cd-sub", "pack-dir", "CD01~03", isFolder = true),
            LibraryFileInput("cd-v1", "cd-sub", "SSIS-001.mp4", gcid = "GCID_CD_1", sizeBytes = 2_000_000_000L, isVideo = true),
            LibraryFileInput("loose-v1", "pack-dir", "bonus_clip.mp4", gcid = "GCID_LOOSE_1", sizeBytes = 500_000_000L, isVideo = true),

            // 3. Clean category leaf folder with 2 unrelated TMDB movies -> stays uncollapsed + becomes category subfolder
            LibraryFileInput("dramas-root", "", "Dramas", isFolder = true),
            LibraryFileInput("thriller-dir", "dramas-root", "悬疑电影", isFolder = true),
            LibraryFileInput("m1", "thriller-dir", "Se7en.1995.mkv", gcid = "GCID_M1", sizeBytes = 4_000_000_000L, isVideo = true),
            LibraryFileInput("m2", "thriller-dir", "Memento.2000.mkv", gcid = "GCID_M2", sizeBytes = 3_800_000_000L, isVideo = true),
        )

        val metadata = mapOf(
            "av:FC2-PPV-1111111" to WorkMetadata(
                canonicalKey = "av:FC2-PPV-1111111",
                title = "FC2 作品一",
                kind = WorkKind.AV,
                providerId = "metatube",
                backdropUrl = "https://img.example/fc2-1.jpg",
            ),
            "av:FC2-PPV-2222222" to WorkMetadata(
                canonicalKey = "av:FC2-PPV-2222222",
                title = "FC2 作品二",
                kind = WorkKind.AV,
                providerId = "metatube",
                backdropUrl = "https://img.example/fc2-2.jpg",
            ),
            "av:SSIS-001" to WorkMetadata(
                canonicalKey = "av:SSIS-001",
                title = "SSIS 作品",
                kind = WorkKind.AV,
                providerId = "metatube",
                posterUrl = "https://img.example/ssis.jpg",
            ),
            "tmdb:movie:807" to WorkMetadata(
                canonicalKey = "tmdb:movie:807",
                title = "七宗罪",
                originalTitle = "Se7en",
                releaseDate = "1995-09-22",
                kind = WorkKind.MOVIE,
                providerId = "tmdb",
            ),
            "tmdb:movie:77" to WorkMetadata(
                canonicalKey = "tmdb:movie:77",
                title = "记忆碎片",
                originalTitle = "Memento",
                releaseDate = "2000-10-11",
                kind = WorkKind.MOVIE,
                providerId = "tmdb",
            ),
        )

        val bindings = listOf(
            WorkBinding(gcid = "GCID_FC2_1", workKey = "av:FC2-PPV-1111111"),
            WorkBinding(gcid = "GCID_FC2_2", workKey = "av:FC2-PPV-2222222"),
            WorkBinding(gcid = "GCID_CD_1", workKey = "av:SSIS-001"),
            WorkBinding(gcid = "GCID_M1", workKey = "tmdb:movie:807"),
            WorkBinding(gcid = "GCID_M2", workKey = "tmdb:movie:77"),
        )

        val projection = projectLibrary(
            files = files,
            metadataByKey = metadata,
            bindings = bindings,
            sections = listOf(codedSection, dramaSection),
        )

        // 1. Actress leaf folder collapsed into 1 card titled "某女优" with 2 members
        val codedWorks = projection.filterBySection("sec-coded")
        assertEquals(2, codedWorks.size)
        val actressCard = assertNotNull(codedWorks.firstOrNull { it.title == "某女优" })
        assertEquals(2, actressCard.seriesMembers.size)
        // 2. CD01~03 + loose bonus video collapsed into 1 card titled "特别收录合集"
        val packCard = assertNotNull(codedWorks.firstOrNull { it.title == "特别收录合集" })
        assertEquals(2, packCard.seriesMembers.size)
        // Neither collapsed leaf folder becomes a category subfolder
        assertTrue(projection.subfoldersBySection["sec-coded"].orEmpty().isEmpty())

        // 3. Unrelated TMDB movies in "悬疑电影" remain separate and expose "悬疑电影" as a category subfolder
        val dramaWorks = projection.filterBySection("sec-dramas")
        assertEquals(2, dramaWorks.size)
        val dramaSubfolders = projection.subfoldersBySection["sec-dramas"].orEmpty()
        assertEquals(1, dramaSubfolders.size)
        assertEquals("悬疑电影", dramaSubfolders.single().name)
        assertEquals(2, dramaSubfolders.single().workCount)
    }
}
