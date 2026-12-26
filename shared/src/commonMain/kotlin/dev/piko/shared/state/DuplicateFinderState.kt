package dev.piko.shared.state

import dev.piko.data.repository.isPlayableVideo
import dev.piko.shared.i18n.tr
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.piko.shared.data.DriveChange
import dev.piko.shared.data.DuplicateScanEvent
import dev.piko.shared.data.LocalLocation
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFolder
import dev.piko.shared.data.DuplicateScanner
import dev.piko.shared.data.PikoClientProvider
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.PikoPathBreadcrumb
import dev.piko.shared.data.ScanStop
import dev.piko.shared.data.ScannedFile
import dev.piko.shared.data.runSuspendCatching
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * 查找重复：递归扫描 [root]，分出完全相同与同集不同版本两类。
 *
 * 创建即开始扫描。扫描在 [scope] 里进行，调用方结束这一次时取消 scope 即可一并停下。
 * 结果在网盘页的「查找重复」位置里按组列出，勾选与移入回收站都是网盘页的多选与删除，这里不另记勾选。
 *
 * 结果基于扫描那一刻的快照，并订阅仓库乐观投影（[PikoDriveRepository.optimisticRevision]）与目录变更
 * （[PikoDriveRepository.folderChanges]）：移入回收站的文件从结果里拿掉再重新分组，使代表版本组的那一行被移走后
 * 由相同副本接替；撤销恢复后自动补回。
 */
