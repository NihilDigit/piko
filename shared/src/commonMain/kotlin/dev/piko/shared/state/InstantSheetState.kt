package dev.piko.shared.state

import dev.piko.shared.i18n.enCount
import dev.piko.shared.i18n.tr

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.piko.data.auth.PikoUserPreferences
import dev.piko.data.repository.FileCategory
import dev.piko.data.repository.fileCategory
import dev.piko.shared.data.InstantFileItem
import dev.piko.shared.data.InstantSaveReceipt
import dev.piko.shared.data.InstantSaveIncomplete
import dev.piko.shared.data.runSuspendCatching
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFailure
import dev.piko.shared.log.logFolder
import dev.piko.shared.log.reportFailure
import dev.piko.shared.data.InstantMagnetRepository
import dev.piko.shared.data.MagnetResolutionResult
import dev.piko.shared.data.OfflinePackTracker
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.PikoPathBreadcrumb
import dev.piko.shared.data.PreviewTempFolder
import dev.piko.shared.data.isDriveFolderId
import dev.piko.shared.naming.FileKind
import dev.piko.shared.naming.ImportExclusionReason
import dev.piko.shared.naming.MediaFileInput
import dev.piko.shared.naming.autoExcludedImportFiles
import dev.piko.shared.naming.av.AvInfo
import dev.piko.shared.naming.av.AvNamingItem
import dev.piko.shared.naming.av.canonicalAvNames
import dev.piko.shared.naming.av.canonicalResourceName
import dev.piko.shared.naming.parseMediaName
import io.github.nihildigit.pikpak.InstantContentUnavailableException
import io.github.nihildigit.pikpak.QuotaResponse
import io.github.nihildigit.pikpak.PikPakException
import io.github.nihildigit.pikpak.shareIdFromUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.concurrent.Volatile
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

data class NameGroupSummary(val selected: Int, val total: Int, val bytes: Long, val unindexed: Int)

/** 保存多文件链接时的目录结构处理方式。 */
enum class ImportStructureMode {
    /** 保留原始相对目录结构。 */
    KEEP_STRUCTURE,

    /** 若所有文件共享同一顶层目录，则剥离该单层外壳目录。 */
    STRIP_SINGLE_WRAPPER,

    /** 拍平到目标文件夹，不创建子目录。 */
    FLATTEN,
}

fun commonSingleWrapperDir(paths: List<String>): String? {
    if (paths.isEmpty()) return null
    var wrapper: String? = null
    for (raw in paths) {
        val normalized = raw.replace('\\', '/').trim('/')
        val slash = normalized.indexOf('/')
        if (slash <= 0) return null
        val first = normalized.substring(0, slash)
        if (wrapper == null) wrapper = first
        else if (wrapper != first) return null
    }
    return wrapper
}

fun transformPathForStructure(
    path: String,
    mode: ImportStructureMode,
    singleWrapper: String?,
): String {
    val normalized = path.replace('\\', '/').trim('/')
    return when (mode) {
        ImportStructureMode.KEEP_STRUCTURE -> normalized
        ImportStructureMode.STRIP_SINGLE_WRAPPER -> {
            if (singleWrapper != null && normalized.startsWith("$singleWrapper/")) {
                normalized.removePrefix("$singleWrapper/")
            } else {
                normalized
            }
        }
        ImportStructureMode.FLATTEN -> normalized.substringAfterLast('/')
    }
}

enum class InstantActionKind {
    INSTANT_SAVE,

    OFFLINE_PACK,

    SUBMIT_OFFLINE,
}

data class InstantPrimaryAction(val kind: InstantActionKind, val fileCount: Int, val enabled: Boolean)

sealed interface InstantSaveOutcome {
    val target: PikoPathBreadcrumb

    data class InstantSaved(
        val createdIds: List<String>,
        override val target: PikoPathBreadcrumb,
        val itemCount: Int = createdIds.size,
        val isReference: Boolean = false,
    ) : InstantSaveOutcome

    data class OfflineTaskCreated(
        override val target: PikoPathBreadcrumb,
        val submittedCount: Int = 1,
    ) : InstantSaveOutcome
}

data class InstantPreviewRequest(val fileId: String, val fileName: String)

internal class InstantSharedContext {
    val saveAsReference = mutableStateOf(false)
    @Volatile var saveAsReferenceTouched = false

    val target = mutableStateOf<PikoPathBreadcrumb?>(null)
    val targetNotice = mutableStateOf<String?>(null)

    @Volatile
    var targetChosen = false
    val targetHeld = MutableStateFlow(false)
    val previewedIds = mutableMapOf<String, String>()
    var previewLease: PreviewTempFolder.Session? = null
    val resolvePermits = Semaphore(RESOLVE_CONCURRENCY)

    val account = mutableStateOf(SaveAccount())

    val canonicalNames = mutableStateOf(true)
    val structureMode = mutableStateOf(ImportStructureMode.KEEP_STRUCTURE)

    fun updateAccount(free: Boolean?, quota: QuotaResponse) {
        account.value = SaveAccount(free = free == true, offlineLeft = quota.quotas.cloudDownload.remaining)
    }

    private companion object {
        const val RESOLVE_CONCURRENCY = 3
    }
}

