@file:JvmMultifileClass
@file:JvmName("PikoDownloadCoordinatorKt")

package dev.piko.shared.download

import dev.piko.data.auth.DownloadConcurrencyDefaults
import dev.piko.data.auth.PikoUserPreferences
import dev.piko.download.DownloadStatus
import dev.piko.download.DownloadTask
import dev.piko.shared.data.LeasedFile
import dev.piko.shared.data.PikoClientProvider
import dev.piko.shared.data.isDriveFolderId
import dev.piko.shared.data.runSuspendCatching
import dev.piko.shared.i18n.tr
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFailure
import dev.piko.shared.log.logFile
import dev.piko.shared.log.logFolder
import dev.piko.shared.media.ORIGINAL_QUALITY
import dev.piko.shared.media.PikoMediaRepository
import dev.piko.shared.media.TRANSCODE_GONE_MESSAGE
import dev.piko.shared.media.cache.PersistentFileStore
import dev.piko.shared.media.cache.PikoFileCachePool
import dev.piko.shared.util.PikoLock
import dev.piko.shared.util.withPikoLock
import io.github.nihildigit.pikpak.BandwidthLimiter
import io.github.nihildigit.pikpak.PikPakException
import io.github.nihildigit.pikpak.StreamRole
import kotlin.jvm.JvmMultifileClass
import kotlin.jvm.JvmName
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class DownloadTaskExecutor(
    private val clientProvider: PikoClientProvider,
    private val preferences: PikoUserPreferences,
    private val scope: CoroutineScope,
    private val segmentDownloader: PikoSegmentDownloader?,
    private val mediaRepository: PikoMediaRepository?,
    private val fileCachePool: PikoFileCachePool,
    private val store: DownloadQueueStore,
) {
    private val jobs = MutableStateFlow<Map<String, Job>>(emptyMap())
    private val limiter = BandwidthLimiter()
    private val queueLock = Mutex()
    private val attemptLock = PikoLock()
    private var nextAttemptId = 0L
    private val activeAttempts = HashMap<String, Long>()
    private val partialPlaybackEpoch = MutableStateFlow(0L)
    private var lastGroup: String? = null
    @kotlin.concurrent.Volatile
    private var maxParallel: Int = DownloadConcurrencyDefaults.sanitize(preferences.currentSnapshot.maxConcurrentDownloads)
    @kotlin.concurrent.Volatile
    internal var beforeCancellationPublish: (suspend (taskId: String, attemptId: Long) -> Unit)? = null
    @kotlin.concurrent.Volatile
    internal var retryBackoffMillis: LongArray = DEFAULT_AUTO_RETRY_BACKOFF_MS

    private fun isAttemptCurrent(taskId: String, attemptId: Long): Boolean =
        withPikoLock(attemptLock) { activeAttempts[taskId] == attemptId }

    private fun updateTaskForAttempt(
        taskId: String,
        attemptId: Long,
        transform: (DownloadTask) -> DownloadTask,
    ): Boolean {
        var updated = false
        withPikoLock(attemptLock) {
            if (activeAttempts[taskId] != attemptId) return false
            store.updateTask(taskId) { current ->
                updated = true
                transform(current)
            }
        }
        return updated
    }

    fun isJobActive(taskId: String): Boolean = jobs.value[taskId]?.isActive == true

    fun notifyPartialPlaybackLookup(fileId: String): DownloadTask? =
        store.tasks.value.values.firstOrNull {
            it.fileId == fileId && store.belongsToCurrent(it) &&
                !it.isSegment && it.mediaId == null && it.status != DownloadStatus.COMPLETED && it.sparseCache
        }?.also { partialPlaybackEpoch.update { epoch -> epoch + 1L } }

    fun startBackgroundLoops() {
        launchProgressAndSpeedSampler()
        scope.launch {
            combine(preferences.snailModeFlow, clientProvider.currentClient) { mode, client -> mode to client }
                .collect { (mode, client) ->
                    limiter.bytesPerSecond = if (mode.enabled) mode.downloadKiBps * 1024L else null
                    client?.downloadLimiter?.bytesPerSecond = limiter.bytesPerSecond
                }
        }
        scope.launch {
            preferences.maxConcurrentDownloadsFlow
                .map(DownloadConcurrencyDefaults::sanitize)
                .distinctUntilChanged()
                .collect { limit ->
                    maxParallel = limit
                    rebalanceConcurrency(limit)
                }
        }
        scope.launch {
            try {
                store.restore()
            } finally {
                store.completeRestore()
            }
            store.resumeListings(::isJobActive, ::pumpQueue)
            runSuspendCatching { fileCachePool.prune() }
                .logFailure(DOWNLOAD_LOG_TAG, "Failed to prune orphan download caches on startup")
            store.persistOnStructuralChange()
        }
        scope.launch {
            clientProvider.currentClient.map { it?.account }.distinctUntilChanged().collect {
                store.awaitRestoreCompleted()
                val currentTasks = store.tasks.value.values
                val runningTasks = currentTasks.count { task -> isJobActive(task.taskId) && !store.belongsToCurrent(task) }
                val foreignBatches = currentTasks
                    .filter { (it.status == DownloadStatus.PENDING || it.status == DownloadStatus.DOWNLOADING) && !store.belongsToCurrent(it) }
                    .mapNotNull { it.batch?.id }
                    .distinct()
                val deferredSinglePending = currentTasks.count {
                    it.status == DownloadStatus.PENDING && it.batch == null && !store.belongsToCurrent(it)
                }
                val pausedListings = store.pauseForeignListings(listingLeftAccountMessage)
                if (runningTasks > 0 || foreignBatches.isNotEmpty() || pausedListings > 0 || deferredSinglePending > 0) {
                    PikoLog.i(
                        DOWNLOAD_LOG_TAG,
                        "Account switched: pausing running=$runningTasks, batches=${foreignBatches.size}, listings=$pausedListings, deferredSinglePending=$deferredSinglePending",
                    )
                }
                foreignBatches.forEach { pauseBatchInternal(it, log = false) }
                store.tasks.value.values.filter { task -> isJobActive(task.taskId) && !store.belongsToCurrent(task) }
                    .forEach { task -> pauseDownloadInternal(task.taskId, log = false) }
                store.resumeListings(::isJobActive, ::pumpQueue)
                resumeInterruptedTasks()
            }
        }
    }

    private fun launchProgressAndSpeedSampler() {
        scope.launch {
            val samples = mutableMapOf<String, ArrayDeque<Pair<TimeMark, Long>>>()
            var observedPlaybackEpoch = partialPlaybackEpoch.value
            while (true) {
                combine(store.tasks, partialPlaybackEpoch) { tasks, epoch ->
                    hasActiveWholeDownload(tasks) || epoch != observedPlaybackEpoch
                }.first { it }

                samples.clear()
                var previousTick = TimeSource.Monotonic.markNow()
                var logMark = previousTick
                for ((path, snapshot) in fileCachePool.progressSnapshot()) {
                    samples[path] = ArrayDeque<Pair<TimeMark, Long>>().apply {
                        addLast(previousTick to snapshot.deliveredBytes)
                    }
                }
                var playbackGraceTicks = if (partialPlaybackEpoch.value != observedPlaybackEpoch) {
                    observedPlaybackEpoch = partialPlaybackEpoch.value
                    PLAYBACK_WAKE_GRACE_TICKS
                } else {
                    0
                }

                while (true) {
                    delay(PROGRESS_INTERVAL_MS)
                    val latestEpoch = partialPlaybackEpoch.value
                    if (latestEpoch != observedPlaybackEpoch) {
                        observedPlaybackEpoch = latestEpoch
                        playbackGraceTicks = PLAYBACK_WAKE_GRACE_TICKS
                    } else if (playbackGraceTicks > 0) {
                        playbackGraceTicks--
                    }

                    val snapshots = fileCachePool.progressSnapshot()
                    val now = TimeSource.Monotonic.markNow()
                    val speeds = if (snapshots.isEmpty()) {
                        emptyMap()
                    } else {
                        snapshots.mapValues { (path, snapshot) ->
                            val window = samples.getOrPut(path) {
                                ArrayDeque<Pair<TimeMark, Long>>().apply { addLast(previousTick to 0L) }
                            }
                            window.addLast(now to snapshot.deliveredBytes)
                            while (window.size > 2 && window.first().first.elapsedNow().inWholeMilliseconds > SPEED_WINDOW_MS) {
                                window.removeFirst()
                            }
                            val (mark, bytes) = window.first()
                            (snapshot.deliveredBytes - bytes).coerceAtLeast(0) * 1000 / mark.elapsedNow().inWholeMilliseconds.coerceAtLeast(1)
                        }
                    }
                    samples.keys.retainAll(snapshots.keys)
                    previousTick = now

                    if (snapshots.isNotEmpty()) {
                        store.updateTasks { tasks ->
                            val primary = HashMap<String, String>()
                            for (task in tasks.values) {
                                if (task.status == DownloadStatus.DOWNLOADING && task.sparseCache && !task.isSegment) {
                                    val id = task.cacheIdentity
                                    val existing = primary[id]
                                    if (existing == null || task.taskId < existing) {
                                        primary[id] = task.taskId
                                    }
                                }
                            }
                            var changed: MutableList<Pair<String, DownloadTask>>? = null
                            for (task in tasks.values) {
                                if (!task.sparseCache || task.isSegment || task.status == DownloadStatus.COMPLETED) continue
                                val identity = task.cacheIdentity
                                val snapshot = snapshots[identity] ?: continue
                                val speed = if (primary[identity] == task.taskId) speeds[identity] ?: 0L else 0L
                                if (snapshot.heldBytes != task.downloadedBytes || speed != task.speedBytesPerSec) {
                                    if (changed == null) changed = ArrayList()
                                    changed.add(task.taskId to task.copy(downloadedBytes = snapshot.heldBytes, speedBytesPerSec = speed))
                                }
                            }
                            if (changed == null) tasks else tasks + changed
                        }
                    }

                    if (logMark.elapsedNow().inWholeMilliseconds >= LOG_INTERVAL_MS) {
                        val activeIdentities = store.tasks.value.values
                            .filter { it.status == DownloadStatus.DOWNLOADING && it.sparseCache && !it.isSegment }
                            .mapTo(HashSet()) { it.cacheIdentity }
                        if (activeIdentities.isNotEmpty()) {
                            val activeSpeed = activeIdentities.sumOf { speeds[it] ?: 0L }
                            PikoLog.d(
                                DOWNLOAD_LOG_TAG,
                                "Active downloads: speed=$activeSpeed B/s, activeCaches=${activeIdentities.size}, poolEntries=${snapshots.size}",
                            )
                        }
                        logMark = TimeSource.Monotonic.markNow()
                    }

                    val currentTasks = store.tasks.value
                    if (
                        !hasActiveWholeDownload(currentTasks) &&
                        !hasOpenTrackedCache(currentTasks, snapshots) &&
                        playbackGraceTicks == 0 &&
                        partialPlaybackEpoch.value == observedPlaybackEpoch
                    ) {
                        samples.clear()
                        break
                    }
                }
            }
        }
    }

    private fun hasActiveWholeDownload(tasks: Map<String, DownloadTask>): Boolean =
        tasks.values.any { it.status == DownloadStatus.DOWNLOADING && !it.isSegment }

    private fun hasOpenTrackedCache(
        tasks: Map<String, DownloadTask>,
        snapshots: Map<String, PikoFileCachePool.Snapshot>,
    ): Boolean = snapshots.isNotEmpty() && tasks.values.any {
        it.sparseCache && !it.isSegment && it.status != DownloadStatus.COMPLETED && it.cacheIdentity in snapshots
    }

    private fun resumeInterruptedTasks() {
        val client = clientProvider.currentClient.value ?: return
        client.downloadLimiter.bytesPerSecond = limiter.bytesPerSecond
        val resumedCount = store.resumeInterruptedForAccount(client.account)
        if (resumedCount > 0) {
            PikoLog.i(DOWNLOAD_LOG_TAG, "Resumed $resumedCount interrupted download tasks for active account")
        }
        pumpQueue()
    }

    /** 所有批次与单文件共用并发上限 [maxParallel]，各组轮流获得位置；已取消但仍在收尾的协程不占并发槽位。 */
    fun pumpQueue() {
        scope.launch {
            queueLock.withLock {
                val activeCount = jobs.value.values.count { it.isActive }
                var slots = (maxParallel - activeCount).coerceAtLeast(0)
                val pending = store.tasks.value.values.filter {
                    it.status == DownloadStatus.PENDING && store.belongsToCurrent(it) && !isJobActive(it.taskId)
                }.sortedWith(compareBy({ it.createdAtMs }, { it.fileName }))
                    .groupBy { it.batch?.id ?: "single" }.mapValues { it.value.toMutableList() }.toMutableMap()
                while (slots > 0 && pending.isNotEmpty()) {
                    val keys = pending.keys.toList()
                    val previous = keys.indexOf(lastGroup)
                    val key = keys[(previous + 1) % keys.size]
                    val next = pending.getValue(key).removeAt(0)
                    if (pending.getValue(key).isEmpty()) pending.remove(key)
                    lastGroup = key
                    var claimedTask: DownloadTask? = null
                    var claimedAttemptId = 0L
                    withPikoLock(attemptLock) {
                        store.updateTask(next.taskId) { current ->
                            if (current.status == DownloadStatus.PENDING && store.belongsToCurrent(current) && !isJobActive(next.taskId)) {
                                val nextId = ++nextAttemptId
                                activeAttempts[next.taskId] = nextId
                                claimedAttemptId = nextId
                                val updated = current.copy(status = DownloadStatus.DOWNLOADING)
                                claimedTask = updated
                                updated
                            } else {
                                current
                            }
                        }
                    }
                    val taskToRun = claimedTask
                    if (taskToRun != null) {
                        launchDownload(taskToRun, claimedAttemptId)
                        slots--
                    }
                }
            }
        }
    }

    private suspend fun rebalanceConcurrency(limit: Int) {
        val toRequeue = queueLock.withLock {
            val activeIds = jobs.value.filterValues { it.isActive }.keys
            val excess = activeIds.size - limit
            if (excess <= 0) return@withLock emptyList()
            val candidates = store.tasks.value.values
                .filter { it.taskId in activeIds && it.status == DownloadStatus.DOWNLOADING && !it.converting && !it.isSegment }
                .sortedByDescending { it.createdAtMs }
                .take(excess)
                .map { it.taskId }
            if (candidates.isNotEmpty()) {
                withPikoLock(attemptLock) {
                    for (id in candidates) {
                        activeAttempts[id] = ++nextAttemptId
                    }
                    store.updateTasks { tasks ->
                        tasks + candidates.mapNotNull { id ->
                            tasks[id]?.takeIf { it.status == DownloadStatus.DOWNLOADING }?.let {
                                id to it.copy(status = DownloadStatus.PENDING, speedBytesPerSec = 0L)
                            }
                        }
                    }
                }
            }
            candidates
        }
        if (toRequeue.isNotEmpty()) {
            toRequeue.forEach { jobs.value[it]?.cancel() }
        } else {
            pumpQueue()
        }
    }

    fun startDownload(taskId: String) {
        val shouldPump = withPikoLock(attemptLock) {
            val task = store.tasks.value[taskId] ?: return
            if (isJobActive(taskId)) return
            activeAttempts[taskId] = ++nextAttemptId
            if (!store.belongsToCurrent(task)) {
                store.updateTask(taskId) { it.copy(status = DownloadStatus.PAUSED, errorMessage = null) }
                false
            } else {
                store.updateTask(taskId) { it.copy(status = DownloadStatus.PENDING, errorMessage = null) }
                true
            }
        }
        if (shouldPump) pumpQueue()
    }

    fun pauseBatchInternal(batchId: String, log: Boolean) {
        val ids = store.batchTaskIds(batchId)
        val batch = ids.firstNotNullOfOrNull { store.tasks.value[it]?.batch }
        var pausedCount = 0
        var pausedJobs = emptyList<Job>()
        store.clearInterruptedTasks(ids.toSet())
        withPikoLock(attemptLock) {
            store.updateTasks { tasks ->
                pausedCount = 0
                tasks + ids.mapNotNull { id ->
                    tasks[id]?.takeIf { it.status == DownloadStatus.PENDING || it.status == DownloadStatus.DOWNLOADING }
                        ?.let {
                            pausedCount++
                            activeAttempts[id] = ++nextAttemptId
                            id to it.copy(
                                status = DownloadStatus.PAUSED,
                                speedBytesPerSec = 0L,
                                converting = false,
                                progressFraction = null,
                            )
                        }
                }
            }
            pausedJobs = ids.mapNotNull { jobs.value[it] }
        }
        pausedJobs.forEach { it.cancel() }
        if (log && pausedCount > 0) {
            PikoLog.i(DOWNLOAD_LOG_TAG, "Paused download batch: batch=$batchId, ${logFolder(batch?.sourceFolderId)}, paused=$pausedCount")
        }
        pumpQueue()
    }

    fun resumeBatch(batchId: String) {
        val ids = store.batchTaskIds(batchId)
        val batch = ids.firstNotNullOfOrNull { store.tasks.value[it]?.batch }
        var resumedCount = 0
        withPikoLock(attemptLock) {
            store.updateTasks { tasks ->
                resumedCount = 0
                tasks + ids.mapNotNull { id ->
                    tasks[id]?.takeIf { (it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.FAILED) && store.belongsToCurrent(it) }
                        ?.let {
                            resumedCount++
                            activeAttempts[id] = ++nextAttemptId
                            id to it.copy(status = DownloadStatus.PENDING, errorMessage = null)
                        }
                }
            }
        }
        if (resumedCount > 0) {
            PikoLog.i(DOWNLOAD_LOG_TAG, "Resumed download batch: batch=$batchId, ${logFolder(batch?.sourceFolderId)}, resumed=$resumedCount")
        }
        pumpQueue()
    }

    fun cancelBatch(batchId: String) {
        store.dismissListing(batchId)
        val tasks = store.tasks.value.values.filter { it.batch?.id == batchId }
        val batch = tasks.firstOrNull()?.batch ?: return
        val folder = batch.folderName
        PikoLog.i(
            DOWNLOAD_LOG_TAG,
            "Cancelling download batch: batch=$batchId, ${logFolder(batch.sourceFolderId)}, " +
                "tasks=${tasks.size}, completed=${tasks.count { it.status == DownloadStatus.COMPLETED }}, deleteLocal=true",
        )
        pauseBatchInternal(batchId, log = false)
        val removals = tasks.mapNotNull { cancelDownloadInternal(it.taskId, log = false) }
        scope.launch(Dispatchers.IO) {
            removals.joinAll()
            if (batch.isFolder) {
                runSuspendCatching { store.storageFor(batch).pruneEmptyFolders(folder) }
                    .logFailure(DOWNLOAD_LOG_TAG, "Failed to prune empty folders after cancelling batch=$batchId (${logFolder(batch.sourceFolderId)})")
            }
        }
    }

    fun pauseDownloadInternal(taskId: String, log: Boolean) {
        store.clearInterruptedTask(taskId)
        val current = store.tasks.value[taskId]
        if (log && current != null && (current.status == DownloadStatus.PENDING || current.status == DownloadStatus.DOWNLOADING)) {
            val progressDetail = when {
                current.isSegment -> "range=${current.startMs}..${current.endMs}ms, progress=${((current.progressFraction ?: 0f) * 100).toInt()}%"
                current.converting -> "stage=remux, progress=${((current.progressFraction ?: 0f) * 100).toInt()}%"
                else -> "bytes=${current.downloadedBytes}/${current.totalBytes}"
            }
            PikoLog.d(DOWNLOAD_LOG_TAG, "Paused download: task=${logDownloadTask(taskId)}, ${logFile(current.fileId, current.fileName)}, $progressDetail")
        }
        val pausedJob = withPikoLock(attemptLock) {
            store.updateTask(taskId) {
                if (it.status == DownloadStatus.PENDING || it.status == DownloadStatus.DOWNLOADING) {
                    activeAttempts[taskId] = ++nextAttemptId
                    it.copy(
                        status = DownloadStatus.PAUSED,
                        speedBytesPerSec = 0L,
                        converting = false,
                        progressFraction = null,
                    )
                } else {
                    it
                }
            }
            jobs.value[taskId]
        }
        pausedJob?.cancel()
        pumpQueue()
    }

    fun pauseAll() {
        store.clearAllInterruptedTasks()
        val ids = ArrayList<String>()
        val pausedJobs = withPikoLock(attemptLock) {
            store.updateTasks { tasks ->
                ids.clear()
                tasks + tasks.values.mapNotNull { task ->
                    if (task.status == DownloadStatus.PENDING || task.status == DownloadStatus.DOWNLOADING) {
                        ids += task.taskId
                        activeAttempts[task.taskId] = ++nextAttemptId
                        task.taskId to task.copy(
                            status = DownloadStatus.PAUSED,
                            speedBytesPerSec = 0L,
                            converting = false,
                            progressFraction = null,
                        )
                    } else {
                        null
                    }
                }
            }
            ids.mapNotNull { jobs.value[it] }
        }
        if (ids.isNotEmpty()) PikoLog.i(DOWNLOAD_LOG_TAG, "Paused all active downloads: count=${ids.size}")
        pausedJobs.forEach { it.cancel() }
        pumpQueue()
    }

    fun cancelDownloadInternal(taskId: String, log: Boolean): Job? {
        store.clearInterruptedTask(taskId)
        val job: Job?
        val task: DownloadTask?
        withPikoLock(attemptLock) {
            activeAttempts.remove(taskId)
            job = jobs.value[taskId]
            task = store.removeTask(taskId)
        }
        job?.cancel()
        if (task == null) {
            pumpQueue()
            return null
        }
        pumpQueue()
        if (log) {
            PikoLog.d(DOWNLOAD_LOG_TAG, "Cancelled download: task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}, status=${task.status}")
        }
        return scope.launch(Dispatchers.IO) {
            suspend fun discardCache() {
                runSuspendCatching { fileCachePool.discard(task.account, task.gcid, task.cacheSize, task.taskId, task.cacheMediaId) }
                    .logFailure(DOWNLOAD_LOG_TAG, "Failed to discard sparse cache for cancelled task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}")
            }
            if (task.sparseCache) {
                discardCache()
            }
            runSuspendCatching { job?.cancelAndJoin() }
                .logFailure(DOWNLOAD_LOG_TAG, "Error while awaiting cancelled download job: task=${logDownloadTask(taskId)}")
            runSuspendCatching { fileCachePool.discardByOwner(taskId) }
                .logFailure(DOWNLOAD_LOG_TAG, "Failed to release owner cache pins for cancelled task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}")
            if (task.sparseCache || !task.isSegment) {
                discardCache()
            }
            if (task.status == DownloadStatus.COMPLETED && task.destinationPath.isNotBlank()) {
                runSuspendCatching {
                    store.storageFor(task).delete(task.destinationPath)
                }.logFailure(DOWNLOAD_LOG_TAG, "Failed to delete local target for cancelled task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}")
            }
        }
    }

    private fun launchDownload(task: DownloadTask, attemptId: Long) {
        val taskId = task.taskId
        if (!store.belongsToCurrent(task)) {
            updateTaskForAttempt(taskId, attemptId) { it.copy(status = DownloadStatus.PAUSED, errorMessage = null) }
            return
        }
        if (task.isSegment) {
            PikoLog.d(DOWNLOAD_LOG_TAG, "Starting segment extraction: task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}, range=${task.startMs}..${task.endMs}ms")
        }
        if (task.isSegment) startSegment(task, attemptId) else launchTracked(taskId, attemptId) { runDownload(task, attemptId) }
    }

    private suspend fun runDownload(queued: DownloadTask, attemptId: Long) {
        var task = queued
        val taskId = task.taskId
        val client = clientProvider.currentClient.value ?: run {
            PikoLog.w(DOWNLOAD_LOG_TAG, "Download failed: not signed in (task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)})")
            updateTaskForAttempt(taskId, attemptId) {
                it.copy(status = DownloadStatus.FAILED, errorMessage = tr("未登录", "Not signed in", "ログインしていません", "로그인하지 않았습니다", "尚未登入"))
            }
            return
        }
        val started = TimeSource.Monotonic.markNow()
        var consecutiveNoProgressRetries = 0
        var totalAutoRetries = 0
        while (true) {
            var lease: PikoFileCachePool.Lease? = null
            var heldBeforeAttempt = task.downloadedBytes
            var retryDelayMs: Long? = null
            try {
                if (task.qualityCap > 0 || task.quality != null) task = chooseQuality(task, attemptId)
                val isLeased = task.leasedSource || LeasedFile.isLeased(task.fileId)
                val leaseParentId = if (isLeased) {
                    runSuspendCatching { mediaRepository?.leaseFolder?.invoke(client) }
                        .logFailure(DOWNLOAD_LOG_TAG, "Failed to resolve lease folder for task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}")
                        .getOrNull()
                        ?: task.parentId.takeIf { isDriveFolderId(it) }.orEmpty()
                } else {
                    task.parentId
                }
                lease = fileCachePool.acquire(
                    client = client,
                    fileId = task.fileId,
                    gcid = task.gcid,
                    size = if (task.mediaId != null) task.fullFileSize else task.totalBytes,
                    name = task.fileName,
                    parentId = leaseParentId,
                    leased = isLeased,
                    retained = true,
                    owner = taskId,
                    mediaId = task.mediaId,
                    streamSize = task.totalBytes,
                )
                val entry = lease.entry
                val importLegacyPrefix = !task.sparseCache && task.mediaId == null && task.downloadedBytes > 0L
                task = task.copy(
                    account = client.account,
                    sparseCache = true,
                    downloadedBytes = entry.store.heldBytes.value,
                    status = DownloadStatus.DOWNLOADING,
                    errorMessage = null,
                )
                if (!updateTaskForAttempt(taskId, attemptId) {
                        it.copy(
                            account = client.account,
                            sparseCache = true,
                            downloadedBytes = entry.store.heldBytes.value,
                            status = DownloadStatus.DOWNLOADING,
                            errorMessage = null,
                        )
                    }
                ) {
                    throw CancellationException("Download attempt superseded")
                }
                val taskStorage = store.storageFor(task)
                if (importLegacyPrefix) {
                    val legacyPath = taskStorage.locate(task.fileName)?.takeUnless { it.startsWith("content:") }
                        ?: if (taskStorage.existingLength(task.fileName) > 0L) taskStorage.downloadTarget(task.fileName) else null
                    if (legacyPath != null) entry.store.importPrefix(legacyPath)
                }
                val heldAtStart = entry.store.heldBytes.value
                heldBeforeAttempt = heldAtStart
                val logEach = task.batch == null || task.totalBytes >= BATCH_LOG_MIN_BYTES
                if (logEach && totalAutoRetries == 0) {
                    PikoLog.d(
                        DOWNLOAD_LOG_TAG,
                        "Download started: task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}, held=$heldAtStart/${task.totalBytes} B" +
                            (if (isLeased) ", leased=true" else "") +
                            (limiter.bytesPerSecond?.let { ", limit=${it / 1024} KiB/s" } ?: ""),
                    )
                }
                coroutineScope {
                    val networkStarted = TimeSource.Monotonic.markNow()
                    val missingAll = entry.store.missing(entry.handle.contentKey, downloadOrder(task.totalBytes))
                    val download = entry.cache.download(missingAll, StreamRole.BACKGROUND)
                    val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
                        if (it != null) download.cancel()
                    }
                    try {
                        download.await()
                    } finally {
                        cancelHandle?.dispose()
                        download.cancel()
                    }
                    val networkMs = networkStarted.elapsedNow().inWholeMilliseconds
                    check(entry.store.heldBytes.value == task.totalBytes) {
                        "Sparse cache still has missing blocks (${entry.store.heldBytes.value}/${task.totalBytes} B)"
                    }
                    val exportStarted = TimeSource.Monotonic.markNow()
                    entry.store.flush()
                    val target = taskStorage.downloadTarget(task.fileName)
                    if (task.mediaId == null) entry.store.exportTo(target) else convertTranscode(task, entry.store, target, attemptId)
                    val destination = taskStorage.commit(task.fileName, target)
                    val exportMs = exportStarted.elapsedNow().inWholeMilliseconds
                    val savedBytes = if (task.mediaId == null) task.totalBytes else taskStorage.existingLength(task.fileName)
                    currentCoroutineContext().ensureActive()
                    val completedPublished = updateTaskForAttempt(taskId, attemptId) {
                        it.copy(
                            status = DownloadStatus.COMPLETED,
                            totalBytes = savedBytes,
                            downloadedBytes = savedBytes,
                            speedBytesPerSec = 0L,
                            destinationPath = destination,
                            sparseCache = false,
                            converting = false,
                            progressFraction = null,
                        )
                    }
                    if (!completedPublished) {
                        throw CancellationException("Download attempt superseded")
                    }
                    withContext(NonCancellable) {
                        fileCachePool.complete(lease, taskId)
                    }
                    val totalMs = started.elapsedNow().inWholeMilliseconds
                    val fetchedBytes = (task.totalBytes - heldAtStart).coerceAtLeast(0L)
                    val netRateSummary = if (fetchedBytes > 0L) "${fetchedBytes * 1000L / networkMs.coerceAtLeast(1L) / 1024L} KiB/s" else "cached"
                    if (logEach) {
                        PikoLog.i(
                            DOWNLOAD_LOG_TAG,
                            "Download completed: task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}, " +
                                "streamBytes=${task.totalBytes}, fetchedBytes=$fetchedBytes, networkMs=$networkMs ($netRateSummary), " +
                                "exportMs=$exportMs, totalMs=$totalMs" +
                                (if (totalAutoRetries > 0) ", autoRetries=$totalAutoRetries" else "") +
                                (task.quality?.let { ", remuxedQuality=$it, savedBytes=$savedBytes" } ?: ""),
                        )
                    }
                    task.batch?.let { batch ->
                        val members = store.tasks.value.values.filter { it.batch?.id == batch.id }
                        if (members.all { it.status == DownloadStatus.COMPLETED }) {
                            PikoLog.i(
                                DOWNLOAD_LOG_TAG,
                                "Download batch completed: batch=${batch.id}, ${logFolder(batch.sourceFolderId)}, " +
                                    "files=${members.size}, totalBytes=${members.sumOf { it.totalBytes }}",
                            )
                        }
                    }
                }
                return
            } catch (e: CancellationException) {
                beforeCancellationPublish?.let { hook ->
                    withContext(NonCancellable) { hook(taskId, attemptId) }
                }
                val held = lease?.entry?.store?.heldBytes?.value
                val updatedByAttempt = updateTaskForAttempt(taskId, attemptId) {
                    it.copy(
                        status = if (it.status == DownloadStatus.PENDING) it.status else DownloadStatus.PAUSED,
                        downloadedBytes = held ?: it.downloadedBytes,
                        speedBytesPerSec = 0L,
                        converting = false,
                        progressFraction = null,
                    )
                }
                if (!updatedByAttempt && held != null) {
                    withPikoLock(attemptLock) {
                        store.updateTask(taskId) {
                            if (it.status == DownloadStatus.PAUSED && held > it.downloadedBytes) {
                                it.copy(downloadedBytes = held)
                            } else {
                                it
                            }
                        }
                    }
                }
                throw e
            } catch (e: Throwable) {
                if (isAttemptCurrent(taskId, attemptId)) {
                    val stillCurrent = store.tasks.value[taskId]?.let(store::belongsToCurrent) ?: store.belongsToCurrent(task)
                    if (!stillCurrent) {
                        PikoLog.i(
                            DOWNLOAD_LOG_TAG,
                            "Download paused after account switch: task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}, " +
                                "held=${lease?.entry?.store?.heldBytes?.value ?: task.downloadedBytes}/${task.totalBytes} B (${e::class.simpleName})",
                        )
                        updateTaskForAttempt(taskId, attemptId) {
                            it.copy(
                                status = DownloadStatus.PAUSED,
                                speedBytesPerSec = 0L,
                                downloadedBytes = lease?.entry?.store?.heldBytes?.value ?: it.downloadedBytes,
                                errorMessage = null,
                                converting = false,
                                progressFraction = null,
                            )
                        }
                    } else {
                        val converting = store.tasks.value[taskId]?.converting == true
                        val heldNow = lease?.entry?.store?.heldBytes?.value ?: task.downloadedBytes
                        val progressedBytes = (heldNow - heldBeforeAttempt).coerceAtLeast(0L)
                        val schedule = retryBackoffMillis
                        val nextConsecutive = if (progressedBytes > 0L) 1 else consecutiveNoProgressRetries + 1
                        val canAutoRetry = !converting &&
                            totalAutoRetries < MAX_TOTAL_AUTO_RETRIES &&
                            nextConsecutive <= schedule.size &&
                            isRetryableDownloadTransferError(e)
                        if (canAutoRetry) {
                            consecutiveNoProgressRetries = nextConsecutive
                            totalAutoRetries++
                            val delayMs = schedule[(nextConsecutive - 1).coerceIn(0, schedule.lastIndex)]
                            retryDelayMs = delayMs
                            task = task.copy(downloadedBytes = heldNow)
                            PikoLog.w(
                                DOWNLOAD_LOG_TAG,
                                "Download transient failure; retrying in ${delayMs}ms " +
                                    "(attempt=$nextConsecutive/${schedule.size}, totalRetries=$totalAutoRetries/$MAX_TOTAL_AUTO_RETRIES, " +
                                    "progressed=$progressedBytes B): task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}, " +
                                    "held=$heldNow/${task.totalBytes} B (${e::class.simpleName}: ${e.message})",
                            )
                            updateTaskForAttempt(taskId, attemptId) {
                                it.copy(
                                    status = DownloadStatus.DOWNLOADING,
                                    speedBytesPerSec = 0L,
                                    downloadedBytes = heldNow,
                                    errorMessage = null,
                                    converting = false,
                                    progressFraction = null,
                                )
                            }
                        } else {
                            PikoLog.w(
                                DOWNLOAD_LOG_TAG,
                                "Download failed: task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}, " +
                                    "held=${lease?.entry?.store?.heldBytes?.value ?: "?"}/${task.totalBytes} B, " +
                                    "elapsedMs=${started.elapsedNow().inWholeMilliseconds}" +
                                    (if (totalAutoRetries > 0) ", autoRetries=$totalAutoRetries" else "") +
                                    (if (lease == null) ", stage=before_cache_lease" else if (converting) ", stage=remux" else ", stage=transfer"),
                                e,
                            )
                            updateTaskForAttempt(taskId, attemptId) {
                                it.copy(
                                    status = DownloadStatus.FAILED,
                                    speedBytesPerSec = 0L,
                                    downloadedBytes = lease?.entry?.store?.heldBytes?.value ?: it.downloadedBytes,
                                    errorMessage = e.message,
                                    converting = false,
                                    progressFraction = null,
                                )
                            }
                        }
                    }
                }
            } finally {
                val currentLease = lease
                if (currentLease != null) {
                    val shouldPersistProgress = store.tasks.value[taskId] != null && currentLease.entry.retained
                    currentLease.release()
                    if (shouldPersistProgress && currentLease.entry.retained) {
                        withContext(NonCancellable) {
                            runCatching { currentLease.entry.store.flush() }
                                .logFailure(DOWNLOAD_LOG_TAG, "Failed to flush sparse cache bitmap on exit: task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}")
                        }
                    }
                }
            }
            val waitMs = retryDelayMs ?: return
            try {
                if (waitMs > 0L) delay(waitMs)
                currentCoroutineContext().ensureActive()
            } catch (e: CancellationException) {
                updateTaskForAttempt(taskId, attemptId) {
                    it.copy(
                        status = if (it.status == DownloadStatus.PENDING) it.status else DownloadStatus.PAUSED,
                        speedBytesPerSec = 0L,
                        converting = false,
                        progressFraction = null,
                    )
                }
                throw e
            }
            if (!isAttemptCurrent(taskId, attemptId)) return
        }
    }

    private suspend fun chooseQuality(task: DownloadTask, attemptId: Long): DownloadTask {
        val repo = mediaRepository
        if (repo == null) {
            if (task.quality != null && (task.mediaId == null || task.totalBytes <= 0L)) error(TRANSCODE_GONE_MESSAGE)
            val fallback = task.copy(qualityCap = 0)
            if (task.qualityCap != 0) updateTaskForAttempt(task.taskId, attemptId) { it.copy(qualityCap = 0) }
            PikoLog.d(DOWNLOAD_LOG_TAG, "Media repository unavailable; using existing target for task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, task.fileName)}")
            return fallback
        }
        val variant = repo.downloadVariant(task.fileId, task.quality, task.qualityCap).getOrThrow()
        var reVerifiedSameTarget = false
        val chosen = when {
            variant != null && variant.sizeBytes != null && variant.sizeBytes > 0 -> {
                reVerifiedSameTarget = task.quality != null && task.mediaId == variant.mediaId && task.totalBytes == variant.sizeBytes
                val name = if (task.quality == null) store.renamedForQuality(task, variant.name ?: ORIGINAL_QUALITY) else task.fileName
                task.copy(
                    qualityCap = 0,
                    quality = variant.name,
                    mediaId = variant.mediaId,
                    totalBytes = variant.sizeBytes,
                    downloadedBytes = if (reVerifiedSameTarget) task.downloadedBytes else 0L,
                    endMs = variant.durationMs,
                    fileName = name,
                    destinationPath = name,
                )
            }
            task.quality != null -> error(TRANSCODE_GONE_MESSAGE)
            else -> task.copy(qualityCap = 0)
        }
        val detail = "task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, chosen.fileName)}, " +
            "quality=${chosen.quality ?: "original"}${if (task.qualityCap > 0) " (cap=${task.qualityCap}p)" else ""}, streamBytes=${chosen.totalBytes}"
        if (reVerifiedSameTarget) {
            PikoLog.d(DOWNLOAD_LOG_TAG, "Verified transcode target: $detail")
        } else {
            PikoLog.i(DOWNLOAD_LOG_TAG, "Selected download quality: $detail")
        }
        updateTaskForAttempt(task.taskId, attemptId) {
            it.copy(
                qualityCap = chosen.qualityCap,
                quality = chosen.quality,
                mediaId = chosen.mediaId,
                totalBytes = chosen.totalBytes,
                downloadedBytes = chosen.downloadedBytes,
                endMs = chosen.endMs,
                fileName = chosen.fileName,
                destinationPath = chosen.destinationPath,
            )
        }
        return chosen
    }

    private suspend fun chooseSegmentQuality(task: DownloadTask, attemptId: Long): DownloadTask {
        val repo = mediaRepository
        if (repo == null) {
            if (task.quality != null && task.mediaId == null) error(TRANSCODE_GONE_MESSAGE)
            val fallback = task.copy(qualityCap = 0)
            if (task.qualityCap != 0) updateTaskForAttempt(task.taskId, attemptId) { it.copy(qualityCap = 0) }
            return fallback
        }
        val variant = repo.downloadVariant(task.fileId, task.quality, task.qualityCap).getOrThrow()
        if (variant == null && task.quality != null) error(TRANSCODE_GONE_MESSAGE)
        PikoLog.i(
            DOWNLOAD_LOG_TAG,
            "Selected segment quality: task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, task.fileName)}, " +
                "quality=${variant?.name ?: "original"}${if (task.qualityCap > 0) " (cap=${task.qualityCap}p)" else ""}",
        )
        updateTaskForAttempt(task.taskId, attemptId) { it.copy(qualityCap = 0, quality = variant?.name, mediaId = variant?.mediaId) }
        return task.copy(qualityCap = 0, quality = variant?.name, mediaId = variant?.mediaId)
    }

    private suspend fun convertTranscode(task: DownloadTask, fileStore: PersistentFileStore, target: String, attemptId: Long) {
        val converter = segmentDownloader ?: error(
            tr(
                "当前平台不支持转封装",
                "Remuxing is not supported on this platform",
                "このプラットフォームでは再多重化に対応していません",
                "이 플랫폼에서는 리먹싱을 지원하지 않습니다",
                "目前平台不支援轉封裝",
            ),
        )
        updateTaskForAttempt(task.taskId, attemptId) { it.copy(converting = true, progressFraction = 0f, speedBytesPerSec = 0L) }
        val started = TimeSource.Monotonic.markNow()
        val logicalOpen = fileStore.logicalSourceFactory()?.let { open -> suspend { open() } }
        converter.remux(
            PikoRemuxRequest(
                sourcePath = fileStore.path,
                destinationPath = target,
                durationMillis = task.endMs,
                openRandomAccess = logicalOpen,
            ),
        ) { fraction ->
            updateTaskForAttempt(task.taskId, attemptId) { it.copy(progressFraction = fraction) }
        }.getOrThrow()
        PikoLog.d(DOWNLOAD_LOG_TAG, "Remuxed transcode stream to MP4: task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, task.fileName)}, elapsedMs=${started.elapsedNow().inWholeMilliseconds}")
    }

    private fun downloadOrder(size: Long): List<LongRange> =
        if (size > 0L) listOf(0L until size) else emptyList()

    private fun startSegment(task: DownloadTask, attemptId: Long) {
        val extractor = segmentDownloader ?: run {
            PikoLog.w(DOWNLOAD_LOG_TAG, "Segment extraction failed: platform extractor unavailable (task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, task.fileName)})")
            updateTaskForAttempt(task.taskId, attemptId) {
                it.copy(
                    status = DownloadStatus.FAILED,
                    errorMessage = tr(
                        "当前平台不支持片段截取",
                        "Clip extraction is not supported on this platform",
                        "このプラットフォームでは区間切り出しに対応していません",
                        "이 플랫폼에서는 구간 추출을 지원하지 않습니다",
                        "目前平台不支援片段擷取",
                    ),
                )
            }
            return
        }
        launchTracked(task.taskId, attemptId) {
            val repo = mediaRepository
            if (!updateTaskForAttempt(task.taskId, attemptId) {
                    it.copy(status = DownloadStatus.DOWNLOADING, progressFraction = 0f, errorMessage = null)
                }
            ) {
                return@launchTracked
            }
            val chosen = try {
                if (task.qualityCap > 0 || task.quality != null) chooseSegmentQuality(task, attemptId) else task
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                PikoLog.w(DOWNLOAD_LOG_TAG, "Failed to select segment quality: task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, task.fileName)}", e)
                updateTaskForAttempt(task.taskId, attemptId) { it.copy(status = DownloadStatus.FAILED, errorMessage = e.message) }
                return@launchTracked
            }
            updateTaskForAttempt(task.taskId, attemptId) { it.copy(sparseCache = it.sparseCache || repo != null) }
            var cacheSize = chosen.fullFileSize
            val started = TimeSource.Monotonic.markNow()
            extractor.extract(
                PikoSegmentRequest(
                    sourceUrl = task.streamUrl.orEmpty(),
                    destinationPath = task.destinationPath,
                    fileName = task.fileName,
                    startMillis = task.startMs,
                    endMillis = task.endMs,
                    openRandomAccess = repo?.let {
                        {
                            it.openRandomAccess(task.fileId, retainedBy = task.taskId, mediaId = chosen.mediaId).getOrThrow().also { source ->
                                if (chosen.mediaId != null && source.size != cacheSize) {
                                    cacheSize = source.size
                                    updateTaskForAttempt(task.taskId, attemptId) { current -> current.copy(fullFileSize = source.size) }
                                }
                            }
                        }
                    },
                ),
            ) { fraction ->
                updateTaskForAttempt(task.taskId, attemptId) { it.copy(progressFraction = fraction) }
            }.onSuccess { path ->
                val size = runSuspendCatching { store.storageFor(task).existingLength(task.fileName) }
                    .logFailure(DOWNLOAD_LOG_TAG, "Failed to read extracted segment size: task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, task.fileName)}")
                    .getOrDefault(0L)
                currentCoroutineContext().ensureActive()
                val published = updateTaskForAttempt(task.taskId, attemptId) {
                    it.copy(
                        status = DownloadStatus.COMPLETED,
                        destinationPath = path,
                        progressFraction = 1f,
                        totalBytes = size,
                        downloadedBytes = size,
                        sparseCache = false,
                    )
                }
                if (published) {
                    PikoLog.i(
                        DOWNLOAD_LOG_TAG,
                        "Segment extraction completed: task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, task.fileName)}, " +
                            "range=${task.startMs}..${task.endMs}ms, quality=${chosen.quality ?: "original"}, savedBytes=$size, elapsedMs=${started.elapsedNow().inWholeMilliseconds}",
                    )
                    if (repo != null) {
                        withContext(NonCancellable) {
                            fileCachePool.discard(task.account, task.gcid, cacheSize, task.taskId, chosen.mediaId)
                            fileCachePool.discardByOwner(task.taskId)
                        }
                    }
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                if (isAttemptCurrent(task.taskId, attemptId)) {
                    PikoLog.w(
                        DOWNLOAD_LOG_TAG,
                        "Segment extraction failed: task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, task.fileName)}, " +
                            "range=${task.startMs}..${task.endMs}ms, elapsedMs=${started.elapsedNow().inWholeMilliseconds}",
                        error,
                    )
                    updateTaskForAttempt(task.taskId, attemptId) { it.copy(status = DownloadStatus.FAILED, errorMessage = error.message) }
                }
            }
        }
    }

    private fun launchTracked(taskId: String, attemptId: Long, block: suspend () -> Unit) {
        var previous: Job? = null
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val self = currentCoroutineContext()[Job]
            try {
                previous?.join()
                if (!isAttemptCurrent(taskId, attemptId)) return@launch
                if (store.tasks.value[taskId]?.status != DownloadStatus.DOWNLOADING) return@launch
                block()
            } finally {
                jobs.update { current -> if (current[taskId] === self) current - taskId else current }
                pumpQueue()
            }
        }
        val registered = withPikoLock(attemptLock) {
            if (activeAttempts[taskId] != attemptId) {
                false
            } else {
                var ok = false
                jobs.update { current ->
                    val existing = current[taskId]
                    if (existing?.isActive == true) {
                        ok = false
                        current
                    } else {
                        ok = true
                        previous = existing
                        current + (taskId to job)
                    }
                }
                ok
            }
        }
        if (registered) job.start() else job.cancel()
    }

    companion object {
        private val listingLeftAccountMessage: String
            get() = tr("切换账号时中断", "Interrupted by account switch", "アカウント切り替えにより中断されました", "계정 전환으로 중단됨", "切換帳號時中斷")
        private const val PROGRESS_INTERVAL_MS = 500L
        private const val PLAYBACK_WAKE_GRACE_TICKS = 10
        private const val LOG_INTERVAL_MS = 10_000L
        private const val SPEED_WINDOW_MS = 3_000L
        private const val BATCH_PARALLEL = 3
        private const val BATCH_LOG_MIN_BYTES = 64L * 1024 * 1024
        internal val DEFAULT_AUTO_RETRY_BACKOFF_MS = longArrayOf(3_000L, 8_000L, 20_000L)
        internal const val MAX_TOTAL_AUTO_RETRIES = 12
    }
}

