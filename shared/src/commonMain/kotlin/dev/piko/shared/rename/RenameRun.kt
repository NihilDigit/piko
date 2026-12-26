package dev.piko.shared.rename

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.piko.shared.data.DriveChangeJournal
import dev.piko.shared.data.LocalLocation
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.runSuspendCatching
import dev.piko.shared.data.DriveWriteAccess
import dev.piko.shared.data.DriveChange
import dev.piko.shared.data.VaultEdit
import dev.piko.shared.data.VaultEdits
import dev.piko.shared.data.VaultEntry
import dev.piko.shared.data.VaultOp
import dev.piko.shared.data.VirtualVaultLocation
import io.github.nihildigit.pikpak.PikPakException
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logEntry
import dev.piko.shared.log.logFailure
import dev.piko.shared.log.logFolder
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Executes independent steps concurrently, with a barrier between dependency waves.
 *
 * When [access] is non-null, requests are bound to the originating account client, each item's current state is verified
 * before renaming, transport failures are reconciled against remote detail to distinguish confirmed vs [unconfirmed]
 * renames, subsequent waves halt if [unconfirmed] is non-empty, and per-item [DriveChange.Renamed] events are published.
 * When [access] is null (used by [BatchRenameState] and `InstantTitleFill`), steps delegate directly to
 * `driveRepo.rename(..., notifyChange = false)` without pre-check or post-timeout detail verification, and touched parent
 * folders are refreshed or invalidated in `finally` (callers may also refresh/invalidate in their own `finally` when
 * handling cancellation or zero-step failures).
 */
class RenameRun(private val driveRepo: PikoDriveRepository, private val tag: String, private val access: DriveWriteAccess? = null) {
    /** 要改名的项数，与已处理的项数（含失败）。 */
    var total by mutableStateOf(0)
        private set
    var processed by mutableStateOf(0)
        private set

    /** 已完成的临时交换步数与失败后回退回原名的步数（供诊断日志区分真实改名与净零回滚）。 */
    var swapsExecuted: Int = 0
        private set
    var rolledBack: Int = 0
        private set

    /** 改名失败的项，成功的不回滚。 */
    val failures = mutableStateListOf<RenameRow>()

    /** 成功的每一步，按执行顺序，撤销时倒着改回去。临时名称的那一步也在里面，撤销时同样倒着经过它。 */
    val renamed = mutableListOf<DriveChangeJournal.Renamed>()

    /** 已确认写入的归档清单批量改名反向编辑，按目录归并。 */
    val vaultReverts = linkedMapOf<String, VaultEdit>()

    /** 已确认写入的引用账本（AccountVaultLedger）批量改名反向操作。 */
    val ledgerRevertOps = mutableListOf<VaultOp>()

    private enum class StepPhase(val label: String) {
        SWAP("swap"),
        FINAL("final"),
        ROLLBACK("rollback"),
    }

    private fun isLedgerOrVaultId(id: String): Boolean =
        VaultEntry.isVaulted(id) || VirtualVaultLocation.isVirtualFolder(id)