class InstantSheetState private constructor(
    private val instantRepo: InstantMagnetRepository,
    private val driveRepo: PikoDriveRepository,
    private val preferences: PikoUserPreferences,
    private val previewFolder: PreviewTempFolder,
    private val packTracker: OfflinePackTracker,
    private val saveRecords: InstantSaveRecords,
    private val scope: CoroutineScope,
    private val saveScope: CoroutineScope,
    initialMagnet: String,
    private val shared: InstantSharedContext,
    private val isRoot: Boolean,
    private val saveTargetContext: SaveTargetContext,
) {
    constructor(
        instantRepo: InstantMagnetRepository,
        driveRepo: PikoDriveRepository,
        preferences: PikoUserPreferences,
        previewFolder: PreviewTempFolder,
        packTracker: OfflinePackTracker,
        saveRecords: InstantSaveRecords,
        scope: CoroutineScope,
        initialMagnet: String = "",
        saveTargetContext: SaveTargetContext = SaveTargetContext.fixed(),
        saveScope: CoroutineScope = scope,
    ) : this(
        instantRepo, driveRepo, preferences, previewFolder, packTracker, saveRecords, scope, saveScope, initialMagnet,
        InstantSharedContext(), isRoot = true, saveTargetContext,
    )

    var input by mutableStateOf(initialMagnet)
        private set

    var needsSharePassCode by mutableStateOf(false)
        private set
    var sharePassCode by mutableStateOf("")
        private set

    var isResolving by mutableStateOf(false)
        private set

    var isAnalyzing by mutableStateOf(false)
        private set

    internal var onSaveAccepted: (() -> Unit)? = null
    private var magnetSaveRunning by mutableStateOf(false)
    var isSaving: Boolean
        get() = magnetSaveRunning
        private set(value) {
            magnetSaveRunning = value
        }
    private fun acceptSave() { onSaveAccepted?.also { onSaveAccepted = null }?.invoke() }
    internal val hasLocalSave: Boolean get() = magnetSaveRunning || batch?.isSaving == true
    private var submittingOfflineAt by mutableStateOf<PikoPathBreadcrumb?>(null)
    internal val hasTrackedOfflineSubmission: Boolean
        get() = submittingOfflineAt?.let { destination ->
            saveAccount?.let { account ->
                instantRepo.offlineSubmissions.conflict(account, submittedUrl(), destination.id)?.isRunning == true
            }
        } == true
    internal val hasTrackedInstantAttempt: Boolean
        get() = saveRecords.attempts.value.any { containsInstantAttempt(it.id) }
    internal val hasUntrackedLocalSave: Boolean
        get() = (magnetSaveRunning && !hasTrackedOfflineSubmission) ||
            (batch?.isSaving == true && batch?.rows?.none { it.state.hasTrackedOfflineSubmission } == true)
    private val saveAccount = driveRepo.currentAccount
    private var instantAttemptId: String? = null
    private var saveAttempts by mutableStateOf(saveRecords.attempts.value)
    private var offlineWorkId: Long? = null
    private var offlineWorks by mutableStateOf(instantRepo.offlineSubmissions.works.value)
    private var targetRulesVersion by mutableStateOf(0L)
    val hasPendingOfflineSubmission: Boolean get() = offlineWorks.any { it.id == offlineWorkId && it.isRunning }
    fun containsOfflineSubmission(id: Long): Boolean = offlineWorkId == id || batch?.rows?.any { it.state.containsOfflineSubmission(id) } == true
    val hasRetainedOfflineSubmission: Boolean get() = offlineWorks.any { containsOfflineSubmission(it.id) }
    private var savedContainer: PikoPathBreadcrumb? = null
    private var saveParent: PikoPathBreadcrumb? = null
    var saveIssue by mutableStateOf<InstantSaveReceipt?>(null)
        private set
    private var instantRetry by mutableStateOf<InstantRetryPlan?>(null)
    val hasInstantRetry: Boolean get() = instantRetry != null
    fun containsInstantAttempt(id: String): Boolean = instantAttemptId == id || batch?.rows?.any { it.state.containsInstantAttempt(id) } == true
    val hasRetainedInstantAttempt: Boolean get() = saveAttempts.any { containsInstantAttempt(it.id) }
    val retryFileCount: Int get() = instantRetry?.let { retry ->
        retry.files.count { it.file.path in (retry.receipt.failed + retry.receipt.notAttempted) }
    } ?: 0
    val retryNeededBytes: Long get() = instantRetry?.let { retry ->
        retry.files.filter { it.file.path in (retry.receipt.failed + retry.receipt.notAttempted) }.sumOf { it.file.size }
    } ?: 0L
    val canEdit: Boolean get() = !isSaving && !hasPendingOfflineSubmission && batch?.isSaving != true && instantRetry == null &&
        batch?.rows?.none { it.state.hasInstantRetry || it.state.hasPendingOfflineSubmission } != false

    private fun resetEditableAttempt() {
        if (saveIssue == null) return
        instantAttemptId = null
        saveIssue = null
        savedContainer = null
        saveParent = null
        shared.targetHeld.value = false
    }
    val saveBlockReason: String? by derivedStateOf {
        targetRulesVersion
        val target = target
        val account = saveAccount
        if (target != null) (saveTargetContext.availability(target.id) as? dev.piko.shared.presentation.ActionAvailability.Blocked)?.let { return@derivedStateOf it.reason }
        if (target != null && account != null && instantRepo.offlineSubmissions.conflict(account, submittedUrl(), target.id, offlineWorks) != null)
            return@derivedStateOf tr("此文件夹已有进行中的离线下载请求，请稍后再试", "A cloud download submission in this folder is already running", "このフォルダーではクラウドダウンロードの送信が進行中です", "이 폴더에서 클라우드 다운로드 제출이 진행 중입니다", "此資料夾已有進行中的離線下載請求，請稍後再試")
        if (target != null && account != null && saveRecords.pendingConflict(account, target.id, itemsToSave.map { it.file },
                excluding = instantAttemptId, snapshot = saveAttempts, containerName = if (willCreateFolder) driveFolderName(folderNameToSave) else null,
                names = SaveNaming(itemsToSave).fileNames, keepStructure = willCreateFolder)) tr("目标位置已有进行中的保存任务，请稍后再试", "A save to this destination is already running", "同じ保存先への保存が進行中です", "같은 대상에 저장이 진행 중입니다", "目標位置已有進行中的儲存任務，請稍後再試") else null
    }
    var resolution by mutableStateOf<MagnetResolutionResult?>(null)
        private set
    var shareTree by mutableStateOf<ShareTreeBrowser?>(null)
        private set
    val isLazyShareMode: Boolean get() = shareTree?.isLazyMode == true
    private var shareSaveJob: Job? = null

    private var selectionState by mutableStateOf(CompactIndexSelection.EMPTY)
    val selectedIndices: Set<Int> get() = selectionState
    val compactSelection: CompactIndexSelection get() = selectionState
    private var subtitleIndexSet: Set<Int> = emptySet()
    private var selectionPicked by mutableStateOf(false)

    val hasPickedFiles: Boolean
        get() = saveIssue != null || hasPendingOfflineSubmission ||
            (shareTree?.let { it.isLazyMode && it.selectionEdited && it.hasSelection } == true) ||
            (selectionPicked && selectionState.isNotEmpty()) ||
            batch?.rows?.any { it.state.hasPickedFiles } == true

    var errorMessage by mutableStateOf<String?>(null)
        private set

    var isUnindexed by mutableStateOf(false)
        private set

    var target: PikoPathBreadcrumb? by shared.target
        private set

    var targetNotice: String? by shared.targetNotice
        private set

    var batch by mutableStateOf<InstantBatchState?>(null)
        private set

    var folderName by mutableStateOf("")
        private set

    var saveAsReference: Boolean by shared.saveAsReference
        private set
    val supportsReferenceSave: Boolean by derivedStateOf { normalizedMagnet != null || findShareLink(input) != null }
    val effectiveSaveAsReference: Boolean by derivedStateOf { saveAsReference && supportsReferenceSave }

    fun updateSaveAsReference(value: Boolean) {
        if (!canEdit || instantRetry != null || saveIssue != null) return
        shared.saveAsReferenceTouched = true
        saveAsReference = value
        if (isRoot) scope.launch { preferences.setSaveAsReference(value) }
    }

    var useCanonicalNames: Boolean by shared.canonicalNames
        private set

    fun updateUseCanonicalNames(enabled: Boolean) {
        if (!canEdit) return
        resetEditableAttempt()
        useCanonicalNames = enabled
    }

    var structureMode: ImportStructureMode by shared.structureMode
        private set

    fun updateStructureMode(mode: ImportStructureMode) {
        if (!canEdit) return
        resetEditableAttempt()
        structureMode = mode
    }

    val singleWrapperDir: String? by derivedStateOf {
        commonSingleWrapperDir(items.map { it.file.path })
    }

    val hasSubdirectories: Boolean by derivedStateOf {
        items.any { '/' in it.file.path.replace('\\', '/').trim('/') }
    }

    var autoExcluded by mutableStateOf<Map<Int, ImportExclusionReason>>(emptyMap())
        private set

    fun restoreAutoExcluded(index: Int) {
        if (index in autoExcluded) setSourceSelected(setOf(index), true)
    }

    fun restoreAllAutoExcluded() {
        if (autoExcluded.isNotEmpty()) setSourceSelected(autoExcluded.keys, true)
    }

    private class CanonicalNames(val titled: List<String>, val bare: List<String>, val codes: List<String?>, val videos: List<AvInfo?>)
    private var canonical by mutableStateOf<CanonicalNames?>(null)

    val offersCanonicalNames: Boolean get() = canonical != null
    private var folderNameEdited by mutableStateOf(false)

    private val selectedVideos: List<AvInfo> by derivedStateOf {
        val videos = canonical?.videos ?: return@derivedStateOf emptyList()
        selectionState.selectedIndicesSorted().mapNotNull { videos.getOrNull(it) }
    }

    private val folderCode: String? by derivedStateOf {
        selectedVideos.map { it.code }.distinct().singleOrNull().takeIf { willCreateFolder }
    }

    fun nameToSave(index: Int): String {
        val original = items[index].file.name
        val names = canonical?.takeIf { useCanonicalNames } ?: return original
        return fileNameIn(names, index, folderCode, original)
    }

    fun renamedLabel(row: InstantRow): String? =
        nameToSave(row.index).takeIf { useCanonicalNames && it != items[row.index].file.name }
    private val folderNamedByCode: Boolean by derivedStateOf { useCanonicalNames && !folderNameEdited && folderCode != null }

    val folderNameToSave: String by derivedStateOf {
        if (folderNamedByCode) canonicalResourceName(folderName, selectedVideos) ?: folderName else folderName
    }

    private inner class SaveNaming(toSave: List<InstantFileItem>, pathByOriginalIndex: Map<String, Int>? = null) {
        val folderNameToSave = this@InstantSheetState.folderNameToSave

        val fileNames: Map<String, String> = canonical?.takeIf { useCanonicalNames }?.let { names ->
            val indexOf = pathByOriginalIndex ?: items.withIndex().associate { (index, item) -> item.file.path to index }
            toSave.mapNotNull { item ->
                val index = indexOf[item.file.path] ?: return@mapNotNull null
                fileNameIn(names, index, folderCode, item.file.name).takeIf { it != item.file.name }?.let { item.file.path to it }
            }.toMap()
        }.orEmpty()
    }

    private fun applyStructureToSaveItems(toSave: List<InstantFileItem>): Triple<List<InstantFileItem>, Map<String, Int>, Boolean> {
        val mode = structureMode
        val wrapper = singleWrapperDir
        val indexByOriginalPath = items.withIndex().associate { (index, item) -> item.file.path to index }
        val indexByTransformedPath = HashMap<String, Int>(toSave.size)
        val transformed = toSave.map { item ->
            val newPath = transformPathForStructure(item.file.path, mode, wrapper)
            indexByOriginalPath[item.file.path]?.let { idx -> indexByTransformedPath[newPath] = idx }
            if (newPath == item.file.path) item else item.copy(file = item.file.copy(path = newPath))
        }
        val keepStructure = mode != ImportStructureMode.FLATTEN && transformed.any { '/' in it.file.path }
        return Triple(transformed, indexByTransformedPath, keepStructure)
    }

    var remainingBytes by mutableStateOf<Long?>(null)
        private set

    var previewingIndex by mutableStateOf<Int?>(null)
        private set

    var previewingShareNodeId by mutableStateOf<String?>(null)
        private set

    private val previewedIds get() = shared.previewedIds

    private val _outcomes = MutableSharedFlow<InstantSaveOutcome>()
    val outcomes: SharedFlow<InstantSaveOutcome> = _outcomes.asSharedFlow()

    private val _previewRequests = MutableSharedFlow<InstantPreviewRequest>(extraBufferCapacity = 1)
    val previewRequests: SharedFlow<InstantPreviewRequest> = _previewRequests.asSharedFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    val normalizedMagnet: String? by derivedStateOf { normalizeMagnet(input) }

    val items: List<InstantFileItem> by derivedStateOf { resolution?.items.orEmpty() }

    val isBlank: Boolean
        get() = input.isBlank() && resolution == null && batch == null && !isResolving && !isSaving

    val selectedItems: List<InstantFileItem> by derivedStateOf {
        selectionState.selectedIndicesSorted().mapNotNull(items::getOrNull)
    }

    private var saveAttachedSubtitles by mutableStateOf(true)
    private var sourceSelectionEdited by mutableStateOf(false)

    val sourceSelection: CompactIndexSelection by derivedStateOf {
        if (saveAttachedSubtitles || sourceSelectionEdited || subtitleIndexSet.isEmpty()) selectionState
        else selectionState.withSelected(subtitleIndexSet, false)
    }

    private val itemsToSave: List<InstantFileItem> by derivedStateOf {
        sourceSelection.selectedIndicesSorted().mapNotNull(items::getOrNull)
    }

    val referenceItemsToSave: List<InstantFileItem> by derivedStateOf { itemsToSave.filter { it.file.gcid != null } }
    val missingReferenceCount: Int by derivedStateOf { itemsToSave.size - referenceItemsToSave.size }

    val sourceSelectedIndices: Set<Int> get() = sourceSelection

    val projectedSaveFiles: List<io.github.nihildigit.pikpak.ResolvedFile> by derivedStateOf {
        projectedSaveEntries.map { it.second }
    }

    val projectedSaveEntries: List<Pair<Int, io.github.nihildigit.pikpak.ResolvedFile>> by derivedStateOf {
        val batchRows = batch?.rows
        if (batchRows != null) {
            batchRows.flatMapIndexed { rowIndex, row ->
                row.state.projectedSaveEntries.map { (idx, file) -> (rowIndex * BATCH_INDEX_STRIDE + idx) to file }
            }
        } else {
            val mode = structureMode
            val wrapper = singleWrapperDir
            sourceSelection.selectedIndicesSorted().filter { !effectiveSaveAsReference || items[it].file.gcid != null }.map { index ->
                val item = items[index]
                val name = nameToSave(index)
                val structured = transformPathForStructure(item.file.path, mode, wrapper)
                val relative = if (willCreateFolder) structured.substringBeforeLast('/', "").let { dir ->
                    if (dir.isEmpty()) name else "$dir/$name"
                } else name
                index to item.file.copy(path = if (willCreateFolder) "$folderNameToSave/$relative" else relative)
            }
        }
    }

    val willCreateFolder: Boolean by derivedStateOf { !isLazyShareMode && resolution != null && selectedEntryCount > 1 }

    val canSaveSelection: Boolean by derivedStateOf {
        if (isLazyShareMode) {
            !isSaving && shareTree?.hasSelection == true && target != null && saveBlockReason == null
        } else {
            !isSaving && selectionState.isNotEmpty() && (!effectiveSaveAsReference || referenceItemsToSave.isNotEmpty()) && target != null && saveBlockReason == null &&
                !(willCreateFolder && folderNameToSave.isBlank())
        }
    }

    val offlineLeft: Int? get() = shared.account.value.offlineLeft

    val confirmsOffline: Boolean get() = shared.account.value.free

    var contentMissing by mutableStateOf(false)
        private set

    val savePlan: SavePlan? by derivedStateOf {
        if (isLazyShareMode) {
            if (shareTree?.hasSelection == true) SavePlan(SaveRoute.INSTANT, fileCount = 1) else null
        } else if (effectiveSaveAsReference && selectionState.isNotEmpty()) {
            SavePlan(SaveRoute.INSTANT, referenceItemsToSave.size, skippedCount = missingReferenceCount)
        } else if (findShareLink(input) != null && itemsToSave.isNotEmpty() && itemsToSave.all { it.file.gcid != null }) {
            planSave(items, selectionState, selectedEntryCount, remainingBytes, shared.account.value.copy(free = true))
        } else {
            planSave(
                items, selectionState, selectedEntryCount, remainingBytes, shared.account.value,
                catalogComplete = resolution?.resource?.truncated == false,
            )
        }
    }

    val isAllSelected: Boolean by derivedStateOf {
        if (isLazyShareMode) shareTree?.isAllSelected == true else selectionState.isAllSelected
    }

    var tree by mutableStateOf<InstantTree?>(null)
        private set

    val entryCount: Int by derivedStateOf { tree?.rows?.size ?: 0 }
    val selectedEntryCount: Int by derivedStateOf {
        val currentTree = tree ?: return@derivedStateOf 0
        when {
            selectionState.isAllSelected -> currentTree.rows.size
            selectionState.isEmpty() -> 0
            else -> currentTree.rows.count { it.index in selectionState }
        }
    }
    private val expandedGroups = mutableStateMapOf<String, Boolean>()

    fun isGroupExpanded(group: InstantGroup): Boolean = expandedGroups[group.key] ?: group.defaultExpanded

    fun toggleGroupExpanded(group: InstantGroup) {
        expandedGroups[group.key] = !isGroupExpanded(group)
    }

    fun isUnindexed(row: InstantRow): Boolean = row.indices.any { !items[it].isInstantReady }

    val unindexedEntryCount: Int by derivedStateOf { tree?.rows?.count(::isUnindexed) ?: 0 }

    var showsOnlyUnindexed by mutableStateOf(false)
        private set

    val isUnindexedFilterActive: Boolean by derivedStateOf { showsOnlyUnindexed && unindexedEntryCount > 0 }

    fun toggleOnlyUnindexed() {
        showsOnlyUnindexed = !isUnindexedFilterActive
    }

    val treeRows: List<InstantTreeRow> by derivedStateOf {
        val tree = tree ?: return@derivedStateOf emptyList()
        if (isUnindexedFilterActive) tree.flattenMatching(::isUnindexed) else tree.flatten(::isGroupExpanded)
    }

    fun summaryOf(group: InstantGroup): NameGroupSummary = NameGroupSummary(
        selected = group.rows.count { it.index in selectedIndices },
        total = group.rows.size,
        bytes = group.indices.sumOf { items[it].file.size },
        unindexed = group.rows.count(::isUnindexed),
    )

    val primaryAction: InstantPrimaryAction? by derivedStateOf {
        when {
            instantRetry != null -> InstantPrimaryAction(InstantActionKind.INSTANT_SAVE, retryFileCount, !isSaving && retryFileCount > 0 && saveBlockReason == null)
            resolution != null && contentMissing -> InstantPrimaryAction(
                kind = InstantActionKind.SUBMIT_OFFLINE,
                fileCount = 0,
                enabled = target != null && !isSaving && saveBlockReason == null && shared.account.value.offlineLeft != 0,
            )
            resolution != null -> {
                val plan = savePlan
                InstantPrimaryAction(
                    kind = when {
                        !effectiveSaveAsReference && normalizedMagnet == null && findShareLink(input) == null -> InstantActionKind.SUBMIT_OFFLINE
                        plan?.route == SaveRoute.OFFLINE_PACK -> InstantActionKind.OFFLINE_PACK
                        else -> InstantActionKind.INSTANT_SAVE
                    },
                    fileCount = plan?.fileCount ?: 0,
                    enabled = canSaveSelection && plan?.blocked != true,
                )
            }
            input.isBlank() || needsSharePassCode -> null
            resolvedKey != null && errorMessage == null -> null
            else -> InstantPrimaryAction(
                kind = InstantActionKind.SUBMIT_OFFLINE,
                fileCount = 0,
                enabled = target != null && !isSaving && !isResolving && saveBlockReason == null && shared.account.value.offlineLeft != 0,
            )
        }
    }

    fun performPrimaryAction() {
        when (primaryAction?.kind) {
            InstantActionKind.INSTANT_SAVE, InstantActionKind.OFFLINE_PACK -> saveSelection()
            InstantActionKind.SUBMIT_OFFLINE -> submitOfflineTask()
            null -> Unit
        }
    }

    private var resolveJob: Job? = null
    private var resolvedKey: String? = null

    init {
        scope.launch { saveRecords.attempts.collect { attempts ->
            saveAttempts = attempts
            if (!isSaving) attempts.firstOrNull { it.id == instantAttemptId }?.let { work ->
                work.receipt?.let { receipt ->
                    val hadIssue = saveIssue != null
                    saveIssue = receipt.takeIf { it.failed.isNotEmpty() || it.notAttempted.isNotEmpty() }
                    instantRetry = instantRetry?.copy(receipt = receipt)
                    if (hadIssue && work.isComplete) {
                        val destination = savedContainer ?: work.target
                        val ids = work.files.mapNotNull { receipt.confirmed[it.path] }
                        instantRetry = null
                        instantAttemptId = null
                        savedContainer = null
                        saveParent = null
                        _outcomes.emit(InstantSaveOutcome.InstantSaved(ids, destination))
                    }
                }
            }
        } }
        scope.launch { instantRepo.offlineSubmissions.works.collect { offlineWorks = it } }
        scope.launch { saveTargetContext.actionChanges.collect { targetRulesVersion++ } }
        if (isRoot) {
            scope.launch {
                val remembered = preferences.saveAsReferenceFlow.first()
                if (!shared.saveAsReferenceTouched) shared.saveAsReference.value = remembered
            }
            val previews = previewFolder.session()
            shared.previewLease = previews
            saveScope.coroutineContext[Job]?.invokeOnCompletion {
                previews.close()
            }
            scope.launch { followDriveFolder() }
            scope.launch { refreshRemainingBytes() }
        }
        scope.launch { preferences.bundleSubtitlesFlow.collect { saveAttachedSubtitles = it } }
        refreshShare()
        if (initialMagnet.isNotBlank() && !startBatchIfMany()) {
            scheduleResolve()
        }
    }

    fun updateInput(value: String) {
        if (!scope.isActive || !canEdit || batch?.isSaving == true) return
        if (input != value) { offlineWorkId = null; instantAttemptId = null; saveIssue = null; savedContainer = null; saveParent = null; shared.targetHeld.value = false }
        input = value
        refreshShare()
        scheduleResolve()
        startBatchIfMany()
    }

    fun updateSharePassCode(value: String) { if (canEdit) sharePassCode = value.trim() }
    fun submitSharePassCode() { if (canEdit) { resolvedKey = null; scheduleResolve(false) } }
    private fun refreshShare() {
        sharePassCode = findSharePassCode(input).orEmpty()
        needsSharePassCode = false
    }

    private suspend fun resolveShare(url: String): Result<MagnetResolutionResult?> = runSuspendCatching {
        val id = requireNotNull(shareIdFromUrl(url))
        val info = driveRepo.shareInfo(id, sharePassCode).getOrThrow()
        val browser = ShareTreeBrowser(
            shareId = id,
            info = info,
            dataSource = driveRepo.asShareTreeDataSource(),
            scope = scope,
        )
        shareTree = browser
        if (browser.isLazyMode) {
            return@runSuspendCatching MagnetResolutionResult(
                resource = io.github.nihildigit.pikpak.MagnetResource(browser.title, emptyList(), truncated = false),
                items = emptyList(),
                instantReadyCount = 0,
                totalCount = 0,
            )
        }
        val items = info.files.map { file ->
            val resolved = io.github.nihildigit.pikpak.ResolvedFile(file.name, file.sizeBytes, file.hash.ifBlank { null })
            val meta = dev.piko.shared.data.VaultMediaMeta.fromFileStat(file).takeUnless { it.isEmpty }
            InstantFileItem(resolved, resolved.gcid != null, meta = meta)
        }
        val files = items.map { it.file }
        MagnetResolutionResult(
            io.github.nihildigit.pikpak.MagnetResource(browser.title, files, truncated = false),
            items,
            items.count { it.isInstantReady },
            items.size,
        )
    }

    private fun startBatchIfMany(): Boolean {
        if (!isRoot) return false
        val links = extractLinks(input)
        if (links.size < 2) return false
        batch?.dispose()
        batch = InstantBatchState(
            links = links,
            newRow = ::newBatchRow,
            driveRepo = driveRepo,
            shared = shared,
            scope = scope,
            saveScope = saveScope,
            emitOutcome = { _outcomes.emit(it) },
            emitMessage = { _messages.emit(it) },
            onEmpty = ::leaveBatch,
            onSaveAsReferenceChanged = { value -> scope.launch { preferences.setSaveAsReference(value) } },
        )
        return true
    }

    private fun newBatchRow(link: PastedLink, rowScope: CoroutineScope) = InstantSheetState(
        instantRepo, driveRepo, preferences, previewFolder, packTracker, saveRecords, rowScope, saveScope, link.uri, shared, isRoot = false, saveTargetContext,
    ).also { it.onSaveAccepted = ::acceptSave }

    private fun leaveBatch() {
        batch = null
        input = ""
    }

    fun retryResolve() {
        resolvedKey = null
        scheduleResolve(debounce = false)
    }

    fun toggleItem(index: Int) {
        setItemSelected(index, index !in selectionState)
    }

    fun setItemSelected(index: Int, selected: Boolean) {
        setItemsSelected(listOf(index), selected)
    }

    fun setSourceSelected(indices: Set<Int>, selected: Boolean) {
        if (!canEdit) return
        val batchRows = batch?.rows
        if (batchRows != null) {
            for ((rowIndex, group) in indices.groupBy { it / BATCH_INDEX_STRIDE }) {
                batchRows.getOrNull(rowIndex)?.state?.setSourceSelected(group.mapTo(HashSet()) { it % BATCH_INDEX_STRIDE }, selected)
            }
            return
        }
        resetEditableAttempt()
        val current = sourceSelection
        sourceSelectionEdited = true
        selectionState = current.withSelected(indices, selected)
        selectionPicked = true
    }

    fun setGroupSelected(group: InstantGroup, selected: Boolean) {
        setItemsSelected(group.indices, selected)
    }

    private fun setItemsSelected(indices: Collection<Int>, selected: Boolean) {
        if (!canEdit) return
        resetEditableAttempt()
        val affected = if (indices.size == 1) {
            val single = indices.first()
            tree?.rowOf(single)?.indices ?: listOf(single)
        } else {
            val currentTree = tree
            if (currentTree == null) indices
            else indices.flatMapTo(LinkedHashSet()) { index -> currentTree.rowOf(index)?.indices ?: listOf(index) }
        }
        selectionState = selectionState.withSelected(affected, selected)
        selectionPicked = true
    }

    fun deselectUnindexed() {
        val unindexed = ArrayList<Int>()
        for (i in items.indices) {
            if (items[i].file.gcid == null) unindexed.add(i)
        }
        if (unindexed.isNotEmpty()) {
            resetEditableAttempt()
            val current = sourceSelection
            sourceSelectionEdited = true
            selectionState = current.withSelected(unindexed, false)
            selectionPicked = true
        }
    }

    fun toggleSelectAll() {
        if (!canEdit) return
        resetEditableAttempt()
        val browser = shareTree
        if (browser != null && browser.isLazyMode) {
            browser.toggleSelectAll()
            return
        }
        selectionState = if (selectionState.isAllSelected) CompactIndexSelection.none(items.size) else CompactIndexSelection.all(items.size)
        selectionPicked = true
    }

    fun canPreviewShareNode(node: ShareTreeNode): Boolean =
        !node.isFolder && node.hash.isNotBlank() && node.name.fileCategory() == FileCategory.VIDEO

    fun previewShareNode(node: ShareTreeNode) {
        val gcid = node.hash.ifBlank { null } ?: return
        previewFile(io.github.nihildigit.pikpak.ResolvedFile(node.relativePath, node.sizeBytes, gcid), index = null, shareNodeId = node.id)
    }

    fun cancelShareSave() {
        shareSaveJob?.cancel()
    }

    fun updateFolderName(value: String) {
        if (!canEdit) return
        resetEditableAttempt()
        folderName = value
        folderNameEdited = true
    }

    fun changeTarget(breadcrumb: PikoPathBreadcrumb) {
        if (!canEdit) return
        resetEditableAttempt()
        shared.targetChosen = true
        target = breadcrumb
        targetNotice = null
    }

    fun canPreview(index: Int): Boolean {
        val item = items.getOrNull(index) ?: return false
        return item.isInstantReady && item.file.name.fileCategory() == FileCategory.VIDEO
    }

    fun preview(index: Int) {
        val item = items.getOrNull(index) ?: return
        previewFile(item.file, index)
    }

    suspend fun leaseForArchiveBrowse(file: io.github.nihildigit.pikpak.ResolvedFile): Result<String> {
        val gcid = file.gcid ?: return Result.failure(IllegalStateException(tr("未收录的压缩包需先通过离线下载保存至网盘", "Save this unindexed archive via cloud download before opening", "未収録の圧縮ファイルは、先にクラウドダウンロードでドライブに保存してください", "미등록 압축 파일은 먼저 클라우드 다운로드로 드라이브에 저장해 주세요", "未收錄的壓縮檔需先透過離線下載儲存至雲端硬碟")))
        previewedIds[gcid]?.let { return Result.success(it) }
        val lease = shared.previewLease ?: return Result.failure(IllegalStateException(tr("预览会话未就绪", "Preview session is not ready", "プレビューの準備ができていません", "미리 보기 세션이 준비되지 않았습니다", "預覽工作階段尚未就緒")))
        return lease.put(file).onSuccess { fileId -> previewedIds[gcid] = fileId }
    }

    private fun previewFile(file: io.github.nihildigit.pikpak.ResolvedFile, index: Int?, shareNodeId: String? = null) {
        val gcid = file.gcid ?: return
        previewedIds[gcid]?.let { fileId ->
            _previewRequests.tryEmit(InstantPreviewRequest(fileId, file.name))
            return
        }
        if (previewingIndex != null || previewingShareNodeId != null) return
        previewingIndex = index
        previewingShareNodeId = shareNodeId
        scope.launch {
            try {
                requireNotNull(shared.previewLease).put(file)
                    .onSuccess { fileId ->
                        previewedIds[gcid] = fileId
                        _previewRequests.emit(InstantPreviewRequest(fileId, file.name))
                    }
                    .logFailure(TAG, "Failed to prepare instant preview (index=$index, gcid=${gcid.take(8)}, bytes=${file.size})")
                    .onFailure { _messages.emit(dev.piko.shared.notice.PikoErrorMapper.failure(tr("预览", "Preview", "プレビュー", "미리 보기", "預覽"), it)) }
            } finally {
                previewingIndex = null
                previewingShareNodeId = null
            }
        }
    }

    fun saveSelection() {
        val browser = shareTree
        if (browser != null && browser.isLazyMode) {
            if (!scope.isActive || isSaving || !browser.hasSelection) return
            saveBlockReason?.let { errorMessage = it; return }
            errorMessage = null
            isSaving = true
            shareSaveJob = saveScope.launch {
                try {
                    val targetBread = target ?: resolveTarget()
                    val outcome = if (effectiveSaveAsReference) {
                        saveShareTreeAsReferences(targetBread, browser)
                    } else {
                        saveShareTreeRestore(targetBread, browser)
                    }
                    outcome.onSuccess { _outcomes.emit(it) }
                } finally {
                    shareSaveJob = null
                    isSaving = false
                }
            }
            return
        }
        if (effectiveSaveAsReference && itemsToSave.isNotEmpty() && referenceItemsToSave.isEmpty()) { errorMessage = tr("所选项目均缺少引用，无法以引用保存", "Selected items lack references and cannot be saved as references", "選択した項目に参照情報がないため、参照として保存できません", "선택한 항목에 참조가 없어 참조로 저장할 수 없습니다", "所選項目均缺少引用，無法以引用儲存"); return }
        if (!effectiveSaveAsReference && normalizedMagnet == null && findShareLink(input) == null) { submitOfflineTask(); return }
        if (!scope.isActive || isSaving) return
        saveBlockReason?.let { errorMessage = it; return }
        if (instantRetry != null) {
            if (retryFileCount == 0) { errorMessage = tr("没有需要重试的文件", "No failed files to retry", "再試行するファイルがありません", "다시 시도할 파일이 없습니다", "沒有需要重試的檔案"); return }
            isSaving = true
            saveScope.launch {
                try {
                    val target = requireNotNull(instantRetry).target
                    resumeInstant().onSuccess { _outcomes.emit(InstantSaveOutcome.InstantSaved(it, target)) }
                } finally { isSaving = false }
            }
            return
        }
        val plan = savePlan ?: return
        if (isSaving || plan.blocked) return
        val toSave = if (effectiveSaveAsReference) referenceItemsToSave else itemsToSave
        isSaving = true
        saveScope.launch {
            try {
                val targetBread = target ?: resolveTarget()
                when (plan.route) {
                    SaveRoute.INSTANT -> if (willCreateFolder) {
                        saveIntoNewFolder(targetBread, toSave).onSuccess { _outcomes.emit(it) }
                    } else {
                        val ref = effectiveSaveAsReference
                        saveInstantOrOffline(targetBread, toSave).onSuccess { ids ->
                            _outcomes.emit(
                                if (ids != null) InstantSaveOutcome.InstantSaved(ids, targetBread, isReference = ref) else InstantSaveOutcome.OfflineTaskCreated(targetBread),
                            )
                        }
                    }
                    SaveRoute.OFFLINE_PACK -> {
                        val remaining = refreshRemainingBytes()
                        if (remaining != null && plan.packBytes > remaining) {
                            PikoLog.i(TAG, "Skipped offline pack submission due to insufficient storage (neededBytes=${plan.packBytes}, remainingBytes=$remaining, target=${logFolder(targetBread.id)})")
                            return@launch
                        }
                        if (shared.account.value.offlineLeft == 0) {
                            PikoLog.i(TAG, "Skipped offline pack submission: daily cloud download quota exhausted (target=${logFolder(targetBread.id)})")
                            return@launch
                        }
                        packSave(targetBread, toSave)
                            .onSuccess { _outcomes.emit(InstantSaveOutcome.OfflineTaskCreated(targetBread)) }
                    }
                }
            } finally {
                isSaving = false
            }
        }
    }

    private suspend fun saveShareTreeRestore(
        target: PikoPathBreadcrumb,
        browser: ShareTreeBrowser,
    ): Result<InstantSaveOutcome.InstantSaved> {
        if (!canReceiveAt(target)) return Result.failure(IllegalStateException(errorMessage))
        val account = saveAccount?.takeIf { it == driveRepo.currentAccount }
            ?: return Result.failure(IllegalStateException(tr("当前保存会话已结束", "This save session has ended", "保存セッションは終了しました", "현재 저장 세션이 종료되었습니다", "目前的儲存工作階段已結束")))
        val title = browser.title.ifBlank { target.name }
        val attemptId = saveRecords.beginAttempt(account, title, target, emptyList(), keepStructure = true, reference = false)
        instantAttemptId = attemptId
        if (attemptId != null) {
            saveRecords.updateAttemptProgress(
                id = attemptId,
                account = account,
                status = tr("正在提交云端转存", "Submitting share save", "共有ファイルの保存を送信中", "공유 파일 저장 제출 중", "正在提交雲端轉存"),
            )
        }
        acceptSave()
        var settled = false
        return try {
            browser.restoreSelected(target.id)
                .map { count ->
                    settled = true
                    if (count > 0) {
                        saveRecords.add(
                            title,
                            count,
                            0L,
                            target.name,
                            locateId = target.id,
                            id = attemptId,
                            expectedAccount = account,
                        )
                    } else if (attemptId != null) {
                        saveRecords.dismissRunningAttempt(attemptId, account)
                    }
                    InstantSaveOutcome.InstantSaved(emptyList(), target, itemCount = count, isReference = false)
                }
                .onFailure { err ->
                    settled = true
                    if (attemptId != null) {
                        val msg = dev.piko.shared.notice.PikoErrorMapper.failure(tr("转存分享", "Save shared files", "共有ファイルの保存", "공유 파일 저장", "轉存分享"), err)
                        saveRecords.failStreamingAttempt(attemptId, account, msg)
                    }
                }
                .reportSaveFailure()
        } finally {
            if (!settled && attemptId != null) {
                saveRecords.dismissRunningAttempt(attemptId, account)
            }
            if (instantAttemptId == attemptId) instantAttemptId = null
        }
    }

    private suspend fun saveShareTreeAsReferences(
        target: PikoPathBreadcrumb,
        browser: ShareTreeBrowser,
    ): Result<InstantSaveOutcome.InstantSaved> {
        if (!canReceiveAt(target)) return Result.failure(IllegalStateException(errorMessage))
        val account = saveAccount?.takeIf { it == driveRepo.currentAccount }
            ?: return Result.failure(IllegalStateException(tr("当前保存会话已结束", "This save session has ended", "保存セッションは終了しました", "현재 저장 세션이 종료되었습니다", "目前的儲存工作階段已結束")))
        val vault = driveRepo.vaultAccess(account)
            ?: return Result.failure(IllegalStateException(tr("账号会话已结束", "Account session ended", "アカウントのセッションが終了しました", "계정 세션이 종료되었습니다", "帳號工作階段已結束")))
        val title = browser.title.ifBlank { target.name }
        val attemptId = saveRecords.beginAttempt(account, title, target, emptyList(), keepStructure = true, reference = true)
        instantAttemptId = attemptId
        acceptSave()
        var resolvedFolders = mapOf("" to target.id)
        val createdIds = mutableListOf<String>()
        var totalBytes = 0L
        var settled = false
        val source = referenceSource()
        val recordNewFolder: (String, String, String) -> Unit = { parentId, id, name ->
            if (driveRepo.currentAccount == account) {
                driveRepo.applyChange(dev.piko.shared.data.DriveChange.Created(parentId, id, name, isFolder = true))
            }
        }
        fun locateFolderId(): String =
            resolvedFolders.entries.filter { it.key.isNotEmpty() && '/' !in it.key }.singleOrNull()?.value ?: target.id
        return try {
            fun formatStreamSummary(foldersScanned: Int, filesCollected: Int, filesSaved: Int, currentFolderName: String?): String = buildString {
                if (filesSaved > 0) {
                    append(
                        tr(
                            "已保存 $filesSaved 项，已扫描 $foldersScanned 个目录，发现 $filesCollected 项",
                            "Saved ${enCount(filesSaved, "item", "items")}, scanned ${enCount(foldersScanned, "folder", "folders")}, found ${enCount(filesCollected, "item", "items")}",
                            "$filesSaved 項目を保存済み、$foldersScanned フォルダーをスキャン、$filesCollected 項目を検出",
                            "${filesSaved}개 항목 저장됨, 폴더 ${foldersScanned}개 스캔, ${filesCollected}개 항목 발견",
                            "已儲存 $filesSaved 項，已掃描 $foldersScanned 個目錄，發現 $filesCollected 項",
                        ),
                    )
                } else {
                    append(
                        tr(
                            "已扫描 $foldersScanned 个目录，发现 $filesCollected 项",
                            "Scanned ${enCount(foldersScanned, "folder", "folders")}, found ${enCount(filesCollected, "item", "items")}",
                            "$foldersScanned フォルダーをスキャン、$filesCollected 項目を検出",
                            "폴더 ${foldersScanned}개 스캔, ${filesCollected}개 항목 발견",
                            "已掃描 $foldersScanned 個目錄，發現 $filesCollected 項",
                        ),
                    )
                }
                val currentName = currentFolderName?.takeIf { it.isNotBlank() }
                if (currentName != null && currentName != title) {
                    append("（")
                    append(currentName)
                    append("）")
                }
            }
            val streamResult = browser.streamSelectedForVault(
                onProgress = { progress ->
                    if (attemptId != null) {
                        val hasSavedAny = progress.filesSaved > 0
                        saveRecords.updateAttemptProgress(
                            id = attemptId,
                            account = account,
                            done = progress.filesSaved,
                            // 边扫边存时最终总数未知，保持不确定进度条，避免随扫描发现更多文件而倒退拉长
                            total = 0,
                            status = if (hasSavedAny) {
                                tr("正在以引用保存", "Saving as references", "参照として保存中", "참조로 저장 중", "正在以引用儲存")
                            } else {
                                tr("正在扫描分享目录", "Scanning shared folders", "共有フォルダーをスキャン中", "공유 폴더 스캔 중", "正在掃描分享目錄")
                            },
                            detail = formatStreamSummary(progress.foldersScanned, progress.filesCollected, progress.filesSaved, progress.currentFolderName),
                        )
                    }
                },
            ) { batch ->
                val ledger = driveRepo.vaultLedger
                val ids = if (ledger != null) {
                    val outcome = ledger.importTree(
                        account = account,
                        anchorFolderId = target.id,
                        containerName = null,
                        items = batch,
                        names = emptyMap(),
                        keepStructure = true,
                        source = source,
                        knownMetaLookup = driveRepo.knownVaultMetaLookupFor(batch),
                    ).getOrThrow()
                    if (attemptId != null) {
                        val vp = browser.vaultProgress
                        val savedNow = createdIds.size + outcome.confirmedByPath.size
                        saveRecords.updateAttemptProgress(
                            id = attemptId,
                            account = account,
                            done = savedNow,
                            total = 0,
                            status = tr("正在以引用保存", "Saving as references", "参照として保存中", "참조로 저장 중", "正在以引用儲存"),
                            detail = vp?.let { formatStreamSummary(it.foldersScanned, it.filesCollected, savedNow, it.currentFolderName) },
                        )
                    }
                    if (driveRepo.currentAccount == account && outcome.touchedFolders.isNotEmpty()) {
                        driveRepo.applyChange(dev.piko.shared.data.DriveChange.ContentsChanged(outcome.touchedFolders))
                    }
                    batch.mapNotNull { outcome.confirmedByPath[it.file.path] }
                } else {
                    instantRepo.saveReferences(
                        items = batch,
                        targetParentId = target.id,
                        keepStructure = true,
                        names = emptyMap(),
                        existingFolders = resolvedFolders,
                        vault = vault,
                        source = source,
                        targetIsFreshFolder = false,
                        knownMetaLookup = driveRepo.knownVaultMetaLookupFor(batch),
                        onFolderCreated = recordNewFolder,
                        onFoldersResolved = { resolvedFolders = it },
                        onFreshVaultFolders = { freshIds ->
                            if (driveRepo.currentAccount == account) driveRepo.rememberFullyVaulted(freshIds)
                        },
                        onProgress = { batchDone, _, status, detail ->
                            if (attemptId != null) {
                                val vp = browser.vaultProgress
                                val savedNow = createdIds.size + batchDone.coerceAtMost(batch.size)
                                saveRecords.updateAttemptProgress(
                                    id = attemptId,
                                    account = account,
                                    done = savedNow,
                                    total = 0,
                                    status = status,
                                    detail = detail ?: vp?.let { formatStreamSummary(it.foldersScanned, it.filesCollected, savedNow, it.currentFolderName) },
                                )
                            }
                        },
                    ) { members ->
                        if (driveRepo.currentAccount == account) driveRepo.vaultTrees.merge(members)
                    }.getOrThrow()
                }
                createdIds += ids
                totalBytes += batch.sumOf { it.file.size }
                Result.success(ids.size)
            }
            if (driveRepo.currentAccount == account) {
                driveRepo.notifyFoldersRefreshed(setOf(target.id))
            }
            streamResult.map {
                settled = true
                if (createdIds.isNotEmpty()) {
                    saveRecords.add(
                        title,
                        createdIds.size,
                        totalBytes,
                        target.name,
                        locateId = locateFolderId(),
                        id = attemptId,
                        expectedAccount = account,
                    )
                } else if (attemptId != null) {
                    saveRecords.dismissRunningAttempt(attemptId, account)
                }
                InstantSaveOutcome.InstantSaved(createdIds, target, itemCount = createdIds.size, isReference = true)
            }.onFailure { err ->
                settled = true
                if (attemptId != null) {
                    val msg = dev.piko.shared.notice.PikoErrorMapper.failure(tr("以引用保存", "Save as references", "参照として保存", "참조로 저장", "以引用儲存"), err)
                    saveRecords.failStreamingAttempt(
                        id = attemptId,
                        account = account,
                        message = msg,
                        confirmedCount = createdIds.size,
                        locateId = locateFolderId(),
                    )
                }
            }.reportSaveFailure()
        } finally {
            if (!settled && attemptId != null) {
                if (createdIds.isNotEmpty()) {
                    saveRecords.add(
                        title,
                        createdIds.size,
                        totalBytes,
                        target.name,
                        locateId = locateFolderId(),
                        id = attemptId,
                        expectedAccount = account,
                    )
                } else {
                    saveRecords.dismissRunningAttempt(attemptId, account)
                }
            }
            if (instantAttemptId == attemptId) instantAttemptId = null
        }
    }

    fun saveSelectionInstantly() {
        if (!scope.isActive) return
        saveBlockReason?.let { errorMessage = it; return }
        if (instantRetry != null) { saveSelection(); return }
        if (isSaving || savePlan?.fallback == null) return
        val toSave = itemsToSave.filter { it.isInstantReady }
        isSaving = true
        saveScope.launch {
            try {
                val targetBread = target ?: resolveTarget()
                val remaining = refreshRemainingBytes()
                val selectedBytes = toSave.sumOf { it.file.size }
                if (remaining != null && selectedBytes > remaining) {
                    PikoLog.i(TAG, "Skipped instant save due to insufficient storage (neededBytes=$selectedBytes, remainingBytes=$remaining, items=${toSave.size}, target=${logFolder(targetBread.id)})")
                    errorMessage = tr("网盘空间不足，无法保存所选文件", "Not enough cloud storage to save selected files", "選択したファイルを保存する空き容量がありません", "선택한 파일을 저장할 클라우드 공간이 부족합니다", "雲端硬碟空間不足，無法儲存所選檔案")
                    return@launch
                }
                val saved = saveIntoNewFolder(targetBread, toSave)
                saved.onSuccess { _outcomes.emit(it) }
            } finally {
                isSaving = false
            }
        }
    }

    private suspend fun saveIntoNewFolder(
        target: PikoPathBreadcrumb,
        toSave: List<InstantFileItem>,
    ): Result<InstantSaveOutcome.InstantSaved> {
        val (structuredItems, pathIndexMap, keepStructure) = applyStructureToSaveItems(toSave)
        val naming = SaveNaming(structuredItems, pathIndexMap)
        val name = driveFolderName(naming.folderNameToSave)
        if (!startInstantAttempt(target, structuredItems, name, containerName = name, names = naming.fileNames, keepStructure = keepStructure)) return Result.failure(IllegalStateException(errorMessage))
        saveParent = target
        val ref = effectiveSaveAsReference
        val ledger = driveRepo.vaultLedger
        if (ref && ledger != null) {
            val account = requireNotNull(saveAccount)
            val attemptId = instantAttemptId
            val outcome = ledger.importTree(
                account = account,
                anchorFolderId = target.id,
                containerName = name,
                items = structuredItems,
                names = naming.fileNames,
                keepStructure = keepStructure,
                source = referenceSource(),
                knownMetaLookup = driveRepo.knownVaultMetaLookupFor(structuredItems),
            ).getOrElse { err ->
                val receipt = InstantSaveReceipt(account, target.id, failed = structuredItems.mapTo(HashSet()) { it.file.path })
                errorMessage = dev.piko.shared.notice.PikoErrorMapper.failure(tr("以引用保存", "Save as references", "参照として保存", "참조로 저장", "以引用儲存"), err)
                saveIssue = receipt
                attemptId?.let { saveRecords.finishAttempt(it, receipt) }
                return Result.failure(InstantSaveIncomplete(receipt, err))
            }
            val virtualContainerId = outcome.containerFolderId ?: target.id
            val folder = PikoPathBreadcrumb(virtualContainerId, name)
            val ids = structuredItems.filter { it.file.gcid != null }.mapNotNull { outcome.confirmedByPath[it.file.path] }
            val receipt = InstantSaveReceipt(
                account = account,
                targetId = target.id,
                confirmed = outcome.confirmedByPath,
                folders = mapOf("" to virtualContainerId),
            )
            attemptId?.let { saveRecords.observeContainer(it, account, virtualContainerId) }
            attemptId?.let { saveRecords.finishAttempt(it, receipt) }
            saveRecords.add(name, ids.size, structuredItems.sumOf { it.file.size }, target.name, locateId = virtualContainerId,
                id = attemptId, expectedAccount = saveAccount)
            val ledgerSource = normalizedMagnet ?: findShareLink(input)
            if (ledgerSource != null) {
                driveRepo.sourceLedger.record(ledgerSource, structuredItems.filter { it.file.path in outcome.confirmedByPath }.map { it.file })
            }
            driveRepo.applyChange(dev.piko.shared.data.DriveChange.ContentsChanged(outcome.touchedFolders + target.id))
            saveIssue = null
            instantRetry = null
            instantAttemptId = null
            savedContainer = null
            saveParent = null
            return Result.success(InstantSaveOutcome.InstantSaved(ids, folder, isReference = true))
        }
        val account = requireNotNull(saveAccount)
        val attemptId = instantAttemptId
        if (!ref && attemptId != null) {
            val persisted = InstantSaveExecutor.persistPendingContainerPlan(
                driveRepo = driveRepo,
                account = account,
                attemptId = attemptId,
                parentTarget = target,
                containerName = name,
                items = structuredItems,
                names = naming.fileNames,
                reusableIds = previewedIds,
                ledgerSource = normalizedMagnet ?: findShareLink(input),
                keepStructure = keepStructure,
            )
            if (!persisted) {
                val persistErr = kotlinx.io.IOException("Failed to persist durable instant-save container plan")
                val receipt = InstantSaveReceipt(account, target.id, notAttempted = structuredItems.mapTo(HashSet()) { it.file.path })
                errorMessage = dev.piko.shared.notice.PikoErrorMapper.failure(tr("保存", "Save", "保存", "저장", "儲存"), persistErr)
                saveIssue = receipt
                saveRecords.finishAttempt(attemptId, receipt)
                return Result.failure(InstantSaveIncomplete(receipt, persistErr))
            }
        }
        val (folderId, isFresh) = driveRepo.createOrClaimFolder(target.id, name).getOrElse { err ->
            PikoLog.w(TAG, "Failed to create destination folder in ${logFolder(target.id)} for instant save (items=${structuredItems.size})", err)
            val failureMessage = dev.piko.shared.notice.PikoErrorMapper.failure(tr("新建文件夹", "Create folder", "フォルダーを作成", "폴더 만들기", "新增資料夾"), err)
            val receipt = InstantSaveReceipt(account, target.id, notAttempted = structuredItems.mapTo(HashSet()) { it.file.path })
            errorMessage = failureMessage
            saveIssue = receipt
            instantAttemptId?.let { saveRecords.finishAttempt(it, receipt) }
            driveRepo.applyChange(dev.piko.shared.data.DriveChange.ContentsChanged(setOf(target.id)))
            return Result.failure(InstantSaveIncomplete(receipt, err))
        }
        val folder = PikoPathBreadcrumb(folderId, name)
        savedContainer = folder
        instantAttemptId?.let { saveRecords.observeContainer(it, account, folderId) }
        return instantSave(folder, structuredItems, naming, keepStructure = keepStructure, targetIsFreshFolder = isFresh).map { ids ->
            saveRecords.add(name, ids.size, structuredItems.sumOf { it.file.size }, target.name, locateId = folderId,
                id = instantAttemptId, expectedAccount = saveAccount)
            instantAttemptId = null
            savedContainer = null
            saveParent = null
            InstantSaveOutcome.InstantSaved(ids, folder, isReference = ref)
        }
    }

    fun submitOfflineTask() {
        if (!scope.isActive) return
        if (instantRetry != null || saveBlockReason != null) return
        if (isSaving || input.isBlank()) return
        isSaving = true
        saveScope.launch {
            try {
                val targetBread = target ?: resolveTarget()
                submitWhole(targetBread)
                    .onSuccess { _outcomes.emit(InstantSaveOutcome.OfflineTaskCreated(targetBread)) }
            } finally {
                isSaving = false
            }
        }
    }

    internal suspend fun submitForBatch(target: PikoPathBreadcrumb): Result<List<String>?> {
        val browser = shareTree
        if (browser != null && browser.isLazyMode) {
            isSaving = true
            try {
                if (saveBlockReason != null) return Result.failure(IllegalStateException(saveBlockReason))
                if (!browser.hasSelection) return Result.failure(IllegalStateException(tr("未勾选文件", "No files selected", "ファイルが選択されていません", "선택한 파일이 없습니다", "未勾選檔案")))
                val outcome = if (effectiveSaveAsReference) {
                    saveShareTreeAsReferences(target, browser)
                } else {
                    saveShareTreeRestore(target, browser)
                }
                return outcome.map { it.createdIds }
            } finally {
                isSaving = false
            }
        }
        val plan = savePlan
        val toSave = if (effectiveSaveAsReference) referenceItemsToSave else itemsToSave
        isSaving = true
        try {
            return when {
                instantRetry != null -> resumeInstant().map { it }
                saveBlockReason != null -> {
                    PikoLog.d(TAG, "Rejected batch row before submission: blocked (target=${logFolder(target.id)})")
                    Result.failure(IllegalStateException(saveBlockReason))
                }
                effectiveSaveAsReference && toSave.isEmpty() -> {
                    PikoLog.d(TAG, "Rejected batch row before submission: selected items lack references (target=${logFolder(target.id)})")
                    Result.failure(IllegalStateException(tr("所选项目均缺少引用，无法以引用保存", "Selected items lack references and cannot be saved as references", "選択した項目に参照情報がないため、参照として保存できません", "선택한 항목에 참조가 없어 참조로 저장할 수 없습니다", "所選項目均缺少引用，無法以引用儲存")))
                }
                resolution == null || (!effectiveSaveAsReference && normalizedMagnet == null && findShareLink(input) == null) -> submitWhole(target).map { null }
                plan == null -> {
                    PikoLog.d(TAG, "Rejected batch row before submission: no files selected (target=${logFolder(target.id)})")
                    Result.failure(IllegalStateException(tr("未勾选文件", "No files selected", "ファイルが選択されていません", "선택한 파일이 없습니다", "未勾選檔案")))
                }
                plan.route == SaveRoute.INSTANT && willCreateFolder -> saveIntoNewFolder(target, toSave).map { it.createdIds }
                plan.route == SaveRoute.INSTANT -> saveInstantOrOffline(target, toSave)
                else -> packSave(target, toSave).map { null }
            }
        } finally {
            isSaving = false
        }
    }

    private suspend fun submitWhole(target: PikoPathBreadcrumb): Result<Unit> {
        if (!canReceiveAt(target)) return Result.failure(IllegalStateException(errorMessage))
        submittingOfflineAt = target
        acceptSave()
        return try {
            instantRepo.enqueueOfflineTask(submittedUrl(), target.id, target.name, folderNameToSave.ifBlank { tr("离线下载", "Cloud download", "クラウドダウンロード", "클라우드 다운로드", "離線下載") }, saveAccount)
                .map { }
                .onSuccess { instantAttemptId?.let(saveRecords::forgetAttempt); instantAttemptId = null; saveIssue = null }
                .reportSaveFailure()
        } finally {
            submittingOfflineAt = null
        }
    }

    private fun scheduleResolve(debounce: Boolean = true) {
        val magnet = extractLinks(input).singleOrNull()?.uri
        if (magnet == resolvedKey) return
        resolvedKey = magnet
        resolveJob?.cancel()
        resolution = null
        shareTree = null
        tree = null
        canonical = null
        autoExcluded = emptyMap()
        selectionState = CompactIndexSelection.EMPTY
        subtitleIndexSet = emptySet()
        sourceSelectionEdited = false
        selectionPicked = false
        errorMessage = null
        isUnindexed = false
        needsSharePassCode = false
        contentMissing = false
        if (magnet == null) return
        resolveJob = scope.launch {
            if (debounce) delay(AUTO_RESOLVE_DEBOUNCE_MS)
            isResolving = true
            try {
                val linkKind = when {
                    findShareLink(magnet) != null -> "share"
                    magnet.startsWith("ed2k://", true) -> "ed2k"
                    magnet.startsWith("http", true) -> "http"
                    normalizeMagnet(magnet) != null -> "magnet"
                    else -> "unknown"
                }
                shared.resolvePermits.withPermit {
                    when (linkKind) {
                        "share" -> resolveShare(magnet)
                        "ed2k" -> Result.success(dev.piko.shared.data.ed2kResource(magnet))
                        "http" -> instantRepo.probeHttpResource(magnet)
                        "magnet" -> instantRepo.resolve(magnet)
                        else -> Result.success(null)
                    }
                }
                    .onSuccess { data -> applyResolution(data) }
                    .onFailure { err ->
                        needsSharePassCode = (err as? io.github.nihildigit.pikpak.ShareUnavailableException)?.needsPassCode == true
                        if (!needsSharePassCode) {
                            PikoLog.w(TAG, "Failed to resolve $linkKind link", err)
                            errorMessage = dev.piko.shared.notice.PikoErrorMapper.failure(tr("解析", "Resolve", "解析", "분석", "解析"), err)
                        }
                    }
            } finally {
                isResolving = false
                isAnalyzing = false
            }
        }
    }

    private suspend fun applyResolution(data: MagnetResolutionResult?) {
        if (data == null) {
            isUnindexed = true
            errorMessage = tr("云端未收录，可使用离线下载", "Not indexed in the cloud; cloud download available", "クラウドに未収録です。クラウドダウンロードを利用できます", "클라우드에 미등록된 항목입니다. 클라우드 다운로드를 이용할 수 있습니다", "雲端未收錄，可使用離線下載")
            return
        }
        if (isLazyShareMode) {
            tree = null
            canonical = null
            autoExcluded = emptyMap()
            subtitleIndexSet = emptySet()
            folderNameEdited = false
            resolution = data
            expandedGroups.clear()
            showsOnlyUnindexed = false
            folderName = data.resource.name
            selectionState = CompactIndexSelection.EMPTY
            selectionPicked = false
            if (isRoot) scope.launch { refreshRemainingBytes() }
            return
        }
        isAnalyzing = true
        val parse = preferences.nameParsingFlow.first() && data.items.size <= LARGE_ANALYSIS_THRESHOLD
        val inputs = data.items.map { MediaFileInput(it.file.path, it.file.size) }
        val excluded = withContext(Dispatchers.Default) {
            autoExcludedImportFiles(data.items.map { it.file.path })
        }
        val built = withContext(Dispatchers.Default) {
            if (parse) buildInstantTree(inputs, data.resource.name) else buildRawInstantTree(inputs, data.resource.name)
        }
        val names = if (parse) withContext(Dispatchers.Default) { canonicalNamesOf(data) } else null
        tree = built
        canonical = names
        autoExcluded = excluded
        subtitleIndexSet = built.rows.flatMapTo(HashSet()) { it.subtitleIndices }
        folderNameEdited = false
        resolution = data
        expandedGroups.clear()
        showsOnlyUnindexed = false
        folderName = built.folderName
        val initialSel = data.items.indices.filterTo(HashSet()) { it !in excluded }
        selectionState = CompactIndexSelection.fromSet(data.items.size, initialSel)
        selectionPicked = false
        if (isRoot) scope.launch { refreshRemainingBytes() }
    }

    private suspend fun refreshRemainingBytes(): Long? {
        driveRepo.getQuota().onSuccess { response ->
            remainingBytes = response.quota.takeIf { it.limitBytes > 0 }?.remainingBytes
            shared.updateAccount(driveRepo.isFreeAccount(), response)
        }.logFailure(TAG, "Failed to query storage quota; ${remainingBytes?.let { "retaining cached $it bytes" } ?: "no cached quota"}")
        return remainingBytes
    }
    private fun referenceSource(): String? = findShareLink(input)?.let { it + if (sharePassCode.isNotBlank()) "?pwd=$sharePassCode" else "" } ?: resolvedKey

    private fun submittedUrl(): String = normalizedMagnet ?: extractLinks(input).singleOrNull()?.uri ?: input.trim()

    private suspend fun followDriveFolder() {
        combine(
            saveTargetContext.folders,
            shared.targetHeld,
            snapshotFlow { isSaving || hasPendingOfflineSubmission || batch?.rows?.any { it.state.hasPendingOfflineSubmission } == true },
        ) { folder, held, busy -> folder to (held || busy) }
            .distinctUntilChanged()
            .collectLatest { (folder, held) ->
                if (held || shared.targetChosen) return@collectLatest
                val resolved = targetFor(folder)
                if (!shared.targetChosen && !shared.targetHeld.value) target = resolved
            }
    }

    private suspend fun resolveTarget(): PikoPathBreadcrumb = targetFor(saveTargetContext.currentFolder())

    private suspend fun targetFor(folder: PikoPathBreadcrumb): PikoPathBreadcrumb {
        if (folder.id.isEmpty() || !driveRepo.isFolderGone(folder.id)) {
            targetNotice = null
            return folder
        }
        PikoLog.i(TAG, "Save target folder ${logFolder(folder.id)} no longer exists; falling back to My Packs")
        targetNotice = tr("原目标文件夹已不存在，已改为保存至 My Packs", "Destination folder no longer exists; saving to My Packs instead", "保存先フォルダーが存在しないため、My Packsに保存します", "대상 폴더가 존재하지 않아 My Packs에 저장합니다", "原目標資料夾已不存在，已改為儲存至 My Packs")
        return driveRepo.getOrCreateMyPacksFolder().logFailure(TAG, "Failed to resolve My Packs fallback folder; falling back to root")
            .getOrDefault(PikoPathBreadcrumb("", "My Packs"))
    }

    private suspend fun instantSave(
        target: PikoPathBreadcrumb,
        toSave: List<InstantFileItem>,
        naming: SaveNaming,
        keepStructure: Boolean,
        targetIsFreshFolder: Boolean = false,
    ): Result<List<String>> = rawInstantSave(target, toSave, naming, keepStructure, targetIsFreshFolder).reportSaveFailure()

    private suspend fun rawInstantSave(
        target: PikoPathBreadcrumb,
        toSave: List<InstantFileItem>,
        naming: SaveNaming,
        keepStructure: Boolean,
        targetIsFreshFolder: Boolean = false,
    ): Result<List<String>> {
        if (!startInstantAttempt(target, toSave, naming.folderNameToSave, names = naming.fileNames, keepStructure = keepStructure)) return Result.failure(IllegalStateException(errorMessage))
        return executeInstant(
            plan = InstantRetryPlan(target, toSave.toList(), naming.fileNames.toMap(), keepStructure, InstantSaveReceipt(requireNotNull(saveAccount), target.id)),
            submitted = toSave,
            targetIsFreshFolder = targetIsFreshFolder,
        )
    }

    private fun startInstantAttempt(target: PikoPathBreadcrumb, files: List<InstantFileItem>, title: String,
        containerName: String? = savedContainer?.name, names: Map<String, String> = emptyMap(), keepStructure: Boolean = false): Boolean {
        if (!canReceiveAt(target)) return false
        val account = saveAccount?.takeIf { it == driveRepo.currentAccount } ?: return false
        if (saveRecords.pendingConflict(account, saveParent?.id ?: target.id, files.map { it.file }, excluding = instantAttemptId,
                containerName = containerName, names = names, keepStructure = keepStructure)) {
            errorMessage = tr("目标位置已有进行中的保存任务，请稍后再试", "A save to this destination is already running", "同じ保存先への保存が進行中です", "같은 대상에 저장이 진행 중입니다", "目標位置已有進行中的儲存任務，請稍後再試")
            return false
        }
        instantAttemptId = saveRecords.beginAttempt(account, title, target, files.map { it.file }, instantAttemptId,
            containerName = containerName, names = names, keepStructure = keepStructure, reference = effectiveSaveAsReference)
        if (instantAttemptId != null) { shared.targetHeld.value = true; acceptSave() }
        return instantAttemptId != null
    }

    private suspend fun executeInstant(
        plan: InstantRetryPlan,
        submitted: List<InstantFileItem>,
        targetIsFreshFolder: Boolean = false,
    ): Result<List<String>> {
        val account = requireNotNull(saveAccount)
        val attemptId = instantAttemptId
        if (attemptId != null) {
            saveRecords.tryClaimExecution(account, attemptId)
        }
        val execution = try {
            InstantSaveExecutor(instantRepo, driveRepo, account).execute(
                plan, submitted, targetIsFreshFolder, effectiveSaveAsReference, previewedIds.toMap(),
                referenceSource(), normalizedMagnet ?: findShareLink(input), saveParent?.id,
                attemptId = attemptId,
                title = savedContainer?.name ?: plan.target.name,
                containerName = savedContainer?.name,
                onProgress = { done, total, status, detail ->
                    if (attemptId != null) {
                        saveRecords.updateAttemptProgress(
                            id = attemptId,
                            account = account,
                            done = done,
                            total = total,
                            status = status,
                            detail = detail,
                        )
                    }
                },
            )
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            instantAttemptId?.let { saveRecords.dismissRunningAttempt(it, account) }
            instantAttemptId = null
            throw cancelled
        } finally {
            if (attemptId != null) {
                saveRecords.releaseExecution(account, attemptId)
            }
        }
        val result = execution.response
        val receipt = execution.receipt
        if (!effectiveSaveAsReference) submitted.filter { it.file.path in execution.confirmedPaths }
            .forEach { item -> item.file.gcid?.let(previewedIds::remove) }
        instantAttemptId?.let { saveRecords.finishAttempt(it, receipt) }
        val complete = receipt.confirmed.keys.containsAll(plan.files.filter { it.file.gcid != null }.map { it.file.path })
        return if (complete) {
            saveIssue = null
            instantRetry = null
            Result.success(plan.files.filter { it.file.gcid != null }.map { receipt.confirmed.getValue(it.file.path) })
        } else {
            saveIssue = receipt
            val missing = result.exceptionOrNull() is InstantContentUnavailableException && plan.files.size == 1
            instantRetry = if (missing) null else plan.copy(receipt = receipt)
            if (missing) result else Result.failure(InstantSaveIncomplete(receipt, result.exceptionOrNull() ?: IllegalStateException(tr("部分文件保存失败", "Some files failed to save", "一部のファイルを保存できませんでした", "일부 파일 저장에 실패했습니다", "部分檔案儲存失敗"))))
        }
    }

    internal fun retrySubmittedAttempt(): Boolean {
        if (!saveScope.isActive || isSaving || retryFileCount == 0 || saveAccount != driveRepo.currentAccount) return false
        isSaving = true
        saveScope.launch {
            try {
                val destination = requireNotNull(instantRetry).target
                resumeInstant().onSuccess { _outcomes.emit(InstantSaveOutcome.InstantSaved(it, destination)) }
            } finally { isSaving = false }
        }
        return true
    }

    private suspend fun resumeInstant(): Result<List<String>> {
        val plan = instantRetry ?: return Result.failure(IllegalStateException(tr("没有可重试的保存", "No saves to retry", "再試行できる保存がありません", "다시 시도할 저장 작업이 없습니다", "沒有可重試的儲存")))
        if (!canReceiveAt(plan.target)) return Result.failure(IllegalStateException(errorMessage))
        val remaining = plan.files.filter { it.file.path in (plan.receipt.failed + plan.receipt.notAttempted) }
        if (remaining.isEmpty()) return Result.failure(IllegalStateException(tr("没有需要重试的文件", "No failed files to retry", "再試行するファイルがありません", "다시 시도할 파일이 없습니다", "沒有需要重試的檔案")))
        instantAttemptId?.let { id -> saveRecords.beginAttempt(requireNotNull(saveAccount), plan.target.name, plan.target, plan.files.map { it.file }, id) }
        return executeInstant(plan, remaining).onSuccess { ids ->
            val container = savedContainer
            if (container == null) recordSingleEntry(plan.target, plan.files, ids) else {
                saveRecords.add(container.name, ids.size, plan.files.sumOf { it.file.size }, saveParent?.name ?: plan.target.name,
                    locateId = container.id, id = instantAttemptId, expectedAccount = saveAccount)
                instantAttemptId = null
            }
            savedContainer = null
            saveParent = null
        }.reportSaveFailure()
    }

    private suspend fun saveInstantOrOffline(
        target: PikoPathBreadcrumb,
        toSave: List<InstantFileItem>,
    ): Result<List<String>?> {
        val naming = SaveNaming(toSave)
        val instant = rawInstantSave(target, toSave, naming, keepStructure = false)
        val missing = instant.exceptionOrNull() as? InstantContentUnavailableException
        if (items.size == 1 && missing != null) {
            if (shared.account.value.free) {
                PikoLog.i(TAG, "Single-file instant save unavailable in cloud; awaiting user confirmation for cloud download (target=${logFolder(target.id)})")
                contentMissing = true
                errorMessage = tr("云端未收录此文件，请使用离线下载", "File not indexed in the cloud. Use cloud download", "クラウドに未収録のファイルです。クラウドダウンロードを利用してください", "클라우드에 등록되지 않은 파일입니다. 클라우드 다운로드를 이용해 주세요", "雲端未收錄此檔案，請使用離線下載")
                return Result.failure(missing)
            }
            PikoLog.i(TAG, "Single-file instant save unavailable in cloud; falling back to cloud download (target=${logFolder(target.id)})")
            return submitWhole(target).map { null }
        }
        return instant.onSuccess { ids -> recordSingleEntry(target, toSave, ids) }.reportSaveFailure()
    }

    private fun recordSingleEntry(target: PikoPathBreadcrumb, toSave: List<InstantFileItem>, ids: List<String>) {
        val saved = toSave.filter { it.file.gcid != null }.zip(ids)
        val (main, mainId) = saved.maxByOrNull { (item, _) -> item.file.size } ?: return
        saveRecords.add(main.file.name, saved.size, saved.sumOf { (item, _) -> item.file.size }, target.name, locateId = mainId,
            id = instantAttemptId, expectedAccount = saveAccount)
        instantAttemptId = null
    }

    private fun <T> Result<T>.reportSaveFailure(): Result<T> {
        val offline = exceptionOrNull() as? OfflineSubmitException
        if (offline != null) {
            offlineWorkId = offline.workId
            errorMessage = offline.message
            return this
        }
        val incomplete = exceptionOrNull() as? InstantSaveIncomplete
        return if (incomplete == null) {
            reportFailure(
                TAG,
                tr("保存", "Save", "保存", "저장", "儲存"),
                "Failed to save link items (attempt=${instantAttemptId ?: "none"}, target=${logFolder(target?.id)})",
            ) { errorMessage = it }
        } else {
            val r = incomplete.receipt
            val causeMessage = incomplete.cause?.let {
                dev.piko.shared.notice.PikoErrorMapper.failure(tr("保存", "Save", "保存", "저장", "儲存"), it)
            }
            errorMessage = if (r.confirmed.isEmpty() && causeMessage != null) causeMessage else r.message
            logFailure(
                TAG,
                "Instant save finished with partial failure (attempt=${instantAttemptId ?: "none"}, target=${logFolder(r.targetId)}, " +
                    "confirmed=${r.confirmed.size}, failed=${r.failed.size}, notAttempted=${r.notAttempted.size})",
            )
        }
    }

    private suspend fun packSave(target: PikoPathBreadcrumb, toSave: List<InstantFileItem>): Result<Unit> {
        if (resolution?.resource?.truncated != false) {
            PikoLog.i(TAG, "Rejected offline pack submission: catalog is truncated (target=${logFolder(target.id)}, listedFiles=${items.size})")
            errorMessage = tr("文件清单不完整，无法提交自动裁剪的整包离线下载", "Incomplete file list; cannot submit a full cloud download with automatic trimming", "ファイル一覧が不完全なため、自動整理付きの一括クラウドダウンロードを送信できません", "파일 목록이 불완전하여 자동 정리 전체 클라우드 다운로드를 제출할 수 없습니다", "檔案清單不完整，無法提交自動裁剪的整包離線下載")
            return Result.failure(IllegalStateException(errorMessage))
        }
        if (!canReceiveAt(target)) return Result.failure(IllegalStateException(errorMessage))
        val allItems = items
        val packBytes = allItems.sumOf { it.file.size }
        submittingOfflineAt = target
        acceptSave()
        return try {
            packTracker.submit(
                url = submittedUrl(),
                targetId = target.id,
                folderName = driveFolderName(folderNameToSave),
                keep = toSave.map { it.file.path }.toSet(),
                totalFiles = allItems.size,
                totalBytes = packBytes,
                keptBytes = toSave.sumOf { it.file.size },
            )
                .map { }
                .reportSaveFailure()
        } finally {
            submittingOfflineAt = null
        }
    }

    private fun canReceiveAt(target: PikoPathBreadcrumb): Boolean {
        if (saveAccount == null || driveRepo.currentAccount != saveAccount || !saveScope.isActive) {
            errorMessage = tr("当前保存会话已结束", "This save session has ended", "保存セッションは終了しました", "현재 저장 세션이 종료되었습니다", "目前的儲存工作階段已結束")
            return false
        }
        val blocked = saveTargetContext.availability(target.id) as? dev.piko.shared.presentation.ActionAvailability.Blocked
        if (blocked != null) { errorMessage = blocked.reason; return false }
        return true
    }

    companion object {
        private const val TAG = "Instant"
        private const val AUTO_RESOLVE_DEBOUNCE_MS = 350L
        private const val BATCH_INDEX_STRIDE = 1_000_000
        private const val LARGE_ANALYSIS_THRESHOLD = 2_000

        private fun canonicalNamesOf(data: MagnetResolutionResult): CanonicalNames? {
            val files = data.items.map { it.file }
            val inputs = files.map { AvNamingItem(it.name, group = it.path.substringBeforeLast('/', "")) }
            val titled = canonicalAvNames(inputs)
            if (titled.indices.none { titled[it] != files[it].name }) return null
            val bare = canonicalAvNames(inputs) { _, _ -> false }
            val codes = titled.map { parseMediaName(it).av?.code }
            val videos = files.map { file -> parseMediaName(file.name).takeIf { it.fileKind == FileKind.VIDEO }?.av }
            return CanonicalNames(titled, bare, codes, videos)
        }

        private fun fileNameIn(names: CanonicalNames, index: Int, folderCode: String?, original: String): String {
            val inNamedFolder = names.codes.getOrNull(index)?.let { it == folderCode } == true
            return (if (inNamedFolder) names.bare else names.titled).getOrNull(index) ?: original
        }

        fun normalizeMagnet(raw: String): String? = extractLinks(raw).singleOrNull()?.takeIf { it.isMagnet }?.uri

        fun findShareLink(text: String): String? {
            val webId = SHARE_LINK.find(text)?.groupValues?.get(1)
            val appId = SHARE_APP_LINK.findAll(text).firstNotNullOfOrNull { link ->
                SHARE_ID.find(link.value)?.groupValues?.get(1)
            }
            return (webId ?: appId)?.let { "https://mypikpak.com/s/$it" }
        }

        fun findSharePassCode(text: String): String? =
            SHARE_QUERY_PASS_CODE.find(text)?.groupValues?.get(1)
                ?: SHARE_PASS_CODE.find(text)?.groupValues?.get(1)

        private val SHARE_LINK = Regex("""https?://(?:[A-Za-z0-9-]+\.)*(?:mypikpak\.com|mypikpak\.net|pikpak\.me|pikpakdrive\.com|pickpackapp\.com)/s/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
        private val SHARE_APP_LINK = Regex("""pikpakapp://[^\s/?#]+/drive/share_watch\?[^\s#]*""", RegexOption.IGNORE_CASE)
        private val SHARE_ID = Regex("""[?&]share_id=([A-Za-z0-9_-]+)(?=[&#\s]|$)""", RegexOption.IGNORE_CASE)
        private val SHARE_QUERY_PASS_CODE = Regex("""[?&](?:pwd|passcode|pass_code)=([A-Za-z0-9]{4,10})(?=[&#\s]|$)""", RegexOption.IGNORE_CASE)
        private val SHARE_PASS_CODE = Regex("""(?<![A-Za-z0-9_?&])(?:提取码|密码|访问码|pwd|passcode|pass_code)(?:\s*[:：=]\s*|\s+)([A-Za-z0-9]{4,10})(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
    }
}
