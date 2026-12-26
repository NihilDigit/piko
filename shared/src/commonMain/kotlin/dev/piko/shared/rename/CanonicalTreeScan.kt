package dev.piko.shared.rename

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.piko.shared.data.DuplicateScanEvent
import dev.piko.shared.data.DuplicateScanner
import dev.piko.shared.data.LocalLocation
import dev.piko.shared.data.PikoClientProvider
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.PikoPathBreadcrumb
import dev.piko.shared.presentation.localizedName
import dev.piko.shared.data.ScanStop
import dev.piko.shared.data.ScannedFile
import dev.piko.shared.data.VaultStore
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFailure
import dev.piko.shared.log.logFolder
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.listFiles
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 批量重命名处理一棵树时另需的两样：每项所在的位置，供预览标出它在哪一层；以及扫描时已列全的目录里不参与改名的名字，
 * 冲突检查据此判断，不必再逐个目录列一遍（几千个目录就是几千次请求）。不在 [siblingNames] 里的目录（树根所在的那一层）
 * 仍由批量重命名自己去列。
 */
class RenameTree(
    /** 条目 ID 到所在目录，以树根的名字开头；树根自己不在里面。 */
    val locations: Map<String, String>,
    val siblingNames: Map<String, Set<String>>,
)

/**
 * 按番号规范命名一个文件夹之前的扫描：递归列出 [root] 下的文件与文件夹（上限、并发同查找重复，见 [DuplicateScanner]），
 * 连同树根本身交给批量重命名。树根查得到详情时也是一项：它本身就是一份资源时同样要改名。
 *
 * 状态随调用方的作用域走，作用域取消即放弃，没有进程级的会话：结果直接进批量重命名的预览，关掉对话框就不再有用。
 */