class DuplicateFinderState(
    private val clients: PikoClientProvider,
    private val driveRepo: PikoDriveRepository,
    private val scope: CoroutineScope,
    override val root: PikoPathBreadcrumb,
) : FolderTask {
    enum class Phase { SCANNING, ANALYZING, DONE, FAILED }

    var phase by mutableStateOf(Phase.SCANNING)
        private set
    var scannedFolders by mutableStateOf(0)
        private set
    var scannedFiles by mutableStateOf(0)
        private set

    /** 扫描提前结束的原因，完整走完为 null。结果只覆盖已扫描的部分。 */
    var scanStop by mutableStateOf<ScanStop?>(null)
        private set

    /** 列不出来而跳过的目录数。 */
    var failedFolders by mutableStateOf(0)
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set

    var report by mutableStateOf(DuplicateReport.EMPTY)
        private set

    /** 仅保留进入首次重复报告（相同组/版本组）的文件完整 [FileStat]，扫描完成后立即释放全部非重复项内存。 */
    private var initialReport: DuplicateReport = DuplicateReport.EMPTY
    private var statsById by mutableStateOf<Map<String, FileStat>>(emptyMap())

    /** 扫描后移入回收站的。不从 [initialReport] 里删：撤销时要按原样补回。 */
    private var gone: Set<String> = emptySet()
    private val regroupLock = Mutex()
    private var groupedInitial: DuplicateReport? = null
    private var groupedRemoved: Set<String>? = null

    /** 结果里出现的文件，按 ID 取回完整的 [FileStat]，网盘页据此画缩略图、打开与操作。 */
    fun fileStat(id: String): FileStat? = statsById[id]

    /** 建议移走的：完全相同的组里，默认保留的那份以外的。版本组不建议，挑哪一版由人定。 */
    val suggestedIds: Set<String> by derivedStateOf {
        val identical = report.identical
        if (identical.isEmpty()) {
            emptySet()
        } else {
            val ids = HashSet<String>(identical.size * 2)
            for (i in 0 until identical.size) {
                val group = identical[i]
                val keptId = group.keptId
                val rows = group.rows
                for (j in 0 until rows.size) {
                    val id = rows[j].file.id
                    if (id != keptId) ids.add(id)
                }
            }
            ids
        }
    }

    /** 还在扫描或比对，结果还没出来。 */
    val isScanning: Boolean get() = phase == Phase.SCANNING || phase == Phase.ANALYZING

    private var scanner: DuplicateScanner? = null
    private var scanJob: Job? = null
    @kotlin.concurrent.Volatile
    private var hashStopRequested = false

    private val rootName: String? get() = root.name.takeIf { root.id.isNotEmpty() }

    init {
        scope.launch {
            driveRepo.optimisticRevision.collect {
                if (phase == Phase.DONE) regroup()
            }
        }
        rescan()
        scope.launch {
            driveRepo.folderChanges.collect { change ->
                when (change) {
                    is DriveChange.Trashed -> updateGone(gone + change.ids)
                    is DriveChange.Restored -> updateGone(gone - change.ids.toSet())
                    else -> Unit
                }
            }
        }
    }

    fun rescan() {
        scanJob?.cancel()
        hashStopRequested = false
        val scanner = DuplicateScanner.forRoot(clients, driveRepo, root.id).also { scanner = it }
        phase = Phase.SCANNING
        scannedFolders = 0
        scannedFiles = 0
        scanStop = null
        failedFolders = 0
        errorMessage = null
        report = DuplicateReport.EMPTY
        initialReport = DuplicateReport.EMPTY
        statsById = emptyMap()
        gone = emptySet()
        groupedInitial = null
        groupedRemoved = null
        scanJob = scope.launch {
            try {
                scanner.scan(root.id).collect { event ->
                    when (event) {
                        is DuplicateScanEvent.Progress -> {
                            scannedFolders = event.folders
                            scannedFiles = event.files
                        }
                        is DuplicateScanEvent.Finished -> {
                            scannedFolders = event.folders
                            scannedFiles = event.files.size
                            scanStop = event.stop
                            failedFolders = event.failedFolders
                            phase = Phase.ANALYZING
                            val (builtReport, retainedStats) = withContext(Dispatchers.Default) {
                                val enriched = if (LocalLocation.isLocal(root.id)) {
                                    enrichLocalHashes(event.files)
                                } else {
                                    enrichScannedFiles(event.files)
                                }
                                val computed = findDuplicates(enriched, rootName)
                                val retainedIds = HashSet<String>((computed.identical.size + computed.versions.size) * 3)
                                for (i in 0 until computed.identical.size) {
                                    val rows = computed.identical[i].rows
                                    for (j in 0 until rows.size) retainedIds.add(rows[j].file.id)
                                }
                                for (i in 0 until computed.versions.size) {
                                    val rows = computed.versions[i].rows
                                    for (j in 0 until rows.size) retainedIds.add(rows[j].file.id)
                                }
                                val keptStats = HashMap<String, FileStat>(retainedIds.size * 4 / 3 + 1)
                                for (i in 0 until enriched.size) {
                                    val stat = enriched[i].file
                                    if (stat.id in retainedIds) keptStats[stat.id] = stat
                                }
                                computed to keptStats
                            }
                            initialReport = builtReport
                            statsById = retainedStats
                            regroup()
                            phase = Phase.DONE
                            val summary = "Duplicate scan finished in ${logFolder(root.id)}: folders=$scannedFolders, files=$scannedFiles, " +
                                "identicalGroups=${report.identical.size}, versionGroups=${report.versions.size}, failedFolders=$failedFolders, stop=${scanStop ?: "none"}"
                            if (failedFolders > 0) PikoLog.w(TAG, summary) else PikoLog.i(TAG, summary)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                PikoLog.w(
                    TAG,
                    "Duplicate scan failed in ${logFolder(root.id)} (phase=$phase, scannedFolders=$scannedFolders, scannedFiles=$scannedFiles)",
                    e,
                )
                errorMessage = e.message ?: tr("未知错误", "Unknown error", "不明なエラー", "알 수 없는 오류", "未知錯誤")
                phase = Phase.FAILED
            }
        }
    }

    /** 提前结束扫描（含本地哈希计算阶段），已扫描的部分照常比对。 */
    fun stopScan() {
        hashStopRequested = true
        scanner?.stop()
    }

    /**
     * 本地挂载目录精确查重三级漏斗：
     * 1. 按文件大小分桶（大小唯一直接淘汰，零磁盘 I/O）；
     * 2. 同大小桶内计算本地 60 KB XunleiCid 快筛（不联网）；
     * 3. 仅对同大小且同 CID 的候选计算本地完整 GCID 确认字节一致。
     */
    private suspend fun enrichLocalHashes(items: List<ScannedFile>): List<ScannedFile> {
        if (items.size < 2) return items
        val bySize = HashMap<Long, MutableList<Int>>()
        for (i in 0 until items.size) {
            val file = items[i].file
            if (!file.isFolder && file.sizeBytes > 0L) {
                bySize.getOrPut(file.sizeBytes) { ArrayList(2) }.add(i)
            }
        }
        val sizeCandidates = ArrayList<Int>()
        for (indices in bySize.values) {
            if (indices.size >= 2) sizeCandidates.addAll(indices)
        }
        if (sizeCandidates.isEmpty()) return items

        val cidSem = Semaphore(4)
        val cidResults = coroutineScope {
            sizeCandidates.map { idx ->
                async {
                    if (hashStopRequested) return@async idx to null
                    cidSem.withPermit {
                        if (hashStopRequested) return@withPermit idx to null
                        val file = items[idx].file
                        idx to runSuspendCatching { driveRepo.localMounts.computeCid(file.id, file.sizeBytes) }.getOrNull()
                    }
                }
            }.awaitAll()
        }
        if (hashStopRequested) return items
        val bySizeAndCid = HashMap<Pair<Long, String>, MutableList<Int>>()
        for ((idx, cid) in cidResults) {
            if (!cid.isNullOrBlank()) {
                bySizeAndCid.getOrPut(items[idx].file.sizeBytes to cid) { ArrayList(2) }.add(idx)
            }
        }
        val gcidCandidates = ArrayList<Int>()
        for (indices in bySizeAndCid.values) {
            if (indices.size >= 2) gcidCandidates.addAll(indices)
        }
        if (gcidCandidates.isEmpty()) return items

        val gcidSem = Semaphore(2)
        val gcidByIndex = coroutineScope {
            gcidCandidates.map { idx ->
                async {
                    if (hashStopRequested) return@async idx to null
                    gcidSem.withPermit {
                        if (hashStopRequested) return@withPermit idx to null
                        val file = items[idx].file
                        idx to runSuspendCatching { driveRepo.localMounts.computeGcid(file.id, file.sizeBytes) }.getOrNull()
                    }
                }
            }.awaitAll()
        }.toMap()

        if (gcidByIndex.values.all { it.isNullOrBlank() }) return items
        val enriched = ArrayList<ScannedFile>(items.size)
        for (i in 0 until items.size) {
            val gcid = gcidByIndex[i]
            if (!gcid.isNullOrBlank()) {
                val item = items[i]
                enriched.add(item.copy(file = item.file.copy(hash = gcid)))
            } else {
                enriched.add(items[i])
            }
        }
        return enriched
    }

    private fun enrichScannedFiles(items: List<ScannedFile>): List<ScannedFile> {
        if (items.size < 2) return items
        // 先 O(N) 统计同内容桶计数：非视频且无同哈希候选的唯一文件绝不会进入任何重复组，直接跳过元数据批查
        val bucketCounts = HashMap<String, Int>(items.size)
        for (i in 0 until items.size) {
            val file = items[i].file
            if (file.hash.isNotBlank() && file.sizeBytes > 0L) {
                val key = "${file.hash.uppercase()}:${file.sizeBytes}"
                bucketCounts[key] = (bucketCounts[key] ?: 0) + 1
            }
        }
        val neededContentKeys = HashSet<dev.piko.shared.data.ContentKey>()
        val neededCreatedIds = ArrayList<String>()
        val candidateFlags = BooleanArray(items.size)
        for (i in 0 until items.size) {
            val file = items[i].file
            val hasIdenticalPeer = file.hash.isNotBlank() && file.sizeBytes > 0L &&
                (bucketCounts["${file.hash.uppercase()}:${file.sizeBytes}"] ?: 0) > 1
            val isCandidate = hasIdenticalPeer || file.isPlayableVideo()
            if (!isCandidate) continue
            candidateFlags[i] = true
            val params = file.params
            val missingWidth = (params["width"]?.toIntOrNull() ?: 0) <= 0
            val missingHeight = (params["height"]?.toIntOrNull() ?: 0) <= 0
            val missingDuration = (params["duration"]?.toDoubleOrNull() ?: 0.0) <= 0.0
            val missingCreated = params["piko_original_created_at"]?.toLongOrNull() == null
            if (missingWidth || missingHeight || missingDuration) {
                dev.piko.shared.data.ContentKey.of(file)?.let(neededContentKeys::add)
            }
            if (missingCreated && hasIdenticalPeer) {
                neededCreatedIds.add(file.id)
            }
        }
        if (neededContentKeys.isEmpty() && neededCreatedIds.isEmpty()) return items
        val contentByKey = if (neededContentKeys.isNotEmpty()) driveRepo.contentMetadataBatch(neededContentKeys) else emptyMap()
        val createdById = if (neededCreatedIds.isNotEmpty()) driveRepo.originalCreatedAtMillisBatch(neededCreatedIds) else emptyMap()
        if (contentByKey.isEmpty() && createdById.isEmpty()) return items

        val enriched = ArrayList<ScannedFile>(items.size)
        for (i in 0 until items.size) {
            val item = items[i]
            if (!candidateFlags[i]) {
                enriched.add(item)
                continue
            }
            val file = item.file
            val params = file.params
            val missingWidth = (params["width"]?.toIntOrNull() ?: 0) <= 0
            val missingHeight = (params["height"]?.toIntOrNull() ?: 0) <= 0
            val missingDuration = (params["duration"]?.toDoubleOrNull() ?: 0.0) <= 0.0
            val missingCreated = params["piko_original_created_at"]?.toLongOrNull() == null
            val meta = if (missingWidth || missingHeight || missingDuration) {
                dev.piko.shared.data.ContentKey.of(file)?.let(contentByKey::get)
            } else {
                null
            }
            val originalCreated = if (missingCreated) createdById[file.id] else null

            val needsWidth = missingWidth && (meta?.width ?: 0) > 0
            val needsHeight = missingHeight && (meta?.height ?: 0) > 0
            val needsDuration = missingDuration && (meta?.durationMillis ?: 0L) > 0L
            val needsCreated = missingCreated && originalCreated != null
            if (!needsWidth && !needsHeight && !needsDuration && !needsCreated) {
                enriched.add(item)
                continue
            }
            val nextParams = LinkedHashMap<String, String>(params.size + 4)
            nextParams.putAll(params)
            if (needsWidth) nextParams["width"] = meta!!.width.toString()
            if (needsHeight) nextParams["height"] = meta!!.height.toString()
            if (needsDuration) nextParams["duration"] = (meta!!.durationMillis!! / 1000L).toString()
            if (needsCreated) nextParams["piko_original_created_at"] = originalCreated.toString()
            enriched.add(item.copy(file = file.copy(params = nextParams)))
        }
        return enriched
    }

    private suspend fun updateGone(next: Set<String>) {
        if (next == gone) return
        gone = next
        // 扫描还没出结果时只记下，出结果那一刻一并扣掉
        if (phase == Phase.DONE) regroup()
    }

    private suspend fun regroup() {
        regroupLock.withLock {
            val base = initialReport
            val retainedStats = statsById
            val removed = if (!driveRepo.hasPendingOptimisticWrites || retainedStats.isEmpty()) {
                gone
            } else {
                val retainedList = retainedStats.values.toList()
                val visible = driveRepo.projectOptimisticFiles(retainedList)
                    .mapTo(HashSet(retainedList.size * 4 / 3 + 1)) { it.id }
                val acc = HashSet<String>(gone)
                for (id in retainedStats.keys) {
                    if (id !in visible) acc.add(id)
                }
                acc
            }
            if (groupedInitial === base && groupedRemoved == removed) return@withLock
            report = if (removed.isEmpty()) {
                base
            } else {
                withContext(Dispatchers.Default) {
                    filterDuplicateReport(base, removed)
                }
            }
            groupedInitial = base
            groupedRemoved = removed
        }
    }

    private companion object {
        const val TAG = "Duplicates"
    }
}