/**
 * 判断下载传输阶段捕获的异常是否属于可恢复的瞬态网络/流截断错误，用于决定是否触发自动退避重试。
 * 磁盘空间不足、本地文件权限拒绝、4xx 永久资源/权限错误及转码源失效等一律直接失败不重试。
 */
internal fun isRetryableDownloadTransferError(error: Throwable): Boolean {
    var cursor: Throwable? = error
    var depth = 0
    var hasRetryableSignal = false
    while (cursor != null && depth < 12) {
        if (cursor is CancellationException) return false
        if (cursor is PikPakException) {
            val status = cursor.httpStatus
            if (status != null) {
                when {
                    status == 408 || status == 429 || status >= 500 -> hasRetryableSignal = true
                    status in 400..499 -> return false
                }
            } else if (cursor.errorCode == -1) {
                // SDK 传输层包装（download failed at offset / stream failed at offset / RangeReader: no host answered）
                hasRetryableSignal = true
            }
        }
        val className = cursor::class.simpleName.orEmpty().lowercase()
        val message = cursor.message.orEmpty().lowercase()
        if (
            "accessdenied" in className ||
            "readonlyfilesystem" in className ||
            "filenotfound" in className ||
            "nosuchfile" in className ||
            "no space left" in message ||
            "enospc" in message ||
            "not enough space" in message ||
            "disk full" in message ||
            "permission denied" in message ||
            message.contains(TRANSCODE_GONE_MESSAGE.lowercase())
        ) {
            return false
        }
        if (
            "protocolexception" in className ||
            "closedbytechannel" in className ||
            "closedreadchannel" in className ||
            "eofexception" in className ||
            "timeout" in className ||
            "socketexception" in className ||
            "connectexception" in className ||
            "unknownhost" in className ||
            "unresolvedaddress" in className ||
            "sslexception" in className ||
            "ioexception" in className ||
            "unexpected end of stream" in message ||
            "connection reset" in message ||
            "broken pipe" in message ||
            "stream failed at offset" in message ||
            "download failed at offset" in message ||
            "no host answered" in message
        ) {
            hasRetryableSignal = true
        }
        cursor = cursor.cause
        depth++
    }
    return hasRetryableSignal
}
