package dev.piko.shared.data

import dev.piko.shared.log.PikoLog
import dev.piko.shared.util.PikoThreadLocal
import dev.piko.shared.util.PikoLock
import dev.piko.shared.util.withPikoLock
import dev.piko.data.repository.NaturalOrder
import dev.piko.shared.search.prepareCjkQuery
import io.github.nihildigit.pikpak.FileDetail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.debounce
import kotlinx.io.Source
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.FileTag
import io.github.nihildigit.pikpak.SearchHit
import io.github.nihildigit.pikpak.TaskPhase
import io.github.nihildigit.pikpak.shareIdFromUrl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private const val TREE_INDEX_TAG = "DriveTreeIndex"

/** 本地目录树搜索命中项：[path] 为不含根节点的完整路径段（从顶级子目录到该目录自身）。 */
data class FolderSearchHit(
    val folder: FileStat,
    val path: List<PikoPathBreadcrumb>,
)

/** 本地目录搜索快照：[isSyncing] 为 true 表示本地全盘目录树尚在补建，命中项会随同步自动更新。 */
data class FolderSearchSnapshot(
    val hits: List<FolderSearchHit> = emptyList(),
    val isSyncing: Boolean = false,
)

/**
 * 当前账号的本地全盘树索引（文件夹骨架、真实文件与已解析的归档虚拟条目）。
 *
 * 存储与投影模型：
 * 1. 常规运行下由原生 SQLite WAL 库（[SqliteTreeStore]）承载全量文件行，Java 堆仅常驻文件夹骨架与物化子树聚合表
 *    （[SubtreeStats]）；未注入 [database] 时（如轻量测试或数据库打开失败）自动回退至纯内存状态表；
 * 2. 全盘基线构建经候选代（[beginCandidate] / [appendCandidate] / [commitCandidate]）分页流式落盘，后续增量对账经
 *    [beginDelta] / [appendDelta] / [commitDelta] 原子推进服务端水位；日常列目录（[putFolderListing]）、归档清单更新
 *    （[putVaultEntries]）与本地变更（[applyChange]）实时原地写穿；
 * 3. 全盘搜索在 SQLite 模式下直接扫描预归一化 `norm_name` 轻量游标完成 CJK 模糊匹配，仅对最终命中项解码完整行。
 */
