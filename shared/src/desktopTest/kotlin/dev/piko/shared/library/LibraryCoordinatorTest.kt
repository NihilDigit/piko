package dev.piko.shared.library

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
import kotlinx.coroutines.withTimeout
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
        var searchCalls: Int = 0
            private set

        override suspend fun search(query: MetadataQuery): Result<List<MetadataCandidate>> {
            searchCalls++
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
}
