package dev.piko.shared.library

import dev.piko.data.auth.accountPreferenceKey
import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.runSuspendCatching
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFailure
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Serializable per-account snapshot persisted by [LibraryStore].
 */
@Serializable
data class LibrarySnapshot(
    val version: Int = CURRENT_VERSION,
    val sections: List<LibrarySection> = emptyList(),
    val sectionUpdatedAt: Map<String, Long> = emptyMap(),
    val sectionTombstones: Map<String, Long> = emptyMap(),
    val metadataByKey: Map<String, WorkMetadata> = emptyMap(),
    val unitsByWorkKey: Map<String, List<WorkUnit>> = emptyMap(),
    val bindings: List<WorkBinding> = emptyList(),
    val aliases: List<WorkKeyAlias> = emptyList(),
) {
    val isEmpty: Boolean
        get() = sections.isEmpty() && sectionTombstones.isEmpty() && metadataByKey.isEmpty() && unitsByWorkKey.isEmpty() && bindings.isEmpty() && aliases.isEmpty()

    companion object {
        const val CURRENT_VERSION = 1
    }
}

/**
 * Compact cross-device sync payload for user-owned Media Library state:
 * configured [LibrarySection]s (with per-section LWW timestamps and deletion tombstones)
 * plus explicit [BindingSource.MANUAL] overrides and their referenced [WorkMetadata].
 */
@Serializable
data class MediaLibrarySyncPayload(
    val version: Int = CURRENT_VERSION,
    val sections: List<LibrarySection> = emptyList(),
    val sectionUpdatedAt: Map<String, Long> = emptyMap(),
    val sectionTombstones: Map<String, Long> = emptyMap(),
    val manualBindings: List<WorkBinding> = emptyList(),
    val manualMetadata: Map<String, WorkMetadata> = emptyMap(),
    val aliases: List<WorkKeyAlias> = emptyList(),
) {
    val isEmpty: Boolean
        get() = sections.isEmpty() && sectionTombstones.isEmpty() && manualBindings.isEmpty() && manualMetadata.isEmpty() && aliases.isEmpty()

    companion object {
        const val CURRENT_VERSION = 1
    }
}

/**
 * Persists scraped [WorkMetadata], [WorkUnit], [WorkBinding], and [WorkKeyAlias] snapshots per account
 * via [PikoCacheStore] with debounced writes, load-on-init / account switch, and strict [WorkBindingMerger]
 * enforcement so restarts preserve both scraped metadata and manual overrides.
 */