class CanonicalTreeScan(
    private val listFolder: suspend (folderId: String) -> List<FileStat>,
    private val driveRepo: PikoDriveRepository,
    private val scope: CoroutineScope,
    val root: PikoPathBreadcrumb,
    private val includeRoot: Boolean = true,
) {
    constructor(
        clients: PikoClientProvider,
        driveRepo: PikoDriveRepository,
        scope: CoroutineScope,
        root: PikoPathBreadcrumb,
        includeRoot: Boolean = true,
    ) : this(
        listFolder = { folderId ->
            val localRoot = LocalLocation.of(root.id)
            if (localRoot != null) {
                val loc = LocalLocation.of(folderId)
                if (loc != null && loc.mountId == localRoot.mountId) {
                    driveRepo.localMounts.listRaw(folderId)
                } else {
                    emptyList()
                }
            } else if (LocalLocation.isLocal(folderId)) {
                emptyList()
            } else {
                val client = clients.currentClient.value ?: error("Not logged in")
                val real = driveRepo.scanRealChildren(folderId, client)
                if (real.any(VaultStore::looksLikeManifest)) {
                    val entries = driveRepo.driveTreeIndex.vaultEntries(folderId)
                        ?: driveRepo.vault.read(folderId, real).getOrDefault(emptyList())
                    real + entries.filter { it.isArchived }.map { it.toFileStat(folderId) }
                } else {
                    real
                }
            }
        },
        driveRepo = driveRepo,
        scope = scope,
        root = root,
        includeRoot = includeRoot,
    )

    enum class Phase { SCANNING, DONE, FAILED }

    var phase by mutableStateOf(Phase.SCANNING)
        private set
    var scannedFolders by mutableStateOf(0)
        private set
    var scannedFiles by mutableStateOf(0)
        private set
    var scanStop by mutableStateOf<ScanStop?>(null)
        private set
    var failedFolders by mutableStateOf(0)
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set

    /** 扫到的条目，树根在最前，其余按路径排，同一个文件夹里的挨在一起。扫完之前为空。 */
    var files by mutableStateOf<List<FileStat>>(emptyList())
        private set
    var tree by mutableStateOf<RenameTree?>(null)
        private set

    private var scanner: DuplicateScanner? = null
    private var job: Job? = null

    init {
        start()
    }

    fun start() {
        job?.cancel()
        // 扫描器只交出列全了的目录与其中要整理的条目；各目录列出的全部名字另记一份，作为冲突检查里不参与改名的名字
        val listings = HashMap<String, List<FileStat>>()
        val listingsLock = Mutex()
        val scanner = DuplicateScanner(
            listFolder = { folderId ->
                listFolder(folderId).also { entries -> listingsLock.withLock { listings[folderId] = entries } }
            },
            isSubtreeClean = { id -> !LocalLocation.isLocal(id) && driveRepo.isSubtreeClean(id) },
        ).also { scanner = it }
        phase = Phase.SCANNING
        scannedFolders = 0
        scannedFiles = 0
        scanStop = null
        failedFolders = 0
        errorMessage = null
        files = emptyList()
        tree = null
        job = scope.launch {
            val started = TimeSource.Monotonic.markNow()
            try {
                val rootEntry = if (includeRoot) loadRoot() else null
                var scanned: List<ScannedFile> = emptyList()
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
                            // 归档清单与 .piko 里的同步文件是 Piko 自己的，不是要整理的内容
                            scanned = (event.subfolders + event.files).filterNot {
                                VaultStore.looksLikeManifest(it.file) || VaultStore.isRecoveryFile(it.file)
                            }
                        }
                    }
                }
                val ordered = scanned.sortedBy { it.path }
                val included = ordered.mapTo(HashSet()) { it.file.id }
                files = listOfNotNull(rootEntry) + ordered.map { it.file }
                tree = RenameTree(
                    locations = ordered.associate { it.file.id to if (it.folderPath.isEmpty()) root.localizedName else "${root.localizedName}/${it.folderPath}" },
                    siblingNames = listingsLock.withLock {
                        listings.mapValues { (_, entries) -> entries.filter { it.id !in included && !it.trashed }.mapTo(HashSet()) { it.name } }
                    },
                )
                val elapsedMs = started.elapsedNow().inWholeMilliseconds
                if (scanStop != null || failedFolders > 0) {
                    PikoLog.w(
                        TAG,
                        "Canonical tree scan finished incomplete for ${logFolder(root.id)}: " +
                            "folders=$scannedFolders, files=$scannedFiles, entries=${files.size}, " +
                            "failedFolders=$failedFolders, stop=$scanStop, elapsedMs=$elapsedMs",
                    )
                } else {
                    PikoLog.i(
                        TAG,
                        "Canonical tree scan finished for ${logFolder(root.id)}: " +
                            "folders=$scannedFolders, files=$scannedFiles, entries=${files.size}, elapsedMs=$elapsedMs",
                    )
                }
                phase = Phase.DONE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                PikoLog.w(
                    TAG,
                    "Canonical tree scan failed for ${logFolder(root.id)} after folders=$scannedFolders, files=$scannedFiles",
                    e,
                )
                errorMessage = e.message ?: dev.piko.shared.i18n.tr("未知错误", "Unknown error", "不明なエラー", "알 수 없는 오류", "未知錯誤")
                phase = Phase.FAILED
            }
        }
    }

    /** 提前结束扫描，已扫描的部分照常交给批量重命名。 */
    fun stop() {
        scanner?.stop()
    }

    // 网盘根目录与本地挂载根目录没有自己可改名的一项；优先读本地已知节点，查不到时再问详情接口
    private suspend fun loadRoot(): FileStat? {
        if (root.id.isEmpty()) return null
        val localLoc = LocalLocation.of(root.id)
        if (localLoc != null) {
            if (localLoc.segments.isEmpty()) return null
            return driveRepo.localMounts.probe(root.id)
        }
        driveRepo.knownFile(root.id)?.takeUnless { it.trashed }?.let { return it }
        val detail = driveRepo.getFileDetail(root.id)
            .logFailure(TAG, "Failed to load root detail for ${logFolder(root.id)}")
            .getOrNull() ?: return null
        return FileStat(kind = detail.kind, id = detail.id, parentId = detail.parentId, name = detail.name)
    }

    private companion object {
        const val TAG = "CanonicalTreeScan"
    }
}
