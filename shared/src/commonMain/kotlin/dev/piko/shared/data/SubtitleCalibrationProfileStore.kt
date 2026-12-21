package dev.piko.shared.data

import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFailure
import dev.piko.shared.media.subtitle.SubtitleCalibrationAnchor
import dev.piko.shared.media.subtitle.SubtitleCalibrationKeys
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@Serializable
data class SubtitleCalibrationProfile(
    val videoKey: String,
    val subtitleKey: String,
    val scaleA: Double = 1.0,
    val offsetB: Long = 0L,
    val anchors: List<SubtitleCalibrationAnchor> = emptyList(),
    val updatedAtMs: Long = 0L,
    val deletedAtMs: Long? = null,
) {
    val isDeleted: Boolean get() = deletedAtMs != null
    val effectiveTimestamp: Long get() = maxOf(updatedAtMs, deletedAtMs ?: 0L)
}

@Serializable
data class VideoPreferredSubtitleRecord(
    val videoKey: String,
    val preferredSubtitleKey: String,
    val updatedAtMs: Long = 0L,
    val deletedAtMs: Long? = null,
) {
    val isDeleted: Boolean get() = deletedAtMs != null
    val effectiveTimestamp: Long get() = maxOf(updatedAtMs, deletedAtMs ?: 0L)
}

@Serializable
data class SubtitleCalibrationSnapshot(
    val version: Int = SCHEMA_VERSION,
    val profiles: List<SubtitleCalibrationProfile> = emptyList(),
    val preferred: List<VideoPreferredSubtitleRecord> = emptyList(),
) {
    companion object {
        const val SCHEMA_VERSION = 1
    }
}

/**
 * 第一层自动校准持久化库：按 `(videoKey, subtitleKey)` 存储时间轴参数，支持防抖写盘、
 * 500 条活跃 LRU 上限、90 天墓碑防复活，以及按账号隔离和 `.piko` 云同步合并。
 */
