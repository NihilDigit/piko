package dev.piko.shared.sync

import dev.piko.shared.library.BindingRole
import dev.piko.shared.library.BindingSource
import dev.piko.shared.library.LibrarySection
import dev.piko.shared.library.LibrarySectionFolder
import dev.piko.shared.library.LibrarySectionKind
import dev.piko.shared.library.LibraryStore
import dev.piko.shared.library.MediaLibrarySyncPayload
import dev.piko.shared.library.WorkBinding
import dev.piko.shared.library.WorkKind
import dev.piko.shared.library.WorkMetadata
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class MediaLibrarySyncTest {
    @Test
    fun mergeRemoteSyncPreservesLwwSectionsTombstonesAndManualBindings() = runBlocking {
        val store = LibraryStore(cacheStore = null, initialAccount = "alice@example.com")
        val localSec = store.addSection(
            name = "剧集",
            folders = listOf(LibrarySectionFolder("f_dramas", "Dramas")),
            kind = LibrarySectionKind.MOVIE_TV,
            id = "sec-dramas",
        )
        val removedSec = store.addSection(
            name = "旧目录",
            folders = listOf(LibrarySectionFolder("f_old", "Old")),
            kind = LibrarySectionKind.AUTO,
            id = "sec-old",
        )
        assertTrue(store.removeSection(removedSec.id))

        val remoteSection = LibrarySection(
            id = "sec-fc2",
            name = "FC2",
            folders = listOf(
                LibrarySectionFolder("f_fc2_a", "FC2(制作商)"),
                LibrarySectionFolder("f_fc2_b", "FC2(女优)"),
            ),
            kind = LibrarySectionKind.CODED,
        )
        val remoteMeta = WorkMetadata(
            canonicalKey = "tmdb:tv:1399",
            title = "权力的游戏",
            kind = WorkKind.TV,
            providerId = "tmdb",
            updatedAt = 5_000L,
        )
        val remoteManualBinding = WorkBinding(
            gcid = "GCID_GOT_01",
            fallbackFileId = "file_got_01",
            workKey = "tmdb:tv:1399",
            unitKey = "S01E01",
            role = BindingRole.MAIN,
            source = BindingSource.MANUAL,
        )
        val remotePayload = MediaLibrarySyncPayload(
            sections = listOf(
                remoteSection,
                // Stale copy of sec-old from another device before deletion
                removedSec,
            ),
            sectionUpdatedAt = mapOf(
                remoteSection.id to 4_000L,
                removedSec.id to 10L,
            ),
            manualBindings = listOf(remoteManualBinding),
            manualMetadata = mapOf(remoteMeta.canonicalKey to remoteMeta),
        )

        val merged = store.mergeRemoteSync(remotePayload, expectedAccount = "alice@example.com")
        assertNotNull(merged)
        val ids = merged.sections.map { it.id }.toSet()
        assertEquals(setOf(localSec.id, remoteSection.id), ids)
        assertTrue(removedSec.id in merged.sectionTombstones)
        assertEquals(1, merged.manualBindings.size)
        assertEquals("tmdb:tv:1399", merged.manualBindings.single().workKey)
        assertEquals("权力的游戏", merged.manualMetadata["tmdb:tv:1399"]?.title)

        val encoded = MediaLibrarySync.encode(merged)
        val decoded = MediaLibrarySync.decode(encoded)
        assertEquals(merged, decoded)
    }
}