    suspend fun execute(plan: RenamePlan) {
        val targets = plan.rows.associateBy { it.source.id }
        val vaultedRows = plan.rows.filter { it.isChanged && it.problem == null && isLedgerOrVaultId(it.source.id) }
        val localWaves = plan.waves.mapNotNull { wave ->
            wave.steps.filter { LocalLocation.isLocal(it.source.id) }.takeIf { it.isNotEmpty() }?.let(::RenameWave)
        }
        val realWaves = plan.waves.mapNotNull { wave ->
            wave.steps.filterNot { isLedgerOrVaultId(it.source.id) || LocalLocation.isLocal(it.source.id) }.takeIf { it.isNotEmpty() }?.let(::RenameWave)
        }
        total = plan.changeCount
        processed = 0
        swapsExecuted = 0
        rolledBack = 0
        failures.clear()
        renamed.clear()
        vaultReverts.clear()
        ledgerRevertOps.clear()
        val failedIds = mutableSetOf<String>()
        val completedIds = mutableSetOf<String>()
        val occupied = mutableSetOf<Pair<String, String>>()
        val currentNames = plan.rows.associate { it.source.id to (it.source.parentId to it.source.name) }.toMutableMap()
        val limit = Semaphore(16)
        try {
            for (wave in realWaves) {
                // Workers report progress immediately; results commit in plan order, including on cancellation.
                val outcomes = arrayOfNulls<StepResult>(wave.steps.size)
                val waveStartProcessed = processed
                val progressLock = Mutex()
                var inWaveDone = 0
                try {
                    coroutineScope {
                        wave.steps.mapIndexed { index, step -> async {
                            limit.withPermit {
                                val targetRow = targets.getValue(step.source.id)
                                val isSwap = step.to != targetRow.newName
                                val outcome = when {
                                    step.source.id in failedIds -> null
                                    (step.source.parentId to step.to) in occupied -> {
                                        PikoLog.w(
                                            tag,
                                            "Skipped rename for ${logEntry(step.source.id, step.from, step.source.isFolder)} " +
                                                "in ${logFolder(step.source.parentId)}: target slot occupied after earlier failure",
                                        )
                                        StepResult(false)
                                    }
                                    else -> renameStep(step, if (isSwap) StepPhase.SWAP else StepPhase.FINAL)
                                }
                                outcomes[index] = outcome
                                if (outcome != null && (!outcome.success || !isSwap)) {
                                    progressLock.withLock {
                                        inWaveDone++
                                        processed = waveStartProcessed + inWaveDone
                                    }
                                }
                            }
                        } }.awaitAll()
                    }
                } finally {
                    processed = waveStartProcessed
                    wave.steps.forEachIndexed { index, step ->
                        val outcome = outcomes[index] ?: return@forEachIndexed
                        val id = step.source.id
                        val row = targets.getValue(id)
                        val isSwap = step.to != row.newName
                        renamed += outcome.renamed
                        if (outcome.success) {
                            currentNames[id] = step.source.parentId to step.to
                            if (isSwap) swapsExecuted++
                        }
                        if (!outcome.success) {
                            failedIds += id
                            occupied += step.source.parentId to step.from
                            failures += row
                        }
                        if (!outcome.success || !isSwap) processed++
                        if (outcome.success && !isSwap) completedIds += id
                    }
                }
                // Restore a temporary name only if its original slot is still free.
                wave.steps.forEachIndexed { index, step ->
                    if (outcomes[index]?.success == false && step.from != step.source.name) {
                        val slotTaken = (step.source.parentId to step.source.name) in currentNames.values
                        if (slotTaken) {
                            PikoLog.w(
                                tag,
                                "Temporary swap name retained on ${logEntry(step.source.id, step.from, step.source.isFolder)} " +
                                    "in ${logFolder(step.source.parentId)}: originalSlotTaken=true",
                            )
                        } else {
                            val restored = renameStep(step.copy(to = step.source.name), StepPhase.ROLLBACK)
                            renamed += restored.renamed
                            if (restored.success) {
                                rolledBack++
                                occupied -= step.source.parentId to step.from
                                occupied += step.source.parentId to step.source.name
                                currentNames[step.source.id] = step.source.parentId to step.source.name
                                PikoLog.i(
                                    tag,
                                    "Rolled back temporary swap name for ${logEntry(step.source.id, step.source.name, step.source.isFolder)} " +
                                        "in ${logFolder(step.source.parentId)}",
                                )
                            } else {
                                PikoLog.w(
                                    tag,
                                    "Failed to roll back temporary swap name on ${logEntry(step.source.id, step.from, step.source.isFolder)} " +
                                        "in ${logFolder(step.source.parentId)}",
                                )
                            }
                        }
                    }
                }
            }
            if (localWaves.isNotEmpty()) {
                executeLocalWaves(localWaves, targets, failedIds, completedIds, occupied, currentNames)
            }
            if (vaultedRows.isNotEmpty()) {
                val store = access?.vault ?: driveRepo.vault
                val ownerAccount = access?.account ?: driveRepo.currentAccount
                val ledger = access?.vaultLedger ?: driveRepo.vaultLedger
                val (ledgerRows, legacyStoreRows) = if (ledger != null && ownerAccount != null) {
                    vaultedRows.partition { row ->
                        val nodeKey = VirtualVaultLocation.nodeIdOf(row.source.id)
                            ?: VaultEntry.entryIdOf(row.source.id)
                            ?: row.source.id
                        ledger.nodeOf(nodeKey) != null || VirtualVaultLocation.isVirtualFolder(row.source.id)
                    }
                } else {
                    emptyList<RenameRow>() to vaultedRows
                }

                if (ledger != null && ownerAccount != null && ledgerRows.isNotEmpty()) {
                    val nowStamp = kotlin.time.Clock.System.now().toEpochMilliseconds()
                    val ops = ArrayList<VaultOp>(ledgerRows.size)
                    val undoOps = ArrayList<VaultOp>(ledgerRows.size)
                    val validRows = ArrayList<Pair<String, RenameRow>>(ledgerRows.size)
                    val confirmedStars = LinkedHashMap<String, String>()
                    for (row in ledgerRows) {
                        val nodeKey = VirtualVaultLocation.nodeIdOf(row.source.id)
                            ?: VaultEntry.entryIdOf(row.source.id)
                        val node = nodeKey?.let(ledger::nodeOf)
                        if (nodeKey == null || node == null) {
                            failures += row
                            processed++
                            continue
                        }
                        if (node.name != row.newName) {
                            ops += VaultOp.RenameNode(nodeKey, row.newName, nowStamp)
                            undoOps += VaultOp.RenameNode(nodeKey, node.name, nowStamp + 1)
                        }
                        if (!node.isFolder) {
                            confirmedStars[nodeKey] = row.newName
                        }
                        validRows += nodeKey to row
                    }
                    if (ops.isNotEmpty()) {
                        val applied = ledger.applyLocalOps(ownerAccount, ops, nowStamp)
                        if (applied.isSuccess) {
                            validRows.forEach { (_, row) ->
                                completedIds += row.source.id
                                processed++
                            }
                            if (confirmedStars.isNotEmpty()) {
                                driveRepo.vaultStars.renameEntries(confirmedStars, expectedAccount = ownerAccount)
                            }
                            ledgerRevertOps += undoOps
                            val touched = applied.getOrThrow()
                            if (touched.isNotEmpty()) {
                                driveRepo.applyChange(DriveChange.ContentsChanged(touched))
                            }
                        } else {
                            applied.logFailure(tag, "Ledger batch rename failed (items=${validRows.size})")
                            failures += validRows.map { it.second }
                            processed += validRows.size
                        }
                    } else {
                        validRows.forEach { (_, row) ->
                            completedIds += row.source.id
                            processed++
                        }
                    }
                }

                val vaultedByFolder = legacyStoreRows.groupBy { it.source.parentId }
                for ((folderId, folderRows) in vaultedByFolder) {
                    if (VirtualVaultLocation.isVirtualFolder(folderId)) {
                        failures += folderRows
                        processed += folderRows.size
                        continue
                    }
                    val rowsByEntryId = LinkedHashMap<String, RenameRow>(folderRows.size)
                    val targetNames = LinkedHashMap<String, String>(folderRows.size)
                    val invalidRows = ArrayList<RenameRow>()
                    for (row in folderRows) {
                        val entryId = VaultEntry.entryIdOf(row.source.id)
                        if (entryId == null) {
                            invalidRows += row
                        } else {
                            rowsByEntryId[entryId] = row
                            targetNames[entryId] = row.newName
                        }
                    }
                    if (invalidRows.isNotEmpty()) {
                        failures += invalidRows
                        processed += invalidRows.size
                    }
                    if (targetNames.isEmpty()) continue
                    val write = store.update(folderId, VaultEdits.renameAll(targetNames))
                    if (write.isSuccess) {
                        val applied = write.getOrThrow()
                        val beforeById = applied.before.associateBy { it.id }
                        val afterById = applied.after.associateBy { it.id }
                        val prevNames = LinkedHashMap<String, String>()
                        val confirmedStars = LinkedHashMap<String, String>()
                        for ((entryId, row) in rowsByEntryId) {
                            val afterEntry = afterById[entryId]
                            if (afterEntry != null && afterEntry.name == row.newName) {
                                completedIds += row.source.id
                                confirmedStars[entryId] = row.newName
                                val oldName = beforeById[entryId]?.name ?: row.source.name
                                if (oldName != row.newName) prevNames[entryId] = oldName
                            } else {
                                failures += row
                            }
                            processed++
                        }
                        if (confirmedStars.isNotEmpty()) {
                            driveRepo.vaultStars.renameEntries(confirmedStars, expectedAccount = ownerAccount)
                        }
                        if (prevNames.isNotEmpty()) {
                            vaultReverts[folderId] = VaultEdits.renameAll(prevNames)
                        }
                    } else {
                        write.logFailure(tag, "Vault batch rename failed in ${logFolder(folderId)} (items=${targetNames.size})")
                        failures += rowsByEntryId.values
                        processed += rowsByEntryId.size
                    }
                }
            }
        } finally {
            val strandedSwaps = currentNames.count { (id, loc) ->
                val row = targets[id]
                row != null && !isLedgerOrVaultId(id) && loc.second != row.source.name && loc.second != row.newName
            }
            if (strandedSwaps > 0) {
                PikoLog.w(tag, "Rename run ended with $strandedSwaps item(s) still holding temporary swap names")
            }
            if (access == null && renamed.isNotEmpty()) {
                val touched = plan.rows.filterNot { isLedgerOrVaultId(it.source.id) }.mapTo(HashSet()) { it.source.parentId }
                if (touched.isNotEmpty()) {
                    if (failures.isEmpty()) {
                        driveRepo.notifyFoldersRefreshed(touched)
                    } else {
                        driveRepo.applyChange(DriveChange.ContentsChanged(touched))
                    }
                }
            }
        }
    }

