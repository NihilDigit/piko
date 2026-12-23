package dev.piko.shared.library

import dev.piko.shared.smoke.MemoryCacheStore
import dev.piko.shared.smoke.MemoryPreferences
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DramasAccuracyRegressionTest {

    private class FakeFileSource(
        account: String? = "dramas@example.com",
        initialFiles: List<LibraryFileInput> = emptyList(),
    ) : LibraryFileSource {
        override val currentAccount = MutableStateFlow(account)
        override val files = MutableStateFlow(initialFiles)
    }

    private class FakeMetadataProvider(
        override val providerId: String,
        private val onSearch: suspend (MetadataQuery) -> Result<List<MetadataCandidate>> = { Result.success(emptyList()) },
        private val onFetchDetail: suspend (String, WorkKind?) -> Result<MetadataFetchResult?> = { _, _ -> Result.success(null) },
    ) : MetadataProvider {
        override suspend fun search(query: MetadataQuery): Result<List<MetadataCandidate>> = onSearch(query)
        override suspend fun fetchDetail(
            externalId: String,
            kind: WorkKind?,
            language: String,
        ): Result<MetadataFetchResult?> = onFetchDetail(externalId, kind)
    }

    @Test
    fun `strict title matcher rejects all five false-positive collisions from Dramas`() {
        // 1. The Fifth Republic vs The Fifth Element (第五元素)
        val fifthHit = MetadataTitleMatcher.selectBestCandidate(
            query = MetadataQuery(title = "The Fifth Republic", kind = WorkKind.TV, isEpisodic = true),
            candidates = listOf(
                MetadataCandidate(
                    canonicalKey = "bgm:464257",
                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                    externalId = "464257",
                    title = "第五元素",
                    originalTitle = "The Fifth Element",
                    releaseDate = "1997-05-07",
                    kind = WorkKind.MOVIE,
                    isMovieOrTheatrical = true,
                    score = 90f,
                ),
            ),
        )
        assertNull(fifthHit, "The Fifth Republic must never match The Fifth Element")

        // 2. Heya Camp vs Hey A.J.!
        val heyaFalse = MetadataTitleMatcher.selectBestCandidate(
            query = MetadataQuery(title = "Heya Camp", kind = WorkKind.ANIME, isEpisodic = true),
            candidates = listOf(
                MetadataCandidate(
                    canonicalKey = "bgm:738794",
                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                    externalId = "738794",
                    title = "Hey A.J.!",
                    kind = WorkKind.ANIME,
                    score = 80f,
                ),
            ),
        )
        assertNull(heyaFalse, "Heya Camp must never match Hey A.J.!")

        // 3. 胜者即是正义 vs 排球少年剧场版 胜者与败者
        val legalHighFalse = MetadataTitleMatcher.selectBestCandidate(
            query = MetadataQuery(title = "胜者即是正义", isEpisodic = true),
            candidates = listOf(
                MetadataCandidate(
                    canonicalKey = "bgm:12345",
                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                    externalId = "12345",
                    title = "排球少年剧场版 胜者与败者",
                    kind = WorkKind.ANIME,
                    isMovieOrTheatrical = true,
                    score = 95f,
                ),
            ),
        )
        assertNull(legalHighFalse, "胜者即是正义 must never match 排球少年剧场版 胜者与败者")

        // 4. Roger Waters The Wall vs Who Framed Roger Rabbit / Jolly Roger
        val rogerFalse = MetadataTitleMatcher.selectBestCandidate(
            query = MetadataQuery(title = "Roger Waters The Wall", year = 2014, kind = WorkKind.MOVIE),
            candidates = listOf(
                MetadataCandidate(
                    canonicalKey = "bgm:140459",
                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                    externalId = "140459",
                    title = "谁陷害了兔子罗杰",
                    originalTitle = "Who Framed Roger Rabbit",
                    releaseDate = "1988-06-22",
                    kind = WorkKind.MOVIE,
                    score = 88f,
                ),
                MetadataCandidate(
                    canonicalKey = "bgm:137243",
                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                    externalId = "137243",
                    title = "海盗骷髅旗",
                    originalTitle = "Jolly Roger",
                    releaseDate = "1999-10-18",
                    kind = WorkKind.ANIME,
                    score = 70f,
                ),
            ),
        )
        assertNull(rogerFalse, "Roger Waters The Wall must never match Who Framed Roger Rabbit or Jolly Roger")

        // 5. Dr House vs Dr. Terrible's House of Horrible
        val houseFalse = MetadataTitleMatcher.selectBestCandidate(
            query = MetadataQuery(title = "Dr House", year = 2004, kind = WorkKind.TV, isEpisodic = true),
            candidates = listOf(
                MetadataCandidate(
                    canonicalKey = "tvmaze:5945",
                    providerId = TvMazeMetadataProvider.PROVIDER_ID,
                    externalId = "5945",
                    title = "Dr. Terrible's House of Horrible",
                    releaseDate = "2001-11-12",
                    kind = WorkKind.TV,
                    score = 80f,
                ),
            ),
        )
        assertNull(houseFalse, "Dr House must never match Dr. Terrible's House of Horrible")
    }

    @Test
    fun `matcher resolves Heya Camp, Yuru Camp S2, Hyouken II, Saijo no Osewa, and 5th Republic via aliases and season scoring`() {
        // Heya Camp -> 房间露营△ via Bangumi infobox alias
        val heyaHit = MetadataTitleMatcher.selectBestCandidate(
            query = MetadataQuery(title = "Heya Camp", isEpisodic = true),
            candidates = listOf(
                MetadataCandidate(
                    canonicalKey = "bgm:738794",
                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                    externalId = "738794",
                    title = "Hey A.J.!",
                    kind = WorkKind.ANIME,
                    score = 90f,
                ),
                MetadataCandidate(
                    canonicalKey = "bgm:266070",
                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                    externalId = "266070",
                    title = "房间露营△",
                    originalTitle = "へやキャン△",
                    aliases = listOf("室内露营△", "Room Camp", "Heya Camp"),
                    releaseDate = "2020-01-06",
                    kind = WorkKind.ANIME,
                    score = 75f,
                ),
            ),
        )
        assertEquals("bgm:266070", heyaHit?.canonicalKey)

        // Yuru Camp Season 2 -> 摇曳露营△ 第二季 (NEVER 电影 摇曳露营△)
        val yuruS2Hit = MetadataTitleMatcher.selectBestCandidate(
            query = MetadataQuery(title = "Yuru Camp", seasonNumber = 2, isEpisodic = true),
            candidates = listOf(
                MetadataCandidate(
                    canonicalKey = "bgm:262898",
                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                    externalId = "262898",
                    title = "电影 摇曳露营△",
                    originalTitle = "映画 ゆるキャン△",
                    aliases = listOf("Yuru Camp Movie"),
                    releaseDate = "2022-07-01",
                    kind = WorkKind.ANIME,
                    isMovieOrTheatrical = true,
                    score = 95f,
                ),
                MetadataCandidate(
                    canonicalKey = "bgm:207195",
                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                    externalId = "207195",
                    title = "摇曳露营△",
                    originalTitle = "ゆるキャン△",
                    aliases = listOf("Yuru Camp"),
                    releaseDate = "2018-01-04",
                    kind = WorkKind.ANIME,
                    score = 92f,
                ),
                MetadataCandidate(
                    canonicalKey = "bgm:262897",
                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                    externalId = "262897",
                    title = "摇曳露营△ 第二季",
                    originalTitle = "ゆるキャン△ SEASON 2",
                    aliases = listOf("Yuru Camp Season 2", "Laid-Back Camp Season 2"),
                    releaseDate = "2021-01-07",
                    kind = WorkKind.ANIME,
                    score = 88f,
                ),
            ),
        )
        assertEquals("bgm:262897", yuruS2Hit?.canonicalKey)

        // Hyouken no Majutsushi ga Sekai o Suberu II -> Season 2 (o vs wo Romaji normalization + II)
        val hyoukenHit = MetadataTitleMatcher.selectBestCandidate(
            query = MetadataQuery(
                title = "Hyouken no Majutsushi ga Sekai o Suberu II",
                seasonNumber = 2,
                isEpisodic = true,
            ),
            candidates = listOf(
                MetadataCandidate(
                    canonicalKey = "bgm:379687",
                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                    externalId = "379687",
                    title = "冰剑的魔术师将要统一世界",
                    originalTitle = "冰剣の魔術師が世界を統べる",
                    aliases = listOf("Hyouken no Majutsushi ga Sekai wo Suberu"),
                    releaseDate = "2023-01-05",
                    kind = WorkKind.ANIME,
                    score = 70f,
                ),
                MetadataCandidate(
                    canonicalKey = "bgm:654294",
                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                    externalId = "654294",
                    title = "冰剑的魔术师将要统一世界 第二季",
                    originalTitle = "冰剣の魔術師が世界を統べるⅡ",
                    aliases = listOf("Hyouken no Majutsushi ga Sekai wo Suberu II"),
                    releaseDate = "2026-10-08",
                    kind = WorkKind.ANIME,
                    score = 70f,
                ),
            ),
        )
        assertEquals("bgm:654294", hyoukenHit?.canonicalKey)

        // Saijo no Osewa -> light-novel long subtitle prefix match
        val saijoHit = MetadataTitleMatcher.selectBestCandidate(
            query = MetadataQuery(title = "Saijo no Osewa", seasonNumber = 1, isEpisodic = true),
            candidates = listOf(
                MetadataCandidate(
                    canonicalKey = "bgm:602733",
                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                    externalId = "602733",
                    title = "才女的侍从 在满是高岭之花的贵族学校暗中照顾（毫无生活自理能力的）学院第一大小姐",
                    originalTitle = "才女のお世話",
                    aliases = listOf(
                        "Saijo no Osewa: Takane no Hanadarake na Meimonkou de, Gakuin Ichi no Ojou-sama (Seikatsu Nouryoku Kaimu) wo Kagenagara Osewa suru Koto ni Narimashita",
                    ),
                    releaseDate = "2026-07-04",
                    kind = WorkKind.ANIME,
                    score = 70f,
                ),
            ),
        )
        assertEquals("bgm:602733", saijoHit?.canonicalKey)

        // The Fifth Republic -> TVMaze 5th Republic (ordinal equivalence fifth == 5th)
        val fifthTvMaze = MetadataTitleMatcher.selectBestCandidate(
            query = MetadataQuery(title = "The Fifth Republic", year = 2005, kind = WorkKind.TV, isEpisodic = true),
            candidates = listOf(
                MetadataCandidate(
                    canonicalKey = "tvmaze:20356",
                    providerId = TvMazeMetadataProvider.PROVIDER_ID,
                    externalId = "20356",
                    title = "5th Republic",
                    releaseDate = "2005-04-23",
                    kind = WorkKind.TV,
                    score = 80f,
                ),
            ),
        )
        assertEquals("tvmaze:20356", fifthTvMaze?.canonicalKey)
    }

    @Test
    fun `clue extractor handles IV02_1, IV03_1, SP01_1, CM_01, PV_02, multi-language loose episodes, and folder alternates`() {
        assertEquals(5, LibraryClueExtractor.EXTRACTOR_VERSION)

        val extraSamples = listOf(
            "[Airota&Nekomoe kissaten&VCB-Studio] Yuru Camp Season 2 [IV02_1][Ma10p_1080p][x265_flac].mkv" to BindingRole.EXTRA,
            "[Airota&Nekomoe kissaten&VCB-Studio] Yuru Camp Season 2 [IV03_1][Ma10p_1080p][x265_flac].mkv" to BindingRole.EXTRA,
            "[VCB-Studio] Yuru Camp Season 2 [SP01_1][Ma10p_1080p].mkv" to BindingRole.EXTRA,
            "[VCB-Studio] Yuru Camp Season 2 [CM_01][Ma10p_1080p].mkv" to BindingRole.EXTRA,
            "[VCB-Studio] Yuru Camp Season 2 [PV_02][Ma10p_1080p].mkv" to BindingRole.TRAILER,
            "[VCB-Studio] Yuru Camp Season 2 [NCOP1][Ma10p_1080p].mkv" to BindingRole.EXTRA,
            "[VCB-Studio] Yuru Camp Season 2 [NCED2][Ma10p_1080p].mkv" to BindingRole.EXTRA,
            "[VCB-Studio] Yuru Camp Season 2 [Menu01][Ma10p_1080p].mkv" to BindingRole.EXTRA,
            "[DBD-Raws][胜者即是正义][片段][01][1080P][BDRip][HEVC-10bit][FLAC].mkv" to BindingRole.EXTRA,
        )
        for ((name, expectedRole) in extraSamples) {
            val clue = LibraryClueExtractor.extract(
                LibraryFileInput(fileId = name, parentId = "d", name = name, isVideo = true),
            )
            assertEquals(expectedRole, clue.role, "Wrong role for $name")
            assertNull(clue.episodeNumber, "Extra/trailer must not claim episodeNumber: $name")
            assertNull(clue.unitKey, "Extra/trailer must not claim unitKey: $name")
        }

        // Multi-language extensionless loose episode
        val yaniClue = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "yani",
                parentId = "dramas",
                name = "[LoliHouse] 尼古喵喵 (邪竜解放版)  ヤニねこ  Yani Neko  Chainsmoker Cat - 12 [WebRip 1080p HEVC-10bit AAC][简繁内封字幕][END]",
                isVideo = true,
            ),
        )
        assertEquals("尼古喵喵", yaniClue.title)
        assertEquals(12, yaniClue.episodeNumber)
        assertEquals("E12", yaniClue.unitKey)
        assertTrue("ヤニねこ" in yaniClue.alternateTitles)
        assertTrue("Yani Neko" in yaniClue.alternateTitles)
        assertTrue("Chainsmoker Cat" in yaniClue.alternateTitles)

        // Roman numeral season II loose episode
        val hyoukenClue = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "hyouken",
                parentId = "dramas",
                name = "[LoliHouse] Hyouken no Majutsushi ga Sekai o Suberu II - 03 [WebRip 1080p HEVC-10bit AAC SRTx2].mkv",
                isVideo = true,
            ),
        )
        assertEquals("Hyouken no Majutsushi ga Sekai o Suberu II", hyoukenClue.title)
        assertEquals(2, hyoukenClue.seasonNumber)
        assertEquals(3, hyoukenClue.episodeNumber)
        assertEquals("S02E03", hyoukenClue.unitKey)
        assertTrue("Hyouken no Majutsushi ga Sekai o Suberu" in hyoukenClue.alternateTitles)

        // Saijo no Osewa loose episode
        val saijoClue = LibraryClueExtractor.extract(
            LibraryFileInput(
                fileId = "saijo",
                parentId = "dramas",
                name = "[smzase&Y-Raws] Saijo no Osewa - S01E08 - [CHI_JPN][WebRip H265 10bit 1080P].mkv",
                isVideo = true,
            ),
        )
        assertEquals("Saijo no Osewa", saijoClue.title)
        assertEquals(1, saijoClue.seasonNumber)
        assertEquals(8, saijoClue.episodeNumber)
        assertEquals("S01E08", saijoClue.unitKey)

        // The Fifth Republic with Korean parent folder
        val fifthClue = LibraryClueExtractor.extract(
            file = LibraryFileInput(
                fileId = "fifth",
                parentId = "fifth_dir",
                name = "The Fifth Republic E01 MBC SDTVRip XviD.avi",
                isVideo = true,
            ),
            parentFolderName = "[2005][한] 제5공화국 E01-E41 [완]",
        )
        assertEquals("The Fifth Republic", fifthClue.title)
        assertEquals(2005, fifthClue.year)
        assertEquals(1, fifthClue.episodeNumber)
        assertTrue("제5공화국" in fifthClue.alternateTitles, "Expected Korean folder title in alternates: ${fifthClue.alternateTitles}")

        // Dr House with dual-title parent folder
        val houseClue = LibraryClueExtractor.extract(
            file = LibraryFileInput(
                fileId = "house",
                parentId = "house_dir",
                name = "Dr.House.S01E02 1080p.AVC.DTS.Lektor PL.mkv",
                isVideo = true,
            ),
            parentFolderName = "Dr House - House M.D. S01 - S08 (2004 - 2012)",
        )
        assertEquals("Dr House", houseClue.title)
        assertEquals(2004, houseClue.year)
        assertEquals(1, houseClue.seasonNumber)
        assertEquals(2, houseClue.episodeNumber)
        assertTrue("House M D" in houseClue.alternateTitles || houseClue.alternateTitles.any { it.contains("House", ignoreCase = true) })

        // Roger Waters Extras folder recognized as auxiliary
        assertTrue(isAuxiliaryMediaFolder("Roger.Waters-The.Wall.Extras-Grym"))
    }

    @Test
    fun `Silicon Valley multi-season separates cleanly on Bangumi-only and binds as 6-season series on TVMaze`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val files = buildList {
                add(LibraryFileInput("dramas", "", "Dramas", isFolder = true))
                add(LibraryFileInput("sv_root", "dramas", "[HBO] Silicon Valley", isFolder = true))
                val seasonCounts = listOf(1 to 8, 2 to 10, 3 to 10, 4 to 10, 5 to 8, 6 to 7)
                for ((season, epCount) in seasonCounts) {
                    val sDir = "sv_s$season"
                    add(LibraryFileInput(sDir, "sv_root", "Silicon.Valley.S0$season.1080p.BluRay.x265-RARBG", isFolder = true))
                    for (ep in 1..epCount) {
                        val epStr = ep.toString().padStart(2, '0')
                        add(
                            LibraryFileInput(
                                fileId = "sv_s${season}_e$ep",
                                parentId = sDir,
                                name = "Silicon.Valley.S0${season}E$epStr.1080p.BluRay.x265-RARBG.mp4",
                                gcid = "GCID_SV_S${season}_E$ep",
                                sizeBytes = 400_000_000L,
                                isVideo = true,
                            ),
                        )
                    }
                }
            }

            // Scenario A: Bangumi-only -> MUST split by season (NEVER attach 53 episodes to "硅谷 第一季")!
            val bgmOnly = FakeMetadataProvider(
                providerId = BangumiMetadataProvider.PROVIDER_ID,
                onSearch = { query ->
                    val s = query.seasonNumber ?: 1
                    val cnSeason = listOf("", "第一季", "第二季", "第三季", "第四季", "第五季", "第六季")[s]
                    Result.success(
                        listOf(
                            MetadataCandidate(
                                canonicalKey = "bgm:sv_s$s",
                                providerId = BangumiMetadataProvider.PROVIDER_ID,
                                externalId = "sv_s$s",
                                title = "硅谷 $cnSeason",
                                originalTitle = "Silicon Valley Season $s",
                                kind = WorkKind.TV,
                                score = 85f,
                            ),
                        ),
                    )
                },
                onFetchDetail = { externalId, _ ->
                    val s = externalId.removePrefix("sv_s").toInt()
                    val cnSeason = listOf("", "第一季", "第二季", "第三季", "第四季", "第五季", "第六季")[s]
                    Result.success(
                        MetadataFetchResult(
                            metadata = WorkMetadata(
                                canonicalKey = "bgm:$externalId",
                                title = "硅谷 $cnSeason",
                                originalTitle = "Silicon Valley Season $s",
                                kind = WorkKind.TV,
                                providerId = BangumiMetadataProvider.PROVIDER_ID,
                                updatedAt = 10_000L + s,
                            ),
                        ),
                    )
                },
            )
            val coordBgm = LibraryCoordinator(
                fileSource = FakeFileSource(account = "a@test.com", initialFiles = files),
                store = LibraryStore(cacheStore = MemoryCacheStore(), scope = scope, initialAccount = "a@test.com", saveDelayMillis = 10L),
                preferences = MemoryPreferences(),
                scope = scope,
                providerResolver = { ConfiguredMetadataProviders(bangumi = bgmOnly) },
                requestDelayMillis = 0L,
            )
            coordBgm.addSection("dramas", "Dramas", LibrarySectionKind.AUTO)
            coordBgm.scanAndScrape(limit = 20).join()

            val projBgm = withTimeout(5_000) {
                coordBgm.projection.first { p -> p.works.size == 6 && p.works.none { it.isUnscrapedCollection } }
            }
            val s1Detail = assertNotNull(projBgm.detailFor("bgm:sv_s1"))
            assertEquals("硅谷 第一季", s1Detail.metadata.title)
            assertEquals(8, s1Detail.units.size, "Season 1 must have 8 episodes, NOT 53!")
            assertEquals(10, assertNotNull(projBgm.detailFor("bgm:sv_s2")).units.size)
            assertEquals(7, assertNotNull(projBgm.detailFor("bgm:sv_s6")).units.size)

            // Scenario B: TVMaze + Bangumi -> binds to single series-level TVMaze entry with 6 distinct seasons (53 total units)
            val tvMaze = FakeMetadataProvider(
                providerId = TvMazeMetadataProvider.PROVIDER_ID,
                onSearch = {
                    Result.success(
                        listOf(
                            MetadataCandidate(
                                canonicalKey = "tvmaze:143",
                                providerId = TvMazeMetadataProvider.PROVIDER_ID,
                                externalId = "143",
                                title = "Silicon Valley",
                                releaseDate = "2014-04-06",
                                kind = WorkKind.TV,
                                score = 95f,
                            ),
                        ),
                    )
                },
                onFetchDetail = { _, _ ->
                    Result.success(
                        MetadataFetchResult(
                            metadata = WorkMetadata(
                                canonicalKey = "tvmaze:143",
                                title = "Silicon Valley",
                                releaseDate = "2014-04-06",
                                kind = WorkKind.TV,
                                providerId = TvMazeMetadataProvider.PROVIDER_ID,
                                updatedAt = 20_000L,
                            ),
                        ),
                    )
                },
            )
            val coordTvMaze = LibraryCoordinator(
                fileSource = FakeFileSource(account = "b@test.com", initialFiles = files),
                store = LibraryStore(cacheStore = MemoryCacheStore(), scope = scope, initialAccount = "b@test.com", saveDelayMillis = 10L),
                preferences = MemoryPreferences(),
                scope = scope,
                providerResolver = { ConfiguredMetadataProviders(bangumi = bgmOnly, tvMaze = tvMaze) },
                requestDelayMillis = 0L,
            )
            coordTvMaze.addSection("dramas", "Dramas", LibrarySectionKind.AUTO)
            coordTvMaze.scanAndScrape(limit = 20).join()

            val projTvMaze = withTimeout(5_000) {
                coordTvMaze.projection.first { p -> p.detailFor("tvmaze:143") != null }
            }
            val seriesDetail = assertNotNull(projTvMaze.detailFor("tvmaze:143"))
            assertEquals("Silicon Valley", seriesDetail.metadata.title)
            assertEquals(53, seriesDetail.units.size)
            assertEquals(setOf(1, 2, 3, 4, 5, 6), seriesDetail.units.mapNotNull { it.seasonNumber }.toSet())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `loose files in Dramas root scrape individually with multi-language fallback and never dump into a Dramas card`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val files = listOf(
                LibraryFileInput("dramas", "", "Dramas", isFolder = true),
                LibraryFileInput(
                    fileId = "loose_hyouken",
                    parentId = "dramas",
                    name = "[LoliHouse] Hyouken no Majutsushi ga Sekai o Suberu II - 03 [WebRip 1080p HEVC-10bit AAC SRTx2].mkv",
                    gcid = "G_HYOUKEN",
                    sizeBytes = 500_000_000L,
                    isVideo = true,
                ),
                LibraryFileInput(
                    fileId = "loose_saijo",
                    parentId = "dramas",
                    name = "[smzase&Y-Raws] Saijo no Osewa - S01E08 - [CHI_JPN][WebRip H265 10bit 1080P].mkv",
                    gcid = "G_SAIJO",
                    sizeBytes = 330_000_000L,
                    isVideo = true,
                ),
                LibraryFileInput(
                    fileId = "loose_yani",
                    parentId = "dramas",
                    name = "[LoliHouse] 尼古喵喵 (邪竜解放版)  ヤニねこ  Yani Neko  Chainsmoker Cat - 12 [WebRip 1080p HEVC-10bit AAC][简繁内封字幕][END]",
                    gcid = "G_YANI",
                    sizeBytes = 620_000_000L,
                    isVideo = true,
                ),
                LibraryFileInput(
                    fileId = "loose_unmatched_1",
                    parentId = "dramas",
                    name = "[Sub] Totally Unknown Indie Show - 01 [1080p].mkv",
                    gcid = "G_INDIE_1",
                    sizeBytes = 400_000_000L,
                    isVideo = true,
                ),
                LibraryFileInput(
                    fileId = "loose_unmatched_2",
                    parentId = "dramas",
                    name = "[Sub] Totally Unknown Indie Show - 02 [1080p].mkv",
                    gcid = "G_INDIE_2",
                    sizeBytes = 400_000_000L,
                    isVideo = true,
                ),
            )

            // Before scraping: loose files in Dramas root MUST project as separate per-show cards, NOT one "Dramas" card!
            val preProjection = projectLibrary(
                files = files.map { it.copy(sectionId = "sec:dramas", sectionKind = LibrarySectionKind.AUTO) },
                metadataByKey = emptyMap(),
                bindings = emptyList(),
                sectionRootFolderIds = setOf("dramas"),
            )
            assertTrue(preProjection.works.none { it.title == "Dramas" }, "Loose files must never be lumped into a 'Dramas' card")
            assertEquals(4, preProjection.works.size, "Expected 4 distinct loose show cards (2 episodes of Indie Show grouped)")
            val indieCard = preProjection.works.first { it.title.contains("Totally Unknown Indie Show") }
            assertEquals(2, indieCard.videoCount)

            val bangumi = FakeMetadataProvider(
                providerId = BangumiMetadataProvider.PROVIDER_ID,
                onSearch = { query ->
                    assertNotEquals("Dramas", query.title, "Loose root files must never query section folder name")
                    when (query.title) {
                        "Hyouken no Majutsushi ga Sekai o Suberu II" -> Result.success(
                            listOf(
                                MetadataCandidate(
                                    canonicalKey = "bgm:654294",
                                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                                    externalId = "654294",
                                    title = "冰剑的魔术师将要统一世界 第二季",
                                    originalTitle = "冰剣の魔術師が世界を統べるⅡ",
                                    aliases = listOf("Hyouken no Majutsushi ga Sekai wo Suberu II"),
                                    kind = WorkKind.ANIME,
                                    score = 80f,
                                ),
                            ),
                        )
                        "Saijo no Osewa" -> Result.success(
                            listOf(
                                MetadataCandidate(
                                    canonicalKey = "bgm:602733",
                                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                                    externalId = "602733",
                                    title = "才女的侍从",
                                    originalTitle = "才女のお世話",
                                    aliases = listOf("Saijo no Osewa: Takane no Hanadarake na Meimonkou"),
                                    kind = WorkKind.ANIME,
                                    score = 80f,
                                ),
                            ),
                        )
                        // Simulate primary "尼古喵喵" returning empty so fallback to "ヤニねこ" is verified!
                        "尼古喵喵" -> Result.success(emptyList())
                        "ヤニねこ" -> Result.success(
                            listOf(
                                MetadataCandidate(
                                    canonicalKey = "bgm:622206",
                                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                                    externalId = "622206",
                                    title = "尼古喵喵",
                                    originalTitle = "ヤニねこ",
                                    kind = WorkKind.ANIME,
                                    score = 80f,
                                ),
                            ),
                        )
                        else -> Result.success(emptyList())
                    }
                },
                onFetchDetail = { externalId, _ ->
                    val title = when (externalId) {
                        "654294" -> "冰剑的魔术师将要统一世界 第二季"
                        "602733" -> "才女的侍从"
                        "622206" -> "尼古喵喵"
                        else -> return@FakeMetadataProvider Result.success(null)
                    }
                    Result.success(
                        MetadataFetchResult(
                            metadata = WorkMetadata(
                                canonicalKey = "bgm:$externalId",
                                title = title,
                                kind = WorkKind.ANIME,
                                providerId = BangumiMetadataProvider.PROVIDER_ID,
                                updatedAt = 10_000L,
                            ),
                        ),
                    )
                },
            )

            val coord = LibraryCoordinator(
                fileSource = FakeFileSource(account = "loose@test.com", initialFiles = files),
                store = LibraryStore(cacheStore = MemoryCacheStore(), scope = scope, initialAccount = "loose@test.com", saveDelayMillis = 10L),
                preferences = MemoryPreferences(),
                scope = scope,
                providerResolver = { ConfiguredMetadataProviders(bangumi = bangumi) },
                requestDelayMillis = 0L,
            )
            coord.addSection("dramas", "Dramas", LibrarySectionKind.AUTO)
            coord.scanAndScrape(limit = 20).join()

            val proj = withTimeout(5_000) {
                coord.projection.first { p ->
                    p.detailFor("bgm:654294") != null &&
                        p.detailFor("bgm:602733") != null &&
                        p.detailFor("bgm:622206") != null
                }
            }
            assertNotNull(proj.detailFor("bgm:654294"))
            assertNotNull(proj.detailFor("bgm:602733"))
            assertNotNull(proj.detailFor("bgm:622206"))
            assertTrue(proj.works.none { it.title == "Dramas" })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `stale v2 AUTO binding inside auxiliary folder is pruned on v3 rescan while MANUAL binding stays intact`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val files = listOf(
                LibraryFileInput("dramas", "", "Dramas", isFolder = true),
                LibraryFileInput("lh_dir", "dramas", "[DBD-Raws][胜者即是正义]", isFolder = true),
                LibraryFileInput("lh_extra_dir", "lh_dir", "特典映像", isFolder = true),
                LibraryFileInput(
                    fileId = "lh_clip",
                    parentId = "lh_extra_dir",
                    name = "[DBD-Raws][胜者即是正义][片段][01][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                    gcid = "G_LH_CLIP_STALE",
                    sizeBytes = 200_000_000L,
                    isVideo = true,
                ),
                LibraryFileInput(
                    fileId = "manual_file",
                    parentId = "lh_dir",
                    name = "[DBD-Raws][胜者即是正义][01][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                    gcid = "G_LH_MANUAL",
                    sizeBytes = 1_500_000_000L,
                    isVideo = true,
                ),
            )
            val store = LibraryStore(cacheStore = MemoryCacheStore(), scope = scope, initialAccount = "prune@test.com", saveDelayMillis = 10L)
            store.upsertWork(
                metadata = WorkMetadata(canonicalKey = "bgm:haikyuu_wrong", title = "排球少年剧场版 胜者与败者", kind = WorkKind.ANIME, providerId = "bangumi"),
                bindings = listOf(
                    WorkBinding(
                        gcid = "G_LH_CLIP_STALE",
                        fallbackFileId = "lh_clip",
                        workKey = "bgm:haikyuu_wrong",
                        source = BindingSource.AUTO,
                        extractorVersion = 2,
                    ),
                ),
            )
            store.applyManualBindings(
                metadata = WorkMetadata(canonicalKey = "bgm:37566", title = "胜者即是正义", kind = WorkKind.TV, providerId = "bangumi"),
                bindings = listOf(
                    WorkBinding(
                        gcid = "G_LH_MANUAL",
                        fallbackFileId = "manual_file",
                        workKey = "bgm:37566",
                        source = BindingSource.MANUAL,
                        extractorVersion = 1,
                    ),
                ),
            )

            val coord = LibraryCoordinator(
                fileSource = FakeFileSource(account = "prune@test.com", initialFiles = files),
                store = store,
                preferences = MemoryPreferences(),
                scope = scope,
                providerResolver = { ConfiguredMetadataProviders() },
                requestDelayMillis = 0L,
            )
            coord.addSection("dramas", "Dramas", LibrarySectionKind.AUTO)
            coord.scanAndScrape(limit = 10).join()

            val proj = withTimeout(5_000) {
                coord.projection.first { p -> p.detailFor("bgm:37566") != null && p.detailFor("bgm:haikyuu_wrong") == null }
            }
            assertNull(proj.detailFor("bgm:haikyuu_wrong"), "Stale v2 AUTO binding in auxiliary folder must be pruned")
            assertNotNull(proj.detailFor("bgm:37566"), "MANUAL binding must remain intact")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `BangumiMetadataProvider parses infobox aliases and platform, and TvMazeMetadataProvider parses series with episodes`(): Unit = runBlocking {
        val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
        val engine = MockEngine { req ->
            when (req.url.encodedPath) {
                "/v0/search/subjects" -> respond(
                    """
                    {
                      "data": [
                        {
                          "id": 266070,
                          "type": 2,
                          "platform": "TV",
                          "name": "へやキャン△",
                          "name_cn": "房间露营△",
                          "date": "2020-01-06",
                          "score": 7.5,
                          "infobox": [
                            {"key": "别名", "value": [{"v": "室内露营△"}, {"v": "Heya Camp"}]}
                          ]
                        },
                        {
                          "id": 262898,
                          "type": 2,
                          "platform": "剧场版",
                          "name": "映画 ゆるキャン△",
                          "name_cn": "电影 摇曳露营△",
                          "date": "2022-07-01",
                          "score": 8.0
                        }
                      ]
                    }
                    """.trimIndent(),
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
                "/search/shows" -> respond(
                    """
                    [
                      {
                        "score": 0.91,
                        "show": {
                          "id": 20356,
                          "name": "5th Republic",
                          "type": "Scripted",
                          "language": "Korean",
                          "premiered": "2005-04-23",
                          "image": {"original": "https://img/5th.jpg"}
                        }
                      }
                    ]
                    """.trimIndent(),
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
                "/shows/20356" -> respond(
                    """
                    {
                      "id": 20356,
                      "name": "5th Republic",
                      "type": "Scripted",
                      "language": "Korean",
                      "premiered": "2005-04-23",
                      "genres": ["Drama", "History"],
                      "summary": "<p>Historical drama about <b>South Korea</b>.</p>",
                      "network": {"name": "MBC"},
                      "externals": {"imdb": "tt1234567"},
                      "_embedded": {
                        "episodes": [
                          {"id": 1, "name": "Episode 1", "season": 1, "number": 1, "airdate": "2005-04-23"},
                          {"id": 2, "name": "Episode 2", "season": 1, "number": 2, "airdate": "2005-04-24"}
                        ]
                      }
                    }
                    """.trimIndent(),
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
                else -> respond("{}", HttpStatusCode.NotFound, jsonHeaders)
            }
        }
        val http = HttpClient(engine)
        try {
            val bgm = BangumiMetadataProvider(http = http, baseUrl = "https://bgm.test")
            val bgmHits = bgm.search(MetadataQuery(title = "Heya Camp")).getOrThrow()
            assertEquals(2, bgmHits.size)
            assertTrue("Heya Camp" in bgmHits[0].aliases)
            assertFalse(bgmHits[0].isMovieOrTheatrical)
            assertTrue(bgmHits[1].isMovieOrTheatrical)

            val tvm = TvMazeMetadataProvider(http = http, baseUrl = "https://tvmaze.test")
            val tvmHits = tvm.search(MetadataQuery(title = "The Fifth Republic", kind = WorkKind.TV)).getOrThrow()
            assertEquals(1, tvmHits.size)
            assertEquals("tvmaze:20356", tvmHits.single().canonicalKey)

            val detail = assertNotNull(tvm.fetchDetail("20356", WorkKind.TV).getOrThrow())
            assertEquals("5th Republic", detail.metadata.title)
            assertEquals("Historical drama about South Korea.", detail.metadata.overview)
            assertEquals("MBC", detail.metadata.studio)
            assertEquals(2, detail.units.size)
            assertEquals("S01E01", detail.units[0].unitKey)
            assertEquals("imdb:tt1234567", detail.aliases.single().aliasKey)
        } finally {
            http.close()
        }
    }
}
