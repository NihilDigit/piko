package dev.piko.shared.state

import dev.piko.download.DownloadBatch
import dev.piko.download.DownloadStatus
import dev.piko.download.DownloadTask
import dev.piko.shared.data.ArchivePasswordVault
import dev.piko.shared.data.InstantMagnetRepository
import dev.piko.shared.data.OfflinePackTracker
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.TaskRepository
import dev.piko.shared.download.DownloadFolderSource
import dev.piko.shared.download.DownloadService
import dev.piko.shared.download.FolderListing
import dev.piko.shared.media.DownloadQuality
import dev.piko.shared.media.cache.PikoFileCachePool
import dev.piko.shared.smoke.FakePikPakServer
import dev.piko.shared.smoke.MemoryPreferences
import dev.piko.shared.smoke.MemorySessionStore
import dev.piko.shared.smoke.awaitUntil
import dev.piko.shared.smoke.smoke
import dev.piko.shared.upload.PikoUploadCoordinator
import dev.piko.shared.upload.PikoUploadSources
import dev.piko.shared.upload.UploadFolder
import dev.piko.shared.upload.UploadSelection
import dev.piko.shared.upload.UploadSourceInfo
import dev.piko.shared.upload.UploadStatus
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.InMemorySessionStore
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.RateLimiter
import io.github.nihildigit.pikpak.ResolvedFile
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.http.HttpMethod
import io.ktor.http.encodedPath
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.io.Buffer
import kotlinx.io.RawSource

class TransfersStateBatchPauseTest {
    private class RecordingDownloadService(
        scope: CoroutineScope,
        cacheDir: File,
        initialTasks: Map<String, DownloadTask>,
    ) : DownloadService {
        private val _tasks = MutableStateFlow(initialTasks)
        override val tasks: StateFlow<Map<String, DownloadTask>> = _tasks
        override val listings: StateFlow<Map<String, FolderListing>> = MutableStateFlow(emptyMap())
        override val fileCachePool: PikoFileCachePool = PikoFileCachePool(scope) { key ->
            cacheDir.resolve("$key.cache").absolutePath
        }

        val pauseAllCalls = AtomicInteger(0)
        val pauseDownloadCalls = AtomicInteger(0)
        val pauseBatchCalls = AtomicInteger(0)

        override fun bindDefaultFolderSource(source: DownloadFolderSource) = Unit
        override suspend fun flushPersistence() = Unit
        override suspend fun findCompletedLocalPath(file: FileStat): String? = null
        override fun enqueue(file: FileStat, targetDirectory: String?) = Unit
        override fun enqueueFiles(files: List<FileStat>, maxHeight: Int?, targetDirectory: String?) = Unit
        override fun enqueueQuality(file: FileStat, quality: DownloadQuality, targetDirectory: String?) = Unit
        override fun enqueueResolved(files: List<ResolvedFile>, parentId: String, targetDirectory: String?) = Unit
        override fun enqueueFolders(
            folders: List<FileStat>,
            source: DownloadFolderSource,
            maxHeight: Int?,
            targetDirectory: String?,
        ): Int = 0

        override fun retryListing(batchId: String) = Unit
        override fun confirmListing(batchId: String) = Unit
        override fun dismissListing(batchId: String) = Unit

        override fun pauseBatch(batchId: String) {
            pauseBatchCalls.incrementAndGet()
        }

        override fun resumeBatch(batchId: String) = Unit
        val cancelledBatches = mutableListOf<String>()
        val deletedFiles = mutableListOf<String>()

        fun complete(id: String) {
            _tasks.update { it + (id to it.getValue(id).copy(status = DownloadStatus.COMPLETED)) }
        }

        override fun cancelBatch(batchId: String) {
            cancelledBatches += batchId
        }
        override suspend fun batchFolderPath(batch: DownloadBatch): String? = null
        override fun startDownload(taskId: String) = Unit
        override fun enqueueSegment(
            file: FileStat,
            startMillis: Long,
            endMillis: Long,
            timeRangeLabel: String,
            sourceUrl: String,
            quality: DownloadQuality?,
            targetDirectory: String?,
        ) = Unit

        override fun enqueueSegment(
            file: FileStat,
            startMs: Long,
            endMs: Long,
            timeRangeLabel: String,
            streamUrl: String?,
            startByte: Long,
            lengthBytes: Long,
            quality: DownloadQuality?,
            targetDirectory: String?,
        ) = Unit

        override fun pauseDownload(taskId: String) {
            pauseDownloadCalls.incrementAndGet()
        }

        override fun pauseAll() {
            pauseAllCalls.incrementAndGet()
            _tasks.update { current ->
                current.mapValues { (_, task) ->
                    if (task.status == DownloadStatus.DOWNLOADING || task.status == DownloadStatus.PENDING) {
                        task.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L)
                    } else {
                        task
                    }
                }
            }
        }

