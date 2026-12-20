package dev.piko.shared.sync

import dev.piko.shared.data.PikoClientProvider
import dev.piko.shared.data.SubtitleCalibrationProfileStore
import dev.piko.shared.data.SubtitleCalibrationSnapshot
import dev.piko.shared.media.player.MediaTrack
import dev.piko.shared.media.subtitle.SubtitleCalibrationAnchor
import dev.piko.shared.media.subtitle.SubtitleCalibrationKeys
import dev.piko.shared.smoke.MemoryCacheStore
import io.github.nihildigit.pikpak.InMemorySessionStore
import io.github.nihildigit.pikpak.PikPakClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class SubtitleCalibrationProfileStoreTest {
    private class MemoryRemote : RemoteSettingsStore {
        var text: String? = null
        override suspend fun read(account: String): String? = text
        override suspend fun write(account: String, text: String, stamp: Long) {
            this.text = text
        }
    }

    private fun accountProvider(account: String = "sub@piko.dev"): PikoClientProvider = object : PikoClientProvider {
        override val currentClient = MutableStateFlow<PikPakClient?>(
            PikPakClient(account = account, password = "pw", sessionStore = InMemorySessionStore()),
        )
    }

    @Test
    fun `persists and restores text and image profiles per track and prevents double apply on tombstone`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cache = MemoryCacheStore()
            val store1 = SubtitleCalibrationProfileStore(cache, scope, saveDelayMillis = 10L)
            store1.switchAccount("u1@piko.dev")
            store1.awaitAccountReady("u1@piko.dev")

            val videoKey = SubtitleCalibrationKeys.videoKey("vid1", null, null, isLeased = false)
            val subKey1 = SubtitleCalibrationKeys.driveSubtitleKey("subA")
            val subKey2 = SubtitleCalibrationKeys.embeddedSubtitleKey(
                MediaTrack(id = "3", title = "PGS JP", language = "jpn", isImage = true, streamIndex = 4),
            )
            // Embedded key must NOT contain runtime mpv id "3"
            assertFalse(subKey2.startsWith("embedded:3:"))
            assertTrue(subKey2.startsWith("embedded:4:jpn:"))

            store1.upsertProfile(videoKey, subKey1, scaleA = 25.0 / 23.976, offsetB = -1200L, anchors = listOf(SubtitleCalibrationAnchor(1000, 900)), nowMs = 1_000L)
            store1.upsertProfile(videoKey, subKey2, scaleA = 1.0, offsetB = 600L, nowMs = 1_100L)
            store1.flushAndAwait()

            // Reopen from cache
            val store2 = SubtitleCalibrationProfileStore(cache, scope, saveDelayMillis = 10L)
            store2.switchAccount("u1@piko.dev")
            store2.awaitAccountReady("u1@piko.dev")

            val restored1 = store2.getProfile(videoKey, subKey1)
            assertNotNull(restored1)
            assertEquals(-1200L, restored1.offsetB)
            assertEquals(25.0 / 23.976, restored1.scaleA)

            val restored2 = store2.getProfile(videoKey, subKey2)
            assertNotNull(restored2)
            assertEquals(600L, restored2.offsetB)

            // Writeback clears old fileId with tombstone and new fileId has clean 0 baseline
            store2.deleteProfileAsTombstone(videoKey, subKey1, nowMs = 2_000L)
            assertNull(store2.getProfile(videoKey, subKey1))
            val newSubKey = SubtitleCalibrationKeys.driveSubtitleKey("subA_new")
            assertNotEquals(subKey1, newSubKey)
            assertNull(store2.getProfile(videoKey, newSubKey))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cloud sync LWW merges tombstones prevents resurrection and excludes local keys`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            withTimeout(5_000) {
                val clients = accountProvider()
                val remote = MemoryRemote()
                var now = 10_000_000L
                val clock = { now++ }

                val storeA = SubtitleCalibrationProfileStore(MemoryCacheStore(), scope, saveDelayMillis = 10L)
                val storeB = SubtitleCalibrationProfileStore(MemoryCacheStore(), scope, saveDelayMillis = 10L)
                val syncA = SubtitleCalibrationSync(clients, remote, storeA, scope, MutableStateFlow(true), now = clock)
                val syncB = SubtitleCalibrationSync(clients, remote, storeB, scope, MutableStateFlow(true), now = clock)

                storeA.switchAccount("sub@piko.dev")
                storeA.awaitAccountReady("sub@piko.dev")
                storeB.switchAccount("sub@piko.dev")
                storeB.awaitAccountReady("sub@piko.dev")

                // Local-only profile must stay local and never be encoded for cloud
                storeA.upsertProfile("local:/movies/a.mp4", "local:/movies/a.srt", 1.0, 500L, nowMs = now++)
                storeA.upsertProfile("drive:v1", "drive:s1", 1.0, 1_400L, nowMs = now++)
                assertTrue(syncA.syncNow())
                assertFalse(remote.text.orEmpty().contains("local:"))
                assertTrue(remote.text.orEmpty().contains("drive:s1"))

                assertTrue(syncB.syncNow())
                assertEquals(1_400L, storeB.getProfile("drive:v1", "drive:s1")?.offsetB)
                assertNull(storeB.getProfile("local:/movies/a.mp4", "local:/movies/a.srt"))

                // Device B resets (writes tombstone); Device A must accept tombstone and NOT resurrect old 1.4s
                storeB.deleteProfileAsTombstone("drive:v1", "drive:s1", nowMs = now + 5_000L)
                now += 6_000L
                assertTrue(syncB.syncNow())
                assertTrue(syncA.syncNow())
                assertNull(storeA.getProfile("drive:v1", "drive:s1"))
                assertNull(storeB.getProfile("drive:v1", "drive:s1"))

                // 90-day tombstone expiry cleanup
                val oldTombstone = SubtitleCalibrationSnapshot(
                    profiles = listOf(
                        dev.piko.shared.data.SubtitleCalibrationProfile(
                            videoKey = "drive:v_old",
                            subtitleKey = "drive:s_old",
                            offsetB = 0L,
                            updatedAtMs = 1_000L,
                            deletedAtMs = 1_000L,
                        ),
                    ),
                )
                val after91Days = 1_000L + 91.days.inWholeMilliseconds
                val pruned = storeA.mergeAndSnapshot(oldTombstone, nowMs = after91Days)!!
                assertTrue(pruned.profiles.none { it.subtitleKey == "drive:s_old" })
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `active profile LRU caps at 500 entries`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = SubtitleCalibrationProfileStore(MemoryCacheStore(), scope, saveDelayMillis = 10L)
            store.switchAccount("lru@piko.dev")
            store.awaitAccountReady("lru@piko.dev")

            for (i in 1..510) {
                store.upsertProfile("drive:v$i", "drive:s$i", 1.0, i * 100L, nowMs = i.toLong())
            }
            val activeCount = store.flow.value.profiles.count { !it.isDeleted }
            assertEquals(SubtitleCalibrationProfileStore.MAX_ACTIVE_PROFILES, activeCount)
            assertNull(store.getProfile("drive:v1", "drive:s1"))
            assertNotNull(store.getProfile("drive:v510", "drive:s510"))
            Unit
        } finally {
            scope.cancel()
        }
    }
}