internal class DriveTreeIndex(
    private val locallyCachedManifestIds: () -> Set<String> = ::emptySet,
    database: PikoTreeDatabase? = null,
    private val ownerAccount: String = "",
) {
    private val disk = database?.let { SqliteTreeStore(it, ownerAccount, locallyCachedManifestIds) }
    @kotlin.concurrent.Volatile
    private var closed = false
    val isPersistent: Boolean get() = disk != null
    val isClosed: Boolean get() = if (disk != null) closed else withPikoLock(lock) { closed }

    fun close() = withPikoLock(lock) { closed = true; disk?.close() }

    private fun publishDisk() {
        val store = disk ?: return
        if (store.currentRevision == state.value.revision) return
        state.value = store.projection()
        lastFullSyncAtMillis = store.syncedAt
    }

    private class RetiredMigration : RuntimeException()

    /** Source framing stays outside the account lock; each batch is a short, unpublished transaction. */
    fun importLegacySnapshot(source: Source): Boolean {
        fun <T> step(block: (SqliteTreeStore) -> T): T = withPikoLock(lock) {
            val store = disk
            if (closed || store == null) throw RetiredMigration()
            block(store).also { if (store.currentRevision != state.value.revision) publishDisk() }
        }
        val generation = withPikoLock(lock) {
            if (closed || disk == null || disk.complete) return false
            disk.beginCandidate()
        }
        val entries = ArrayList<StoredTreeEntry>(256)
        val sources = ArrayList<Pair<Int, String>>(256)
        val metadata = ArrayList<StoredContentMetadata>(128)
        val instances = ArrayList<Pair<String, EntryMetadata>>(256)
        var entryCharacters = 0; var sourceCharacters = 0; var metadataCharacters = 0
        fun flushEntries() { if (entries.isNotEmpty()) { step { it.appendLegacyEntries(generation, entries) }; entries.clear(); entryCharacters = 0 } }
        fun flushSources() { if (sources.isNotEmpty()) { step { it.appendLegacySources(generation, sources) }; sources.clear(); sourceCharacters = 0 } }
        fun flushMetadata() { if (metadata.isNotEmpty()) { step { it.appendLegacyContent(generation, metadata) }; metadata.clear(); metadataCharacters = 0 } }
        fun flushInstances() { if (instances.isNotEmpty()) { step { it.appendLegacyInstances(generation, instances) }; instances.clear() } }
        return try {
            val header = TreeSnapshotCodec.readStreaming(source,
                entry = { entry ->
                    entries += entry
                    entryCharacters += entry.name.length + entry.id.length + entry.parentId.length + entry.thumbnailLink.length + entry.hash.length + entry.size.length + entry.createdTime.length + entry.modifiedTime.length + entry.mimeType.length + entry.fileExtension.length + entry.phase.length + entry.params.entries.sumOf { it.key.length + it.value.length } + entry.tags.sumOf { it.id.length + it.name.length }
                    if (entries.size >= 256 || entryCharacters >= 131072) flushEntries()
                },
                sourceValue = { id, value -> sources += id to value; sourceCharacters += value.length; if (sources.size >= 256 || sourceCharacters >= 131072) flushSources() },
                content = { metadata += it; metadataCharacters += it.key.gcid.length + (it.metadata.cid?.length ?: 0) + (it.metadata.mimeType?.length ?: 0); if (metadata.size >= 128 || metadataCharacters >= 131072) flushMetadata() },
                instance = { id, value -> instances += id to value; if (instances.size >= 256) flushInstances() },
            )
            flushEntries(); flushSources(); flushMetadata(); flushInstances()
            var after: String? = null
            while (true) { after = step { it.resolveLegacySources(generation, after) } ?: break }
            after = null
            while (true) { after = step { it.resolveLegacyContent(generation, after) } ?: break }
            step { it.finishLegacy(generation, header).also { publishDisk() } }
        } catch (_: RetiredMigration) {
            false
        } catch (err: IllegalArgumentException) {
            PikoLog.w(
                TREE_INDEX_TAG,
                "Corrupted legacy tree snapshot rejected (acct=${logAccountSlot(ownerAccount)}, error=${err::class.simpleName})",
            )
            false
        } catch (err: kotlinx.io.IOException) {
            PikoLog.w(
                TREE_INDEX_TAG,
                "I/O failure while importing legacy tree snapshot (acct=${logAccountSlot(ownerAccount)}, error=${err::class.simpleName})",
                err,
            )
            false
        } finally {
            withPikoLock(lock) { if (!closed) disk?.abortCandidate(generation) }
        }
    }

    internal data class CandidateResumeCheckpoint(
        val generation: Long,
        val pageToken: String,
        val firstSyncTime: String,
        val foldersRead: Int,
        val filesRead: Int,
    )

    fun resumableCandidate(): CandidateResumeCheckpoint? = withPikoLock(lock) {
        if (closed) null else disk?.resumableCandidate()
    }
    fun candidateManifests(generation: Long): List<FileStat> = withPikoLock(lock) {
        if (closed) emptyList() else disk?.candidateManifests(generation).orEmpty()
    }
    fun beginCandidate(): Long = withPikoLock(lock) { if (closed) -1 else disk?.beginCandidate() ?: error("Candidates require SQLite") }
    fun appendCandidate(generation: Long, files: List<FileStat>, checkpoint: CandidateResumeCheckpoint? = null) = withPikoLock(lock) {
        if (!closed) disk?.let { it.appendCandidate(generation, files, checkpoint); if (it.currentRevision != state.value.revision) publishDisk() }
    }
    fun appendCandidateVault(generation: Long, folderId: String, entries: List<VaultEntry>) = withPikoLock(lock) {
        if (!closed) disk?.let { it.vault(folderId, entries, null, false, emptySet(), generation); if (it.currentRevision != state.value.revision) publishDisk() }
    }
    fun appendCandidateVaultBatch(generation: Long, batches: List<Pair<String, List<VaultEntry>>>) = withPikoLock(lock) {
        if (!closed) disk?.let { it.vaultBatch(generation, batches); if (it.currentRevision != state.value.revision) publishDisk() }
    }
    fun commitCandidate(generation: Long, usageBytes: Long?, syncedAtMillis: Long = 0L, syncCursor: String? = null): Set<String> = withPikoLock(lock) {
        if (closed) emptySet() else disk?.commitCandidate(generation, usageBytes, syncedAtMillis, syncCursor).orEmpty().also { publishDisk() }
    }

    val syncCursor: String? get() = disk?.let { if (closed) null else it.syncCursor }
    fun beginDelta() = withPikoLock(lock) { check(!closed); requireNotNull(disk).beginDelta() }
    fun appendDelta(files: List<FileStat>) = withPikoLock(lock) { check(!closed); requireNotNull(disk).appendDelta(files) }
    fun abortDelta() = withPikoLock(lock) { if (!closed) disk?.abortDelta() }
    fun commitDelta(cursor: String): Set<String> = withPikoLock(lock) {
        check(!closed)
        requireNotNull(disk).commitDelta(cursor).also { publishDisk() }
    }
    fun abortCandidate(generation: Long) = withPikoLock(lock) { if (!closed) disk?.abortCandidate(generation) }


    data class State(
        val entries: Map<String, FileStat> = emptyMap(),
        val childrenByParent: Map<String, Set<String>> = emptyMap(),
        val manifestsByFolder: Map<String, FileStat> = emptyMap(),
        val vaultEntriesByFolder: Map<String, List<VaultEntry>> = emptyMap(),
        val listedFolders: Set<String> = emptySet(),
        val dirtyFolders: Set<String> = emptySet(),
        val lastUsageBytes: Long? = null,
        val complete: Boolean = false,
        val revision: Long = 0L,
        val storageSequence: Long = 0L,
        val contentMetadata: Map<ContentKey, ContentMetadata> = emptyMap(),
        val entryMetadata: Map<String, EntryMetadata> = emptyMap(),
        /** SQLite mode publishes only immutable folder projections, including their captured aggregates. */
        val sortProjection: SortContext? = null,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is State) return false
            if (revision != other.revision || complete != other.complete || lastUsageBytes != other.lastUsageBytes) return false
            if (entries.size != other.entries.size ||
                childrenByParent.size != other.childrenByParent.size ||
                listedFolders.size != other.listedFolders.size ||
                dirtyFolders.size != other.dirtyFolders.size ||
                manifestsByFolder.size != other.manifestsByFolder.size ||
                vaultEntriesByFolder.size != other.vaultEntriesByFolder.size ||
                contentMetadata.size != other.contentMetadata.size ||
                entryMetadata.size != other.entryMetadata.size
            ) return false
            return entries == other.entries &&
                childrenByParent == other.childrenByParent &&
                manifestsByFolder == other.manifestsByFolder &&
                vaultEntriesByFolder == other.vaultEntriesByFolder &&
                listedFolders == other.listedFolders &&
                dirtyFolders == other.dirtyFolders &&
                contentMetadata == other.contentMetadata &&
                entryMetadata == other.entryMetadata &&
                sortProjection == other.sortProjection
        }

        override fun hashCode(): Int {
            var result = revision.hashCode()
            result = 31 * result + complete.hashCode()
            result = 31 * result + (lastUsageBytes?.hashCode() ?: 0)
            result = 31 * result + entries.size
            result = 31 * result + listedFolders.size
            result = 31 * result + dirtyFolders.size
            return result
        }
    }

    private var cachedSortContext: SortContext? = null
    private val canonicalizer = TreeCanonicalizer()
    private val lock = PikoLock()
    private val state = MutableStateFlow(disk?.projection() ?: State())
    val flow: StateFlow<State> = state.asStateFlow()

    private var mutationSeq: Long = 0L
    private var treeInvalidatedAtSeq: Long = 0L
    private var usagePatchedAtSeq: Long = 0L
    private val dirtyAtSeq = HashMap<String, Long>()
    private val listedAtSeq = HashMap<String, Long>()
    private val removedAtSeq = HashMap<String, Long>()
    private val renamedAtSeq = HashMap<String, Pair<Long, String>>()
    private val movedAtSeq = HashMap<String, Pair<Long, String>>()
    private val patchedAtSeq = HashMap<String, Pair<Long, FileStat>>()
    private val historyPins = HashMap<Long, Long>()
    private var nextHistoryPin = 0L

    inner class MutationHistoryToken internal constructor(private val id: Long, val sequence: Long) {
        fun close() { withPikoLock(lock) { historyPins.remove(id) } }
    }

    fun retainMutationHistory(): MutationHistoryToken = withPikoLock(lock) {
        val id = ++nextHistoryPin
        val sequence = disk?.mutationSequence ?: mutationSeq
        historyPins[id] = sequence
        MutationHistoryToken(id, sequence)
    }

    /** Caller confirms legacy, unpinned readers through this baseline have finished. Pins always win. */
    fun pruneMutationHistory(throughSequence: Long) = withPikoLock(lock) {
        val cutoff = minOf(throughSequence, historyPins.values.minOrNull() ?: (disk?.mutationSequence ?: mutationSeq))
        disk?.pruneMutationHistory(cutoff)
        dirtyAtSeq.keys.removeAll { dirtyAtSeq.getValue(it) <= cutoff }
        listedAtSeq.keys.removeAll { listedAtSeq.getValue(it) <= cutoff }
        removedAtSeq.keys.removeAll { removedAtSeq.getValue(it) <= cutoff }
        renamedAtSeq.keys.removeAll { renamedAtSeq.getValue(it).first <= cutoff }
        movedAtSeq.keys.removeAll { movedAtSeq.getValue(it).first <= cutoff }
        patchedAtSeq.keys.removeAll { patchedAtSeq.getValue(it).first <= cutoff }
    }

    @kotlin.concurrent.Volatile
    var lastFullSyncAtMillis: Long = disk?.syncedAt ?: 0L
        private set

    val currentMutationSeq: Long get() = disk?.mutationSequence ?: withPikoLock(lock) { mutationSeq }

    enum class FolderCoverage { UNKNOWN, PARTIAL, COMPLETE, DIRTY }

    data class FolderChildren(val files: List<FileStat>, val coverage: FolderCoverage)

    private inline fun update(transform: (State) -> State) {
        withPikoLock(lock) {
            if (closed) return
            val current = state.value
            val transformed = transform(current)
            if (transformed === current) return
            val next = if (transformed.revision == current.revision) transformed else transformed.copy(revision = current.revision)
            if (next != current) {
                cachedSortContext = null
                state.value = next.copy(revision = current.revision + 1)
            }
        }
    }

    fun contentMetadata(key: ContentKey): ContentMetadata? {
        val normalized = ContentKey.of(key.gcid, key.sizeBytes) ?: return null
        disk?.let { return if (closed) null else it.content(normalized) }
        return withPikoLock(lock) { state.value.contentMetadata[normalized] }
    }

    fun contentMetadataBatch(keys: Collection<ContentKey>): Map<ContentKey, ContentMetadata> {
        if (closed || keys.isEmpty()) return emptyMap()
        val normalized = keys.mapNotNullTo(HashSet(keys.size)) { ContentKey.of(it.gcid, it.sizeBytes) }
        if (normalized.isEmpty()) return emptyMap()
        disk?.let { return if (closed) emptyMap() else it.contentBatch(normalized) }
        return withPikoLock(lock) {
            buildMap(normalized.size) {
                val map = state.value.contentMetadata
                for (key in normalized) map[key]?.let { put(key, it) }
            }
        }
    }

    fun observeContentMetadata(key: ContentKey, metadata: ContentMetadata) {
        withPikoLock(lock) { if (closed) return; disk?.let { it.observeContent(key, metadata); publishDisk(); return } }
        val normalized = ContentKey.of(key.gcid, key.sizeBytes) ?: return
        update { current ->
            val prev = current.contentMetadata[normalized]
            val merged = prev?.merge(metadata) ?: ContentMetadata().merge(metadata)
            if (merged == prev || (prev == null && merged == ContentMetadata())) current
            else current.copy(contentMetadata = current.contentMetadata + (normalized to merged))
        }
    }

    /** Temporary lease identities never enter the physical tree. Only original media supplies dimensions. */
    fun observeDetail(detail: FileDetail) {
        val (key, metadata) = detail.toObservedContentMetadata() ?: return
        observeContentMetadata(key, metadata)
    }

    fun observeDetails(details: Collection<FileDetail>) {
        if (details.isEmpty()) return
        val pairs = details.mapNotNull { it.toObservedContentMetadata() }
        if (pairs.isEmpty()) return
        withPikoLock(lock) {
            if (closed) return
            disk?.let {
                it.observeContentBatch(pairs)
                publishDisk()
                return
            }
        }
        update { current ->
            var updatedMap: MutableMap<ContentKey, ContentMetadata>? = null
            for ((key, incoming) in pairs) {
                val baseMap = updatedMap ?: current.contentMetadata
                val prev = baseMap[key]
                val merged = prev?.merge(incoming) ?: ContentMetadata().merge(incoming)
                if (merged != prev && !(prev == null && merged == ContentMetadata())) {
                    val mutable = updatedMap ?: current.contentMetadata.toMutableMap().also { updatedMap = it }
                    mutable[key] = merged
                }
            }
            val finalMap = updatedMap
            if (finalMap != null) current.copy(contentMetadata = finalMap) else current
        }
    }

    fun observeTranscodeSize(
        gcid: String,
        sizeBytes: Long,
        mediaId: String,
        streamSizeBytes: Long?,
        unreadable: Boolean = false,
    ) {
        if (mediaId.isBlank()) return
        val normalized = ContentKey.of(gcid, sizeBytes) ?: return
        withPikoLock(lock) {
            if (closed) return
            disk?.let {
                it.observeTranscodeSize(normalized, mediaId, streamSizeBytes, unreadable)
                publishDisk()
                return
            }
        }
        update { current ->
            val prev = current.contentMetadata[normalized] ?: return@update current
            val next = prev.withTranscodeProbe(mediaId, streamSizeBytes, unreadable)
            if (next == prev) current else current.copy(contentMetadata = current.contentMetadata + (normalized to next))
        }
    }

    fun observeTranscodeSizesBatch(items: Collection<SqliteTreeStore.TranscodeSizeObservation>) {
        if (items.isEmpty()) return
        withPikoLock(lock) {
            if (closed) return
            disk?.let {
                it.observeTranscodeSizesBatch(items)
                publishDisk()
                return
            }
        }
        update { current ->
            var updatedMap: MutableMap<ContentKey, ContentMetadata>? = null
            for (item in items) {
                if (item.mediaId.isBlank()) continue
                val normalized = ContentKey.of(item.key.gcid, item.key.sizeBytes) ?: continue
                val baseMap = updatedMap ?: current.contentMetadata
                val prev = baseMap[normalized] ?: continue
                val next = prev.withTranscodeProbe(item.mediaId, item.streamSizeBytes, item.unreadable)
                if (next != prev) {
                    val mutable = updatedMap ?: current.contentMetadata.toMutableMap().also { updatedMap = it }
                    mutable[normalized] = next
                }
            }
            val finalMap = updatedMap
            if (finalMap != null) current.copy(contentMetadata = finalMap) else current
        }
    }

    fun originalCreatedAtMillis(id: String): Long? {
        if (closed || id.isBlank()) return null
        disk?.let { return if (closed) null else it.originalCreated(id) }
        return withPikoLock(lock) {
            if (closed) null else state.value.entryMetadata[id]?.originalCreatedAtMillis
        }
    }

    fun originalCreatedAtMillisBatch(ids: Collection<String>): Map<String, Long> {
        if (closed || ids.isEmpty()) return emptyMap()
        val valid = ids.filterTo(HashSet(ids.size)) { it.isNotBlank() }
        if (valid.isEmpty()) return emptyMap()
        disk?.let { return if (closed) emptyMap() else it.originalCreatedBatch(valid) }
        return withPikoLock(lock) {
            if (closed) return@withPikoLock emptyMap()
            buildMap(valid.size) {
                val map = state.value.entryMetadata
                for (id in valid) map[id]?.originalCreatedAtMillis?.let { put(id, it) }
            }
        }
    }

    fun subtreeStats(folderId: String): SubtreeStats? {
        val projected = fastSortContext().subtreeStats[folderId]
        return projected?.takeIf { it.structuralValid }
    }

    fun setEntryMetadata(id: String, metadata: EntryMetadata) {
        withPikoLock(lock) { if (closed) return; disk?.let { it.instance(id, metadata); publishDisk(); return } }
        update { current ->
            if (current.entryMetadata[id] == metadata) current
            else current.copy(entryMetadata = current.entryMetadata + (id to metadata))
        }
    }

    /** Capture all sort keys for this caller-owned list under the same tree revision. */
    fun sortContext(files: List<FileStat>, order: PikoFileSortOrder? = null): SortContext {
        if (files.isEmpty() || files.all { it.isFolder } || order == PikoFileSortOrder.NAME_ASC || order == PikoFileSortOrder.NAME_DESC || order == PikoFileSortOrder.SIZE_ASC || order == PikoFileSortOrder.SIZE_DESC) {
            flow.value.sortProjection?.let { return it }
        }
        disk?.let { store ->
            return if (closed) SortContext(state.value.revision, emptyMap(), emptyMap(), emptyMap(), emptyMap())
            else withReadState { store.sortContext(it, files = files, order = order) }
        }
        return withPikoLock(lock) { sortContextOf(state.value) }
    }

    /** 无锁快速读取内存已物化的目录聚合排序上下文，供主线程即时重排使用，绝不触发 SQLite 查询或等待写锁。 */
    fun fastSortContext(): SortContext = flow.value.sortProjection ?: sortContextOf(flow.value)

    /** A non-suspending scope for compound reads. Published State itself contains immutable folder projections. */
    private val readState = PikoThreadLocal<State>()

    fun <T> withReadState(block: (State) -> T): T {
        readState.get()?.let { return block(it) }
        val store = disk ?: return withPikoLock(lock) { block(state.value) }
        fun read(captured: State): SqliteTreeStore.SnapshotResult<T>? =
            store.readAtSequence(captured.storageSequence) {
                readState.set(captured)
                try { block(captured) } finally { readState.set(null) }
            }
        repeat(3) {
            val captured = state.value
            if (closed) return block(captured)
            read(captured)?.let { return it.value }
        }
        // 写入已提交但内存投影尚未发布时，等待发布完成再获取一致快照。
        return withPikoLock(lock) {
            if (closed) block(state.value)
            else checkNotNull(read(state.value)) { "Tree projection does not match its database sequence" }.value
        }
    }

    fun sortContext(): SortContext = sortContextOf(flow.value)

    private fun sortContextOf(captured: State): SortContext {
        captured.sortProjection?.let { return it }
        withPikoLock(lock) { cachedSortContext?.takeIf { it.revision == captured.revision }?.let { return it } }
        val computed = SortContext.of(captured)
        withPikoLock(lock) { if (state.value.revision == captured.revision) cachedSortContext = computed }
        return computed
    }

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    @Suppress("UNUSED_PARAMETER")
    fun observeSortContext(folderId: String): Flow<SortContext> = flow.debounce(50L).map { captured ->
        withContext(Dispatchers.Default) {
            disk?.let { store ->
                if (closed) SortContext(captured.revision, emptyMap(), emptyMap(), emptyMap(), emptyMap())
                else withReadState { store.sortContext(it, folderId) }
            } ?: withPikoLock(lock) { sortContextOf(captured) }
        }
    }

    val isComplete: Boolean get() = flow.value.complete

    val dirtyFolders: Set<String> get() = flow.value.dirtyFolders

    val lastUsageBytes: Long? get() = flow.value.lastUsageBytes

    fun setLastUsageBytes(bytes: Long?) {
        withPikoLock(lock) { if (closed) return; disk?.let { it.usage(bytes); publishDisk(); return } }
        update { current -> if (current.lastUsageBytes == bytes) current else current.copy(lastUsageBytes = bytes) }
    }

    fun clear() {
        withPikoLock(lock) {
            if (closed) return
            disk?.let { it.clear(); publishDisk(); return }
            canonicalizer.clear()
            cachedSortContext = null
            historyPins.clear()
            mutationSeq = 0L
            treeInvalidatedAtSeq = 0L
            usagePatchedAtSeq = 0L
            dirtyAtSeq.clear()
            listedAtSeq.clear()
            removedAtSeq.clear()
            renamedAtSeq.clear()
            movedAtSeq.clear()
            patchedAtSeq.clear()
            lastFullSyncAtMillis = 0L
            val current = state.value
            val next = State(revision = current.revision)
            if (next != current) {
                state.value = next.copy(revision = current.revision + 1)
            }
        }
    }

    fun file(id: String): FileStat? {
        disk?.let { return if (closed) null else it.file(id) }
        return withPikoLock(lock) {
            val s = flow.value
            val raw = s.entries[id] ?: return@withPikoLock null
            raw.enrichWithContentMetadata(ContentKey.of(raw)?.let { s.contentMetadata[it] })
        }
    }

    fun filesByIds(ids: Collection<String>): Map<String, FileStat> {
        disk?.let { return if (closed) emptyMap() else it.filesByIds(ids) }
        return withPikoLock(lock) {
            val s = state.value
            ids.mapNotNull { id ->
                s.entries[id]?.let { raw ->
                    id to raw.enrichWithContentMetadata(ContentKey.of(raw)?.let { s.contentMetadata[it] })
                }
            }.toMap()
        }
    }

    fun parentIdsByIds(ids: Collection<String>): Map<String, String> {
        disk?.let { return if (closed) emptyMap() else it.parentIdsByIds(ids) }
        return withPikoLock(lock) {
            val s = state.value
            val out = HashMap<String, String>(ids.size * 4 / 3 + 1)
            for (id in ids) {
                s.entries[id]?.parentId?.let { out[id] = it }
            }
            out
        }
    }

    fun vaultEntries(folderId: String): List<VaultEntry>? {
        disk?.let { return if (closed) null else it.vaultEntries(folderId) }
        return withPikoLock(lock) { state.value.vaultEntriesByFolder[folderId] }
    }

    fun vaultFolders(): Set<String> {
        disk?.let { return if (closed) emptySet() else it.vaultFolders() }
        return withPikoLock(lock) { state.value.vaultEntriesByFolder.keys }
    }

    fun hasPhysicalMissingFrom(ids: Set<String>): Boolean {
        disk?.let { return if (closed) false else it.hasPhysicalMissingFrom(ids) }
        return withPikoLock(lock) { state.value.entries.values.any { !VaultEntry.isVaulted(it.id) && it.id !in ids } }
    }

    fun children(folderId: String): FolderChildren = children(folderId, realOnly = false)

    fun realChildren(folderId: String): FolderChildren = children(folderId, realOnly = true)

    internal fun directSpaceFiles(folderId: String, includeVaulted: Boolean): List<SqliteTreeStore.RawSpaceFile>? =
        disk?.let { if (closed) emptyList() else it.directSpaceFiles(folderId, includeVaulted) }

    internal fun topSpacePreviewFiles(folderId: String, includeVaulted: Boolean, limit: Int): List<dev.piko.shared.space.SpacePreviewBlock>? =
        disk?.let { if (closed) emptyList() else it.topSpacePreviewFiles(folderId, includeVaulted, limit) }

    internal fun topSpacePreviewFilesByParent(
        folderIds: Collection<String>,
        includeVaulted: Boolean,
        limitPerParent: Int,
    ): Map<String, List<dev.piko.shared.space.SpacePreviewBlock>>? =
        disk?.let { if (closed) emptyMap() else it.topSpacePreviewFilesByParent(folderIds, includeVaulted, limitPerParent) }

    internal fun totalPhysicalBytes(): Long? {
        disk?.let { return if (closed) 0L else it.totalPhysicalBytes() }
        return withPikoLock(lock) {
            state.value.entries.values.sumOf { if (it.isFolder || VaultEntry.isVaulted(it.id)) 0L else it.sizeBytes.coerceAtLeast(0L) }
        }
    }

    internal fun findFilesByByteSizes(sizes: Collection<Long>): List<CachedFileLookupRow> {
        if (sizes.isEmpty()) return emptyList()
        disk?.let { return if (closed) emptyList() else it.findFilesByByteSizes(sizes) }
        return withPikoLock(lock) {
            val targetSet = sizes.asSequence().filter { it > 0L }.toHashSet()
            if (targetSet.isEmpty()) return@withPikoLock emptyList()
            state.value.entries.values.mapNotNull { file ->
                if (!file.isFolder && file.hash.isNotBlank() && file.sizeBytes in targetSet) {
                    CachedFileLookupRow(id = file.id, name = file.name, gcid = file.hash, sizeBytes = file.sizeBytes)
                } else {
                    null
                }
            }
        }
    }

    internal fun findFirstByShareId(shareId: String): String? {
        if (shareId.isBlank()) return null
        disk?.let { return if (closed) null else it.findFirstByShareId(shareId) }
        return withPikoLock(lock) {
            var fileMatch: String? = null
            for (file in state.value.entries.values) {
                val matched = file.params["original_share_id"] == shareId ||
                    shareIdFromUrl(file.sourceUrl.orEmpty()) == shareId
                if (!matched) continue
                if (file.isFolder) return@withPikoLock file.id
                if (fileMatch == null) fileMatch = file.id
            }
            fileMatch
        }
    }

    private fun children(folderId: String, realOnly: Boolean): FolderChildren {
        disk?.let { return if (closed) FolderChildren(emptyList(), FolderCoverage.UNKNOWN) else it.children(folderId, realOnly) }
        val current = flow.value
        val ids = current.childrenByParent[folderId].orEmpty()
        val coverage = when {
            folderId in current.dirtyFolders -> FolderCoverage.DIRTY
            folderId in current.listedFolders -> FolderCoverage.COMPLETE
            ids.isNotEmpty() || folderId in current.entries -> FolderCoverage.PARTIAL
            else -> FolderCoverage.UNKNOWN
        }
        return FolderChildren(
            ids.mapNotNull { id ->
                current.entries[id]?.takeUnless { realOnly && VaultEntry.isVaulted(id) }?.let { raw ->
                    raw.enrichWithContentMetadata(ContentKey.of(raw)?.let { current.contentMetadata[it] })
                }
            },
            coverage,
        )
    }

    /** 完整列举替换真实子项；分页列举只合并已观察到的条目。返回因跨目录移动而受影响的原父目录集合。 */
    fun putFolderListing(parentId: String, files: List<FileStat>, complete: Boolean = true): Set<String> {
        withPikoLock(lock) { if (closed) return emptySet(); disk?.let { store ->
            val revision = store.currentRevision
            return store.listing(parentId, files, complete).also { if (store.currentRevision != revision) publishDisk() }
        } }
        val physical = files.filterNot { it.trashed || VaultEntry.isVaulted(it.id) }
        var reparentedFrom = emptySet<String>()
        update { current ->
            val seq = ++mutationSeq
            for (file in physical) {
                removedAtSeq.remove(file.id)
            }
            val movedParents = physical.mapNotNullTo(HashSet()) { file ->
                current.entries[file.id]?.parentId?.takeIf { it != parentId }
            }
            reparentedFrom = movedParents
            if (!complete) {
                val upserted = upsert(current, physical)
                return@update refreshManifestsForFolders(upserted, setOf(parentId) + movedParents)
            }
            val observed = physical.mapTo(HashSet()) { it.id }
            val winningManifest = VaultStore.winnerOf(physical, locallyCachedManifestIds())
            val prevManifest = current.manifestsByFolder[parentId]
            val clearStaleVault = prevManifest != null && winningManifest?.id != prevManifest.id
            val missing = current.childrenByParent[parentId].orEmpty().filterTo(HashSet()) {
                if (VaultEntry.isVaulted(it)) clearStaleVault else it !in observed
            }
            // 一次列举只能证明子目录已离开此父目录，不能证明其后代已删除；但其整棵子树失去已列举完备性。
            val directDetachedFolders = missing.filterTo(HashSet()) { current.entries[it]?.isFolder == true }
            val detachedSubtreeFolders = collectDescendantFolders(current, directDetachedFolders)
            listedAtSeq[parentId] = seq
            dirtyAtSeq.remove(parentId)
            for (detachedId in detachedSubtreeFolders) {
                dirtyAtSeq[detachedId] = seq
            }
            for (movedParent in movedParents) {
                listedAtSeq[movedParent] = seq
            }
            val nextUsageBytes = if (current.complete && current.lastUsageBytes != null &&
                directDetachedFolders.isEmpty() && movedParents.isEmpty() &&
                (parentId in current.listedFolders || parentId in current.dirtyFolders)
            ) {
                val oldDirectBytes = current.childrenByParent[parentId].orEmpty().sumOf { id ->
                    current.entries[id]?.takeIf { !it.isFolder && !it.trashed && !VaultEntry.isVaulted(id) }?.sizeBytes ?: 0L
                }
                val newDirectBytes = physical.sumOf { if (it.isFolder) 0L else it.sizeBytes }
                val delta = newDirectBytes - oldDirectBytes
                if (delta != 0L) {
                    usagePatchedAtSeq = seq
                    (current.lastUsageBytes + delta).coerceAtLeast(0L)
                } else current.lastUsageBytes
            } else current.lastUsageBytes
            val upserted = upsert(current, physical, missing)
            val updatedManifests = if (winningManifest != null) {
                upserted.manifestsByFolder + (parentId to winningManifest)
            } else {
                upserted.manifestsByFolder - parentId
            }
            val updatedVaultEntries = if (clearStaleVault) {
                upserted.vaultEntriesByFolder - parentId
            } else {
                upserted.vaultEntriesByFolder
            }
            refreshManifestsForFolders(
                upserted.copy(
                    manifestsByFolder = updatedManifests,
                    vaultEntriesByFolder = updatedVaultEntries,
                    listedFolders = (upserted.listedFolders - detachedSubtreeFolders) + parentId,
                    dirtyFolders = (upserted.dirtyFolders + detachedSubtreeFolders) - parentId,
                    lastUsageBytes = nextUsageBytes,
                ),
                movedParents,
            )
        }
        return reparentedFrom
    }

    /**
     * 某个文件夹下的归档条目（保留完整条目表以供已取回文件回填元数据，并将仍在归档中的条目投影为虚拟行）。
     * 若 [requireMatch] 为 true，仅当目录当前胜出清单仍为 [expectedManifestId] 时才写入，防止旧清单的异步读取覆盖新清单状态。
     */
    fun putVaultEntries(
        folderId: String,
        entries: List<VaultEntry>,
        expectedManifestId: String? = null,
        requireMatch: Boolean = false,
        starredEntryIds: Set<String> = emptySet(),
        optimistic: Boolean = false,
    ): Boolean {
        withPikoLock(lock) { if (closed) return false; disk?.let { return it.vault(folderId, entries, expectedManifestId, requireMatch, starredEntryIds, optimistic = optimistic).also { publishDisk() } } }
        val virtualStats = entries.filter { it.isArchived }.map { it.toFileStat(folderId, starred = it.id in starredEntryIds) }
        val storedEntries = entries.toList()
        var accepted = true
        update { current ->
            if (requireMatch) {
                val hasAuthoritativeManifestState =
                    folderId in current.manifestsByFolder || folderId in current.listedFolders || current.complete
                if (hasAuthoritativeManifestState && current.manifestsByFolder[folderId]?.id != expectedManifestId) {
                    accepted = false
                    return@update current
                }
            }
            val replaced = current.childrenByParent[folderId].orEmpty().filterTo(HashSet()) {
                VaultEntry.isVaulted(it)
            }
            val nextVaultMap = current.vaultEntriesByFolder + (folderId to storedEntries)
            upsert(current, virtualStats, replaced).copy(vaultEntriesByFolder = nextVaultMap)
        }
        return accepted
    }

    /** 全盘平铺拉回的文件夹列表。 */
    fun putFolders(folders: List<FileStat>) {
        putFiles(folders)
    }

    /** 全盘平铺分页拉回的真实文件列表。 */
    fun putFiles(files: List<FileStat>) {
        withPikoLock(lock) { if (closed) return; disk?.let { it.putFiles(files); publishDisk(); return } }
        val physical = files.filterNot { it.trashed || VaultEntry.isVaulted(it.id) }
        if (physical.isEmpty()) return
        update { current ->
            for (file in physical) {
                removedAtSeq.remove(file.id)
            }
            val touchedManifestFolders = HashSet<String>()
            for (file in physical) {
                if (VaultStore.looksLikeManifest(file)) {
                    touchedManifestFolders += file.parentId
                    current.entries[file.id]?.parentId?.let(touchedManifestFolders::add)
                }
            }
            refreshManifestsForFolders(upsert(current, physical), touchedManifestFolders)
        }
    }

    /** 哨兵探针增量补丁：写入新增/修改的节点并记入变更日志，防止并发进行的后台整树重建回滚补丁。 */
    fun applyCanaryPatch(files: List<FileStat>, usageBytes: Long? = null) {
        withPikoLock(lock) { if (closed) return; disk?.let { it.canary(files, usageBytes); publishDisk(); return } }
        val physical = files.filterNot { it.trashed || VaultEntry.isVaulted(it.id) }
        if (physical.isEmpty() && usageBytes == null) return
        update { current ->
            val seq = ++mutationSeq
            val touchedManifestFolders = HashSet<String>()
            for (file in physical) {
                removedAtSeq.remove(file.id)
                patchedAtSeq[file.id] = seq to file
                if (VaultStore.looksLikeManifest(file)) {
                    touchedManifestFolders += file.parentId
                    current.entries[file.id]?.parentId?.let(touchedManifestFolders::add)
                }
            }
            val next = if (physical.isNotEmpty()) {
                refreshManifestsForFolders(upsert(current, physical), touchedManifestFolders)
            } else {
                current
            }
            if (usageBytes != null) {
                usagePatchedAtSeq = seq
                next.copy(lastUsageBytes = usageBytes)
            } else {
                next
            }
        }
    }

    fun markComplete() {
        withPikoLock(lock) { if (closed) return; disk?.let { it.markComplete(); publishDisk(); return } }
        update { it.copy(complete = true) }
    }

    /** 返回当前本地树中已知属于 [rootFolderId] 子树的全部文件夹 ID（含自身），直接走内存文件夹骨架避免 SQLite 全表递归扫描。 */
    fun descendantFolders(rootFolderId: String): Set<String> = collectDescendantFolders(flow.value, setOf(rootFolderId))

    fun applyChange(change: DriveChange) {
        withPikoLock(lock) { if (closed) return; disk?.let { it.change(change); publishDisk(); return } }
        update { current ->
            val seq = ++mutationSeq
            when (change) {
                is DriveChange.Renamed -> {
                    renamedAtSeq[change.id] = seq to change.name
                    val target = current.entries[change.id] ?: return@update current
                    val renamed = target.copy(name = change.name)
                    val updated = current.copy(entries = current.entries + (change.id to renamed))
                    if (VaultStore.looksLikeManifest(target) || VaultStore.looksLikeManifest(renamed)) {
                        refreshManifestsForFolders(updated, setOf(target.parentId))
                    } else updated
                }
                is DriveChange.Moved -> {
                    val known = change.ids.mapNotNull { current.entries[it] }
                    val allKnown = known.size == change.ids.size
                    val affected = change.folders.orEmpty() + known.map { it.parentId } + change.to
                    val manifestFolders = HashSet<String>()
                    for (entry in known) {
                        if (VaultStore.looksLikeManifest(entry)) {
                            manifestFolders += entry.parentId
                            manifestFolders += change.to
                        }
                    }
                    for (id in change.ids) {
                        movedAtSeq[id] = seq to change.to
                    }
                    val upserted = upsert(current, known.map { it.copy(parentId = change.to) })
                    val manifestUpdated = if (manifestFolders.isNotEmpty()) {
                        refreshManifestsForFolders(upserted, manifestFolders)
                    } else upserted
                    if (allKnown) {
                        manifestUpdated
                    } else {
                        for (folderId in affected) {
                            dirtyAtSeq[folderId] = seq
                        }
                        manifestUpdated.copy(dirtyFolders = current.dirtyFolders + affected)
                    }
                }
                is DriveChange.Trashed -> {
                    for (id in change.ids) {
                        removedAtSeq[id] = seq
                        renamedAtSeq.remove(id)
                        movedAtSeq.remove(id)
                        patchedAtSeq.remove(id)
                    }
                    for (folderId in change.folders.orEmpty()) {
                        dirtyAtSeq[folderId] = seq
                    }
                    removeEntriesAndDescendants(current, change.ids.toSet(), adjustUsageSeq = seq)
                }
                is DriveChange.Deleted -> {
                    for (id in change.ids) {
                        removedAtSeq[id] = seq
                        renamedAtSeq.remove(id)
                        movedAtSeq.remove(id)
                        patchedAtSeq.remove(id)
                    }
                    for (folderId in change.folders) {
                        dirtyAtSeq[folderId] = seq
                    }
                    removeEntriesAndDescendants(current, change.ids.toSet(), adjustUsageSeq = seq)
                }
                is DriveChange.Created -> {
                    if (change.isFolder) {
                        val folderStat = FileStat(
                            kind = FileKind.FOLDER,
                            id = change.id,
                            parentId = change.parentId,
                            name = change.name,
                        )
                        removedAtSeq.remove(change.id)
                        patchedAtSeq[change.id] = seq to folderStat
                        listedAtSeq[change.id] = seq
                        upsert(current, listOf(folderStat)).copy(
                            listedFolders = current.listedFolders + change.id,
                            dirtyFolders = current.dirtyFolders - change.id,
                        )
                    } else if (change.stat != null) {
                        removedAtSeq.remove(change.id)
                        patchedAtSeq[change.id] = seq to change.stat
                        val existed = current.entries[change.id]
                        val delta = change.stat.sizeBytes - (existed?.sizeBytes ?: 0L)
                        val nextUsage = if (current.complete && current.lastUsageBytes != null && delta != 0L) {
                            usagePatchedAtSeq = seq
                            (current.lastUsageBytes + delta).coerceAtLeast(0L)
                        } else current.lastUsageBytes
                        val upserted = upsert(current, listOf(change.stat)).copy(lastUsageBytes = nextUsage)
                        if (VaultStore.looksLikeManifest(change.stat)) {
                            refreshManifestsForFolders(upserted, setOf(change.parentId))
                        } else upserted
                    } else {
                        for (folderId in change.folders) {
                            dirtyAtSeq[folderId] = seq
                        }
                        current.copy(dirtyFolders = current.dirtyFolders + change.folders)
                    }
                }
                is DriveChange.Copied -> {
                    for (folderId in change.folders.orEmpty()) {
                        dirtyAtSeq[folderId] = seq
                    }
                    current.copy(dirtyFolders = current.dirtyFolders + change.folders.orEmpty())
                }
                is DriveChange.Starred -> {
                    var updatedEntries: MutableMap<String, FileStat>? = null
                    for (id in change.ids) {
                        val target = current.entries[id] ?: continue
                        val withoutStar = target.tags.filterNot { it.name.equals("STAR", ignoreCase = true) }
                        val nextTags = if (change.starred) {
                            withoutStar + FileTag(id = "STAR", name = "STAR")
                        } else withoutStar
                        if (nextTags != target.tags) {
                            val map = updatedEntries ?: current.entries.toMutableMap().also { updatedEntries = it }
                            val patched = target.copy(starred = change.starred, tags = nextTags)
                            map[id] = patched
                            if (!VaultEntry.isVaulted(id)) patchedAtSeq[id] = seq to patched
                        }
                    }
                    val finalEntries = updatedEntries
                    if (finalEntries != null) current.copy(entries = finalEntries.toMap()) else current
                }
                is DriveChange.Restored, is DriveChange.ContentsChanged -> {
                    val folders = change.folders
                    if (folders == null) {
                        treeInvalidatedAtSeq = seq
                        current.copy(complete = false, listedFolders = emptySet(), dirtyFolders = emptySet())
                    } else {
                        for (folderId in folders) {
                            dirtyAtSeq[folderId] = seq
                        }
                        current.copy(dirtyFolders = current.dirtyFolders + folders)
                    }
                }
            }
        }
    }

    private fun upsert(current: State, added: Iterable<FileStat>, removed: Set<String> = emptySet(), owned: Boolean = false): State {
        // owned is restricted to unpublished shadow states. Published maps are always copy-on-write.
        val entries = if (owned && current.entries.isNotEmpty()) current.entries as MutableMap<String, FileStat> else current.entries.toMutableMap()
        val children = if (owned && current.childrenByParent.isNotEmpty()) current.childrenByParent as MutableMap<String, Set<String>> else current.childrenByParent.toMutableMap()
        // 每个受影响的桶只复制一次，避免批量写入时反复复制同一组兄弟节点。
        val changedBuckets = HashMap<String, MutableSet<String>>()
        fun bucket(parentId: String): MutableSet<String> = changedBuckets.getOrPut(parentId) {
            children[parentId].orEmpty().toMutableSet()
        }
        fun detach(entry: FileStat) {
            bucket(entry.parentId).remove(entry.id)
        }
        for (id in removed) entries.remove(id)?.let(::detach)
        val contentMetadata = if (owned && current.contentMetadata.isNotEmpty()) current.contentMetadata as MutableMap<ContentKey, ContentMetadata> else current.contentMetadata.toMutableMap()
        val entryMetadata = if (owned && current.entryMetadata.isNotEmpty()) current.entryMetadata as MutableMap<String, EntryMetadata> else current.entryMetadata.toMutableMap()
        for (id in removed) entryMetadata.remove(id)
        for (rawEntry in added) {
            if (rawEntry.trashed) continue
            val entry = canonicalizer.compact(rawEntry)
            ContentKey.of(entry)?.let { key ->
                val observed = ContentMetadata.of(entry)
                if (observed != ContentMetadata()) contentMetadata[key] = contentMetadata[key]?.merge(observed) ?: observed
            }
            entry.params["piko_original_created_at"]?.toLongOrNull()?.let {
                entryMetadata[entry.id] = EntryMetadata(it)
            }
            val old = entries.put(entry.id, entry)
            if (old != null && old.parentId != entry.parentId) detach(old)
            bucket(entry.parentId).add(entry.id)
        }
        for ((parentId, ids) in changedBuckets) {
            if (ids.isEmpty()) children.remove(parentId) else children[parentId] = ids.toSet()
        }
        return current.copy(entries = entries, childrenByParent = children,
            contentMetadata = contentMetadata, entryMetadata = entryMetadata)
    }

    private fun collectDescendantFolders(current: State, rootFolders: Set<String>): Set<String> {
        if (rootFolders.isEmpty()) return emptySet()
        val visited = HashSet<String>()
        val pending = ArrayDeque<String>()
        pending.addAll(rootFolders)
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (!visited.add(id)) continue
            for (childId in current.childrenByParent[id].orEmpty()) {
                if (current.entries[childId]?.isFolder == true || childId in current.childrenByParent) {
                    pending.add(childId)
                }
            }
        }
        return visited
    }

    private fun refreshManifestsForFolders(current: State, folderIds: Set<String>): State {
        if (folderIds.isEmpty()) return current
        val manifests = current.manifestsByFolder.toMutableMap()
        val vaultByFolder = current.vaultEntriesByFolder.toMutableMap()
        val staleVirtualIds = HashSet<String>()
        var changed = false
        val cachedIds = locallyCachedManifestIds()
        for (folderId in folderIds) {
            val childStats = current.childrenByParent[folderId].orEmpty().mapNotNull { id ->
                current.entries[id]?.takeUnless { VaultEntry.isVaulted(id) }
            }
            val winner = VaultStore.winnerOf(childStats, cachedIds)
            val prev = manifests[folderId]
            if (winner != prev) {
                changed = true
                if (winner != null) manifests[folderId] = winner else manifests.remove(folderId)
                if (prev != null && winner?.id != prev.id) {
                    vaultByFolder.remove(folderId)
                    current.childrenByParent[folderId].orEmpty().filterTo(staleVirtualIds) {
                        VaultEntry.isVaulted(it)
                    }
                }
            }
        }
        if (!changed) return current
        val cleaned = if (staleVirtualIds.isNotEmpty()) upsert(current, emptyList(), staleVirtualIds) else current
        return cleaned.copy(
            manifestsByFolder = manifests.toMap(),
            vaultEntriesByFolder = vaultByFolder.toMap(),
        )
    }

    private fun removeEntriesAndDescendants(
        current: State,
        removedIds: Set<String>,
        adjustUsageSeq: Long? = null,
    ): State {
        val allRemoved = HashSet<String>()
        val pending = ArrayDeque<String>()
        pending.addAll(removedIds)
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (allRemoved.add(id)) pending.addAll(current.childrenByParent[id].orEmpty())
        }
        val nextUsageBytes = if (adjustUsageSeq != null && current.complete && current.lastUsageBytes != null &&
            allRemoved.none { it in current.dirtyFolders }
        ) {
            val removedBytes = allRemoved.sumOf { id ->
                current.entries[id]?.takeIf { !it.isFolder && !it.trashed && !VaultEntry.isVaulted(id) }?.sizeBytes ?: 0L
            }
            if (removedBytes > 0L) {
                usagePatchedAtSeq = adjustUsageSeq
                (current.lastUsageBytes - removedBytes).coerceAtLeast(0L)
            } else current.lastUsageBytes
        } else current.lastUsageBytes
        val affectedManifestParents = allRemoved.mapNotNullTo(HashSet()) { id ->
            current.entries[id]?.takeIf(VaultStore::looksLikeManifest)?.parentId
        } - allRemoved
        val upserted = upsert(current, emptyList(), allRemoved)
        val refreshed = refreshManifestsForFolders(upserted, affectedManifestParents)
        return refreshed.copy(
            manifestsByFolder = refreshed.manifestsByFolder - allRemoved,
            vaultEntriesByFolder = refreshed.vaultEntriesByFolder - allRemoved,
            listedFolders = refreshed.listedFolders - allRemoved,
            dirtyFolders = refreshed.dirtyFolders - allRemoved,
            lastUsageBytes = nextUsageBytes,
        )
    }

    /**
     * 后台双缓冲整树替换（Shadow Tree Swap）：
     * 将后台拉齐的完整树（[folders]、[files]、[vaultByFolder]）与重建期间发生本地改动的目录（[keepDirtyFolders]）合并后一次性原子发布，
     * 返回实际子项发生变化的目录集合，供仓库定向发出 [DriveChange.ContentsChanged]。
     */
    fun replaceTree(
        folders: List<FileStat>,
        files: List<FileStat>,
        vaultByFolder: Map<String, List<VaultEntry>>,
        usageBytes: Long?,
        sinceMutationSeq: Long? = null,
        keepDirtyFolders: Set<String> = emptySet(),
        freshlyListedFolders: Set<String> = emptySet(),
        removedIds: Set<String> = emptySet(),
        renamedNames: Map<String, String> = emptyMap(),
        movedParents: Map<String, String> = emptyMap(),
        syncedAtMillis: Long = 0L,
    ): Set<String> {
        withPikoLock(lock) {
            if (closed) return emptySet()
            disk?.let {
                val generation = it.beginCandidate()
                try {
                    it.appendCandidate(generation, folders)
                    it.appendCandidate(generation, files)
                    for ((folder, entries) in vaultByFolder) it.vault(folder, entries, null, false, emptySet(), generation)
                    return it.commitCandidate(generation, usageBytes, syncedAtMillis).also { publishDisk() }
                } finally { it.abortCandidate(generation) }
            }
        }
        var changedFolders = emptySet<String>()
        update { current ->
            if (sinceMutationSeq != null && treeInvalidatedAtSeq > sinceMutationSeq) {
                return@update current
            }
            val journalDirty = if (sinceMutationSeq == null) {
                emptySet()
            } else {
                dirtyAtSeq.filter { (folderId, dirtySeq) ->
                    dirtySeq > sinceMutationSeq && dirtySeq >= (listedAtSeq[folderId] ?: 0L)
                }.keys
            }
            val journalListed = if (sinceMutationSeq == null) {
                emptySet()
            } else {
                listedAtSeq.filter { (folderId, listSeq) ->
                    listSeq > sinceMutationSeq && listSeq > (dirtyAtSeq[folderId] ?: 0L)
                }.keys
            }
            val effListed = (freshlyListedFolders - keepDirtyFolders) + journalListed
            val effDirty = (keepDirtyFolders - journalListed) + journalDirty
            val effRemoved = if (sinceMutationSeq == null) {
                removedIds
            } else {
                removedIds + removedAtSeq.filterValues { it > sinceMutationSeq }.keys
            }
            val effRenamed = if (sinceMutationSeq == null) {
                renamedNames
            } else {
                buildMap {
                    putAll(renamedNames)
                    for ((id, pair) in renamedAtSeq) {
                        if (pair.first > sinceMutationSeq) put(id, pair.second)
                    }
                }
            }
            val effMoved = if (sinceMutationSeq == null) {
                movedParents
            } else {
                buildMap {
                    putAll(movedParents)
                    for ((id, pair) in movedAtSeq) {
                        if (pair.first > sinceMutationSeq) put(id, pair.second)
                    }
                }
            }
            val effPatched = if (sinceMutationSeq == null) {
                emptyMap()
            } else {
                buildMap {
                    for ((id, pair) in patchedAtSeq) {
                        if (pair.first > sinceMutationSeq && id !in effRemoved) put(id, pair)
                    }
                }
            }
            val cleanListedFolders = effListed - current.dirtyFolders - effDirty
            val stillDirty = effDirty intersect current.dirtyFolders
            val preservedFolders = cleanListedFolders + stillDirty
            val rawManifestsByFolder = HashMap<String, MutableList<FileStat>>()
            for (rawEntry in files) {
                if (!rawEntry.trashed && VaultStore.looksLikeManifest(rawEntry)) {
                    rawManifestsByFolder.getOrPut(rawEntry.parentId) { ArrayList() }.add(rawEntry)
                }
            }
            val cachedIds = locallyCachedManifestIds()
            val rawWinnerIds = HashMap<String, String>(rawManifestsByFolder.size)
            for ((folderId, list) in rawManifestsByFolder) {
                VaultStore.winnerOf(list, cachedIds)?.id?.let { rawWinnerIds[folderId] = it }
            }
            val candidateIds = HashSet<String>(folders.size + files.size)
            val candidateEntries = sequence {
                for (rawEntry in folders.asSequence() + files.asSequence()) {
                    if (!rawEntry.trashed) candidateIds += rawEntry.id
                    val patchedPair = effPatched[rawEntry.id]
                    val entry = patchedPair?.second ?: rawEntry
                    val patchSeq = patchedPair?.first ?: 0L
                    val newName = effRenamed[entry.id]?.takeIf {
                        sinceMutationSeq == null || (renamedAtSeq[entry.id]?.first ?: Long.MAX_VALUE) >= patchSeq
                    }
                    val newParent = effMoved[entry.id]?.takeIf {
                        sinceMutationSeq == null || (movedAtSeq[entry.id]?.first ?: Long.MAX_VALUE) >= patchSeq
                    }
                    val patched = when {
                        newName != null && newParent != null -> entry.copy(name = newName, parentId = newParent)
                        newName != null -> entry.copy(name = newName)
                        newParent != null -> entry.copy(parentId = newParent)
                        else -> entry
                    }
                    yield(patched)
                }
                for ((patchedId, pair) in effPatched) {
                    if (patchedId in candidateIds) continue
                    val (patchSeq, entry) = pair
                    val newName = effRenamed[patchedId]?.takeIf {
                        (renamedAtSeq[patchedId]?.first ?: Long.MAX_VALUE) >= patchSeq
                    }
                    val newParent = effMoved[patchedId]?.takeIf {
                        (movedAtSeq[patchedId]?.first ?: Long.MAX_VALUE) >= patchSeq
                    }
                    val patched = when {
                        newName != null && newParent != null -> entry.copy(name = newName, parentId = newParent)
                        newName != null -> entry.copy(name = newName)
                        newParent != null -> entry.copy(parentId = newParent)
                        else -> entry
                    }
                    yield(patched)
                }
                for ((movedId, newParent) in effMoved) {
                    if (movedId !in candidateIds && movedId !in effPatched) {
                        current.entries[movedId]?.takeUnless { VaultEntry.isVaulted(it.id) }?.let { live ->
                            val newName = effRenamed[movedId] ?: live.name
                            yield(live.copy(name = newName, parentId = newParent))
                        }
                    }
                }
            }
            val rawCandidateBase = upsert(State(), candidateEntries.asIterable())
            val candidateBase = if (effRemoved.isNotEmpty()) {
                removeEntriesAndDescendants(rawCandidateBase, effRemoved)
            } else {
                rawCandidateBase
            }
            val candidateManifests = HashMap<String, FileStat>()
            for ((folderId, ids) in candidateBase.childrenByParent) {
                val childStats = ids.mapNotNull { candidateBase.entries[it] }
                VaultStore.winnerOf(childStats, cachedIds)?.let { candidateManifests[folderId] = it }
            }
            val virtualStats = ArrayList<FileStat>()
            val mergedVaultByFolder = HashMap<String, List<VaultEntry>>()
            for ((folderId, entries) in vaultByFolder) {
                if (folderId in preservedFolders) continue
                val winner = candidateManifests[folderId] ?: continue
                if (winner.id != rawWinnerIds[folderId]) continue
                if (entries.isNotEmpty()) {
                    mergedVaultByFolder[folderId] = entries.toList()
                    entries.filter { it.isArchived }.forEach { virtualStats += it.toFileStat(folderId) }
                }
            }
            for ((folderId, winner) in candidateManifests) {
                if (folderId in preservedFolders || folderId in mergedVaultByFolder) continue
                if (current.manifestsByFolder[folderId]?.id == winner.id) {
                    current.vaultEntriesByFolder[folderId]?.let { entries ->
                        mergedVaultByFolder[folderId] = entries
                        entries.filter { it.isArchived }.forEach { virtualStats += it.toFileStat(folderId) }
                    }
                }
            }
            for (preservedId in preservedFolders) {
                val liveWinner = current.manifestsByFolder[preservedId]
                if (liveWinner != null) candidateManifests[preservedId] = liveWinner else candidateManifests.remove(preservedId)
                current.vaultEntriesByFolder[preservedId]?.let { entries ->
                    mergedVaultByFolder[preservedId] = entries
                    entries.filter { it.isArchived }.forEach { virtualStats += it.toFileStat(preservedId) }
                }
            }
            var merged = upsert(candidateBase, virtualStats, owned = true)
            val goneFromPreserved = HashSet<String>()
            val preservedPhysical = ArrayList<FileStat>()
            val replacedPhysical = HashSet<String>()
            if (preservedFolders.isNotEmpty()) {
                for (preservedId in preservedFolders) {
                    val livePhysical = current.childrenByParent[preservedId].orEmpty().mapNotNull { id ->
                        current.entries[id]?.takeUnless { VaultEntry.isVaulted(id) }?.let { live ->
                            val newName = effRenamed[live.id]
                            if (newName != null && newName != live.name) live.copy(name = newName) else live
                        }
                    }
                    val candidatePhysicalIds = merged.childrenByParent[preservedId].orEmpty().filterTo(HashSet()) {
                        !VaultEntry.isVaulted(it)
                    }
                    val missingInLive = candidatePhysicalIds - livePhysical.mapTo(HashSet()) { it.id }
                    missingInLive.filterTo(goneFromPreserved) { it !in current.entries }
                    preservedPhysical.addAll(livePhysical)
                    replacedPhysical.addAll(missingInLive)
                }
                merged = upsert(merged, preservedPhysical, replacedPhysical, owned = true)
            }
            val allRemovedIds = effRemoved + goneFromPreserved
            if (allRemovedIds.isNotEmpty()) {
                merged = removeEntriesAndDescendants(merged, allRemovedIds)
                candidateManifests.keys.removeAll(allRemovedIds)
                mergedVaultByFolder.keys.removeAll(allRemovedIds)
            }
            val unlistedOverlayFolders = merged.entries.values.asSequence()
                .filter { it.isFolder && it.id !in candidateIds && it.id !in cleanListedFolders }
                .mapTo(HashSet()) { it.id }
            val survivingDirty = (stillDirty + unlistedOverlayFolders) - allRemovedIds
            val allListedFolders = buildSet {
                add("")
                for (entry in merged.entries.values) {
                    if (entry.isFolder) add(entry.id)
                }
                removeAll(survivingDirty)
            }
            if (syncedAtMillis > 0L) {
                lastFullSyncAtMillis = syncedAtMillis
            }
            val effectiveUsageBytes = if (sinceMutationSeq != null && usagePatchedAtSeq > sinceMutationSeq) {
                current.lastUsageBytes ?: usageBytes
            } else {
                usageBytes ?: current.lastUsageBytes
            }
            val nextState = merged.copy(
                manifestsByFolder = candidateManifests.toMap(),
                vaultEntriesByFolder = mergedVaultByFolder.toMap(),
                listedFolders = allListedFolders,
                dirtyFolders = survivingDirty,
                lastUsageBytes = effectiveUsageBytes,
                complete = true,
                contentMetadata = mergeTreeContentMetadata(current.contentMetadata, merged.contentMetadata),
                entryMetadata = current.entryMetadata.filterKeys { it in merged.entries } + merged.entryMetadata,
            )
            val allParents = current.childrenByParent.keys + nextState.childrenByParent.keys
            val diffs = HashSet<String>()
            for (parentId in allParents) {
                val oldIds = current.childrenByParent[parentId].orEmpty()
                val newIds = nextState.childrenByParent[parentId].orEmpty()
                if (oldIds != newIds) {
                    diffs += parentId
                    continue
                }
                val modified = oldIds.any { id ->
                    val a = current.entries[id]
                    val b = nextState.entries[id]
                    a?.name != b?.name || a?.size != b?.size || a?.modifiedTime != b?.modifiedTime || a?.hash != b?.hash
                }
                if (modified || current.vaultEntriesByFolder[parentId] != nextState.vaultEntriesByFolder[parentId]) {
                    diffs += parentId
                }
            }
            changedFolders = diffs
            nextState
        }
        return changedFolders
    }

    /**
     * 若 [rootId] 子树在本地树中已完整且无脏目录，直接内存 $O(K)$ 汇总真实文件数与总字节数；否则返回 null 交由网络遍历兜底。
     */
    fun folderUsage(rootId: String): FolderUsage? {
        disk?.let { return if (closed) null else withReadState { captured -> it.folderUsage(rootId, captured) } }
        val current = flow.value
        if (!current.complete && rootId !in current.listedFolders) return null
        if (rootId in current.dirtyFolders) return null
        var files = 0
        var bytes = 0L
        val visited = HashSet<String>()
        val queue = ArrayDeque<String>()
        queue.add(rootId)
        while (queue.isNotEmpty()) {
            val folderId = queue.removeFirst()
            if (!visited.add(folderId)) continue
            if (folderId in current.dirtyFolders) return null
            if (!current.complete && folderId !in current.listedFolders) return null
            for (childId in current.childrenByParent[folderId].orEmpty()) {
                val entry = current.entries[childId] ?: continue
                if (VaultEntry.isVaulted(entry.id) || entry.trashed) continue
                if (entry.isFolder) {
                    queue.add(entry.id)
                } else {
                    files++
                    bytes += entry.sizeBytes
                }
            }
        }
        return FolderUsage(files, bytes, FolderUsage.Progress.COMPLETE)
    }

    /**
     * 在当前已知的本地文件树中搜索 [parentId] 子树下匹配 [query] 的条目，按匹配度排序返回。
     * [skipIds] 可传入本轮流式扫描中已确认不匹配的条目 ID，避免分页到达时对数万旧节点重复跑模糊匹配。
     */
    fun searchLocal(
        query: String,
        parentId: String,
        folderIndex: FolderIndex,
        extraFolderTitle: (FileStat) -> String? = { null },
        transformFile: (FileStat) -> FileStat = { it },
        skipIds: MutableSet<String>? = null,
    ): List<SearchHit> {
        val preparedQuery = prepareCjkQuery(query)
        disk?.let { store ->
            if (closed) return emptyList()
            return withReadState { before ->
                val entries = before.entries
                val nodes = folderIndex.flow.value.nodes
                val hits = ArrayList<Pair<Int, SearchHit>>()
                store.searchCandidates(preparedQuery, extraFolderTitle, entries) { score, file ->
                    if (!isPikoInternalFolder(file, file.parentId) && !VaultStore.looksLikeManifest(file) && !VaultStore.isRecoveryFile(file)) {
                        resolveBreadcrumb(file, parentId, entries, nodes)?.let { hits += score to SearchHit(transformFile(file), it) }
                    }
                }
                hits.sortWith { a, b ->
                        val byScore = b.first.compareTo(a.first)
                        if (byScore != 0) byScore else if (a.second.file.isFolder != b.second.file.isFolder) {
                            if (a.second.file.isFolder) -1 else 1
                        } else NaturalOrder.compare(a.second.file.name, b.second.file.name)
                    }
                hits.map { it.second }
            }
        }
        val currentEntries = flow.value.entries
        if (currentEntries.isEmpty()) return emptyList()
        val indexNodes = folderIndex.flow.value.nodes

        fun breadcrumbOf(entry: FileStat): List<String>? =
            resolveBreadcrumb(entry, parentId, currentEntries, indexNodes)

        val scoredHits = ArrayList<Pair<Int, SearchHit>>()
        for (entry in currentEntries.values) {
            if (skipIds != null && entry.id in skipIds) continue
            if (entry.trashed) {
                skipIds?.add(entry.id)
                continue
            }
            if (isPikoInternalFolder(entry, entry.parentId) ||
                VaultStore.looksLikeManifest(entry) || VaultStore.isRecoveryFile(entry)
            ) {
                skipIds?.add(entry.id)
                continue
            }
            val nameScore = preparedQuery.score(entry.name)
            val titleScore = if (nameScore == null && entry.isFolder) {
                extraFolderTitle(entry)?.let(preparedQuery::score)
            } else null
            val score = nameScore ?: titleScore
            if (score == null) {
                if (!entry.isFolder) skipIds?.add(entry.id)
                continue
            }
            val crumb = breadcrumbOf(entry) ?: continue
            scoredHits.add(score to SearchHit(transformFile(entry), crumb))
        }
        scoredHits.sortWith { a, b ->
            val byScore = b.first.compareTo(a.first)
            if (byScore != 0) byScore
            else {
                val fa = a.second.file
                val fb = b.second.file
                if (fa.isFolder != fb.isFolder) {
                    if (fa.isFolder) -1 else 1
                } else {
                    NaturalOrder.compare(fa.name, fb.name)
                }
            }
        }
        return scoredHits.map { it.second }
    }

    @Serializable
    internal data class PersistedTreeSnapshot(
        val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
        val savedAtMillis: Long = 0L,
        val lastFullSyncAtMillis: Long = 0L,
        val lastUsageBytes: Long? = null,
        val complete: Boolean = true,
        val dirtyFolders: Set<String> = emptySet(),
    )

    @Serializable
    internal data class StoredTreeEntry(
        val id: String,
        @SerialName("p") val parentId: String = "",
        @SerialName("n") val name: String,
        @SerialName("f") val isFolder: Boolean = false,
        @SerialName("s") val size: String = "0",
        @SerialName("h") val hash: String = "",
        @SerialName("c") val createdTime: String = "",
        @SerialName("m") val modifiedTime: String = "",
        @SerialName("t") val mimeType: String = "",
        @SerialName("e") val fileExtension: String = "",
        @SerialName("th") val thumbnailLink: String = "",
        @SerialName("ph") val phase: String = TaskPhase.COMPLETE,
        @SerialName("pa") val params: Map<String, String> = emptyMap(),
        @SerialName("tg") val tags: List<FileTag> = emptyList(),
        @SerialName("sr") val sourceRef: Int? = null,
        @SerialName("oc") val originalCreatedAtMillis: Long? = null,
    ) {
        fun toFileStat(): FileStat = FileStat(
            kind = if (isFolder) FileKind.FOLDER else FileKind.FILE,
            id = id,
            parentId = parentId,
            name = name,
            size = size,
            hash = hash,
            createdTime = createdTime,
            modifiedTime = modifiedTime,
            mimeType = mimeType,
            fileExtension = fileExtension,
            thumbnailLink = thumbnailLink,
            params = params,
            tags = tags,
            phase = phase,
        )

        companion object {
            fun of(stat: FileStat): StoredTreeEntry = StoredTreeEntry(
                id = stat.id,
                parentId = stat.parentId,
                name = stat.name,
                isFolder = stat.isFolder,
                size = stat.size,
                hash = stat.hash,
                createdTime = stat.createdTime,
                modifiedTime = stat.modifiedTime,
                mimeType = stat.mimeType,
                fileExtension = stat.fileExtension,
                thumbnailLink = stat.thumbnailLink,
                phase = stat.phase,
                params = stat.params,
                tags = if (stat.starred && stat.tags.none { it.name == FileTag.STAR }) stat.tags + FileTag(name = FileTag.STAR) else stat.tags,
            )
        }
    }

    companion object {
        private const val CURRENT_SCHEMA_VERSION = 2
        private val UNSAFE_KEY_CHARS = Regex("""[^A-Za-z0-9._@-]""")

        fun snapshotKeyOf(account: String): String =
            "drive-tree-" + account.replace(UNSAFE_KEY_CHARS, "_") + ".json"

        internal fun resolveBreadcrumb(
            entry: FileStat,
            parentId: String,
            entries: Map<String, FileStat>,
            indexNodes: Map<String, FolderIndex.Node>,
        ): List<String>? {
            if (entry.id == parentId) return null
            val names = ArrayList<String>(4)
            val seen = HashSet<String>(8)
            seen.add(entry.id)
            var ancestor = entry.parentId
            while (ancestor != parentId) {
                if (ancestor.isEmpty() || !seen.add(ancestor)) return null
                val folderStat = entries[ancestor]
                val indexNode = indexNodes[ancestor]?.takeUnless { it.provisional }
                val folderName = folderStat?.name ?: indexNode?.name ?: return null
                val folderParent = folderStat?.parentId ?: indexNode?.parentId ?: return null
                if (folderParent.isEmpty() && isPikoInternalFolderName(folderName) && parentId.isEmpty()) return null
                names.add(folderName)
                ancestor = folderParent
            }
            if (parentId.isEmpty() && names.lastOrNull()?.let(::isPikoInternalFolderName) == true) return null
            names.reverse()
            return names
        }

        /**
         * 将目标文件夹还原为不含根节点的完整 [PikoPathBreadcrumb] 路径栈。
         * 路径中任一环节缺失、成环、已标记删除或穿过 `.piko` 内部目录时返回 null。
         */
        internal fun resolveFolderPath(
            folder: FileStat,
            entries: Map<String, FileStat>,
            indexNodes: Map<String, FolderIndex.Node>,
            gone: Set<String> = emptySet(),
        ): List<PikoPathBreadcrumb>? {
            if (folder.id.isEmpty() || folder.id in gone || !folder.isFolder || folder.trashed) return null
            if (VaultEntry.isVaulted(folder.id) || LocalLocation.isLocal(folder.id)) return null
            if (isPikoInternalFolder(folder, folder.parentId)) return null
            val chain = ArrayList<PikoPathBreadcrumb>(4)
            val seen = HashSet<String>(8)
            seen.add(folder.id)
            chain.add(PikoPathBreadcrumb(folder.id, folder.name))
            var ancestor = folder.parentId
            while (ancestor.isNotEmpty()) {
                if (ancestor in gone || !seen.add(ancestor)) return null
                val folderStat = entries[ancestor]?.takeIf { it.isFolder && !it.trashed }
                val indexNode = indexNodes[ancestor]?.takeUnless { it.provisional }
                val folderName = folderStat?.name ?: indexNode?.name ?: return null
                val folderParent = folderStat?.parentId ?: indexNode?.parentId ?: return null
                if (folderParent.isEmpty() && isPikoInternalFolderName(folderName)) return null
                chain.add(PikoPathBreadcrumb(ancestor, folderName))
                ancestor = folderParent
            }
            chain.reverse()
            return chain
        }

        /**
         * 仅在内存中的文件夹骨架与 [FolderIndex] 节点中执行 CJK 模糊检索，不扫描 SQLite 普通文件表。
         * 优先匹配目录名与解析后的作品标题，其次支持以完整路径（如 `影视/2026`）兜底匹配。
         */
        internal fun searchLocalFolders(
            query: String,
            entries: Map<String, FileStat>,
            indexNodes: Map<String, FolderIndex.Node>,
            gone: Set<String> = emptySet(),
            limit: Int = 80,
            extraFolderTitle: (FileStat) -> String? = { null },
            transformFile: (FileStat) -> FileStat = { it },
        ): List<FolderSearchHit> {
            val cleanQuery = query.trim()
            if (cleanQuery.isEmpty() || limit <= 0) return emptyList()
            val preparedQuery = prepareCjkQuery(cleanQuery)
            val candidates = LinkedHashMap<String, FileStat>()
            for (entry in entries.values) {
                if (!entry.isFolder || entry.trashed || entry.id.isEmpty() || entry.id in gone) continue
                if (VaultEntry.isVaulted(entry.id) || LocalLocation.isLocal(entry.id)) continue
                if (isPikoInternalFolder(entry, entry.parentId)) continue
                candidates[entry.id] = entry
            }
            for ((id, node) in indexNodes) {
                if (id.isEmpty() || id in gone || id in candidates || node.provisional) continue
                val parentId = node.parentId ?: continue
                if (LocalLocation.isLocal(id) || VaultEntry.isVaulted(id)) continue
                if (isExtractableArchive(node.name)) continue
                if (parentId.isEmpty() && isPikoInternalFolderName(node.name)) continue
                candidates[id] = FileStat(kind = FileKind.FOLDER, id = id, parentId = parentId, name = node.name)
            }
            if (candidates.isEmpty()) return emptyList()

            // 分层权重：直接命中目录名 > 命中解析作品标题 > 命中完整路径，确保精准名称排在前面
            data class ScoredFolder(val tier: Int, val score: Int, val hit: FolderSearchHit)
            val scored = ArrayList<ScoredFolder>()
            for (folder in candidates.values) {
                val path = resolveFolderPath(folder, candidates, indexNodes, gone) ?: continue
                val nameScore = preparedQuery.score(folder.name)
                if (nameScore != null) {
                    scored.add(ScoredFolder(tier = 3, score = nameScore, hit = FolderSearchHit(folder, path)))
                    continue
                }
                val titleScore = extraFolderTitle(folder)?.let(preparedQuery::score)
                if (titleScore != null) {
                    scored.add(ScoredFolder(tier = 2, score = titleScore, hit = FolderSearchHit(folder, path)))
                    continue
                }
                if (path.size > 1) {
                    val fullPath = path.joinToString("/") { it.name }
                    val pathScore = preparedQuery.score(fullPath)
                    if (pathScore != null) {
                        scored.add(ScoredFolder(tier = 1, score = pathScore, hit = FolderSearchHit(folder, path)))
                    }
                }
            }
            scored.sortWith { a, b ->
                val byTier = b.tier.compareTo(a.tier)
                if (byTier != 0) return@sortWith byTier
                val byScore = b.score.compareTo(a.score)
                if (byScore != 0) return@sortWith byScore
                val byDepth = a.hit.path.size.compareTo(b.hit.path.size)
                if (byDepth != 0) return@sortWith byDepth
                NaturalOrder.compare(a.hit.folder.name, b.hit.folder.name)
            }
            val resultCount = minOf(scored.size, limit)
            return List(resultCount) { index ->
                val hit = scored[index].hit
                hit.copy(folder = transformFile(hit.folder))
            }
        }
    }
}
