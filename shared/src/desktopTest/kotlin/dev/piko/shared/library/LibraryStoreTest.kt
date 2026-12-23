package dev.piko.shared.library

import dev.piko.shared.auth.SecretVault
import dev.piko.shared.preferences.PreferenceSettings
import dev.piko.shared.preferences.StoredPikoPreferences
import dev.piko.shared.smoke.MemoryCacheStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LibraryStoreTest {

    @Test
    fun `persists scraped metadata and manual overrides across restarts`() = runBlocking {
        val cache = MemoryCacheStore()
        val store1 = LibraryStore(cacheStore = cache, initialAccount = "alice@example.com", saveDelayMillis = 20L)
        store1.ensureLoaded()

        val scrapedMeta = WorkMetadata(
            canonicalKey = "tmdb:movie:550",
            title = "Fight Club",
            overview = "An insomniac office worker...",
            posterUrl = "https://img/550.jpg",
            kind = WorkKind.MOVIE,
            providerId = "tmdb",
            updatedAt = 1_000L,
        )
        store1.upsertWork(
            metadata = scrapedMeta,
            bindings = listOf(
                WorkBinding(
                    gcid = "GCID_FIGHT_CLUB",
                    fallbackFileId = "f1",
                    workKey = "tmdb:movie:550",
                    source = BindingSource.AUTO,
                ),
            ),
        )

        val manualMeta = WorkMetadata(
            canonicalKey = "bgm:42",
            title = "Frieren",
            posterUrl = "https://img/42.jpg",
            kind = WorkKind.ANIME,
            providerId = "bangumi",
            updatedAt = 2_000L,
        )
        store1.applyManualBindings(
            metadata = manualMeta,
            units = listOf(WorkUnit(unitKey = "S01E01", workKey = "bgm:42", seasonNumber = 1, episodeNumber = 1, title = "The Journey's End")),
            bindings = listOf(
                WorkBinding(
                    gcid = "GCID_FRIEREN_01",
                    fallbackFileId = "f2",
                    workKey = "bgm:42",
                    unitKey = "S01E01",
                    source = BindingSource.MANUAL,
                ),
            ),
        )
        store1.flush()

        // Simulate app restart with a fresh LibraryStore instance reading from the same cache.
        val store2 = LibraryStore(cacheStore = cache, initialAccount = "alice@example.com", saveDelayMillis = 20L)
        store2.ensureLoaded()

        val loaded = store2.state.value
        assertEquals("Fight Club", loaded.metadataByKey["tmdb:movie:550"]?.title)
        assertEquals("Frieren", loaded.metadataByKey["bgm:42"]?.title)
        assertEquals(1, loaded.unitsByWorkKey["bgm:42"]?.size)
        val manualBinding = loaded.bindings.firstOrNull { it.normalizedGcid == "GCID_FRIEREN_01" }
        assertNotNull(manualBinding)
        assertEquals(BindingSource.MANUAL, manualBinding.source)
    }

    @Test
    fun `never overwrites good metadata with blank title or manual binding with auto`() = runBlocking {
        val store = LibraryStore(cacheStore = MemoryCacheStore(), initialAccount = "bob@example.com")
        store.ensureLoaded()

        val goodMeta = WorkMetadata(
            canonicalKey = "tmdb:movie:603",
            title = "The Matrix",
            overview = "A computer hacker learns...",
            posterUrl = "https://img/matrix.jpg",
            kind = WorkKind.MOVIE,
            providerId = "tmdb",
            updatedAt = 1_000L,
        )
        store.applyManualBindings(
            metadata = goodMeta,
            bindings = listOf(
                WorkBinding(
                    gcid = "GCID_MATRIX",
                    fallbackFileId = "f1",
                    workKey = "tmdb:movie:603",
                    source = BindingSource.MANUAL,
                ),
            ),
        )

        // Attempt to overwrite with blank metadata and an AUTO binding to a wrong work.
        store.upsertWork(
            metadata = WorkMetadata(
                canonicalKey = "tmdb:movie:603",
                title = "   ",
                kind = WorkKind.MOVIE,
                providerId = "tmdb",
                updatedAt = 5_000L,
            ),
            bindings = listOf(
                WorkBinding(
                    gcid = "GCID_MATRIX",
                    fallbackFileId = "f1",
                    workKey = "tmdb:movie:999",
                    source = BindingSource.AUTO,
                ),
            ),
        )

        val state = store.state.value
        assertEquals("The Matrix", state.metadataByKey["tmdb:movie:603"]?.title)
        assertEquals("https://img/matrix.jpg", state.metadataByKey["tmdb:movie:603"]?.posterUrl)
        val bindingsForFile = state.bindings.filter { it.normalizedGcid == "GCID_MATRIX" }
        assertEquals(1, bindingsForFile.size)
        assertEquals("tmdb:movie:603", bindingsForFile.single().workKey)
        assertEquals(BindingSource.MANUAL, bindingsForFile.single().source)
    }

    @Test
    fun `corrupted snapshot recovers cleanly and accounts stay isolated`() = runBlocking {
        val cache = MemoryCacheStore()
        cache.write(LibraryStore.snapshotKey("corrupt@example.com"), "{not valid json!!!")

        val store = LibraryStore(cacheStore = cache, initialAccount = "corrupt@example.com")
        store.ensureLoaded()
        assertTrue(store.state.value.isEmpty)

        store.upsertWork(
            metadata = WorkMetadata(canonicalKey = "av:SSIS-123", title = "Sample", kind = WorkKind.AV, providerId = "metatube"),
            bindings = listOf(WorkBinding(gcid = "GCID_1", fallbackFileId = "f1", workKey = "av:SSIS-123")),
        )

        // Switching accounts flushes previous account and isolates state.
        store.switchAccount("other@example.com")
        assertTrue(store.state.value.isEmpty)

        store.switchAccount("corrupt@example.com")
        assertEquals("Sample", store.state.value.metadataByKey["av:SSIS-123"]?.title)
    }

    @Test
    fun `StoredPikoPreferences persists TMDB, Bangumi, and NFO metadata settings`() = runBlocking {
        val settingsMap = LinkedHashMap<String, String>()
        val secretMap = LinkedHashMap<String, ByteArray>()
        val prefSettings = object : PreferenceSettings {
            override val downloadDirectoryPath: String = ""
            override fun setDownloadDirectory(path: String) = Unit
            override fun get(key: String, default: String): String = settingsMap[key] ?: default
            override fun set(key: String, value: String) { settingsMap[key] = value }
            override fun remove(key: String) { settingsMap.remove(key) }
            override fun keysWithPrefix(prefix: String): List<String> = settingsMap.keys.filter { it.startsWith(prefix) }
        }
        val secretVault = object : SecretVault {
            override fun read(key: String): ByteArray? = secretMap[key]
            override fun write(key: String, value: ByteArray) { secretMap[key] = value }
            override fun delete(key: String) { secretMap.remove(key) }
        }

        val prefs = StoredPikoPreferences(prefSettings) { secretVault }
        assertTrue(prefs.nfoMetadataEnabledFlow.first())
        assertEquals("", prefs.tmdbApiKeyFlow.first())
        assertEquals("", prefs.tmdbMirrorUrlFlow.first())
        assertEquals("", prefs.bangumiTokenFlow.first())
        assertEquals("", prefs.bangumiMirrorUrlFlow.first())

        prefs.setTmdbApiKey("tmdb-secret-key")
        prefs.setTmdbMirrorUrl("https://tmdb.mirror.example/3")
        prefs.setBangumiToken("bgm-secret-token")
        prefs.setBangumiMirrorUrl("https://bgm.mirror.example")
        prefs.setNfoMetadataEnabled(false)

        // Secrets must be stored in SecretVault, never in plaintext settingsMap.
        assertFalse(settingsMap.values.any { it.contains("tmdb-secret-key") || it.contains("bgm-secret-token") })

        // Verify reload from backing stores.
        val reloaded = StoredPikoPreferences(prefSettings) { secretVault }
        assertEquals("tmdb-secret-key", reloaded.tmdbApiKeyFlow.first())
        assertEquals("https://tmdb.mirror.example/3", reloaded.tmdbMirrorUrlFlow.first())
        assertEquals("bgm-secret-token", reloaded.bangumiTokenFlow.first())
        assertEquals("https://bgm.mirror.example", reloaded.bangumiMirrorUrlFlow.first())
        assertFalse(reloaded.nfoMetadataEnabledFlow.first())
    }
}
