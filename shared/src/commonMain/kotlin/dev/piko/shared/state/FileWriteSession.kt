package dev.piko.shared.state

import dev.piko.shared.data.DriveChange
import dev.piko.shared.data.DriveChangeJournal
import dev.piko.shared.data.DriveWriteAccess
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.PikoPathBreadcrumb
import dev.piko.shared.i18n.tr
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFolder
import dev.piko.shared.notice.PikoErrorMapper
import dev.piko.shared.work.DurableCopyJobPayload
import dev.piko.shared.work.DurableCopyTask
import dev.piko.shared.work.WorkJobStatus
import io.github.nihildigit.pikpak.PikPakException
import io.github.nihildigit.pikpak.TaskPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.io.IOException
import kotlin.time.Clock

private val fileWriteIds = MutableStateFlow(0L)

/** 仅复制保留远端任务；普通编辑委托 Mutation 执行器。 */
class FileWriteSession(
    private val repository: PikoDriveRepository,
    private val scope: CoroutineScope,
    private val pollMillis: Long = 3_000,
) {
    private val executions = AccountExecutionScopes(repository, scope)
    private val _works = MutableStateFlow<List<FileWriteWork>>(emptyList())
    val works = _works.asStateFlow()
    private val _outcomes = MutableSharedFlow<FileWriteOutcome>(extraBufferCapacity = 16)
    val mutations = FileMutations(repository, scope)
    val outcomes = merge(_outcomes.asSharedFlow(), mutations.outcomes)
    suspend fun awaitResult(id: Long): FileWriteResult? {
        mutations.awaitResult(id)?.let { return it }
        if (works.value.none { it.id == id }) return null
        return works.first { all -> all.any { it.id == id && it.result != null } }.first { it.id == id }.result
    }
    private val jobs = MutableStateFlow<Map<Long, Job>>(emptyMap())

    init {
        val readyState = repository.durableStore?.readyState
        if (repository.workJournal != null && readyState != null) {
            scope.launch {
                readyState.collect { ready ->
                    if (ready != null) restoreDurableWorks(ready.account)
                }
            }
        }
    }

    internal fun submit(command: FileWriteCommand): Long? {
        val account = repository.currentAccount ?: return null
        val access = repository.writeAccess(account) ?: return null
        if (command !is FileWriteCommand.Copy) return mutations.submit(fileWriteIds.getAndUpdate { it + 1 } + 1, command.frozen())
        val dedupedCommand = command.copy(ids = command.ids.distinct())
        val work = FileWriteWork(fileWriteIds.getAndUpdate { it + 1 } + 1, account, dedupedCommand, now())
        _works.update { it + work }
        val persisted = persistCopyWork(
            work = work,
            submittedChunks = 0,
            submittingChunkIndex = null,
            confirmed = emptySet(),
            targetName = dedupedCommand.target.name,
            status = WorkJobStatus.IN_PROGRESS,
        )
        if (!persisted) {
            finishWork(
                current = work,
                command = dedupedCommand,
                confirmed = emptySet(),
                failureError = IOException("Durable work journal unavailable"),
                submittedChunks = 0,
            )
            return work.id
        }
        execute(work, access, initialSubmittedChunks = 0, interruptedSubmittingChunk = null, initialConfirmed = emptySet())
        return work.id
    }

    fun requestStop(id: Long): Boolean {
        val work = _works.value.firstOrNull { it.id == id } ?: return false
        if (!work.isRunning || work.account != repository.currentAccount) return false
        val updated = work.copy(stopping = true)
        _works.update { all -> all.map { if (it.id == id) updated else it } }
        val chunks = updated.command.ids.chunked(COPY_CHUNK_SIZE).size
        persistCopyWork(
            work = updated,
            submittedChunks = updated.copies.size.coerceAtMost(chunks),
            submittingChunkIndex = null,
            confirmed = updated.copies.filter { it.phase == TaskPhase.COMPLETE }.flatMapTo(HashSet()) { it.sources },
            targetName = updated.command.target.name,
            status = WorkJobStatus.IN_PROGRESS,
        )
        return true
    }

    fun forget(id: Long): Boolean {
        val work = _works.value.firstOrNull { it.id == id } ?: return false
        if (work.isRunning || jobs.value[id]?.isActive == true) return false
        if (work.result?.undoChangeIds.orEmpty().any {
            repository.changes.state.value.undo[it]?.status == DriveChangeJournal.UndoStatus.RUNNING
        }) return false
        _works.update { it.filterNot { item -> item.id == id } }
        return true
    }

    fun clear(account: String? = null) {
        mutations.clear(account)
        val ids = _works.value.filter { account == null || it.account == account }.mapTo(HashSet()) { it.id }
        jobs.getAndUpdate { all -> if (account == null) emptyMap() else all - ids }.filterKeys { account == null || it in ids }.values.forEach { it.cancel() }
        _works.update { all -> if (account == null) emptyList() else all.filterNot { it.account == account } }
    }

    private fun restoreDurableWorks(account: String) {
        val journal = repository.workJournal ?: return
        val access = repository.writeAccess(account) ?: return
        val activeIds = _works.value.filter { it.account == account }.mapTo(HashSet()) { it.id }
        val stored = journal.loadInProgressCopyJobs(account)
        for (payload in stored) {
            val numericId = payload.id.removePrefix("copy-").toLongOrNull() ?: (fileWriteIds.getAndUpdate { it + 1 } + 1)
            fileWriteIds.update { current -> maxOf(current, numericId) }
            if (numericId in activeIds) continue
            val targetName = payload.sourceParentById[TARGET_NAME_KEY].orEmpty()
            val preExistingTargetIds = payload.sourceParentById[PREEXISTING_IDS_KEY]?.let { raw ->
                if (raw.isEmpty()) emptySet() else raw.split(',').filterTo(HashSet()) { it.isNotEmpty() }
            }
            val command = FileWriteCommand.Copy(
                ids = payload.sourceIds.distinct(),
                target = PikoPathBreadcrumb(payload.destinationParentId, targetName),
            )
            val chunks = command.ids.chunked(COPY_CHUNK_SIZE)
            val restoredCopies = payload.copies.mapIndexed { idx, task ->
                val sources = chunks.getOrNull(idx) ?: command.ids
                FileCopyTask(
                    id = task.id,
                    sources = sources,
                    phase = if (task.finished) TaskPhase.COMPLETE else "",
                    progress = if (task.finished) 100 else 0,
                )
            }
            val work = FileWriteWork(
                id = numericId,
                account = account,
                command = command,
                createdAtMs = now(),
                phase = FileWritePhase.COPYING,
                stopping = payload.stopping,
                copies = restoredCopies,
            )
            val initialConfirmed = buildSet {
                addAll(payload.confirmedSourceIds)
                restoredCopies.filter { it.phase == TaskPhase.COMPLETE }.forEach { addAll(it.sources) }
            }
            _works.update { it + work }
            execute(
                initial = work,
                access = access,
                initialSubmittedChunks = payload.submittedChunks.coerceAtLeast(restoredCopies.size),
                interruptedSubmittingChunk = payload.submittingChunkIndex,
                initialConfirmed = initialConfirmed,
                initialPreExistingTargetIds = preExistingTargetIds,
            )
        }
    }

    private fun persistCopyWork(
        work: FileWriteWork,
        submittedChunks: Int,
        submittingChunkIndex: Int?,
        confirmed: Set<String>,
        targetName: String,
        status: WorkJobStatus,
        preExistingTargetIds: Set<String>? = null,
    ): Boolean {
        val journal = repository.workJournal ?: return true
        if (!journal.isPersistentFor(work.account)) return false
        val meta = buildMap {
            if (targetName.isNotEmpty()) put(TARGET_NAME_KEY, targetName)
            if (submittingChunkIndex != null && preExistingTargetIds != null) {
                put(PREEXISTING_IDS_KEY, preExistingTargetIds.joinToString(","))
            }
        }
        val payload = DurableCopyJobPayload(
            id = "copy-${work.id}",
            account = work.account,
            sourceIds = work.command.ids,
            sourceParentById = meta,
            destinationParentId = work.command.target.id,
            totalCount = work.command.ids.size,
            phase = work.phase.name,
            stopping = work.stopping,
            submittedChunks = submittedChunks,
            submittingChunkIndex = submittingChunkIndex,
            copies = work.copies.map { copy ->
                DurableCopyTask(
                    id = copy.id,
                    finished = copy.phase == TaskPhase.COMPLETE,
                )
            },
            confirmedSourceIds = confirmed.toList(),
        )
        return journal.saveCopyJob(payload, status = status)
    }

    private suspend fun reconcileInterruptedChunk(
        access: DriveWriteAccess,
        chunk: List<String>,
        targetParentId: String,
        preExistingTargetIds: Set<String>?,
    ): Pair<List<String>, Set<String>> {
        // Without a pre-submission target snapshot we cannot prove a same-name entry was created
        // by this copy request rather than pre-existing before submission.
        if (preExistingTargetIds == null) return chunk to emptySet()
        val alreadyCopied = HashSet<String>()
        var targetListing = access.listFolder(targetParentId).getOrNull() ?: return chunk to emptySet()
        if (targetListing.any { !it.trashed && (it.phase == TaskPhase.PENDING || it.phase == TaskPhase.RUNNING) }) {
            delay(pollMillis)
            targetListing = access.listFolder(targetParentId).getOrDefault(targetListing)
        }
        val newActiveTargets = targetListing.filter { !it.trashed && it.id !in preExistingTargetIds }
        for (srcId in chunk) {
            val src = access.detail(srcId).getOrNull() ?: continue
            val srcIsFolder = src.kind == io.github.nihildigit.pikpak.FileKind.FOLDER
            val srcSize = src.size.toLongOrNull() ?: 0L
            val matched = newActiveTargets.any { cand ->
                cand.name == src.name &&
                    cand.isFolder == srcIsFolder &&
                    (srcIsFolder || (cand.phase == TaskPhase.COMPLETE && cand.sizeBytes == srcSize &&
                        (src.hash.isBlank() || cand.hash.equals(src.hash, ignoreCase = true))))
            }
            if (matched) alreadyCopied += srcId
        }
        return chunk.filterNot { it in alreadyCopied } to alreadyCopied
    }

    private fun isTransientPollError(error: Throwable): Boolean = when (error) {
        is IOException -> true
        is PikPakException -> {
            val code = error.httpStatus ?: 0
            code == 408 || code == 429 || code >= 500 || code == 0
        }
        else -> false
    }

    private fun execute(
        initial: FileWriteWork,
        access: DriveWriteAccess,
        initialSubmittedChunks: Int = 0,
        interruptedSubmittingChunk: Int? = null,
        initialConfirmed: Set<String> = emptySet(),
        initialPreExistingTargetIds: Set<String>? = null,
    ) {
        val command = initial.command
        val owner = executions.forAccount(initial.account)
        val durable = repository.workJournal != null
        val job = owner.launch(start = CoroutineStart.LAZY) {
            var work = initial.copy(result = null, phase = FileWritePhase.COPYING)
            val confirmed = (initial.result?.confirmed.orEmpty() + initialConfirmed).toMutableSet()
            var submittedChunks = initialSubmittedChunks
            var pendingReconcileChunk = interruptedSubmittingChunk
            var pendingPreExistingIds = initialPreExistingTargetIds
            var failureError: Throwable? = null
            fun publish() { _works.update { all -> all.map { if (it.id == work.id) work else it } } }
            try {
                publish()
                val chunks = command.ids.chunked(COPY_CHUNK_SIZE)
                while (submittedChunks < chunks.size) {
                    if (_works.value.firstOrNull { it.id == work.id }?.stopping == true) break
                    val rawChunk = chunks[submittedChunks]
                    val chunk = if (pendingReconcileChunk == submittedChunks) {
                        val baselineIds = pendingPreExistingIds
                        pendingReconcileChunk = null
                        pendingPreExistingIds = null
                        val (remainingToSubmit, reconciledDone) = reconcileInterruptedChunk(access, rawChunk, command.target.id, baselineIds)
                        if (reconciledDone.isNotEmpty()) {
                            confirmed += reconciledDone
                            access.publish(DriveChange.Copied(reconciledDone.toList(), command.target.id))
                        }
                        if (remainingToSubmit.isEmpty()) {
                            submittedChunks += 1
                            persistCopyWork(work, submittedChunks, null, confirmed, command.target.name, WorkJobStatus.IN_PROGRESS)
                            continue
                        }
                        remainingToSubmit
                    } else {
                        rawChunk
                    }
                    val preExistingIds = if (durable) {
                        access.listFolder(command.target.id).getOrNull()?.filterNot { it.trashed }?.mapTo(HashSet()) { it.id }
                    } else {
                        null
                    }
                    if (!persistCopyWork(work, submittedChunks, submittedChunks, confirmed, command.target.name, WorkJobStatus.IN_PROGRESS, preExistingIds)) {
                        failureError = IOException("Failed to record copy submission intent")
                        break
                    }
                    val chunkTasks = access.copy(chunk, command.target.id).getOrElse { error ->
                        if (error is CancellationException) throw error
                        failureError = error
                        val pikpak = error as? PikPakException
                        PikoLog.w(
                            TAG,
                            "Copy request failed (work=${work.id}, chunk=${submittedChunks + 1}/${chunks.size}, items=${chunk.size}, target=${logFolder(command.target.id)}, status=${pikpak?.httpStatus}, code=${pikpak?.errorMessage})",
                            error,
                        )
                        null
                    }
                    if (chunkTasks == null) {
                        // Preserve pending reconciliation state on ambiguous/timeout errors so retries
                        // reconcile against the server instead of blindly creating duplicate copies.
                        val ambiguous = failureError?.let(::isTransientPollError) == true
                        persistCopyWork(
                            work = work,
                            submittedChunks = submittedChunks,
                            submittingChunkIndex = if (ambiguous) submittedChunks else null,
                            confirmed = confirmed,
                            targetName = command.target.name,
                            status = WorkJobStatus.IN_PROGRESS,
                            preExistingTargetIds = if (ambiguous) preExistingIds else null,
                        )
                        break
                    }
                    submittedChunks += 1
                    work = work.copy(copies = work.copies + chunkTasks.map { FileCopyTask(it, chunk) })
                    publish()
                    persistCopyWork(work, submittedChunks, null, confirmed, command.target.name, WorkJobStatus.IN_PROGRESS)
                }
                var queryFailures = 0
                var lastPollError: Throwable? = null
                while (currentCoroutineContext().isActive && work.copies.isNotEmpty()) {
                    if (_works.value.firstOrNull { it.id == work.id }?.stopping == true) {
                        work = work.copy(stopping = true)
                        break
                    }
                    var unreadable = false
                    var terminalPollError = false
                    var phaseChanged = false
                    val newlyCompletedSources = ArrayList<String>()
                    work = work.copy(copies = work.copies.map { copy ->
                        if (copy.phase == TaskPhase.COMPLETE || copy.phase == TaskPhase.ERROR) copy
                        else {
                            val taskInfo = access.task(copy.id).getOrElse { pollErr ->
                                if (pollErr is CancellationException) throw pollErr
                                unreadable = true
                                lastPollError = pollErr
                                if (!isTransientPollError(pollErr)) terminalPollError = true
                                null
                            }
                            if (taskInfo != null) {
                                if (taskInfo.phase == TaskPhase.ERROR && copy.phase != TaskPhase.ERROR) {
                                    PikoLog.w(
                                        TAG,
                                        "Remote copy task failed (work=${work.id}, task=${copy.id}, target=${logFolder(command.target.id)}, message=${taskInfo.message.ifBlank { "none" }})",
                                    )
                                }
                                if (taskInfo.phase != copy.phase) phaseChanged = true
                                if (taskInfo.phase == TaskPhase.COMPLETE) {
                                    newlyCompletedSources += copy.sources
                                }
                                copy.copy(phase = taskInfo.phase, progress = taskInfo.progress)
                            } else {
                                copy
                            }
                        }
                    })
                    if (newlyCompletedSources.isNotEmpty()) {
                        confirmed += newlyCompletedSources
                        access.publish(DriveChange.Copied(newlyCompletedSources.distinct(), command.target.id))
                    }
                    publish()
                    if (phaseChanged) {
                        persistCopyWork(work, submittedChunks, null, confirmed, command.target.name, WorkJobStatus.IN_PROGRESS)
                    }
                    queryFailures = if (unreadable) queryFailures + 1 else 0
                    if (work.copies.all { it.phase == TaskPhase.COMPLETE || it.phase == TaskPhase.ERROR }) {
                        break
                    }
                    if (queryFailures >= MAX_POLL_FAILURES && (!durable || terminalPollError)) {
                        if (failureError == null) failureError = lastPollError
                        PikoLog.w(
                            TAG,
                            "Copy status polling aborted after $queryFailures consecutive failures (work=${work.id}, tasks=${work.copies.size}, target=${logFolder(command.target.id)})",
                            lastPollError,
                        )
                        break
                    }
                    val nextDelay = if (durable && queryFailures > 0) {
                        val shift = (queryFailures - 1).coerceIn(0, 4)
                        (pollMillis shl shift).coerceAtMost(MAX_DURABLE_POLL_BACKOFF_MS)
                    } else {
                        pollMillis
                    }
                    delay(nextDelay)
                }
                currentCoroutineContext().ensureActive()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (failureError == null) failureError = error
                PikoLog.w(
                    TAG,
                    "Copy execution failed (work=${work.id}, items=${command.ids.size}, target=${logFolder(command.target.id)})",
                    error,
                )
            } finally {
                jobs.update { it - initial.id }
            }
            finishWork(work, command, confirmed, failureError, submittedChunks)
        }
        jobs.update { it + (initial.id to job) }
        job.start()
    }

    private fun finishWork(
        current: FileWriteWork,
        command: FileWriteCommand.Copy,
        confirmed: Set<String>,
        failureError: Throwable?,
        submittedChunks: Int,
    ) {
        val complete = confirmed.containsAll(command.ids)
        val remaining = command.ids.toSet() - confirmed
        val completion = if (complete) FileWriteCompletion.SUCCEEDED else FileWriteCompletion.FAILED
        val message = when {
            complete -> tr("复制完成", "Copy completed", "コピー完了", "복사 완료", "複製完成")
            failureError != null -> PikoErrorMapper.failure(tr("复制", "Copy", "コピー", "복사", "複製"), failureError)
            else -> tr("复制失败，请刷新后重试", "Copy failed. Refresh and retry", "コピーに失敗しました。更新して再試行してください", "복사에 실패했습니다. 새로고침 후 다시 시도하세요", "複製失敗，請重新整理後重試")
        }
        val result = FileWriteResult(
            completion,
            message,
            confirmed = confirmed,
            failed = remaining,
            finishedAtMs = now(),
        )
        val finished = current.copy(phase = FileWritePhase.FINISHED, result = result)
        _works.update { all -> all.map { if (it.id == finished.id) finished else it } }
        persistCopyWork(
            work = finished,
            submittedChunks = submittedChunks,
            submittingChunkIndex = null,
            confirmed = confirmed,
            targetName = command.target.name,
            status = if (complete) WorkJobStatus.COMPLETED else WorkJobStatus.FAILED,
        )
        _outcomes.tryEmit(FileWriteOutcome(finished.account, finished.id, command.title, result))
    }

    private fun now(): Long = Clock.System.now().toEpochMilliseconds()

    private companion object {
        const val TAG = "FileCopy"
        const val MAX_POLL_FAILURES = 5
        const val COPY_CHUNK_SIZE = 100
        const val MAX_DURABLE_POLL_BACKOFF_MS = 30_000L
        const val TARGET_NAME_KEY = "__target_name__"
        const val PREEXISTING_IDS_KEY = "__preexisting_target_ids__"
    }
}

private fun FileWriteCommand.frozen(): FileWriteCommand = when (this) {
    is FileWriteCommand.CreateFolder -> copy(name = name.trim())
    is FileWriteCommand.Rename -> copy(name = name.trim())
    is FileWriteCommand.Move -> copy(ids = ids.distinct(), knownBefore = knownBefore.toMap())
    is FileWriteCommand.Copy -> copy(ids = ids.distinct())
    is FileWriteCommand.Trash -> copy(ids = ids.distinct())
    is FileWriteCommand.Restore -> copy(ids = ids.distinct())
    is FileWriteCommand.Delete -> copy(ids = ids.distinct())
    is FileWriteCommand.Star -> copy(ids = ids.distinct())
}