class SubtitleCalibrationProfileStore(
    private val store: PikoCacheStore?,
    private val scope: CoroutineScope,
    private val saveDelayMillis: Long = 500L,
) {
    private val ioLock = Mutex()
    @kotlin.concurrent.Volatile
    private var dirtyVersion = 0L

    private data class StoreState(
        val account: String? = null,
        val ready: Boolean = true,
        val initialized: Boolean = false,
        val profiles: Map<ProfileKey, SubtitleCalibrationProfile> = emptyMap(),
        val preferred: Map<String, VideoPreferredSubtitleRecord> = emptyMap(),
    )

    private data class ProfileKey(val videoKey: String, val subtitleKey: String)

    private val state = MutableStateFlow(StoreState())
    val flow: StateFlow<SubtitleCalibrationSnapshot> = state.map { current ->
        toSnapshot(current.profiles, current.preferred)
    }.stateIn(scope, SharingStarted.Eagerly, SubtitleCalibrationSnapshot())

    private var pendingSave: Job? = null

    init {
        switchAccount(null)
    }

    suspend fun awaitAccountReady(expectedAccount: String): SubtitleCalibrationSnapshot? {
        val snapshot = state.first { it.account != null && (it.account != expectedAccount || it.ready) }
        return if (snapshot.account == expectedAccount && snapshot.ready) {
            toSnapshot(snapshot.profiles, snapshot.preferred)
        } else {
            null
        }
    }

    fun getProfile(videoKey: String, subtitleKey: String): SubtitleCalibrationProfile? {
        if (videoKey.isBlank() || subtitleKey.isBlank()) return null
        val record = state.value.profiles[ProfileKey(videoKey, subtitleKey)] ?: return null
        return record.takeUnless { it.isDeleted }
    }

    fun getPreferredSubtitleKey(videoKey: String): String? {
        if (videoKey.isBlank()) return null
        val record = state.value.preferred[videoKey] ?: return null
        return record.preferredSubtitleKey.takeUnless { record.isDeleted || it.isBlank() }
    }

    fun upsertProfile(
        videoKey: String,
        subtitleKey: String,
        scaleA: Double,
        offsetB: Long,
        anchors: List<SubtitleCalibrationAnchor> = emptyList(),
        nowMs: Long = now(),
        expectedAccount: String? = null,
    ) {
        if (videoKey.isBlank() || subtitleKey.isBlank()) return
        val key = ProfileKey(videoKey, subtitleKey)
        mutate(expectedAccount, nowMs) { profiles, preferred ->
            val previous = profiles[key]
            val nextStamp = maxOf(nowMs, (previous?.effectiveTimestamp ?: 0L) + 1L)
            if (previous != null && !previous.isDeleted &&
                previous.scaleA == scaleA &&
                previous.offsetB == offsetB &&
                previous.anchors == anchors
            ) {
                profiles to preferred
            } else {
                val updated = SubtitleCalibrationProfile(
                    videoKey = videoKey,
                    subtitleKey = subtitleKey,
                    scaleA = scaleA,
                    offsetB = offsetB,
                    anchors = anchors,
                    updatedAtMs = nextStamp,
                    deletedAtMs = null,
                )
                (profiles + (key to updated)) to preferred
            }
        }
    }

    fun deleteProfileAsTombstone(
        videoKey: String,
        subtitleKey: String,
        nowMs: Long = now(),
        expectedAccount: String? = null,
    ) {
        if (videoKey.isBlank() || subtitleKey.isBlank()) return
        val key = ProfileKey(videoKey, subtitleKey)
        mutate(expectedAccount, nowMs) { profiles, preferred ->
            val previous = profiles[key] ?: return@mutate profiles to preferred
            if (previous.isDeleted) return@mutate profiles to preferred
            val stamp = maxOf(nowMs, previous.effectiveTimestamp + 1L)
            val tombstone = previous.copy(
                scaleA = 1.0,
                offsetB = 0L,
                anchors = emptyList(),
                updatedAtMs = stamp,
                deletedAtMs = stamp,
            )
            (profiles + (key to tombstone)) to preferred
        }
    }

    fun setPreferredSubtitleKey(
        videoKey: String,
        subtitleKey: String,
        nowMs: Long = now(),
        expectedAccount: String? = null,
    ) {
        if (videoKey.isBlank() || subtitleKey.isBlank()) return
        mutate(expectedAccount, nowMs) { profiles, preferred ->
            val previous = preferred[videoKey]
            if (previous != null && !previous.isDeleted && previous.preferredSubtitleKey == subtitleKey) {
                profiles to preferred
            } else {
                val stamp = maxOf(nowMs, (previous?.effectiveTimestamp ?: 0L) + 1L)
                val next = VideoPreferredSubtitleRecord(
                    videoKey = videoKey,
                    preferredSubtitleKey = subtitleKey,
                    updatedAtMs = stamp,
                    deletedAtMs = null,
                )
                profiles to (preferred + (videoKey to next))
            }
        }
    }

    fun mergeAndSnapshot(
        incoming: SubtitleCalibrationSnapshot,
        nowMs: Long = now(),
        expectedAccount: String? = null,
    ): SubtitleCalibrationSnapshot? {
        var result: SubtitleCalibrationSnapshot? = null
        var changed = false
        val incomingProfiles = incoming.profiles.associateBy { ProfileKey(it.videoKey, it.subtitleKey) }
        val incomingPreferred = incoming.preferred.associateBy { it.videoKey }
        state.update { current ->
            if (expectedAccount != null && current.account != expectedAccount) return@update current
            val (mergedProfiles, mergedPreferred) = mergeMaps(
                localProfiles = current.profiles,
                remoteProfiles = incomingProfiles,
                localPreferred = current.preferred,
                remotePreferred = incomingPreferred,
                nowMs = nowMs,
            )
            changed = mergedProfiles != current.profiles || mergedPreferred != current.preferred
            result = toSnapshot(mergedProfiles, mergedPreferred)
            current.copy(profiles = mergedProfiles, preferred = mergedPreferred)
        }
        if (changed) scheduleSave()
        return result
    }

    fun switchAccount(account: String?) {
        val normalized = account?.takeIf { it.isNotEmpty() }
        val previous = state.value
        if (previous.initialized && previous.account == normalized) return
        flushPendingSave()
        val cache = store
        val slot = slotOf(normalized)
        state.value = StoreState(account = normalized, ready = cache == null, initialized = true)
        if (cache == null) return
        scope.launch {
            val raw = ioLock.withLock {
                runSuspendCatching { cache.read(keyOf(slot)) }
                    .logFailure(TAG, "Failed to read subtitle calibrations (acct=${logAccountSlot(slot)})")
                    .getOrNull()
            }
            val stored = raw?.let(::decode)
            val storedProfiles = stored?.profiles.orEmpty().associateBy { ProfileKey(it.videoKey, it.subtitleKey) }
            val storedPreferred = stored?.preferred.orEmpty().associateBy { it.videoKey }
            var needSaveAfterMerge = false
            state.update { current ->
                if (current.account != normalized) {
                    current
                } else {
                    needSaveAfterMerge = current.profiles.isNotEmpty() || current.preferred.isNotEmpty()
                    val (mergedProfiles, mergedPreferred) = mergeMaps(
                        localProfiles = current.profiles,
                        remoteProfiles = storedProfiles,
                        localPreferred = current.preferred,
                        remotePreferred = storedPreferred,
                        nowMs = now(),
                    )
                    current.copy(ready = true, profiles = mergedProfiles, preferred = mergedPreferred)
                }
            }
            if (needSaveAfterMerge) scheduleSave()
        }
    }

    private fun mutate(
        expectedAccount: String?,
        nowMs: Long,
        change: (Map<ProfileKey, SubtitleCalibrationProfile>, Map<String, VideoPreferredSubtitleRecord>) -> Pair<Map<ProfileKey, SubtitleCalibrationProfile>, Map<String, VideoPreferredSubtitleRecord>>,
    ) {
        var changed = false
        state.update { current ->
            if (expectedAccount != null && current.account != expectedAccount) return@update current
            val (rawProfiles, rawPreferred) = change(current.profiles, current.preferred)
            val (prunedProfiles, prunedPreferred) = mergeMaps(
                localProfiles = rawProfiles,
                remoteProfiles = emptyMap(),
                localPreferred = rawPreferred,
                remotePreferred = emptyMap(),
                nowMs = nowMs,
            )
            changed = prunedProfiles != current.profiles || prunedPreferred != current.preferred
            current.copy(profiles = prunedProfiles, preferred = prunedPreferred)
        }
        if (changed) scheduleSave()
    }

    private fun scheduleSave() {
        val cache = store ?: return
        val expectedOwner = state.value.account
        val slot = slotOf(expectedOwner)
        dirtyVersion++
        if (pendingSave?.isActive == true) return
        pendingSave = scope.launch {
            while (true) {
                val targetVersion = dirtyVersion
                delay(saveDelayMillis)
                val snapshot = state.value
                if (snapshot.account != expectedOwner || !snapshot.ready) break
                val encoded = encode(toSnapshot(snapshot.profiles, snapshot.preferred))
                ioLock.withLock {
                    runSuspendCatching { cache.write(keyOf(slot), encoded) }
                        .logFailure(TAG, "Failed to persist subtitle calibrations (acct=${logAccountSlot(slot)})")
                }
                if (dirtyVersion == targetVersion) break
            }
        }
    }

    fun flushPendingSave() {
        val job = startFlushPendingSave() ?: return
        @Suppress("UNUSED_VARIABLE")
        val unused = job
    }

    internal suspend fun flushAndAwait() {
        startFlushPendingSave()?.join()
    }

    private fun startFlushPendingSave(): Job? {
        val pending = pendingSave ?: return null
        pendingSave = null
        if (!pending.isActive) return null
        pending.cancel()
        val cache = store ?: return null
        val snapshot = state.value
        if (!snapshot.ready) return null
        val slot = slotOf(snapshot.account)
        val encoded = encode(toSnapshot(snapshot.profiles, snapshot.preferred))
        return scope.launch {
            ioLock.withLock {
                runSuspendCatching { cache.write(keyOf(slot), encoded) }
                    .logFailure(TAG, "Failed to flush subtitle calibrations (acct=${logAccountSlot(slot)})")
            }
        }
    }

    private fun slotOf(account: String?): String =
        account?.takeIf { it.isNotEmpty() } ?: LOCAL_ONLY_SLOT

    private fun keyOf(slot: String): String =
        "subtitle-timings-" + slot.replace(UNSAFE_KEY_CHARS, "_") + ".json"

    companion object {
        private const val TAG = "SubtitleCalibrations"
        private const val LOCAL_ONLY_SLOT = "_local"
        const val MAX_ACTIVE_PROFILES = 500
        private val TOMBSTONE_TTL_MS = 90.days.inWholeMilliseconds
        private val UNSAFE_KEY_CHARS = Regex("""[^A-Za-z0-9._@-]""")
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        private fun now(): Long = Clock.System.now().toEpochMilliseconds()

        fun encode(snapshot: SubtitleCalibrationSnapshot): String =
            json.encodeToString(SubtitleCalibrationSnapshot.serializer(), snapshot)

        fun encodeForCloud(snapshot: SubtitleCalibrationSnapshot): String = encode(
            SubtitleCalibrationSnapshot(
                version = SubtitleCalibrationSnapshot.SCHEMA_VERSION,
                profiles = snapshot.profiles.filter {
                    SubtitleCalibrationKeys.isCloudSyncableKey(it.videoKey, it.subtitleKey)
                },
                preferred = snapshot.preferred.filter {
                    SubtitleCalibrationKeys.isCloudSyncableKey(it.videoKey, it.preferredSubtitleKey)
                },
            ),
        )

        fun decode(text: String): SubtitleCalibrationSnapshot? = runCatching {
            val parsed = json.decodeFromString(SubtitleCalibrationSnapshot.serializer(), text)
            if (parsed.version > SubtitleCalibrationSnapshot.SCHEMA_VERSION) null else parsed
        }.onFailure { err ->
            PikoLog.w(
                TAG,
                "Corrupted subtitle timings JSON; ignoring snapshot (chars=${text.length}, error=${err::class.simpleName})",
                err.takeIf { it !is SerializationException },
            )
        }.getOrNull()

        private fun toSnapshot(
            profiles: Map<ProfileKey, SubtitleCalibrationProfile>,
            preferred: Map<String, VideoPreferredSubtitleRecord>,
        ): SubtitleCalibrationSnapshot = SubtitleCalibrationSnapshot(
            version = SubtitleCalibrationSnapshot.SCHEMA_VERSION,
            profiles = profiles.values.sortedWith(compareBy({ it.videoKey }, { it.subtitleKey })),
            preferred = preferred.values.sortedBy { it.videoKey },
        )

        private fun mergeMaps(
            localProfiles: Map<ProfileKey, SubtitleCalibrationProfile>,
            remoteProfiles: Map<ProfileKey, SubtitleCalibrationProfile>,
            localPreferred: Map<String, VideoPreferredSubtitleRecord>,
            remotePreferred: Map<String, VideoPreferredSubtitleRecord>,
            nowMs: Long,
        ): Pair<Map<ProfileKey, SubtitleCalibrationProfile>, Map<String, VideoPreferredSubtitleRecord>> {
            val tombstoneCutoff = nowMs - TOMBSTONE_TTL_MS
            val profileOrder = compareBy<SubtitleCalibrationProfile>(
                { it.effectiveTimestamp },
                { it.isDeleted },
                { json.encodeToString(SubtitleCalibrationProfile.serializer(), it) },
            )
            val mergedProfilesRaw = (localProfiles.keys + remoteProfiles.keys).associateWith { key ->
                listOfNotNull(localProfiles[key], remoteProfiles[key]).maxWith(profileOrder)
            }.filterValues { record ->
                !record.isDeleted || record.effectiveTimestamp >= tombstoneCutoff
            }

            val active = mergedProfilesRaw.filterValues { !it.isDeleted }
            val mergedProfiles = if (active.size > MAX_ACTIVE_PROFILES) {
                val keepActiveKeys = active.entries
                    .sortedWith(compareByDescending<Map.Entry<ProfileKey, SubtitleCalibrationProfile>> { it.value.updatedAtMs }.thenBy { it.key.videoKey }.thenBy { it.key.subtitleKey })
                    .take(MAX_ACTIVE_PROFILES)
                    .mapTo(HashSet()) { it.key }
                mergedProfilesRaw.filter { (key, record) -> record.isDeleted || key in keepActiveKeys }
            } else {
                mergedProfilesRaw
            }

            val preferredOrder = compareBy<VideoPreferredSubtitleRecord>(
                { it.effectiveTimestamp },
                { it.isDeleted },
                { json.encodeToString(VideoPreferredSubtitleRecord.serializer(), it) },
            )
            val mergedPreferredRaw = (localPreferred.keys + remotePreferred.keys).associateWith { key ->
                listOfNotNull(localPreferred[key], remotePreferred[key]).maxWith(preferredOrder)
            }.filterValues { record ->
                !record.isDeleted || record.effectiveTimestamp >= tombstoneCutoff
            }
            val activePref = mergedPreferredRaw.filterValues { !it.isDeleted }
            val mergedPreferred = if (activePref.size > MAX_ACTIVE_PROFILES) {
                val keepKeys = activePref.entries
                    .sortedWith(compareByDescending<Map.Entry<String, VideoPreferredSubtitleRecord>> { it.value.updatedAtMs }.thenBy { it.key })
                    .take(MAX_ACTIVE_PROFILES)
                    .mapTo(HashSet()) { it.key }
                mergedPreferredRaw.filter { (key, record) -> record.isDeleted || key in keepKeys }
            } else {
                mergedPreferredRaw
            }

            return mergedProfiles to mergedPreferred
        }
    }
}