    val succeeded: Int get() = processed - failures.size

    private data class StepResult(
        val success: Boolean,
        val renamed: List<DriveChangeJournal.Renamed> = emptyList(),
    )

    /**
     * 本地挂载批量重命名按路径深度自底向上执行（先子项后父目录），保证改名时祖先路径始终有效，
     * 且撤销按倒序（先父目录后子项）回放时每条记录的 [LocalLocation.id] 都精确有效。
     */
    private suspend fun executeLocalWaves(
        localWaves: List<RenameWave>,
        targets: Map<String, RenameRow>,
        failedIds: MutableSet<String>,
        completedIds: MutableSet<String>,
        occupied: MutableSet<Pair<String, String>>,
        currentNames: MutableMap<String, Pair<String, String>>,
    ) {
        val currentLocalId = HashMap<String, String>()
        val touchedLocalFolders = HashSet<String>()
        suspend fun rollbackSwapIfNeeded(step: RenameStep) {
            if (step.from == step.source.name) return
            val sourceId = step.source.id
            val slotTaken = (step.source.parentId to step.source.name) in currentNames.values
            if (slotTaken) return
            val activeId = currentLocalId[sourceId] ?: sourceId
            val rollback = runSuspendCatching { driveRepo.localMounts.rename(activeId, step.source.name, notifyChange = false) }
            if (rollback.isSuccess) {
                val rolledLoc = rollback.getOrThrow()
                currentLocalId[sourceId] = rolledLoc.id
                rolledBack++
                occupied -= step.source.parentId to step.from
                occupied += step.source.parentId to step.source.name
                currentNames[sourceId] = step.source.parentId to step.source.name
                renamed += DriveChangeJournal.Renamed(rolledLoc.id, step.from, step.source.name)
                touchedLocalFolders += step.source.parentId
            }
        }
        val allSteps = localWaves.flatMapIndexed { waveIdx, wave ->
            wave.steps.map { step ->
                val depth = LocalLocation.of(step.source.id)?.segments?.size ?: 0
                Triple(depth, waveIdx, step)
            }
        }
        val groupedByDepth = allSteps.groupBy { it.first }.entries.sortedByDescending { it.key }
        try {
            for ((_, depthItems) in groupedByDepth) {
                val byWave = depthItems.groupBy { it.second }.entries.sortedBy { it.key }
                for ((_, waveItems) in byWave) {
                    for ((_, _, step) in waveItems) {
                        val sourceId = step.source.id
                        val row = targets.getValue(sourceId)
                        val isSwap = step.to != row.newName
                        if (sourceId in failedIds) continue
                        if ((step.source.parentId to step.to) in occupied) {
                            failedIds += sourceId
                            occupied += step.source.parentId to step.from
                            failures += row
                            processed++
                            rollbackSwapIfNeeded(step)
                            continue
                        }
                        val activeId = currentLocalId[sourceId] ?: sourceId
                        val result = runSuspendCatching { driveRepo.localMounts.rename(activeId, step.to, notifyChange = false) }
                        if (result.isSuccess) {
                            val nextLoc = result.getOrThrow()
                            currentLocalId[sourceId] = nextLoc.id
                            currentNames[sourceId] = step.source.parentId to step.to
                            renamed += DriveChangeJournal.Renamed(nextLoc.id, step.from, step.to)
                            touchedLocalFolders += step.source.parentId
                            if (step.source.isFolder) {
                                touchedLocalFolders += activeId
                                touchedLocalFolders += nextLoc.id
                            }
                            if (isSwap) swapsExecuted++ else {
                                processed++
                                completedIds += sourceId
                            }
                        } else {
                            val err = result.exceptionOrNull()
                            if (err is kotlinx.coroutines.CancellationException) throw err
                            PikoLog.w(tag, "Local rename failed for ${logEntry(sourceId, step.from, step.source.isFolder)}", err)
                            failedIds += sourceId
                            occupied += step.source.parentId to step.from
                            failures += row
                            processed++
                            rollbackSwapIfNeeded(step)
                        }
                    }
                }
            }
        } finally {
            driveRepo.localMounts.notifyChanged(touchedLocalFolders)
        }
    }