        override fun cancelDownload(taskId: String): Job? = null
        override fun deleteCompleted(task: DownloadTask): Job? {
            deletedFiles += task.taskId
            return null
        }
    }

    private object StubUploadSources : PikoUploadSources {
        override fun describe(uri: String): UploadSourceInfo = UploadSourceInfo("$uri.bin", 0, 1)
        override fun readAt(uri: String, offset: Long, length: Int) = ByteArray(length)
        override fun open(uri: String, offset: Long): RawSource = Buffer()
        override fun listFolder(uri: String): UploadFolder? = null
    }

    @Test
    fun `pauseAll delegates to batch pause on download and upload coordinators instead of per-item pause`() = smoke { scope ->
        val cacheDir = Files.createTempDirectory("piko-transfers-batch-pause").toFile()
        val server = FakePikPakServer()
        val http = server.httpClient()
        val uploadRelease = CompletableDeferred<Unit>()
        http.plugin(HttpSend).intercept { request ->
            if (request.method == HttpMethod.Post && request.url.encodedPath.endsWith("/drive/v1/files")) {
                uploadRelease.await()
            }
            execute(request)
        }
        val account = "batch@piko.dev"
        val client = PikPakClient(
            account = account,
            password = "pw",
            sessionStore = InMemorySessionStore(),
            httpClient = http,
            rateLimiter = RateLimiter(capacity = 1000, refillPerSecond = 1000.0),
        )
        val provider = server.provider(client)
        val prefs = MemoryPreferences()
        val driveRepo = PikoDriveRepository(provider, prefs)
        val instantRepo = InstantMagnetRepository(provider)
        val target = server.addFolder("uploads")

        val batch = DownloadBatch("dl-batch-1", "FolderBatch")
        val initialDownloads = buildMap<String, DownloadTask> {
            repeat(15) { i ->
                val id = "dl-$i"
                put(
                    id,
                    DownloadTask(
                        taskId = id,
                        fileId = "file-$i",
                        fileName = "video-$i.mkv",
                        gcid = "G$i",
                        totalBytes = 1000L,
                        downloadedBytes = 100L,
                        status = if (i % 2 == 0) DownloadStatus.DOWNLOADING else DownloadStatus.PENDING,
                        account = account,
                    ),
                )
            }
            repeat(5) { i ->
                val id = "dl-b-$i"
                put(
                    id,
                    DownloadTask(
                        taskId = id,
                        fileId = "bfile-$i",
                        fileName = "ep-$i.mkv",
                        gcid = "BG$i",
                        totalBytes = 1000L,
                        downloadedBytes = 50L,
                        status = DownloadStatus.PENDING,
                        account = account,
                        batch = batch,
                    ),
                )
            }
        }
        val downloads = RecordingDownloadService(scope, cacheDir, initialDownloads)
        val uploads = PikoUploadCoordinator(provider, prefs, StubUploadSources, driveRepo, scope)
        val state = TransfersState(
            coordinator = downloads,
            taskRepo = TaskRepository(provider, driveRepo, instantRepo),
            packTracker = OfflinePackTracker(instantRepo, driveRepo, prefs),
            scope = scope,
            driveRepo = driveRepo,
            uploads = uploads,
            instantSaves = InstantSaveRecords(provider, null, scope),
            account = account,
            extracts = ArchiveExtractSession(provider, driveRepo, ArchivePasswordVault(provider, MemorySessionStore(), prefs), scope),
            vault = FolderVaultSession(driveRepo, scope),
            listsServerWork = false,
        )
        try {
            awaitUntil("uploads restored") { !uploads.isRestoring.value }
            uploads.enqueue(UploadSelection(files = (1..6).map { "u$it" }), target.id, target.name)
            awaitUntil("downloads and uploads visible as pausable") {
                state.canPauseAll &&
                    uploads.tasks.value.size == 6 &&
                    state.inProgress.size >= 17 &&
                    state.inProgress.any { it is TransferItem.Upload || it is TransferItem.UploadBatch }
            }

            state.pauseAll()

            assertEquals(1, downloads.pauseAllCalls.get(), "Expected a single atomic coordinator.pauseAll() call")
            assertEquals(0, downloads.pauseDownloadCalls.get(), "Must not invoke per-task pauseDownload in a loop")
            assertEquals(0, downloads.pauseBatchCalls.get(), "Must not invoke per-batch pauseBatch in a loop")
            awaitUntil("all downloads and uploads transitioned to paused") {
                !state.canPauseAll &&
                    downloads.tasks.value.values.all { it.status == DownloadStatus.PAUSED } &&
                    uploads.tasks.value.values.all { it.status == UploadStatus.PAUSED }
            }
            assertFalse(state.canPauseAll)
            assertTrue(state.canResumeAll)

            downloads.complete("dl-b-0")
            val batchKey = "batch:${batch.id}"
            val keys = setOf(batchKey, TransferItem.Local(initialDownloads.getValue("dl-b-0")).key)
            awaitUntil("mixed batch") {
                state.itemsForKeys(keys).filterIsInstance<TransferItem.LocalBatch>().singleOrNull()?.completedCount == 1
            }
            val pendingRemoval = state.itemsForKeys(keys)
            assertEquals(1, pendingRemoval.size)
            repeat(5) { downloads.complete("dl-b-$it") }
            awaitUntil("batch finished while confirmation was open") {
                (state.itemsForKeys(keys).singleOrNull() as? TransferItem.LocalBatch)?.status == DownloadStatus.COMPLETED
            }
            state.removeItems(pendingRemoval)
            assertEquals(listOf(batch.id), downloads.cancelledBatches)
            assertTrue(downloads.deletedFiles.isEmpty())
            state.removeKeys(keys)
            assertEquals(5, downloads.deletedFiles.size)
        } finally {
            uploadRelease.complete(Unit)
            cacheDir.deleteRecursively()
        }
    }
}
