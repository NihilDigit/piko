package dev.piko.shared.library

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.scrape.MetaTubeService
import dev.piko.shared.smoke.FakePikPakServer
import dev.piko.shared.smoke.MemoryCacheStore
import dev.piko.shared.smoke.MemoryPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryCoordinatorTest {

    private class FakeFileSource(
        account: String? = "test@example.com",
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
        private val _searchCalls = AtomicInteger(0)
        val searchCalls: Int
            get() = _searchCalls.get()

        override suspend fun search(query: MetadataQuery): Result<List<MetadataCandidate>> {
            _searchCalls.incrementAndGet()
            return onSearch(query)
        }

        override suspend fun fetchDetail(
            externalId: String,
            kind: WorkKind?,
            language: String,
        ): Result<MetadataFetchResult?> = onFetchDetail(externalId, kind)
    }

    @Test
    fun `projects unscraped folder collections on the fly and upgrades after scanAndScrape`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val files = listOf(
                LibraryFileInput(fileId = "dir1", parentId = "", name = "SciFi", isFolder = true),
                LibraryFileInput(
                    fileId = "f1",
                    parentId = "dir1",
                    name = "Dune.Part.Two.2024.2160p.mkv",
                    gcid = "GCID_DUNE_4K",
                    sizeBytes = 5_000_000_000L,
                    isVideo = true,
                    thumbnailUrl = "https://thumb/dune.jpg",
                ),
                LibraryFileInput(
                    fileId = "f2",
                    parentId = "dir1",
                    name = "poster.jpg",
                    gcid = "GCID_IMG",
                    sizeBytes = 200_000L,
                    isImage = true,
                    thumbnailUrl = "https://thumb/poster.jpg",
                ),
            )
            val fileSource = FakeFileSource(initialFiles = files)
            val cache = MemoryCacheStore()
            val store = LibraryStore(cacheStore = cache, scope = scope, initialAccount = "test@example.com", saveDelayMillis = 10L)
            val tmdb = FakeMetadataProvider(
                providerId = TmdbMetadataProvider.PROVIDER_ID,
                onSearch = {
                    Result.success(
                        listOf(
                            MetadataCandidate(
                                canonicalKey = "tmdb:movie:693134",
                                providerId = TmdbMetadataProvider.PROVIDER_ID,
                                externalId = "movie:693134",
                                title = "沙丘2",
                                originalTitle = "Dune: Part Two",
                                releaseDate = "2024-02-27",
                                posterUrl = "https://img/dune2.jpg",
                                kind = WorkKind.MOVIE,
                                score = 95f,
                            ),
                        ),
                    )
                },
                onFetchDetail = { _, _ ->
                    Result.success(
                        MetadataFetchResult(
                            metadata = WorkMetadata(
                                canonicalKey = "tmdb:movie:693134",
                                title = "沙丘2",
                                originalTitle = "Dune: Part Two",
                                overview = "Paul Atreides unites with Chani...",
                                releaseDate = "2024-02-27",
                                posterUrl = "https://img/dune2.jpg",
                                kind = WorkKind.MOVIE,
                                providerId = TmdbMetadataProvider.PROVIDER_ID,
                                updatedAt = 10_000L,
                            ),
                        ),
                    )
                },
            )
            val coordinator = LibraryCoordinator(
                fileSource = fileSource,
                store = store,
                preferences = MemoryPreferences(),
                scope = scope,
                providerResolver = { ConfiguredMetadataProviders(tmdb = tmdb) },
                requestDelayMillis = 0L,
            )

            // When no sections are configured, projection MUST stay empty (no full-Drive dump).
            assertTrue(coordinator.projection.value.works.isEmpty())
            coordinator.scanAndScrape(limit = 10).join()
            assertEquals(0, tmdb.searchCalls)

            // Configure dir1 as a MOVIE_TV section.
            coordinator.addSection(folderId = "dir1", folderName = "SciFi", kind = LibrarySectionKind.MOVIE_TV)

            // Before scraping: unscraped folder collection is projected on the fly.
            val initial = withTimeout(5_000) {
                coordinator.projection.first { it.works.isNotEmpty() }
            }
            val collection = initial.works.single()
            assertTrue(collection.isUnscrapedCollection)
            assertEquals(1, collection.videoCount)
            assertEquals(1, collection.imageCount)

            // Run scanAndScrape.
            coordinator.scanAndScrape(limit = 10).join()
            assertFalse(coordinator.isScanning.value)
            assertNull(coordinator.scanProgress.value)
            assertEquals(1, tmdb.searchCalls)
            assertEquals(1, coordinator.lastScanSummary.value?.scannedWorks)
            assertEquals(1, coordinator.lastScanSummary.value?.matchedWorks)
            assertEquals(0, coordinator.lastScanSummary.value?.failedWorks)

            val scraped = withTimeout(5_000) {
                coordinator.projection.first { p -> p.works.any { it.canonicalKey == "tmdb:movie:693134" } }
            }
            val movieCard = scraped.works.first { it.canonicalKey == "tmdb:movie:693134" }
            assertEquals("沙丘2", movieCard.title)
            assertEquals(LibraryCategory.MOVIE_TV, movieCard.category)
            assertFalse(movieCard.isUnscrapedCollection)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `searchCandidates and applyManualMatch override auto bindings and survive scanAndScrape`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val files = listOf(
                LibraryFileInput(
                    fileId = "f1",
                    parentId = "root",
                    name = "SSIS-123-CD1.mp4",
                    gcid = "GCID_AV_1",
                    sizeBytes = 2_000_000_000L,
                    isVideo = true,
                ),
            )
            val fileSource = FakeFileSource(initialFiles = files)
            val cache = MemoryCacheStore()
            val store = LibraryStore(cacheStore = cache, scope = scope, initialAccount = "test@example.com", saveDelayMillis = 10L)

            val metaTube = FakeMetadataProvider(
                providerId = MetaTubeMetadataProvider.PROVIDER_ID,
                onSearch = {
                    Result.success(
                        listOf(
                            MetadataCandidate(
                                canonicalKey = "av:SSIS-123",
                                providerId = MetaTubeMetadataProvider.PROVIDER_ID,
                                externalId = "SSIS-123",
                                title = "Auto Scraped Title",
                                kind = WorkKind.AV,
                                score = 1.0f,
                            ),
                        ),
                    )
                },
                onFetchDetail = { _, _ ->
                    Result.success(
                        MetadataFetchResult(
                            metadata = WorkMetadata(
                                canonicalKey = "av:SSIS-123",
                                title = "Auto Scraped Title",
                                kind = WorkKind.AV,
                                providerId = MetaTubeMetadataProvider.PROVIDER_ID,
                                updatedAt = 1_000L,
                            ),
                        ),
                    )
                },
            )
            val tmdb = FakeMetadataProvider(
                providerId = TmdbMetadataProvider.PROVIDER_ID,
                onSearch = {
                    Result.success(
                        listOf(
                            MetadataCandidate(
                                canonicalKey = "tmdb:movie:100",
                                providerId = TmdbMetadataProvider.PROVIDER_ID,
                                externalId = "movie:100",
                                title = "User Chosen Movie",
                                releaseDate = "2023-05-01",
                                kind = WorkKind.MOVIE,
                                score = 80f,
                            ),
                        ),
                    )
                },
                onFetchDetail = { _, _ ->
                    Result.success(
                        MetadataFetchResult(
                            metadata = WorkMetadata(
                                canonicalKey = "tmdb:movie:100",
                                title = "User Chosen Movie",
                                releaseDate = "2023-05-01",
                                kind = WorkKind.MOVIE,
                                providerId = TmdbMetadataProvider.PROVIDER_ID,
                                updatedAt = 2_000L,
                            ),
                        ),
                    )
                },
            )

            val coordinator = LibraryCoordinator(
                fileSource = fileSource,
                store = store,
                preferences = MemoryPreferences(),
                scope = scope,
                providerResolver = { ConfiguredMetadataProviders(metaTube = metaTube, tmdb = tmdb) },
                requestDelayMillis = 0L,
            )
            coordinator.addSection(folderId = "root", folderName = "Root", kind = LibrarySectionKind.AUTO)

            val hits = coordinator.searchCandidates("User Chosen", kind = WorkKind.MOVIE)
            assertEquals(1, hits.size)
            assertEquals("tmdb:movie:100", hits.single().canonicalKey)

            val applied = coordinator.applyManualMatch(
                gcids = listOf("GCID_AV_1"),
                fallbackFileIds = listOf("f1"),
                candidate = hits.single(),
            )
            assertTrue(applied.isSuccess)
            assertEquals("User Chosen Movie", applied.getOrThrow().title)

            // Subsequent scanAndScrape must NOT overwrite the MANUAL binding.
            coordinator.scanAndScrape(limit = 10).join()
            assertEquals(0, metaTube.searchCalls)

            val projected = withTimeout(5_000) {
                coordinator.projection.first { p -> p.detailFor("tmdb:movie:100") != null }
            }
            val detail = projected.detailFor("tmdb:movie:100")
            assertNotNull(detail)
            assertEquals(BindingSource.MANUAL, detail.mainVersions.versions.single().source)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cancelling scanAndScrape cleanly resets isScanning and scanProgress`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val files = listOf(
                LibraryFileInput(
                    fileId = "f1",
                    parentId = "root",
                    name = "Inception.2010.1080p.mkv",
                    gcid = "GCID_INCEPTION",
                    sizeBytes = 3_000_000_000L,
                    isVideo = true,
                ),
            )
            val tmdb = FakeMetadataProvider(
                providerId = TmdbMetadataProvider.PROVIDER_ID,
                onSearch = {
                    entered.complete(Unit)
                    gate.await()
                    Result.success(emptyList())
                },
            )
            val coordinator = LibraryCoordinator(
                fileSource = FakeFileSource(initialFiles = files),
                store = LibraryStore(cacheStore = MemoryCacheStore(), scope = scope, initialAccount = "test@example.com"),
                preferences = MemoryPreferences(),
                scope = scope,
                providerResolver = { ConfiguredMetadataProviders(tmdb = tmdb) },
                requestDelayMillis = 0L,
            )
            coordinator.addSection(folderId = "root", folderName = "Movies", kind = LibrarySectionKind.MOVIE_TV)

            val job = coordinator.scanAndScrape(limit = 5)
            withTimeout(5_000) { entered.await() }
            assertTrue(coordinator.isScanning.value)

            coordinator.cancelScan()
            job.join()

            assertFalse(coordinator.isScanning.value)
            assertNull(coordinator.scanProgress.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `scopes projection and scraping routing strictly to configured sections and reports scan summary`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val files = listOf(
                LibraryFileInput(fileId = "anime_dir", parentId = "", name = "Anime", isFolder = true),
                LibraryFileInput(fileId = "anime_ep", parentId = "anime_dir", name = "Frieren.S01E01.mkv", gcid = "G_ANIME", sizeBytes = 1_000_000_000L, isVideo = true),
                LibraryFileInput(fileId = "coll_dir", parentId = "", name = "HomeVideos", isFolder = true),
                LibraryFileInput(fileId = "coll_vid", parentId = "coll_dir", name = "Trip.2024.mp4", gcid = "G_COLL", sizeBytes = 500_000_000L, isVideo = true),
                LibraryFileInput(fileId = "other_dir", parentId = "", name = "Unscoped", isFolder = true),
                LibraryFileInput(fileId = "other_vid", parentId = "other_dir", name = "Secret.2024.mkv", gcid = "G_OTHER", sizeBytes = 1_000_000_000L, isVideo = true),
                // Cyclic folder under anime_dir to verify infinite-loop guard
                LibraryFileInput(fileId = "cycle_a", parentId = "anime_dir", name = "CycleA", isFolder = true),
                LibraryFileInput(fileId = "cycle_b", parentId = "cycle_a", name = "CycleB", isFolder = true),
                LibraryFileInput(fileId = "cycle_back", parentId = "cycle_b", name = "CycleA", isFolder = true),
            )
            val cache = MemoryCacheStore()
            val store = LibraryStore(cacheStore = cache, scope = scope, initialAccount = "test@example.com", saveDelayMillis = 10L)

            val callOrder = mutableListOf<String>()
            val bangumi = FakeMetadataProvider(
                providerId = BangumiMetadataProvider.PROVIDER_ID,
                onSearch = {
                    callOrder += "bangumi"
                    Result.failure(RuntimeException("bgm timeout"))
                },
            )
            val tmdb = FakeMetadataProvider(
                providerId = TmdbMetadataProvider.PROVIDER_ID,
                onSearch = {
                    callOrder += "tmdb"
                    Result.success(emptyList())
                },
            )

            val coordinator = LibraryCoordinator(
                fileSource = FakeFileSource(initialFiles = files),
                store = store,
                preferences = MemoryPreferences(),
                scope = scope,
                providerResolver = { ConfiguredMetadataProviders(tmdb = tmdb, bangumi = bangumi) },
                requestDelayMillis = 0L,
            )

            val animeSec = coordinator.addSection("anime_dir", "Anime", LibrarySectionKind.ANIME)
            val collSec = coordinator.addSection("coll_dir", "HomeVideos", LibrarySectionKind.COLLECTION)
            assertEquals(2, coordinator.sections.value.size)

            val proj = withTimeout(5_000) {
                coordinator.projection.first { it.works.size == 2 }
            }
            // other_dir MUST NOT appear in projection
            assertTrue(proj.works.none { it.title == "Unscoped" })

            // Scan: COLLECTION is skipped, ANIME tries Bangumi first then TMDB, and failure is surfaced in lastScanSummary
            coordinator.scanAndScrape(limit = 10).join()
            assertEquals(listOf("bangumi", "tmdb"), callOrder)
            val summary = assertNotNull(coordinator.lastScanSummary.value)
            assertEquals(1, summary.scannedWorks)
            assertEquals(0, summary.matchedWorks)
            assertEquals(1, summary.failedWorks)
            assertTrue(summary.lastError.orEmpty().contains("bgm timeout"))

            // Update section kind & remove section persist across store reload
            coordinator.updateSectionKind(animeSec.id, LibrarySectionKind.MOVIE_TV)
            coordinator.removeSection(collSec.id)
            assertEquals(1, coordinator.sections.value.size)
            assertEquals(LibrarySectionKind.MOVIE_TV, coordinator.sections.value.single().kind)

            val reloadedStore = LibraryStore(cacheStore = cache, scope = scope, initialAccount = "test@example.com")
            reloadedStore.ensureLoaded()
            assertEquals(1, reloadedStore.state.value.sections.size)
            assertEquals(LibrarySectionKind.MOVIE_TV, reloadedStore.state.value.sections.single().kind)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `testTmdbConnection and testBangumiConnection verify provider reachability`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
            val engine = MockEngine { req ->
                when (req.url.encodedPath) {
                    "/3/configuration" -> respond("""{"images":{}}""", headers = jsonHeaders)
                    "/v0/me" -> respond("""{"username":"piko","nickname":"PikoUser"}""", headers = jsonHeaders)
                    "/v0/subjects/1" -> respond("""{"id":1,"name":"Test"}""", headers = jsonHeaders)
                    else -> respond("""{"status_message":"Not found"}""", HttpStatusCode.NotFound, jsonHeaders)
                }
            }
            val coordinator = LibraryCoordinator(
                fileSource = FakeFileSource(),
                store = LibraryStore(cacheStore = MemoryCacheStore(), scope = scope, initialAccount = "test@example.com"),
                preferences = MemoryPreferences(),
                scope = scope,
                providerResolver = { ConfiguredMetadataProviders() },
                metadataHttpClient = { HttpClient(engine) },
            )

            assertTrue(coordinator.testTmdbConnection(apiKey = "test-key", mirrorUrl = "https://tmdb.test").isSuccess)
            assertTrue(coordinator.testTmdbConnection(apiKey = "", mirrorUrl = "https://tmdb.test").isFailure)
            val bgmAuth = coordinator.testBangumiConnection(token = "my-token", mirrorUrl = "https://bgm.test")
            assertTrue(bgmAuth.isSuccess)
            assertTrue(bgmAuth.getOrThrow().contains("PikoUser"))
            assertTrue(coordinator.testBangumiConnection(token = "", mirrorUrl = "https://bgm.test").isSuccess)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `DriveTreeLibraryFileSource indexes unindexed section and publishes immediately before debounce`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val server = FakePikPakServer()
            val movies = server.addFolder("Movies")
            val movieFile = server.addFile("Dune.Part.Two.2024.2160p.mkv", movies.id, hash = "GCID_DUNE_NEW")
            val other = server.addFolder("Unscoped")
            server.addFile("Secret.2024.mkv", other.id, hash = "GCID_SECRET")

            val drive = PikoDriveRepository(server.provider(), MemoryPreferences())
            // Intentionally long debounce (10s) to verify ensureSectionsIndexed publishes synchronously.
            val fileSource = DriveTreeLibraryFileSource(
                driveRepository = drive,
                scope = scope,
                debounceMillis = 10_000L,
            )
            val tmdb = FakeMetadataProvider(
                providerId = TmdbMetadataProvider.PROVIDER_ID,
                onSearch = {
                    Result.success(
                        listOf(
                            MetadataCandidate(
                                canonicalKey = "tmdb:movie:693134",
                                providerId = TmdbMetadataProvider.PROVIDER_ID,
                                externalId = "movie:693134",
                                title = "沙丘2",
                                originalTitle = "Dune: Part Two",
                                kind = WorkKind.MOVIE,
                                score = 95f,
                            ),
                        ),
                    )
                },
                onFetchDetail = { _, _ ->
                    Result.success(
                        MetadataFetchResult(
                            metadata = WorkMetadata(
                                canonicalKey = "tmdb:movie:693134",
                                title = "沙丘2",
                                kind = WorkKind.MOVIE,
                                providerId = TmdbMetadataProvider.PROVIDER_ID,
                                updatedAt = 1_000L,
                            ),
                        ),
                    )
                },
            )
            val coordinator = LibraryCoordinator(
                fileSource = fileSource,
                store = LibraryStore(cacheStore = MemoryCacheStore(), scope = scope, initialAccount = drive.currentAccount),
                preferences = MemoryPreferences(),
                scope = scope,
                providerResolver = { ConfiguredMetadataProviders(tmdb = tmdb) },
                requestDelayMillis = 0L,
            )

            // Add unindexed section and immediately scan without waiting for debounce.
            coordinator.addSection(movies.id, "Movies", LibrarySectionKind.MOVIE_TV)
            coordinator.scanAndScrape(limit = 10).join()

            assertTrue(fileSource.files.value.any { it.fileId == movieFile.id })
            assertTrue(fileSource.files.value.none { it.name == "Secret.2024.mkv" })
            assertEquals(1, tmdb.searchCalls)
            assertEquals(1, coordinator.lastScanSummary.value?.scannedWorks)
            assertEquals(1, coordinator.lastScanSummary.value?.matchedWorks)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `scanAndScrape runs concurrently, skips auxiliary subfolders, and caches negative queries`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val files = listOf(
                LibraryFileInput(fileId = "movies", parentId = "", name = "Movies", isFolder = true),
                LibraryFileInput(fileId = "m1", parentId = "movies", name = "Alpha.2021.1080p.mkv", gcid = "G_ALPHA", sizeBytes = 2_000_000_000L, isVideo = true),
                LibraryFileInput(fileId = "m2", parentId = "movies", name = "Beta.2022.1080p.mkv", gcid = "G_BETA", sizeBytes = 2_000_000_000L, isVideo = true),
                LibraryFileInput(fileId = "m3", parentId = "movies", name = "Gamma.2023.1080p.mkv", gcid = "G_GAMMA", sizeBytes = 2_000_000_000L, isVideo = true),
                LibraryFileInput(fileId = "m4", parentId = "movies", name = "UnknownTitle.2024.1080p.mkv", gcid = "G_UNKNOWN", sizeBytes = 2_000_000_000L, isVideo = true),
                LibraryFileInput(fileId = "sps", parentId = "movies", name = "SPs", isFolder = true),
                LibraryFileInput(fileId = "sp1", parentId = "sps", name = "NCOP.1080p.mkv", gcid = "G_NCOP", sizeBytes = 200_000_000L, isVideo = true),
            )
            val concurrencyLock = Mutex()
            var inFlight = 0
            var maxInFlight = 0
            val bothEntered = CompletableDeferred<Unit>()
            val queriedTitles = mutableListOf<String>()

            val tmdb = FakeMetadataProvider(
                providerId = TmdbMetadataProvider.PROVIDER_ID,
                onSearch = { query ->
                    val reachedParallel = concurrencyLock.withLock {
                        queriedTitles.add(query.title)
                        inFlight++
                        if (inFlight > maxInFlight) maxInFlight = inFlight
                        inFlight >= 2
                    }
                    if (reachedParallel) {
                        bothEntered.complete(Unit)
                    } else {
                        // Wait briefly for a peer coroutine to enter concurrently.
                        runCatching { withTimeout(500) { bothEntered.await() } }
                    }
                    try {
                        if (query.title.contains("UnknownTitle", ignoreCase = true)) {
                            Result.success(emptyList())
                        } else {
                            val key = "tmdb:movie:${query.title.lowercase()}"
                            Result.success(
                                listOf(
                                    MetadataCandidate(
                                        canonicalKey = key,
                                        providerId = TmdbMetadataProvider.PROVIDER_ID,
                                        externalId = "movie:${query.title}",
                                        title = query.title,
                                        kind = WorkKind.MOVIE,
                                        score = 90f,
                                    ),
                                ),
                            )
                        }
                    } finally {
                        concurrencyLock.withLock { inFlight-- }
                    }
                },
                onFetchDetail = { externalId, _ ->
                    val title = externalId.removePrefix("movie:")
                    Result.success(
                        MetadataFetchResult(
                            metadata = WorkMetadata(
                                canonicalKey = "tmdb:movie:${title.lowercase()}",
                                title = title,
                                kind = WorkKind.MOVIE,
                                providerId = TmdbMetadataProvider.PROVIDER_ID,
                                updatedAt = 1_000L,
                            ),
                        ),
                    )
                },
            )

            val coordinator = LibraryCoordinator(
                fileSource = FakeFileSource(initialFiles = files),
                store = LibraryStore(cacheStore = MemoryCacheStore(), scope = scope, initialAccount = "test@example.com", saveDelayMillis = 10L),
                preferences = MemoryPreferences(),
                scope = scope,
                providerResolver = { ConfiguredMetadataProviders(tmdb = tmdb) },
                requestDelayMillis = 0L,
            )
            coordinator.addSection("movies", "Movies", LibrarySectionKind.MOVIE_TV)

            coordinator.scanAndScrape(limit = 10).join()
            assertTrue(maxInFlight >= 2, "Expected concurrent scraping (maxInFlight=$maxInFlight)")
            assertEquals(4, tmdb.searchCalls)
            assertTrue(queriedTitles.none { it.contains("NCOP", ignoreCase = true) })
            assertEquals(4, coordinator.lastScanSummary.value?.scannedWorks)
            assertEquals(3, coordinator.lastScanSummary.value?.matchedWorks)

            // Second scan in the same session MUST hit the negative cache for UnknownTitle.
            coordinator.scanAndScrape(limit = 10).join()
            assertEquals(4, tmdb.searchCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `DriveTreeLibraryFileSource skips descending into auxiliary subfolders for non-COLLECTION sections`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val server = FakePikPakServer()
            val anime = server.addFolder("Anime")
            val frieren = server.addFolder("Frieren", anime.id)
            val ep1 = server.addFile("Frieren - 01.mkv", frieren.id, hash = "GCID_EP1")
            val scans = server.addFolder("Scans", frieren.id)
            val scanImg = server.addFile("page01.jpg", scans.id, hash = "GCID_SCAN1")
            val fonts = server.addFolder("Fonts", frieren.id)
            val fontFile = server.addFile("main.ttf", fonts.id, hash = "GCID_FONT1")

            val drive = PikoDriveRepository(server.provider(), MemoryPreferences())
            val fileSource = DriveTreeLibraryFileSource(
                driveRepository = drive,
                scope = scope,
                debounceMillis = 10_000L,
            )
            val section = LibrarySection(id = "sec-anime", folderId = anime.id, folderName = "Anime", kind = LibrarySectionKind.ANIME)
            fileSource.ensureSectionsIndexed(listOf(section))

            val indexedIds = fileSource.files.value.map { it.fileId }.toSet()
            assertTrue(ep1.id in indexedIds)
            assertFalse(scanImg.id in indexedIds, "Auxiliary Scans subfolder should not be walked")
            assertFalse(fontFile.id in indexedIds, "Auxiliary Fonts subfolder should not be walked")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `golden regression - title similarity gate rejects unrelated Null Cipher and anime mismatches`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val files = listOf(
                LibraryFileInput(fileId = "sec_dir", parentId = "", name = "Shows", isFolder = true),
                LibraryFileInput(
                    fileId = "f_fifth",
                    parentId = "sec_dir",
                    name = "The Fifth Republic E01 MBC SDTVRip XviD.avi",
                    gcid = "G_FIFTH_01",
                    sizeBytes = 700_000_000L,
                    isVideo = true,
                ),
                LibraryFileInput(
                    fileId = "f_lh_ep2",
                    parentId = "sec_dir",
                    name = "[DBD-Raws][胜者即是正义][02][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                    gcid = "G_LH_02",
                    sizeBytes = 2_000_000_000L,
                    isVideo = true,
                ),
                LibraryFileInput(
                    fileId = "f_lh_clip",
                    parentId = "sec_dir",
                    name = "[DBD-Raws][胜者即是正义][片段][01][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                    gcid = "G_LH_CLIP",
                    sizeBytes = 300_000_000L,
                    isVideo = true,
                ),
                LibraryFileInput(
                    fileId = "f_yc_iv",
                    parentId = "sec_dir",
                    name = "[Airota&Nekomoe kissaten&VCB-Studio] Yuru Camp Season 2 [IV01][Ma10p_1080p][x265_aac].mkv",
                    gcid = "G_YC_IV",
                    sizeBytes = 400_000_000L,
                    isVideo = true,
                ),
                LibraryFileInput(
                    fileId = "f_yc_cm",
                    parentId = "sec_dir",
                    name = "[Airota&Nekomoe kissaten&VCB-Studio] Yuru Camp Season 2 [CM][Ma10p_1080p][x265_flac].mkv",
                    gcid = "G_YC_CM",
                    sizeBytes = 100_000_000L,
                    isVideo = true,
                ),
            )
            val store = LibraryStore(
                cacheStore = MemoryCacheStore(),
                scope = scope,
                initialAccount = "test@example.com",
                saveDelayMillis = 10L,
            )

            val bangumi = FakeMetadataProvider(
                providerId = BangumiMetadataProvider.PROVIDER_ID,
                onSearch = { query ->
                    when {
                        query.title.equals("The Fifth Republic", ignoreCase = true) -> Result.success(
                            listOf(
                                MetadataCandidate(
                                    canonicalKey = "bgm:99999",
                                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                                    externalId = "99999",
                                    title = "Null Cipher",
                                    kind = WorkKind.ANIME,
                                    score = 99f,
                                ),
                            ),
                        )
                        query.title == "胜者即是正义" -> {
                            // AUTO section must NOT restrict Bangumi to anime-only (query.kind == null) so live-action dramas match.
                            assertNull(query.kind)
                            Result.success(
                                listOf(
                                    MetadataCandidate(
                                        canonicalKey = "bgm:12345",
                                        providerId = BangumiMetadataProvider.PROVIDER_ID,
                                        externalId = "12345",
                                        title = "排球少年剧场版 胜者与败者",
                                        kind = WorkKind.ANIME,
                                        score = 95f,
                                    ),
                                    MetadataCandidate(
                                        canonicalKey = "bgm:54321",
                                        providerId = BangumiMetadataProvider.PROVIDER_ID,
                                        externalId = "54321",
                                        title = "最强王者的第二人生 第二季",
                                        kind = WorkKind.ANIME,
                                        score = 92f,
                                    ),
                                    MetadataCandidate(
                                        canonicalKey = "bgm:38162",
                                        providerId = BangumiMetadataProvider.PROVIDER_ID,
                                        externalId = "38162",
                                        title = "胜者即是正义",
                                        originalTitle = "リーガル・ハイ",
                                        releaseDate = "2012-04-17",
                                        kind = WorkKind.TV,
                                        score = 88f,
                                    ),
                                ),
                            )
                        }
                        query.title.equals("Yuru Camp", ignoreCase = true) -> Result.success(
                            listOf(
                                MetadataCandidate(
                                    canonicalKey = "bgm:262897",
                                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                                    externalId = "262897",
                                    title = "摇曳露营△ 第二季",
                                    originalTitle = "Yuru Camp Season 2",
                                    releaseDate = "2021-01-07",
                                    kind = WorkKind.ANIME,
                                    score = 85f,
                                ),
                            ),
                        )
                        else -> Result.success(emptyList())
                    }
                },
                onFetchDetail = { externalId, kind ->
                    when (externalId) {
                        "38162" -> Result.success(
                            MetadataFetchResult(
                                metadata = WorkMetadata(
                                    canonicalKey = "bgm:38162",
                                    title = "胜者即是正义",
                                    originalTitle = "リーガル・ハイ",
                                    releaseDate = "2012-04-17",
                                    kind = WorkKind.TV,
                                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                                    updatedAt = 10_000L,
                                ),
                            ),
                        )
                        "262897" -> Result.success(
                            MetadataFetchResult(
                                metadata = WorkMetadata(
                                    canonicalKey = "bgm:262897",
                                    title = "摇曳露营△ 第二季",
                                    originalTitle = "Yuru Camp Season 2",
                                    releaseDate = "2021-01-07",
                                    kind = WorkKind.ANIME,
                                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                                    updatedAt = 10_000L,
                                ),
                            ),
                        )
                        else -> Result.success(null)
                    }
                },
            )

            val coordinator = LibraryCoordinator(
                fileSource = FakeFileSource(initialFiles = files),
                store = store,
                preferences = MemoryPreferences(),
                scope = scope,
                providerResolver = { ConfiguredMetadataProviders(bangumi = bangumi) },
                requestDelayMillis = 0L,
            )
            coordinator.addSection("sec_dir", "Shows", LibrarySectionKind.AUTO)
            coordinator.scanAndScrape(limit = 20).join()

            val bindings = store.state.value.bindings
            // 1. The Fifth Republic MUST reject Null Cipher and remain unbound.
            assertTrue(bindings.none { it.fallbackFileId == "f_fifth" })
            assertNull(store.state.value.metadataByKey["bgm:99999"])

            // 2. Legal High [02] and [片段][01] MUST both bind to bgm:38162 (same work), NOT Haikyuu or TBATE.
            val lhEp2Binding = bindings.single { it.fallbackFileId == "f_lh_ep2" }
            val lhClipBinding = bindings.single { it.fallbackFileId == "f_lh_clip" }
            assertEquals("bgm:38162", lhEp2Binding.workKey)
            assertEquals("E02", lhEp2Binding.unitKey)
            assertEquals(BindingRole.MAIN, lhEp2Binding.role)
            assertEquals(LibraryClueExtractor.EXTRACTOR_VERSION, lhEp2Binding.extractorVersion)

            assertEquals("bgm:38162", lhClipBinding.workKey)
            assertNull(lhClipBinding.unitKey)
            assertEquals(BindingRole.EXTRA, lhClipBinding.role)

            // 3. Yuru Camp Season 2 [IV01] and [CM] MUST be EXTRA with NO E02/S02E02 unitKey.
            val ycIvBinding = bindings.single { it.fallbackFileId == "f_yc_iv" }
            val ycCmBinding = bindings.single { it.fallbackFileId == "f_yc_cm" }
            assertEquals("bgm:262897", ycIvBinding.workKey)
            assertEquals(BindingRole.EXTRA, ycIvBinding.role)
            assertNull(ycIvBinding.unitKey)
            assertEquals("bgm:262897", ycCmBinding.workKey)
            assertEquals(BindingRole.EXTRA, ycCmBinding.role)
            assertNull(ycCmBinding.unitKey)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `golden regression - extractorVersion bump replaces stale v1 AUTO bindings while keeping MANUAL bindings`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val files = listOf(
                LibraryFileInput(fileId = "sec_dir", parentId = "", name = "Shows", isFolder = true),
                LibraryFileInput(
                    fileId = "f_fifth",
                    parentId = "sec_dir",
                    name = "The Fifth Republic E01 MBC SDTVRip XviD.avi",
                    gcid = "G_FIFTH_STALE",
                    sizeBytes = 700_000_000L,
                    isVideo = true,
                ),
                LibraryFileInput(
                    fileId = "f_lh",
                    parentId = "sec_dir",
                    name = "[DBD-Raws][胜者即是正义][02][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                    gcid = "G_LH_STALE",
                    sizeBytes = 2_000_000_000L,
                    isVideo = true,
                ),
                LibraryFileInput(
                    fileId = "f_manual",
                    parentId = "sec_dir",
                    name = "[DBD-Raws][胜者即是正义][03][1080P][BDRip][HEVC-10bit][FLAC].mkv",
                    gcid = "G_LH_MANUAL",
                    sizeBytes = 2_000_000_000L,
                    isVideo = true,
                ),
            )
            val store = LibraryStore(
                cacheStore = MemoryCacheStore(),
                scope = scope,
                initialAccount = "test@example.com",
                saveDelayMillis = 10L,
            )
            // Seed stale v1 bad AUTO bindings and one v1 MANUAL binding.
            store.upsertWork(
                metadata = WorkMetadata(
                    canonicalKey = "bgm:99999",
                    title = "Null Cipher",
                    kind = WorkKind.ANIME,
                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                    updatedAt = 1_000L,
                ),
                bindings = listOf(
                    WorkBinding(
                        gcid = "G_FIFTH_STALE",
                        fallbackFileId = "f_fifth",
                        workKey = "bgm:99999",
                        source = BindingSource.AUTO,
                        extractorVersion = 1,
                    ),
                ),
            )
            store.upsertWork(
                metadata = WorkMetadata(
                    canonicalKey = "bgm:12345",
                    title = "排球少年剧场版 胜者与败者",
                    kind = WorkKind.ANIME,
                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                    updatedAt = 1_000L,
                ),
                bindings = listOf(
                    WorkBinding(
                        gcid = "G_LH_STALE",
                        fallbackFileId = "f_lh",
                        workKey = "bgm:12345",
                        source = BindingSource.AUTO,
                        extractorVersion = 1,
                    ),
                ),
            )
            store.applyManualBindings(
                metadata = WorkMetadata(
                    canonicalKey = "bgm:77777",
                    title = "Manual Override Work",
                    kind = WorkKind.TV,
                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                    updatedAt = 1_000L,
                ),
                bindings = listOf(
                    WorkBinding(
                        gcid = "G_LH_MANUAL",
                        fallbackFileId = "f_manual",
                        workKey = "bgm:77777",
                        source = BindingSource.MANUAL,
                        extractorVersion = 1,
                    ),
                ),
            )

            val bangumi = FakeMetadataProvider(
                providerId = BangumiMetadataProvider.PROVIDER_ID,
                onSearch = { query ->
                    when {
                        query.title.equals("The Fifth Republic", ignoreCase = true) -> Result.success(
                            listOf(
                                MetadataCandidate(
                                    canonicalKey = "bgm:99999",
                                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                                    externalId = "99999",
                                    title = "Null Cipher",
                                    kind = WorkKind.ANIME,
                                    score = 99f,
                                ),
                            ),
                        )
                        query.title == "胜者即是正义" -> Result.success(
                            listOf(
                                MetadataCandidate(
                                    canonicalKey = "bgm:38162",
                                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                                    externalId = "38162",
                                    title = "胜者即是正义",
                                    kind = WorkKind.TV,
                                    score = 90f,
                                ),
                            ),
                        )
                        else -> Result.success(emptyList())
                    }
                },
                onFetchDetail = { externalId, _ ->
                    if (externalId == "38162") {
                        Result.success(
                            MetadataFetchResult(
                                metadata = WorkMetadata(
                                    canonicalKey = "bgm:38162",
                                    title = "胜者即是正义",
                                    kind = WorkKind.TV,
                                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                                    updatedAt = 5_000L,
                                ),
                            ),
                        )
                    } else {
                        Result.success(null)
                    }
                },
            )

            val coordinator = LibraryCoordinator(
                fileSource = FakeFileSource(initialFiles = files),
                store = store,
                preferences = MemoryPreferences(),
                scope = scope,
                providerResolver = { ConfiguredMetadataProviders(bangumi = bangumi) },
                requestDelayMillis = 0L,
            )
            coordinator.addSection("sec_dir", "Shows", LibrarySectionKind.AUTO)
            coordinator.scanAndScrape(limit = 20).join()

            val bindings = store.state.value.bindings
            // Stale bad AUTO binding for The Fifth Republic -> Null Cipher is pruned.
            assertTrue(bindings.none { it.fallbackFileId == "f_fifth" })

            // Stale bad AUTO binding for Legal High -> Haikyuu is replaced with bgm:38162 at extractorVersion = 2.
            val lhBindings = bindings.filter { it.fallbackFileId == "f_lh" }
            assertEquals(1, lhBindings.size)
            assertEquals("bgm:38162", lhBindings.single().workKey)
            assertEquals(LibraryClueExtractor.EXTRACTOR_VERSION, lhBindings.single().extractorVersion)

            // MANUAL binding remains untouched.
            val manualBinding = bindings.single { it.fallbackFileId == "f_manual" }
            assertEquals("bgm:77777", manualBinding.workKey)
            assertEquals(BindingSource.MANUAL, manualBinding.source)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `scanAndScrape scrapes FC2 files (direct filename and parent folder) via MetaTube with fallback=true and proxy images`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
            val searchRequests = java.util.Collections.synchronizedList(mutableListOf<Pair<String?, String?>>())
            val mockEngine = MockEngine { request ->
                when (request.url.encodedPath) {
                    "/v1/movies/search" -> {
                        val q = request.url.parameters["q"]
                        val fallback = request.url.parameters["fallback"]
                        searchRequests.add(q to fallback)
                        if (fallback != "true") {
                            respond("""{"error":{"code":404,"message":"info not found"}}""", HttpStatusCode.NotFound, jsonHeaders)
                        } else when (q) {
                            "FC2-1234567" -> respond(
                                """{"data":[{"id":"1234567","number":"FC2-1234567","title":"【個撮】素人作品A","provider":"FC2","cover_url":"https://upstream.fc2/a.jpg"}]}""",
                                headers = jsonHeaders,
                            )
                            "FC2-7654321" -> respond(
                                """{"data":[{"id":"7654321","number":"FC2-7654321","title":"【個人撮影】素人作品B","provider":"FC2PPVDB","cover_url":"https://upstream.fc2/b.jpg"}]}""",
                                headers = jsonHeaders,
                            )
                            else -> respond("""{"error":{"code":404,"message":"info not found"}}""", HttpStatusCode.NotFound, jsonHeaders)
                        }
                    }
                    "/v1/movies/FC2/1234567" -> respond(
                        """{"data":{"id":"1234567","number":"FC2-1234567","title":"【個撮】素人作品A 完整版","provider":"FC2","cover_url":"https://upstream.fc2/a.jpg","release_date":"2025-03-01","maker":"SellerA"}}""",
                        headers = jsonHeaders,
                    )
                    "/v1/movies/FC2PPVDB/7654321" -> respond(
                        """{"data":{"id":"7654321","number":"FC2-7654321","title":"【個人撮影】素人作品B 完整版","provider":"FC2PPVDB","cover_url":"https://upstream.fc2/b.jpg","release_date":"2025-03-02","maker":"SellerB"}}""",
                        headers = jsonHeaders,
                    )
                    else -> respond("""{"error":{"code":404,"message":"not found"}}""", HttpStatusCode.NotFound, jsonHeaders)
                }
            }

            val prefs = MemoryPreferences().apply {
                metaTubeUrlFlow.value = "http://metatube.local:8080"
                metaTubeTokenFlow.value = "tok"
            }
            val metaTubeService = MetaTubeService(prefs, scope = scope) { HttpClient(mockEngine) }
            val metaTubeProvider = MetaTubeMetadataProvider(metaTubeService)

            val files = listOf(
                LibraryFileInput("auto-root", "", "AutoMedia", isFolder = true, sectionId = "sec-auto", sectionKind = LibrarySectionKind.AUTO),
                LibraryFileInput("fc2-direct", "auto-root", "FC2-PPV-1234567.mp4", gcid = "GCID_FC2_A", sizeBytes = 1_500_000_000L, isVideo = true, sectionId = "sec-auto", sectionKind = LibrarySectionKind.AUTO),
                LibraryFileInput("coded-root", "", "CodedMedia", isFolder = true, sectionId = "sec-coded", sectionKind = LibrarySectionKind.CODED),
                LibraryFileInput("fc2-folder", "coded-root", "FC2-PPV-7654321", isFolder = true, sectionId = "sec-coded", sectionKind = LibrarySectionKind.CODED),
                LibraryFileInput("fc2-nested", "fc2-folder", "1.mp4", gcid = "GCID_FC2_B", sizeBytes = 1_600_000_000L, isVideo = true, sectionId = "sec-coded", sectionKind = LibrarySectionKind.CODED),
            )

            val store = LibraryStore(cacheStore = MemoryCacheStore(), scope = scope, initialAccount = "test@example.com", saveDelayMillis = 10L)
            val coordinator = LibraryCoordinator(
                fileSource = FakeFileSource(initialFiles = files),
                store = store,
                preferences = prefs,
                scope = scope,
                providerResolver = { ConfiguredMetadataProviders(metaTube = metaTubeProvider) },
                requestDelayMillis = 0L,
            )
            coordinator.addSection("auto-root", "AutoMedia", LibrarySectionKind.AUTO)
            coordinator.addSection("coded-root", "CodedMedia", LibrarySectionKind.CODED)

            coordinator.scanAndScrape(limit = 10).join()

            assertTrue(searchRequests.contains("FC2-1234567" to "true"), "Expected FC2-1234567 with fallback=true, got $searchRequests")
            assertTrue(searchRequests.contains("FC2-7654321" to "true"), "Expected FC2-7654321 with fallback=true, got $searchRequests")

            val projection = withTimeout(3_000) {
                coordinator.projection.first { p -> p.detailFor("av:FC2-PPV-1234567") != null && p.detailFor("av:FC2-PPV-7654321") != null }
            }
            val directDetail = assertNotNull(projection.detailFor("av:FC2-PPV-1234567"))
            assertEquals("【個撮】素人作品A 完整版", directDetail.metadata.title)
            assertEquals("http://metatube.local:8080/v1/images/primary/FC2/1234567", directDetail.metadata.posterUrl)
            assertEquals("http://metatube.local:8080/v1/images/backdrop/FC2/1234567", directDetail.metadata.backdropUrl)

            val nestedDetail = assertNotNull(projection.detailFor("av:FC2-PPV-7654321"))
            assertEquals("【個人撮影】素人作品B 完整版", nestedDetail.metadata.title)
            assertEquals("http://metatube.local:8080/v1/images/primary/FC2PPVDB/7654321", nestedDetail.metadata.posterUrl)
            assertEquals("http://metatube.local:8080/v1/images/backdrop/FC2PPVDB/7654321", nestedDetail.metadata.backdropUrl)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `CODED section skips uncoded folders and scrapes FC2 and JAV works with MetaTube`() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val queries = java.util.Collections.synchronizedList(mutableListOf<String>())
            val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
            val mockEngine = MockEngine { req ->
                when (req.url.encodedPath) {
                    "/v1/movies/search" -> {
                        val q = req.url.parameters["q"].orEmpty()
                        queries.add(q)
                        when (q) {
                            "FC2-3121790" -> respond(
                                """{"data":[{"id":"3121790","number":"FC2-3121790","title":"【衝撃の問題作】","provider":"FC2DB","release_date":"2022-11-03T00:00:00Z"}]}""",
                                headers = jsonHeaders,
                            )
                            "AVOP-069" -> respond(
                                """{"data":[{"id":"AVOP-069","number":"AVOP-069","title":"100人×中出し 上原亜衣","provider":"JavBus","actors":["上原亜衣"],"release_date":"2014-08-01T00:00:00Z"}]}""",
                                headers = jsonHeaders,
                            )
                            else -> respond("""{"error":{"code":404,"message":"info not found"}}""", HttpStatusCode.NotFound, jsonHeaders)
                        }
                    }
                    "/v1/movies/FC2DB/3121790" -> respond(
                        """{"data":{"id":"3121790","number":"FC2-3121790","title":"【衝撃の問題作】","provider":"FC2DB","maker":"KING POWER D","release_date":"2022-11-03T00:00:00Z"}}""",
                        headers = jsonHeaders,
                    )
                    "/v1/movies/JavBus/AVOP-069" -> respond(
                        """{"data":{"id":"AVOP-069","number":"AVOP-069","title":"100人×中出し 上原亜衣","provider":"JavBus","actors":["上原亜衣"],"release_date":"2014-08-01T00:00:00Z"}}""",
                        headers = jsonHeaders,
                    )
                    else -> respond("""{"error":{"code":404,"message":"not found"}}""", HttpStatusCode.NotFound, jsonHeaders)
                }
            }

            val prefs = MemoryPreferences().apply {
                metaTubeUrlFlow.value = "https://metatube-server.hf.space/"
            }
            val metaTubeService = MetaTubeService(prefs, scope = scope) { HttpClient(mockEngine) }
            val metaTubeProvider = MetaTubeMetadataProvider(metaTubeService)

            val files = listOf(
                LibraryFileInput("coded-root", "", "FC2", isFolder = true, sectionId = "sec-coded", sectionKind = LibrarySectionKind.CODED),
                LibraryFileInput("uncoded-dir", "coded-root", "英文学を学ぶ有名大学1年生 ちあき", isFolder = true, sectionId = "sec-coded", sectionKind = LibrarySectionKind.CODED),
                LibraryFileInput("uncoded-vid", "uncoded-dir", "clip1.mp4", gcid = "GCID_UNCODED", sizeBytes = 900_000_000L, isVideo = true, sectionId = "sec-coded", sectionKind = LibrarySectionKind.CODED),
                LibraryFileInput("fc2-vid", "coded-root", "FC2-PPV-3121790.mp4", gcid = "GCID_3121790", sizeBytes = 1_500_000_000L, isVideo = true, sectionId = "sec-coded", sectionKind = LibrarySectionKind.CODED),
                LibraryFileInput("jav-vid", "coded-root", "AVOP-069-U 100人×中出し 上原亜衣.mkv", gcid = "GCID_AVOP069", sizeBytes = 1_800_000_000L, isVideo = true, sectionId = "sec-coded", sectionKind = LibrarySectionKind.CODED),
            )

            val store = LibraryStore(cacheStore = MemoryCacheStore(), scope = scope, initialAccount = "test@example.com", saveDelayMillis = 10L)
            val coordinator = LibraryCoordinator(
                fileSource = FakeFileSource(initialFiles = files),
                store = store,
                preferences = prefs,
                scope = scope,
                providerResolver = { ConfiguredMetadataProviders(metaTube = metaTubeProvider) },
                requestDelayMillis = 0L,
            )
            coordinator.addSection("coded-root", "FC2", LibrarySectionKind.CODED)

            // Even with limit = 2, the uncoded folder must NOT consume a scan slot or hit MetaTube.
            coordinator.scanAndScrape(limit = 2).join()

            assertEquals(setOf("FC2-3121790", "AVOP-069"), queries.toSet(), "Uncoded folders must not be queried on MetaTube")
            val summary = assertNotNull(coordinator.lastScanSummary.value)
            assertEquals(2, summary.scannedWorks)
            assertEquals(2, summary.matchedWorks)
            assertEquals(0, summary.failedWorks)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `scanAndScrape with sectionId only scrapes works inside the targeted multi-folder section`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val files = listOf(
                LibraryFileInput("m-dir-1", "", "Movies Part 1", isFolder = true),
                LibraryFileInput("f-m1", "m-dir-1", "Dune.Part.Two.2024.mkv", gcid = "GCID_M1", sizeBytes = 4_000_000_000L, isVideo = true),
                LibraryFileInput("m-dir-2", "", "Movies Part 2", isFolder = true),
                LibraryFileInput("f-m2", "m-dir-2", "Inception.2010.mkv", gcid = "GCID_M2", sizeBytes = 3_500_000_000L, isVideo = true),
                LibraryFileInput("a-dir", "", "Anime", isFolder = true),
                LibraryFileInput("f-a1", "a-dir", "Frieren - 01.mkv", gcid = "GCID_A1", sizeBytes = 1_200_000_000L, isVideo = true),
            )

            val queriedTitles = mutableListOf<String>()
            val queryLock = Mutex()
            val tmdb = FakeMetadataProvider(
                providerId = TmdbMetadataProvider.PROVIDER_ID,
                onSearch = { query ->
                    queryLock.withLock { queriedTitles.add(query.title) }
                    when {
                        query.title.contains("Dune", ignoreCase = true) -> Result.success(
                            listOf(
                                MetadataCandidate(
                                    canonicalKey = "tmdb:movie:693134",
                                    providerId = TmdbMetadataProvider.PROVIDER_ID,
                                    externalId = "movie:693134",
                                    title = "Dune: Part Two",
                                    releaseDate = "2024-02-27",
                                    kind = WorkKind.MOVIE,
                                    score = 95f,
                                ),
                            ),
                        )
                        query.title.contains("Inception", ignoreCase = true) -> Result.success(
                            listOf(
                                MetadataCandidate(
                                    canonicalKey = "tmdb:movie:27205",
                                    providerId = TmdbMetadataProvider.PROVIDER_ID,
                                    externalId = "movie:27205",
                                    title = "Inception",
                                    releaseDate = "2010-07-16",
                                    kind = WorkKind.MOVIE,
                                    score = 95f,
                                ),
                            ),
                        )
                        else -> Result.success(emptyList())
                    }
                },
            )
            val bgm = FakeMetadataProvider(
                providerId = BangumiMetadataProvider.PROVIDER_ID,
                onSearch = { query ->
                    queryLock.withLock { queriedTitles.add(query.title) }
                    if (query.title.contains("Frieren", ignoreCase = true)) {
                        Result.success(
                            listOf(
                                MetadataCandidate(
                                    canonicalKey = "bgm:400602",
                                    providerId = BangumiMetadataProvider.PROVIDER_ID,
                                    externalId = "400602",
                                    title = "Frieren",
                                    kind = WorkKind.ANIME,
                                    score = 95f,
                                ),
                            ),
                        )
                    } else {
                        Result.success(emptyList())
                    }
                },
            )

            val store = LibraryStore(cacheStore = MemoryCacheStore(), scope = scope, initialAccount = "test@example.com", saveDelayMillis = 10L)
            val coordinator = LibraryCoordinator(
                fileSource = FakeFileSource(initialFiles = files),
                store = store,
                preferences = MemoryPreferences(),
                scope = scope,
                providerResolver = { ConfiguredMetadataProviders(tmdb = tmdb, bangumi = bgm) },
                requestDelayMillis = 0L,
            )

            val moviesSec = coordinator.addSection(
                name = "Movies",
                folders = listOf(
                    LibrarySectionFolder("m-dir-1", "Movies Part 1"),
                    LibrarySectionFolder("m-dir-2", "Movies Part 2"),
                ),
                kind = LibrarySectionKind.MOVIE_TV,
            )
            val animeSec = coordinator.addSection(
                name = "Anime",
                folders = listOf(LibrarySectionFolder("a-dir", "Anime")),
                kind = LibrarySectionKind.ANIME,
            )

            // Scan ONLY the movies multi-folder section: both m-dir-1 and m-dir-2 are scraped, anime is untouched.
            coordinator.scanAndScrape(sectionId = moviesSec.id, limit = 10).join()

            assertTrue(queriedTitles.none { it.contains("Frieren", ignoreCase = true) }, "Anime section must not be queried when scanning movies section")
            val summary1 = assertNotNull(coordinator.lastScanSummary.value)
            assertEquals(2, summary1.scannedWorks)
            assertEquals(2, summary1.matchedWorks)

            val projAfterMovies = withTimeout(3_000L) {
                coordinator.projection.first { p ->
                    p.works.any { it.canonicalKey == "tmdb:movie:693134" } &&
                        p.works.any { it.canonicalKey == "tmdb:movie:27205" }
                }
            }
            assertEquals(setOf(moviesSec.id), projAfterMovies.works.single { it.canonicalKey == "tmdb:movie:693134" }.sectionIds)
            assertEquals(TmdbMetadataProvider.PROVIDER_ID, projAfterMovies.works.single { it.canonicalKey == "tmdb:movie:693134" }.providerId)
            assertEquals(setOf(moviesSec.id), projAfterMovies.works.single { it.canonicalKey == "tmdb:movie:27205" }.sectionIds)
            assertTrue(projAfterMovies.works.none { it.canonicalKey == "bgm:400602" })

            // Now scan ONLY the anime section.
            coordinator.scanAndScrape(sectionId = animeSec.id, limit = 10).join()
            val projAfterAnime = withTimeout(3_000L) {
                coordinator.projection.first { p -> p.works.any { it.canonicalKey == "bgm:400602" } }
            }
            val frierenCard = projAfterAnime.works.single { it.canonicalKey == "bgm:400602" }
            assertEquals(setOf(animeSec.id), frierenCard.sectionIds)
            assertEquals(BangumiMetadataProvider.PROVIDER_ID, frierenCard.providerId)
        } finally {
            scope.cancel()
        }
    }
}