    private suspend fun renameStep(step: RenameStep, phase: StepPhase): StepResult {
        val (source, from, to) = step
        val id = source.id
        val bound = access
        var parentId = source.parentId
        val entryDesc = logEntry(id, from, source.isFolder)
        if (bound != null) {
            val current = bound.detail(id)
                .logFailure(tag, "Rename pre-check failed for $entryDesc in ${logFolder(parentId)} (phase=${phase.label})")
                .getOrNull() ?: return StepResult(false)
            if (current.trashed || current.name != from) {
                PikoLog.w(
                    tag,
                    "Rename pre-check rejected $entryDesc in ${logFolder(current.parentId)}: " +
                        "trashed=${current.trashed}, nameChanged=${current.name != from} (phase=${phase.label})",
                )
                return StepResult(false)
            }
            parentId = current.parentId
        }
        var result = bound?.rename(id, to) ?: driveRepo.rename(id, to, parentId, notifyChange = false)
        var retries = 0
        for (retry in 0 until 3) {
            val error = result.exceptionOrNull() as? PikPakException ?: break
            if (error.httpStatus != 429 && error.httpStatus !in 500..599) break
            retries = retry + 1
            delay(300L shl retry)
            result = bound?.rename(id, to) ?: driveRepo.rename(id, to, parentId, notifyChange = false)
        }
        val error = result.exceptionOrNull()
        val refused = error is PikPakException && error.httpStatus in setOf(400, 401, 403, 404, 409, 422)
        val observed = if (result.isFailure && bound != null && !refused) bound.detail(id).getOrNull()?.let {
            !it.trashed && it.name == to && it.parentId == parentId
        } == true else false
        val change = DriveChangeJournal.Renamed(id, from, to)
        if (result.isSuccess || observed) {
            if (observed) {
                PikoLog.i(
                    tag,
                    "Rename confirmed after transport failure: ${logEntry(id, to, source.isFolder)} in ${logFolder(parentId)} " +
                        "(phase=${phase.label}, retries=$retries, cause=${error?.let { it::class.simpleName } ?: "unknown"})",
                )
            }
            bound?.publish(DriveChange.Renamed(id, to, parentId))
            return StepResult(true, renamed = listOf(change))
        }
        result.logFailure(
            tag,
            "Rename failed: $entryDesc in ${logFolder(parentId)} (phase=${phase.label}, retries=$retries)",
        )
        return StepResult(false)
    }
}