class LibraryStore(
    private val cacheStore: PikoCacheStore? = null,
    scope: CoroutineScope? = null,
    initialAccount: String? = null,
    private val saveDelayMillis: Long = DEFAULT_SAVE_DELAY_MILLIS,
) {
    private val storeScope = scope?.let { CoroutineScope(SupervisorJob(it.coroutineContext[Job]) + Dispatchers.Default) }
        ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val lock = Mutex()
    private val _state = MutableStateFlow(LibrarySnapshot())
    val state: StateFlow<LibrarySnapshot> = _state.asStateFlow()

    private var activeAccount: String? = initialAccount?.trim()?.takeIf { it.isNotEmpty() }
    private var loadedAccount: String? = null
    private var dirty: Boolean = false
    private var pendingSave: Job? = null

    init {
        if (activeAccount != null && cacheStore != null) {
            val accountToLoad = activeAccount
            storeScope.launch {
                ensureLoaded(accountToLoad)
            }
        }
    }

    /**
     * Switches the active account, flushing any pending dirty writes for the previous account
     * before loading the new account's snapshot from [cacheStore].
     */
    suspend fun switchAccount(account: String?) {
        val normalized = account?.trim()?.takeIf { it.isNotEmpty() }
        val toFlush: Pair<String, LibrarySnapshot>?
        val oldJob: Job?
        val needLoad: Boolean
        lock.withLock {
            if (normalized == activeAccount && (normalized == null || normalized == loadedAccount)) {
                return
            }
            oldJob = pendingSave
            pendingSave = null
            toFlush = if (dirty && activeAccount != null) {
                dirty = false
                activeAccount!! to _state.value
            } else {
                null
            }
            activeAccount = normalized
            loadedAccount = null
            _state.value = LibrarySnapshot()
            needLoad = normalized != null
        }
        oldJob?.cancel()
        if (toFlush != null) {
            writeSnapshot(toFlush.first, toFlush.second)
        }
        if (needLoad) {
            ensureLoaded(normalized)
        }
    }

    /** Ensures the snapshot for [account] (or current active account) has been loaded from disk. */
    suspend fun ensureLoaded(account: String? = null) {
        val target = lock.withLock {
            val resolved = account?.trim()?.takeIf { it.isNotEmpty() } ?: activeAccount
            if (resolved == null || resolved == loadedAccount) return
            resolved
        }
        val loaded = readSnapshot(target)
        lock.withLock {
            if (activeAccount != target || loadedAccount == target) return
            loadedAccount = target
            _state.value = if (_state.value.isEmpty) {
                loaded
            } else {
                mergeSnapshots(base = loaded, overlay = _state.value)
            }
        }
    }

    /**
     * Adds or updates a configured single-folder [LibrarySection] for [folderId] in the active account's snapshot.
     */
    suspend fun addSection(
        folderId: String,
        folderName: String,
        kind: LibrarySectionKind = LibrarySectionKind.AUTO,
    ): LibrarySection {
        val normalizedFolderId = folderId.trim()
        val normalizedName = folderName.trim().ifEmpty { if (normalizedFolderId.isEmpty()) "网盘根目录" else normalizedFolderId }
        val targetFolder = LibrarySectionFolder(folderId = normalizedFolderId, folderName = normalizedName)
        ensureLoaded()
        return lock.withLock {
            val current = _state.value
            val normalizedSections = current.sections.map { it.normalized() }
            val expectedId = sectionIdFor(normalizedFolderId)
            val existing = normalizedSections.firstOrNull { sec ->
                sec.id == expectedId ||
                    (sec.resolvedFolders.size == 1 && sec.resolvedFolders.first().folderId == normalizedFolderId)
            }
            val section = if (existing != null) {
                existing.copy(
                    name = normalizedName,
                    folders = listOf(targetFolder),
                    kind = kind,
                    folderId = "",
                    folderName = "",
                ).normalized()
            } else {
                LibrarySection(
                    id = expectedId,
                    name = normalizedName,
                    folders = listOf(targetFolder),
                    kind = kind,
                ).normalized()
            }
            val updatedSections = if (existing != null) {
                normalizedSections.map { if (it.id == existing.id) section else it }
            } else {
                normalizedSections + section
            }
            if (updatedSections != current.sections) {
                val stamp = Clock.System.now().toEpochMilliseconds()
                _state.value = current.copy(
                    sections = updatedSections,
                    sectionUpdatedAt = current.sectionUpdatedAt + (section.id to stamp),
                    sectionTombstones = current.sectionTombstones - section.id,
                )
                dirty = true
                scheduleSaveLocked()
            }
            section
        }
    }

    /**
     * Adds or updates a multi-folder [LibrarySection] in the active account's snapshot.
     * Deduplicates folder IDs within the section and normalizes legacy fields.
     */
    suspend fun addSection(
        name: String,
        folders: List<LibrarySectionFolder>,
        kind: LibrarySectionKind = LibrarySectionKind.AUTO,
        id: String? = null,
        iconKey: String? = null,
        accentTone: String? = null,
    ): LibrarySection {
        val cleanFolders = deduplicateSectionFolders(folders)
        val cleanName = name.trim()
            .ifEmpty { cleanFolders.firstOrNull()?.folderName?.trim().orEmpty() }
            .ifEmpty { "媒体分区" }
        val cleanIcon = iconKey?.trim()?.takeIf { it.isNotEmpty() }
        val cleanTone = accentTone?.trim()?.takeIf { it.isNotEmpty() }
        ensureLoaded()
        return lock.withLock {
            val current = _state.value
            val normalizedSections = current.sections.map { it.normalized() }
            val explicitId = id?.trim()?.takeIf { it.isNotEmpty() }
            val resolvedId = explicitId ?: allocateUniqueSectionId(
                existingIds = normalizedSections.mapTo(HashSet()) { it.id },
                firstFolderId = cleanFolders.firstOrNull()?.folderId.orEmpty(),
            )
            val section = LibrarySection(
                id = resolvedId,
                name = cleanName,
                folders = cleanFolders,
                kind = kind,
                iconKey = cleanIcon,
                accentTone = cleanTone,
            ).normalized()
            val exists = normalizedSections.any { it.id == resolvedId }
            val updatedSections = if (exists) {
                normalizedSections.map { if (it.id == resolvedId) section else it }
            } else {
                normalizedSections + section
            }
            if (updatedSections != current.sections) {
                val stamp = Clock.System.now().toEpochMilliseconds()
                _state.value = current.copy(
                    sections = updatedSections,
                    sectionUpdatedAt = current.sectionUpdatedAt + (section.id to stamp),
                    sectionTombstones = current.sectionTombstones - section.id,
                )
                dirty = true
                scheduleSaveLocked()
            }
            section
        }
    }

    /**
     * Updates an existing [LibrarySection] by [id] (name, folders, and/or kind).
     * Returns the updated section, or `null` if no section with [id] exists.
     */
    suspend fun updateSection(
        id: String,
        name: String? = null,
        folders: List<LibrarySectionFolder>? = null,
        kind: LibrarySectionKind? = null,
        iconKey: String? = null,
        updateIconKey: Boolean = false,
        accentTone: String? = null,
        updateAccentTone: Boolean = false,
    ): LibrarySection? {
        val normalizedId = id.trim()
        if (normalizedId.isEmpty()) return null
        ensureLoaded()
        return lock.withLock {
            val current = _state.value
            val normalizedSections = current.sections.map { it.normalized() }
            var updatedTarget: LibrarySection? = null
            val updatedSections = normalizedSections.map { sec ->
                if (sec.id == normalizedId) {
                    val nextFolders = folders?.let(::deduplicateSectionFolders) ?: sec.resolvedFolders
                    val nextName = name?.trim()?.ifEmpty { null } ?: sec.displayName
                    val nextIcon = if (updateIconKey) iconKey?.trim()?.takeIf { it.isNotEmpty() } else sec.iconKey
                    val nextTone = if (updateAccentTone) accentTone?.trim()?.takeIf { it.isNotEmpty() } else sec.accentTone
                    val next = sec.copy(
                        name = nextName,
                        folders = nextFolders,
                        kind = kind ?: sec.kind,
                        iconKey = nextIcon,
                        accentTone = nextTone,
                        folderId = "",
                        folderName = "",
                    ).normalized()
                    updatedTarget = next
                    next
                } else {
                    sec
                }
            }
            val result = updatedTarget ?: return@withLock null
            if (updatedSections != current.sections) {
                val stamp = Clock.System.now().toEpochMilliseconds()
                _state.value = current.copy(
                    sections = updatedSections,
                    sectionUpdatedAt = current.sectionUpdatedAt + (result.id to stamp),
                    sectionTombstones = current.sectionTombstones - result.id,
                )
                dirty = true
                scheduleSaveLocked()
            }
            result
        }
    }

    /** Removes a configured [LibrarySection] by [id]. */
    suspend fun removeSection(id: String): Boolean {
        val normalizedId = id.trim()
        if (normalizedId.isEmpty()) return false
        ensureLoaded()
        return lock.withLock {
            val current = _state.value
            val updatedSections = current.sections.filterNot { it.id == normalizedId }
            if (updatedSections.size == current.sections.size) return@withLock false
            val stamp = Clock.System.now().toEpochMilliseconds()
            _state.value = current.copy(
                sections = updatedSections,
                sectionUpdatedAt = current.sectionUpdatedAt - normalizedId,
                sectionTombstones = current.sectionTombstones + (normalizedId to stamp),
            )
            dirty = true
            scheduleSaveLocked()
            true
        }
    }

    /** Updates the [LibrarySectionKind] of an existing [LibrarySection]. */
    suspend fun updateSectionKind(id: String, kind: LibrarySectionKind): Boolean {
        val normalizedId = id.trim()
        if (normalizedId.isEmpty()) return false
        ensureLoaded()
        return lock.withLock {
            val current = _state.value
            var changed = false
            val updatedSections = current.sections.map { rawSec ->
                val sec = rawSec.normalized()
                if (sec.id == normalizedId && sec.kind != kind) {
                    changed = true
                    sec.copy(kind = kind).normalized()
                } else {
                    sec
                }
            }
            if (!changed) return@withLock false
            val stamp = Clock.System.now().toEpochMilliseconds()
            _state.value = current.copy(
                sections = updatedSections,
                sectionUpdatedAt = current.sectionUpdatedAt + (normalizedId to stamp),
                sectionTombstones = current.sectionTombstones - normalizedId,
            )
            dirty = true
            scheduleSaveLocked()
            true
        }
    }

    /** Exports the user-owned syncable slice (sections + tombstones + manual bindings/metadata). */
    fun exportSyncPayload(snapshot: LibrarySnapshot = _state.value): MediaLibrarySyncPayload =
        buildSyncPayload(snapshot)

    /**
     * Merges a remote [MediaLibrarySyncPayload] into the active account's snapshot using per-section LWW
     * timestamps/tombstones and [WorkBindingMerger] for [BindingSource.MANUAL] bindings.
     * Returns the merged [MediaLibrarySyncPayload] ready for remote push, or `null` if the active account switched.
     */
    suspend fun mergeRemoteSync(
        remote: MediaLibrarySyncPayload,
        expectedAccount: String,
    ): MediaLibrarySyncPayload? {
        val normalizedAccount = expectedAccount.trim()
        if (normalizedAccount.isEmpty()) return null
        switchAccount(normalizedAccount)
        ensureLoaded(normalizedAccount)
        return lock.withLock {
            if (activeAccount != normalizedAccount) return@withLock null
            val current = _state.value
            val localSectionsById = current.sections.associate { it.normalized().let { n -> n.id to n } }
            val remoteSectionsById = remote.sections.associate { it.normalized().let { n -> n.id to n } }
            val allSectionIds = LinkedHashSet<String>().apply {
                addAll(localSectionsById.keys)
                addAll(remoteSectionsById.keys)
                addAll(current.sectionTombstones.keys)
                addAll(remote.sectionTombstones.keys)
            }
            val mergedSections = mutableListOf<LibrarySection>()
            val mergedSectionUpdatedAt = LinkedHashMap<String, Long>()
            val mergedSectionTombstones = LinkedHashMap<String, Long>()
            for (secId in allSectionIds) {
                val localSec = localSectionsById[secId]
                val remoteSec = remoteSectionsById[secId]
                val localLiveTs = if (localSec != null) current.sectionUpdatedAt[secId] ?: 1L else 0L
                val remoteLiveTs = if (remoteSec != null) remote.sectionUpdatedAt[secId] ?: 1L else 0L
                val localTombTs = current.sectionTombstones[secId] ?: 0L
                val remoteTombTs = remote.sectionTombstones[secId] ?: 0L
                val bestLiveTs = maxOf(localLiveTs, remoteLiveTs)
                val bestTombTs = maxOf(localTombTs, remoteTombTs)
                if (bestTombTs >= bestLiveTs && bestTombTs > 0L) {
                    mergedSectionTombstones[secId] = bestTombTs
                } else if (bestLiveTs > 0L) {
                    val winner = if (remoteSec != null && (localSec == null || remoteLiveTs >= localLiveTs)) {
                        remoteSec
                    } else {
                        localSec!!
                    }
                    mergedSections += winner
                    mergedSectionUpdatedAt[secId] = bestLiveTs
                }
            }

            val mergedAliases = mergeAliases(current.aliases, remote.aliases)
            val resolver = WorkKeyAliasResolver(mergedAliases)
            val incomingManual = remote.manualBindings
                .filter { it.source == BindingSource.MANUAL }
                .map { b ->
                    val rk = resolver.resolve(b.workKey)
                    if (rk == b.workKey) b else b.copy(workKey = rk)
                }
            val mergedBindings = if (incomingManual.isEmpty()) {
                current.bindings
            } else {
                WorkBindingMerger.merge(
                    existing = current.bindings,
                    incoming = incomingManual,
                )
            }
            val mergedMetadata = LinkedHashMap(current.metadataByKey)
            for ((rawKey, meta) in remote.manualMetadata) {
                val key = resolver.resolve(rawKey.ifBlank { meta.canonicalKey })
                val normalizedMeta = if (meta.canonicalKey == key) meta else meta.copy(canonicalKey = key)
                val prev = mergedMetadata[key]
                mergedMetadata[key] = if (prev == null) {
                    normalizedMeta
                } else {
                    mergeWorkMetadata(prev, normalizedMeta, preferIncoming = normalizedMeta.updatedAt >= prev.updatedAt)
                }
            }

            val next = current.copy(
                sections = mergedSections,
                sectionUpdatedAt = mergedSectionUpdatedAt,
                sectionTombstones = mergedSectionTombstones,
                metadataByKey = mergedMetadata,
                bindings = mergedBindings,
                aliases = mergedAliases,
            )
            if (next != current) {
                _state.value = next
                dirty = true
                scheduleSaveLocked()
            }
            buildSyncPayload(next)
        }
    }

    /**
     * Upserts scraped work metadata, optional episodic units, bindings, and aliases.
     *
     * - Never overwrites valid existing metadata with blank/empty metadata.
     * - Enforces [WorkBindingMerger] rules (M:N bindings, [GcidGuard], and [BindingSource.MANUAL] immunity).
     */
    suspend fun upsertWork(
        metadata: WorkMetadata,
        units: List<WorkUnit> = emptyList(),
        bindings: List<WorkBinding> = emptyList(),
        aliases: List<WorkKeyAlias> = emptyList(),
        fileSizesByFileId: Map<String, Long> = emptyMap(),
        blacklistedGcids: Set<String> = emptySet(),
    ) {
        if (metadata.canonicalKey.isBlank()) return
        ensureLoaded()
        lock.withLock {
            val current = _state.value
            val mergedAliases = mergeAliases(current.aliases, aliases)
            val resolver = WorkKeyAliasResolver(mergedAliases)
            val canonicalKey = resolver.resolve(metadata.canonicalKey)
            val normalizedMeta = if (metadata.canonicalKey == canonicalKey) {
                metadata
            } else {
                metadata.copy(canonicalKey = canonicalKey)
            }

            val updatedMetaMap = LinkedHashMap(current.metadataByKey)
            val existingMeta = updatedMetaMap[canonicalKey]
            if (normalizedMeta.title.isNotBlank()) {
                updatedMetaMap[canonicalKey] = if (existingMeta != null) {
                    mergeWorkMetadata(existing = existingMeta, incoming = normalizedMeta, preferIncoming = false)
                } else {
                    normalizedMeta
                }
            } else if (existingMeta == null) {
                // Never seed a brand-new record with completely empty metadata.
                return
            }

            val updatedUnitsMap = mergeUnitsMap(current.unitsByWorkKey, canonicalKey, units, resolver)
            val mergedBindings = if (bindings.isEmpty()) {
                current.bindings
            } else {
                WorkBindingMerger.merge(
                    existing = current.bindings,
                    incoming = bindings,
                    aliases = mergedAliases,
                    blacklistedGcids = blacklistedGcids,
                    fileSizesByFileId = fileSizesByFileId,
                )
            }

            val next = LibrarySnapshot(
                version = LibrarySnapshot.CURRENT_VERSION,
                sections = current.sections,
                metadataByKey = updatedMetaMap,
                unitsByWorkKey = updatedUnitsMap,
                bindings = mergedBindings,
                aliases = mergedAliases,
            )
            if (next != current) {
                _state.value = next
                dirty = true
                scheduleSaveLocked()
            }
        }
    }

    /**
     * Merges enriched episode/season [units] (e.g. TMDB episode titles & stills) into [workKey]
     * without disturbing sections, sync timestamps, or bindings.
     */
    suspend fun upsertUnits(
        workKey: String,
        units: List<WorkUnit>,
    ) {
        if (workKey.isBlank() || units.isEmpty()) return
        ensureLoaded()
        lock.withLock {
            val current = _state.value
            val resolver = WorkKeyAliasResolver(current.aliases)
            val canonicalKey = resolver.resolve(workKey)
            val updatedUnitsMap = mergeUnitsMap(current.unitsByWorkKey, canonicalKey, units, resolver)
            if (updatedUnitsMap != current.unitsByWorkKey) {
                _state.value = current.copy(unitsByWorkKey = updatedUnitsMap)
                dirty = true
                scheduleSaveLocked()
            }
        }
    }

    /**
     * Removes stale [BindingSource.AUTO] bindings whose [WorkBinding.fileIdentityKey] is in [fileIdentityKeys]
     * and whose [WorkBinding.extractorVersion] is strictly below [minExtractorVersion].
     * Never removes or alters [BindingSource.MANUAL] bindings.
     */
    suspend fun pruneStaleAutoBindings(
        fileIdentityKeys: Set<String>,
        minExtractorVersion: Int,
    ) {
        if (fileIdentityKeys.isEmpty()) return
        ensureLoaded()
        lock.withLock {
            val current = _state.value
            val filtered = current.bindings.filterNot { binding ->
                binding.source == BindingSource.AUTO &&
                    binding.extractorVersion < minExtractorVersion &&
                    binding.fileIdentityKey in fileIdentityKeys
            }
            if (filtered.size != current.bindings.size) {
                _state.value = current.copy(bindings = filtered)
                dirty = true
                scheduleSaveLocked()
            }
        }
    }

    /**
     * Applies user-selected manual match metadata and [BindingSource.MANUAL] bindings.
     * Supersedes prior [BindingSource.AUTO] bindings for the target file identities and immediately
     * marks the store dirty.
     */
    suspend fun applyManualBindings(
        metadata: WorkMetadata,
        units: List<WorkUnit> = emptyList(),
        bindings: List<WorkBinding>,
        aliases: List<WorkKeyAlias> = emptyList(),
        fileSizesByFileId: Map<String, Long> = emptyMap(),
        blacklistedGcids: Set<String> = emptySet(),
    ) {
        if (metadata.canonicalKey.isBlank() || metadata.title.isBlank()) return
        ensureLoaded()
        lock.withLock {
            val current = _state.value
            val mergedAliases = mergeAliases(current.aliases, aliases)
            val resolver = WorkKeyAliasResolver(mergedAliases)
            val canonicalKey = resolver.resolve(metadata.canonicalKey)
            val normalizedMeta = if (metadata.canonicalKey == canonicalKey) {
                metadata
            } else {
                metadata.copy(canonicalKey = canonicalKey)
            }

            val updatedMetaMap = LinkedHashMap(current.metadataByKey)
            val existingMeta = updatedMetaMap[canonicalKey]
            updatedMetaMap[canonicalKey] = if (existingMeta != null) {
                mergeWorkMetadata(existing = existingMeta, incoming = normalizedMeta, preferIncoming = true)
            } else {
                normalizedMeta
            }

            val updatedUnitsMap = mergeUnitsMap(current.unitsByWorkKey, canonicalKey, units, resolver)
            val manualBindings = bindings.map { binding ->
                if (binding.source == BindingSource.MANUAL) binding else binding.copy(source = BindingSource.MANUAL)
            }
            val mergedBindings = WorkBindingMerger.merge(
                existing = current.bindings,
                incoming = manualBindings,
                aliases = mergedAliases,
                blacklistedGcids = blacklistedGcids,
                fileSizesByFileId = fileSizesByFileId,
            )

            val next = LibrarySnapshot(
                version = LibrarySnapshot.CURRENT_VERSION,
                sections = current.sections,
                metadataByKey = updatedMetaMap,
                unitsByWorkKey = updatedUnitsMap,
                bindings = mergedBindings,
                aliases = mergedAliases,
            )
            _state.value = next
            dirty = true
            scheduleSaveLocked()
        }
    }

    /** Cancels any pending debounced write and persists the current snapshot immediately if dirty. */
    suspend fun flush() {
        val job: Job?
        val toWrite: Pair<String, LibrarySnapshot>?
        lock.withLock {
            job = pendingSave
            pendingSave = null
            toWrite = if (dirty && activeAccount != null) {
                dirty = false
                activeAccount!! to _state.value
            } else {
                null
            }
        }
        job?.cancel()
        if (toWrite != null) {
            writeSnapshot(toWrite.first, toWrite.second)
        }
    }

    private fun scheduleSaveLocked() {
        if (cacheStore == null || activeAccount == null) return
        pendingSave?.cancel()
        val expectedAccount = activeAccount
        pendingSave = storeScope.launch {
            delay(saveDelayMillis)
            val snapshotToWrite = lock.withLock {
                if (!dirty || activeAccount != expectedAccount || expectedAccount == null) {
                    null
                } else {
                    dirty = false
                    expectedAccount to _state.value
                }
            }
            if (snapshotToWrite != null) {
                writeSnapshot(snapshotToWrite.first, snapshotToWrite.second)
            }
        }
    }

    private suspend fun readSnapshot(account: String): LibrarySnapshot {
        val store = cacheStore ?: return LibrarySnapshot()
        val key = snapshotKey(account)
        val raw = runSuspendCatching { store.read(key) }
            .logFailure(TAG, "Failed to read library snapshot ($key)")
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: return LibrarySnapshot()
        return try {
            val decoded = json.decodeFromString(LibrarySnapshot.serializer(), raw)
            decoded.copy(sections = decoded.sections.map { it.normalized() })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            PikoLog.w(TAG, "Corrupted library snapshot ($key); starting fresh: ${e::class.simpleName}")
            LibrarySnapshot()
        }
    }

    private suspend fun writeSnapshot(account: String, snapshot: LibrarySnapshot) {
        val store = cacheStore ?: return
        val key = snapshotKey(account)
        val encoded = json.encodeToString(LibrarySnapshot.serializer(), snapshot)
        runSuspendCatching { store.write(key, encoded) }
            .logFailure(TAG, "Failed to persist library snapshot ($key)")
    }

    private fun mergeSnapshots(base: LibrarySnapshot, overlay: LibrarySnapshot): LibrarySnapshot {
        val aliases = mergeAliases(base.aliases, overlay.aliases)
        val resolver = WorkKeyAliasResolver(aliases)
        val metadata = LinkedHashMap(base.metadataByKey)
        for ((k, v) in overlay.metadataByKey) {
            val resolved = resolver.resolve(v.canonicalKey.ifBlank { k })
            val existing = metadata[resolved]
            metadata[resolved] = if (existing != null) {
                mergeWorkMetadata(existing, v.copy(canonicalKey = resolved), preferIncoming = true)
            } else {
                v.copy(canonicalKey = resolved)
            }
        }
        var units = base.unitsByWorkKey
        for ((k, list) in overlay.unitsByWorkKey) {
            units = mergeUnitsMap(units, resolver.resolve(k), list, resolver)
        }
        val bindings = WorkBindingMerger.merge(
            existing = base.bindings,
            incoming = overlay.bindings,
            aliases = aliases,
        )
        val sections = mergeSections(base.sections, overlay.sections)
        return LibrarySnapshot(
            version = LibrarySnapshot.CURRENT_VERSION,
            sections = sections,
            metadataByKey = metadata,
            unitsByWorkKey = units,
            bindings = bindings,
            aliases = aliases,
        )
    }

    companion object {
        private const val TAG = "LibraryStore"
        const val DEFAULT_SAVE_DELAY_MILLIS = 1_500L

        private val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            encodeDefaults = false
        }

        internal fun snapshotKey(account: String): String =
            "library-metadata-${accountPreferenceKey(account)}.json"

        internal fun sectionIdFor(folderId: String): String =
            "sec:${folderId.trim().ifEmpty { "root" }}"

        private fun deduplicateSectionFolders(folders: List<LibrarySectionFolder>): List<LibrarySectionFolder> {
            val seen = HashSet<String>(folders.size)
            return buildList(folders.size) {
                for (entry in folders) {
                    val cleanId = entry.folderId.trim()
                    if (seen.add(cleanId)) {
                        val cleanName = entry.folderName.trim()
                            .ifEmpty { if (cleanId.isEmpty()) "网盘根目录" else cleanId }
                        add(LibrarySectionFolder(folderId = cleanId, folderName = cleanName))
                    }
                }
            }
        }

        private fun buildSyncPayload(snapshot: LibrarySnapshot): MediaLibrarySyncPayload {
            val normalizedSections = snapshot.sections.map { it.normalized() }
            val manualBindings = snapshot.bindings.filter { it.source == BindingSource.MANUAL }
            val manualKeys = manualBindings.mapTo(HashSet()) { it.workKey }
            val manualMetadata = snapshot.metadataByKey.filterKeys { it in manualKeys }
            val relevantAliases = snapshot.aliases.filter { it.canonicalKey in manualKeys }
            return MediaLibrarySyncPayload(
                version = MediaLibrarySyncPayload.CURRENT_VERSION,
                sections = normalizedSections,
                sectionUpdatedAt = snapshot.sectionUpdatedAt.filterKeys { id -> normalizedSections.any { it.id == id } },
                sectionTombstones = snapshot.sectionTombstones,
                manualBindings = manualBindings,
                manualMetadata = manualMetadata,
                aliases = relevantAliases,
            )
        }

        private fun allocateUniqueSectionId(existingIds: Set<String>, firstFolderId: String): String {
            val base = sectionIdFor(firstFolderId)
            if (base !in existingIds) return base
            var suffix = 2
            while ("$base-$suffix" in existingIds) {
                suffix++
            }
            return "$base-$suffix"
        }

        private fun mergeSections(
            base: List<LibrarySection>,
            overlay: List<LibrarySection>,
        ): List<LibrarySection> {
            if (overlay.isEmpty()) return base.map { it.normalized() }
            if (base.isEmpty()) return overlay.map { it.normalized() }
            val byId = LinkedHashMap<String, LibrarySection>(base.size + overlay.size)
            for (sec in base) {
                val norm = sec.normalized()
                byId[norm.id] = norm
            }
            for (sec in overlay) {
                val norm = sec.normalized()
                byId[norm.id] = norm
            }
            return byId.values.toList()
        }

        private fun mergeAliases(
            existing: List<WorkKeyAlias>,
            incoming: List<WorkKeyAlias>,
        ): List<WorkKeyAlias> {
            if (incoming.isEmpty()) return existing
            val byAlias = LinkedHashMap<String, WorkKeyAlias>(existing.size + incoming.size)
            for (item in existing) {
                val key = item.aliasKey.trim()
                if (key.isNotEmpty()) byAlias[key] = item
            }
            for (item in incoming) {
                val key = item.aliasKey.trim()
                if (key.isEmpty()) continue
                val prev = byAlias[key]
                if (prev == null || item.createdAt >= prev.createdAt) {
                    byAlias[key] = item
                }
            }
            return byAlias.values.toList()
        }

        private fun mergeUnitsMap(
            existing: Map<String, List<WorkUnit>>,
            canonicalWorkKey: String,
            incomingUnits: List<WorkUnit>,
            resolver: WorkKeyAliasResolver,
        ): Map<String, List<WorkUnit>> {
            if (incomingUnits.isEmpty()) return existing
            val updated = LinkedHashMap(existing)
            val bucket = LinkedHashMap<String, WorkUnit>()
            for (unit in updated[canonicalWorkKey].orEmpty()) {
                bucket[unit.unitKey] = unit
            }
            for (raw in incomingUnits) {
                val resolvedKey = resolver.resolve(raw.workKey.ifBlank { canonicalWorkKey })
                val unit = if (raw.workKey == resolvedKey) raw else raw.copy(workKey = resolvedKey)
                val prev = bucket[unit.unitKey]
                bucket[unit.unitKey] = if (prev == null) {
                    unit
                } else {
                    prev.copy(
                        seasonNumber = unit.seasonNumber ?: prev.seasonNumber,
                        episodeNumber = unit.episodeNumber ?: prev.episodeNumber,
                        title = unit.title?.takeIf(String::isNotBlank) ?: prev.title,
                        overview = unit.overview?.takeIf(String::isNotBlank) ?: prev.overview,
                        airDate = unit.airDate?.takeIf(String::isNotBlank) ?: prev.airDate,
                        stillUrl = unit.stillUrl?.takeIf(String::isNotBlank) ?: prev.stillUrl,
                    )
                }
            }
            updated[canonicalWorkKey] = bucket.values.sorted()
            return updated
        }

        private fun mergeWorkMetadata(
            existing: WorkMetadata,
            incoming: WorkMetadata,
            preferIncoming: Boolean,
        ): WorkMetadata {
            val incomingWins = preferIncoming || incoming.updatedAt >= existing.updatedAt
            val primary = if (incomingWins) incoming else existing
            val secondary = if (incomingWins) existing else incoming
            return primary.copy(
                title = primary.title.ifBlank { secondary.title },
                originalTitle = primary.originalTitle?.takeIf(String::isNotBlank) ?: secondary.originalTitle,
                overview = primary.overview?.takeIf(String::isNotBlank) ?: secondary.overview,
                releaseDate = primary.releaseDate?.takeIf(String::isNotBlank) ?: secondary.releaseDate,
                posterUrl = primary.posterUrl?.takeIf(String::isNotBlank) ?: secondary.posterUrl,
                backdropUrl = primary.backdropUrl?.takeIf(String::isNotBlank) ?: secondary.backdropUrl,
                actors = primary.actors.ifEmpty { secondary.actors },
                tags = primary.tags.ifEmpty { secondary.tags },
                studio = primary.studio?.takeIf(String::isNotBlank) ?: secondary.studio,
                series = primary.series?.takeIf(String::isNotBlank) ?: secondary.series,
                kind = if (primary.kind != WorkKind.OTHER) primary.kind else secondary.kind,
                updatedAt = maxOf(primary.updatedAt, secondary.updatedAt),
            )
        }
    }
}
