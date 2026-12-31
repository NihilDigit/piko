package dev.piko.shared.presentation

import kotlinx.coroutines.IO
import dev.piko.shared.data.AccountDriveLocation
import dev.piko.shared.data.DriveLibrary
import dev.piko.shared.data.FolderReferenceSource
import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.PikoPathBreadcrumb
import dev.piko.shared.data.RecentFolders
import dev.piko.shared.data.PinnedTabs
import dev.piko.shared.data.PinnedTabCrumb
import dev.piko.shared.data.PinnedTabRecord
import dev.piko.shared.data.ImportPreviewLocation
import dev.piko.shared.data.LocalLocation
import kotlin.uuid.Uuid
import dev.piko.shared.data.ScrollAnchor
import dev.piko.shared.data.archive
import dev.piko.shared.data.isDriveFolderId
import dev.piko.shared.data.library
import dev.piko.shared.data.outsideArchives
import dev.piko.shared.data.PikoDriveRepository.Companion.ROOT_BREADCRUMB
import dev.piko.shared.state.SaveTargetContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import dev.piko.shared.data.runSuspendCatching
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFailure
import dev.piko.shared.log.logFolder
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.random.Random

class DriveWorkspace(
    private val repository: PikoDriveRepository,
    private val cacheStore: PikoCacheStore? = null,
    backgroundScope: CoroutineScope,
    private val homeStack: List<PikoPathBreadcrumb> = listOf(ROOT_BREADCRUMB),
    private val accountDisplayName: (String) -> String = { it },
) : FileWorkspace, FolderReferenceSource {
    private val job = SupervisorJob(backgroundScope.coroutineContext[Job])
    private val workScope = CoroutineScope(backgroundScope.coroutineContext + job)
    override val clipboard = DriveClipboardState()
    val pinnedTabs = PinnedTabs(cacheStore, workScope)
    private var reconcilingPins = false
    private var canRestoreSavedTabs = true
    private val folderIndex get() = repository.folderIndex
    private class EntrySnapshot(
        val tabId: Long,
        val account: String?,
        val enteredStack: List<PikoPathBreadcrumb>,
        val previousStack: List<PikoPathBreadcrumb>,
        val previousHistory: FolderHistory,
    )
    private val entrySnapshots = MutableStateFlow<Map<Long, EntrySnapshot>>(emptyMap())
    private var nextEntryId = 0L
    private val scrollAnchors = MutableStateFlow<Map<Long, Map<String, ScrollAnchor>>>(emptyMap())
    private val navigations = MutableStateFlow<Set<TabNavigation>>(emptySet())
    private val _folderStackFlow = MutableStateFlow(homeStack)
    override val folderStackFlow: StateFlow<List<PikoPathBreadcrumb>> = _folderStackFlow.asStateFlow()

    /**
     * 浏览历史，与资源管理器、Finder 的后退与前进同义：记的是去过的位置（整条路径），不是层级。
     * 「上一级」与它是两回事：从信息流或星标跳到很深的目录后，上一级只会一层层往上走，后退才回到跳之前在看的地方。
     * 每次改动路径栈都记一笔，只有启动时恢复上次的位置不记。不落盘，进程内有效。
     */
    private val _historyFlow = MutableStateFlow(FolderHistory())
    override val historyFlow: StateFlow<FolderHistory> = _historyFlow.asStateFlow()

    /**
     * 网盘页的标签，各有自己的路径栈与浏览历史。活动的那个就是 [folderStackFlow] 与 [historyFlow]：
     * 网盘页、定位、快捷访问、信息流都只认这两个，切标签时把它们换成目标标签存着的那一份，别处不用知道有标签。
     * 活动标签在 [_tabs] 中存的是切走之前的旧快照，实时标签列表统一从 [tabsFlow] 读取；
     * 标签位置与固定状态经 [saveTabs] 按账号持久化，各标签内的浏览历史仅在当前进程内保留。
     */
    private val _tabs = MutableStateFlow(listOf(DriveTab(FIRST_TAB_ID, homeStack)))
    private val _activeTabId = MutableStateFlow(FIRST_TAB_ID)
    val activeTabId: StateFlow<Long> = _activeTabId.asStateFlow()
    private var selectingFileContext = false

    /** File tabs and transient task contexts share one ordered identity space. */
    val contexts = WorkspaceContexts(FIRST_TAB_ID).also { collection ->
        collection.onActivated = { context ->
            if (!selectingFileContext && context is WorkspaceContext.File) switchTab(context.id)
        }
    }
    val contextsFlow: StateFlow<List<WorkspaceContext>> get() = contexts.contextsFlow
    val activeContextId: StateFlow<Long> get() = contexts.activeContextId
    val primaryTabId: Long get() = _tabs.value.firstOrNull { !it.isPinned }?.id ?: contexts.primaryFileId
    fun canCloseContext(id: Long): Boolean = contexts.canClose(id)

    fun isTabPinned(id: Long): Boolean = _tabs.value.any { it.id == id && it.isPinned }

    fun canPinTab(id: Long): Boolean = tabSnapshot(id)?.let { tab ->
        tab.session == null && tab.stack.isNotEmpty() && tab.stack.none { ImportPreviewLocation.of(it.id) != null }
    } == true

    fun togglePinTab(id: Long): Boolean {
        if (!canPinTab(id)) return false
        canRestoreSavedTabs = false
        val tab = tabSnapshot(id) ?: return false
        val pinId = tab.pinId ?: Uuid.random().toString()
        val pin = !tab.isPinned
        _tabs.update { tabs ->
            val rest = tabs.filterNot { it.id == id }
            rest.toMutableList().apply {
                add(rest.count { it.isPinned }, tab.copy(pinId = pinId.takeIf { pin }))
            }
        }
        if (!pin) pinnedTabs.unpin(pinId, expectedAccount = navigationAccount.value)
        else if (tab.stack.none { LocalLocation.isLocal(it.id) }) {
            pinnedTabs.upsert(
                pinId = pinId,
                crumbs = tab.stack.outsideArchives().map { PinnedTabCrumb(it.id, it.name) },
                order = _tabs.value.indexOfFirst { it.id == id },
                note = tab.note,
                expectedAccount = navigationAccount.value,
            )
        }
        normalizePinnedOrder()
        // An unpinned tab goes immediately after the fixed section, not to its old position.
        contexts.move(id, _tabs.value.indexOfFirst { it.id == id })
        pinnedTabs.reorder(_tabs.value.mapNotNull { it.pinId }, expectedAccount = navigationAccount.value)
        publishTabs()
        saveTabs(immediate = true)
        return true
    }

    fun setTabNote(tabId: Long, note: String): Boolean {
        val normalized = note.trim()
        val tab = tabSnapshot(tabId) ?: return false
        if (tab.note == normalized) return true
        canRestoreSavedTabs = false
        _tabs.update { tabs -> tabs.map { if (it.id == tabId) it.copy(note = normalized) else it } }
        val pinId = tab.pinId
        if (pinId != null && tab.stack.none { LocalLocation.isLocal(it.id) }) {
            val order = _tabs.value.indexOfFirst { it.id == tabId }.coerceAtLeast(0)
            pinnedTabs.upsert(
                pinId = pinId,
                crumbs = tab.stack.outsideArchives().map { PinnedTabCrumb(it.id, it.name) },
                order = order,
                note = normalized,
                expectedAccount = navigationAccount.value,
            )
        }
        publishTabs()
        saveTabs(immediate = true)
        return true
    }

    private fun normalizePinnedOrder() {
        _tabs.update { tabs -> tabs.sortedBy { !it.isPinned } }
        _tabs.value.filter { it.isPinned }.forEachIndexed { index, tab -> contexts.move(tab.id, index) }
    }

    private val resolvingPins = MutableStateFlow<Map<String, Long>>(emptyMap())
    private var reconciledPinRecords: Map<String, PinnedTabRecord> = emptyMap()

    private fun tryClaimPinResolution(pinId: String, updatedAt: Long): Boolean {
        while (true) {
            val current = resolvingPins.value
            if (current[pinId] == updatedAt) return false
            if (resolvingPins.compareAndSet(current, current + (pinId to updatedAt))) return true
        }
    }

    private fun releasePinResolution(pinId: String, updatedAt: Long) {
        resolvingPins.update { current -> if (current[pinId] == updatedAt) current - pinId else current }
    }

    /** Remote changes update retained tabs without activating them or creating navigation history. */
    private fun reconcilePinnedTabs(records: Map<String, PinnedTabRecord>) {
        val account = navigationAccount.value ?: return
        if (account != repository.currentAccount) return
        reconcilingPins = true
        try {
            _tabs.update { tabs -> tabs.map { tab ->
                if (tab.pinId?.let { records[it]?.pinned } == false) tab.copy(pinId = null) else tab
            } }
            val activeRecords = records.values.filter { it.pinned }.sortedWith(compareBy({ it.order }, { it.pinId }))
            for (record in activeRecords) {
                val stack = accountScopedStack(account, record.crumbs.map { PikoPathBreadcrumb(it.id, it.name) })
                if (stack.isEmpty() || stack.library?.isSession == true || stack.any {
                    LocalLocation.isLocal(it.id) || ImportPreviewLocation.of(it.id) != null
                }) continue
                val existing = _tabs.value.firstOrNull { it.pinId == record.pinId }
                    ?: _tabs.value.firstOrNull { tabSnapshot(it.id)?.stack?.lastOrNull()?.id == stack.last().id }
                val id = existing?.id ?: openTab(stack, activate = false)
                val currentStack = tabSnapshot(id)?.stack
                val next = if (existing != null && (reconciledPinRecords[record.pinId] == record ||
                        currentStack?.outsideArchives()?.map { PinnedTabCrumb(it.id, it.name) } == record.crumbs)) {
                    currentStack ?: stack
                } else folderIndex.resolve(stack)
                _tabs.update { tabs -> tabs.map { if (it.id == id) it.copy(pinId = record.pinId, stack = next, note = record.note) else it } }
                if (_activeTabId.value == id) _folderStackFlow.value = next
                if (next.last().id.isNotEmpty() && isDriveFolderId(next.last().id)) {
                    if (tryClaimPinResolution(record.pinId, record.updatedAt)) workScope.launch {
                        var resolvedOk = false
                        try {
                            val leaf = next.last()
                            val parentStack = repository.locateFolder(leaf.id)
                                .logFailure(TAG, "Failed to resolve parent path for pinned tab ${record.pinId} (${logFolder(leaf.id)})")
                                .getOrNull() ?: return@launch
                            resolvedOk = true
                            val resolved = folderIndex.resolve(parentStack + leaf)
                            if (navigationAccount.value != account || repository.currentAccount != account) return@launch
                            val current = pinnedTabs.awaitAccountReady(account)?.get(record.pinId)
                            if (current != record || !isTabPinned(id) || tabSnapshot(id)?.stack?.lastOrNull()?.id != leaf.id) return@launch
                            if (resolved.isNotEmpty() && resolved != next) {
                                updateTabStack(id, resolved, restoring = true)
                            }
                        } finally {
                            if (!resolvedOk) releasePinResolution(record.pinId, record.updatedAt)
                        }
                    }
                }
            }
            val order = activeRecords.mapIndexed { index, record -> record.pinId to index }.toMap()
            _tabs.update { tabs -> tabs.sortedWith(compareBy<DriveTab>({ !it.isPinned }, { if (it.isPinned) order[it.pinId] ?: Int.MAX_VALUE else 0 })) }
            normalizePinnedOrder()
            reconciledPinRecords = records
            publishTabs()
        } finally {
            reconcilingPins = false
        }
    }

    fun activatePrimaryFileBrowser(): Long {
        val id = _tabs.value.firstOrNull { !it.isPinned }?.id ?: openTab(homeStack)
        switchTab(id)
        contexts.activate(id)
        return id
    }

    fun enterPrimaryWithToken(stack: List<PikoPathBreadcrumb>): NavigationEntryToken {
        activatePrimaryFileBrowser()
        return enterWithToken(stack)
    }

    /** Reuse an entry only when the caller is already displaying the file browser's home page. */
    fun pushLibrary(library: DriveLibrary, reuseCurrentEntry: Boolean = true): NavigationEntryToken? {
        if (reuseCurrentEntry && !isTabPinned(_activeTabId.value) && activeContextId.value == primaryTabId && _folderStackFlow.value.firstOrNull()?.id == library.id) {
            if (_folderStackFlow.value.size > 1) updateFolderStack(listOf(library.crumb))
            return null
        }
        activatePrimaryFileBrowser()
        return enterWithToken(listOf(library.crumb), preserveNonLibraryOrigin = reuseCurrentEntry)
    }

    fun goToDrive() {
        activatePrimaryFileBrowser()
        if (_folderStackFlow.value.library != null) {
            val snapshot = entrySnapshots.value.values.firstOrNull {
                it.tabId == primaryTabId &&
                    it.account == navigationAccount.value &&
                    it.previousStack.library == null
            }
            if (snapshot != null) {
                entrySnapshots.update { snapshots -> snapshots.filterValues { it.tabId != primaryTabId } }
                _folderStackFlow.value = folderIndex.resolve(repository.localMounts.restoredStack(snapshot.previousStack))
                _historyFlow.value = snapshot.previousHistory.retainingValid(_folderStackFlow.value, repository.localMounts::isMountedCached).resolved(folderIndex)
                forgetFoldersOutsideStack()
                publishTabs()
            } else {
                updateFolderStack(homeStack)
            }
        }
    }

    /** The owner uses this to stop a task when its context is actually discarded. */
    var onContextClosed: (WorkspaceContext) -> Unit = {}

    private val _tabsFlow = MutableStateFlow(_tabs.value)

    /** Retained file browsers, with pinned tabs leading and [primaryTabId] first among unpinned browsers. */
    val tabsFlow: StateFlow<List<DriveTab>> = _tabsFlow.asStateFlow()

    private fun newTabId(excluding: Set<Long> = emptySet()): Long {
        var id: Long
        do { id = Random.nextLong() } while (id == 0L || id == FIRST_TAB_ID || id in excluding || _tabs.value.any { it.id == id } || contextsFlow.value.any { it.id == id })
        return id
    }

    private fun publishTabs() {
        val active = _activeTabId.value
        val tabs = _tabs.value.map { if (it.id == active) it.copy(stack = _folderStackFlow.value, history = _historyFlow.value) else it }
        // 文件夹索引每变一次都会来这里对一遍，没变的不重写存盘
        if (tabs == _tabsFlow.value) return
        _tabsFlow.value = tabs
        if (!reconcilingPins) tabs.forEachIndexed { index, tab ->
            val pinId = tab.pinId ?: return@forEachIndexed
            if (tab.stack.none { LocalLocation.isLocal(it.id) }) {
                pinnedTabs.upsert(
                    pinId = pinId,
                    crumbs = tab.stack.outsideArchives().map { PinnedTabCrumb(it.id, it.name) },
                    order = index,
                    note = tab.note,
                    expectedAccount = navigationAccount.value,
                )
            }
        }
        navigations.value.forEach { navigation -> tabs.firstOrNull { it.id == navigation.tabId }?.let(navigation::update) }
        saveTabs()
    }

    fun navigationForTab(id: Long): TabNavigation = TabNavigation(this, id).also { navigation ->
        navigations.update { it + navigation }
    }

    internal fun releaseNavigation(navigation: TabNavigation) { navigations.update { it - navigation } }

    internal fun tabSnapshot(id: Long): DriveTab? = _tabs.value.firstOrNull { it.id == id }?.let { tab ->
        if (id == _activeTabId.value) tab.copy(stack = _folderStackFlow.value, history = _historyFlow.value) else tab
    }

    internal fun updateTabStack(id: Long, stack: List<PikoPathBreadcrumb>, restoring: Boolean = false) {
        if (stack.isEmpty()) return
        if (id == _activeTabId.value) {
            if (restoring) restoreFolderStack(stack) else updateFolderStack(stack)
            return
        }
        val next = folderIndex.resolve(stack)
        _tabs.update { tabs -> tabs.map { tab ->
            if (tab.id != id || tab.stack == next) tab
            else tab.copy(stack = next, history = if (restoring) tab.history else tab.history.visited(tab.stack))
        } }
        forgetFoldersOutsideStack()
        publishTabs()
    }

    internal fun moveTabHistory(id: Long, backwards: Boolean): Boolean {
        refreshFolderReferences()
        if (id == _activeTabId.value) return if (backwards) goBack() else goForward()
        val tab = tabSnapshot(id) ?: return false
        val target = (if (backwards) tab.history.back else tab.history.forward).lastOrNull() ?: return false
        val history = if (backwards) {
            FolderHistory(tab.history.back.dropLast(1), tab.history.forward + listOf(tab.stack))
        } else {
            FolderHistory(tab.history.back + listOf(tab.stack), tab.history.forward.dropLast(1))
        }
        _tabs.update { tabs -> tabs.map { if (it.id == id) it.copy(stack = target, history = history) else it } }
        publishTabs()
        return true
    }

    // 标签按账号存进缓存目录，重启后接着用。只存各自停在哪、哪个是活动的，历史不存
    private var tabsSave: Job? = null
    private val pendingTabs = MutableStateFlow<Map<String, SavedTabs>>(emptyMap())
    private val tabsPersistLock = Mutex()

    private fun saveTabs(immediate: Boolean = false) {
        if (cacheStore == null) return
        val account = navigationAccount.value ?: return
        if (account != repository.currentAccount) return
        val tabs = _tabsFlow.value
        val saved = SavedTabs(
            tabs = tabs.map { tab -> tab.stack.outsideArchives().map { SavedCrumb(it.id, it.name) } },
            active = tabs.indexOfFirst { it.id == _activeTabId.value }.coerceAtLeast(0),
            ids = tabs.map { it.id },
            pinIds = tabs.map { it.pinId },
            notes = tabs.map { it.note },
        )
        pendingTabs.update { it + (account to saved) }
        tabsSave?.cancel()
        tabsSave = workScope.launch {
            if (!immediate) delay(TABS_SAVE_DELAY_MS)
            writePendingTabs()
        }
    }

    /** 退到后台或系统移除任务时，不等待标签保存的防抖延迟。 */
    suspend fun flushPersistence() {
        tabsSave?.cancel()
        // 写入属于工作区；调用方可停止等待，而不会取消已接受的落盘或被慢 IO 拖过超时。
        workScope.launch(Dispatchers.IO) { writePendingTabs() }.join()
    }

    private suspend fun writePendingTabs() {
        val store = cacheStore ?: return
        // 已开始的写入必须完成；换号或新的防抖任务不能留下半份旧账号快照。
        withContext(Dispatchers.IO + NonCancellable) {
            tabsPersistLock.withLock {
                pendingTabs.value.forEach { (account, saved) ->
                    runSuspendCatching {
                        store.write(tabsKey(account), tabsJson.encodeToString(SavedTabs.serializer(), saved))
                    }.onSuccess {
                        pendingTabs.update { pending -> if (pending[account] === saved) pending - account else pending }
                    }.logFailure(TAG, "Failed to save open tabs (${saved.tabs.size} tabs)")
                }
            }
        }
    }

    /**
     * 启动或换号后恢复当前账号上次保存的文件标签与位置，仅在未固定文件标签仍停在初始根目录且无外部跳转时执行。
     * 已存在的固定标签与查重/导入辅助上下文会保留；没有可恢复记录时返回 false。恢复不记浏览历史，与 [restoreFolderStack] 相同。
     */
    override suspend fun restoreLocation(): Boolean {
        val store = cacheStore ?: return false
        val account = repository.currentAccount ?: return false
        enterAccount(account)
        if (!canRestoreSavedTabs || _tabs.value.any { !it.isPinned && tabSnapshot(it.id)?.stack != homeStack }) return false
        val initialHighlightRevision = highlightRequests.value
        if (pendingByTab.value.values.any { it.isNotEmpty() }) return false
        val key = tabsKey(account)
        val raw = runSuspendCatching { store.read(key) }
            .logFailure(TAG, "Failed to read saved tabs snapshot")
            .getOrNull() ?: return false
        val saved = runSuspendCatching { tabsJson.decodeFromString(SavedTabs.serializer(), raw) }
            .logFailure(TAG, "Failed to decode saved tabs snapshot; resetting to root")
            .getOrNull() ?: return false
        // A remote tombstone is authoritative over an older local tab snapshot.
        // Wait for pinned tabs before mutating activeTabId/contexts, otherwise switching contexts
        // disposes the caller's DriveScreen and cancels this suspend call before publishTabs() runs.
        val records = pinnedTabs.awaitAccountReady(account) ?: return false
        // 读取缓存期间可能已经导航或换号，旧的恢复结果不能覆盖用户刚打开的位置。
        if (
            !canRestoreSavedTabs ||
            highlightRequests.value != initialHighlightRevision ||
            navigationAccount.value != account ||
            repository.currentAccount != account
        ) return false
        // Older releases saved duplicate report positions as tabs. Their task state was never saved,
        // so only actual file positions can be restored into this workspace.
        repository.localMounts.all()
        val stacks = saved.tabs.mapIndexedNotNull { index, crumbs ->
            val restored = repository.localMounts.restoredStack(crumbs.map { PikoPathBreadcrumb(it.id, it.name) })
            folderIndex.resolve(accountScopedStack(account, restored))
                .takeIf { it.isNotEmpty() && it.library?.isSession != true }?.let { index to it }
        }
        if (stacks.isEmpty()) return false
        val auxiliaryIds = contextsFlow.value.filterNot { it is WorkspaceContext.File }.mapTo(HashSet()) { it.id }
        val savedIds = saved.ids.takeIf { it.size == saved.tabs.size && it.distinct().size == it.size && it.none { id -> id == 0L || id in auxiliaryIds } }
        val allocated = HashSet<Long>()
        val tabs = stacks.map { (savedIndex, stack) ->
            val id = savedIds?.get(savedIndex) ?: newTabId(allocated)
            allocated += id
            DriveTab(id, stack, pinId = saved.pinIds.getOrNull(savedIndex), note = saved.notes.getOrNull(savedIndex).orEmpty())
        }
        val activeIndex = stacks.indexOfFirst { it.first >= saved.active }.takeIf { it >= 0 } ?: tabs.lastIndex
        val active = tabs[activeIndex]
        _tabs.value = tabs.sortedBy { !it.isPinned }
        _activeTabId.value = active.id
        _historyFlow.value = FolderHistory()
        _folderStackFlow.value = active.stack

        canRestoreSavedTabs = false
        contexts.restoreFilesPreservingAux(_tabs.value.map { it.id }, active.id)
        forgetFoldersOutsideStack()
        reconciledPinRecords = emptyMap()
        reconcilePinnedTabs(records)
        _tabs.value.forEachIndexed { index, tab ->
            val pinId = tab.pinId ?: return@forEachIndexed
            if (pinId !in records && tab.stack.none { LocalLocation.isLocal(it.id) }) {
                pinnedTabs.upsert(
                    pinId = pinId,
                    crumbs = tab.stack.outsideArchives().map { PinnedTabCrumb(it.id, it.name) },
                    order = index,
                    note = tab.note,
                    expectedAccount = account,
                )
            }
        }
        publishTabs()
        PikoLog.d(TAG, "Restored ${_tabs.value.size} saved tabs (${_tabs.value.count { it.isPinned }} pinned)")
        return true
    }

    // 当前工作区导航栈、标签集合与缓存快照归属的账号（与 repository.currentAccount 对齐后才落盘），见 enterAccount
    private val navigationAccount = MutableStateFlow<String?>(null)

    /**
     * 换号后把工作区的位置、标签、历史与滚动记忆换成新账号的一份：全回到根目录，
     * 由网盘页接着恢复新账号上次的标签。同一账号再调不做事，所以账号变化的收集者与网盘页都调它，谁先到谁做。
     * 不写回标签：写回会拿根目录盖掉新账号存着的那一份，恢复就没了。
     */
    fun enterAccount(account: String?) {
        repository.enterAccount(account)
        bindActivatedAccount(account)
    }

    /** 绑定已完成仓库激活的账号，避免工作区回调再次发起账号切换。 */
    fun bindActivatedAccount(account: String?) {
        pinnedTabs.switchAccount(account)
        while (true) {
            val previous = navigationAccount.value
            if (previous == account) return
            if (!navigationAccount.compareAndSet(previous, account)) continue
            entrySnapshots.value = emptyMap()
            reconciledPinRecords = emptyMap()
            resolvingPins.value = emptyMap()
            canRestoreSavedTabs = true
            if (previous == null) {
                PikoLog.d(TAG, "Initialized workspace for active account")
                return
            }
            break
        }
        PikoLog.i(TAG, if (account == null) "Cleared workspace on sign-out" else "Reset workspace for account switch")
        val root = DriveTab(newTabId(), homeStack)
        _tabs.value = listOf(root)
        _activeTabId.value = root.id
        _historyFlow.value = FolderHistory()
        _folderStackFlow.value = root.stack

        val auxiliary = contextsFlow.value.filterNot { it is WorkspaceContext.File }
        contexts.resetFiles(root.id)
        auxiliary.forEach { context -> contexts.close(context.id)?.let(onContextClosed) }
        _tabsFlow.value = _tabs.value
        scrollAnchors.value = emptyMap()
        pendingHighlight.value = emptySet()
        pendingByTab.value = emptyMap()
        clipboard.clear()
    }

    private fun tabsKey(account: String) ="drive-tabs-" + account.replace(Regex("[^A-Za-z0-9._@-]"), "_") + ".json"

    /** 在活动标签后面开一个新标签，停在 [stack]。[activate] 为 false 是在后台开（中键点文件夹）。 */
    fun openTab(stack: List<PikoPathBreadcrumb>, activate: Boolean = true): Long {
        if (!reconcilingPins) canRestoreSavedTabs = false
        val tab = DriveTab(newTabId(), stack.ifEmpty { homeStack })
        _tabs.update { tabs ->
            val at = tabs.indexOfFirst { it.id == _activeTabId.value }
            tabs.toMutableList().apply { add((at + 1).coerceAtLeast(tabs.count { it.isPinned }), tab) }
        }
        val afterId = _activeTabId.value.takeIf { id -> contextsFlow.value.any { it.id == id } } ?: contexts.activeContextId.value
        contexts.openFile(tab.id, activate = false, afterId = afterId)
        normalizePinnedOrder()
        if (activate) switchFileTab(tab.id, activateContext = true) else publishTabs()
        return tab.id
    }

    fun switchTab(id: Long) {
        if (!reconcilingPins && id != _activeTabId.value) canRestoreSavedTabs = false
        switchFileTab(id, activateContext = true)
    }

    private fun switchFileTab(id: Long, activateContext: Boolean) {
        val active = _activeTabId.value
        val target = _tabs.value.firstOrNull { it.id == id } ?: return
        if (activateContext) {
            if (contextsFlow.value.none { it.id == id }) contexts.openFile(id, activate = false)
            selectingFileContext = true
            try { contexts.activate(id) } finally { selectingFileContext = false }
        }
        if (id == active) return
        // 将当前活动标签实时持有的 folderStackFlow 与 historyFlow 快照写回 _tabs，再切换为目标标签状态
        _tabs.update { tabs -> tabs.map { if (it.id == active) it.copy(stack = _folderStackFlow.value, history = _historyFlow.value) else it } }
        _activeTabId.value = id
        _historyFlow.value = target.history
        _folderStackFlow.value = target.stack
        pendingHighlight.value = pendingForTab(id)
        forgetFoldersOutsideStack()
        publishTabs()
    }

    /** Close a secondary file browser without disturbing rejected closures. */
    fun closeTab(id: Long): Boolean {
        if (!contexts.canClose(id)) return false
        entrySnapshots.update { snapshots -> snapshots.filterValues { it.tabId != id } }
        val tabs = _tabs.value
        val index = tabs.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: return false
        if (id == _activeTabId.value) {
            switchFileTab((tabs.getOrNull(index + 1) ?: tabs[index - 1]).id, activateContext = false)
        }
        _tabs.update { current -> current.filterNot { it.id == id } }
        contexts.close(id)?.let(onContextClosed)
        pendingByTab.update { it - id }
        forgetFoldersOutsideStack()
        publishTabs()
        return true
    }

    fun openDuplicateContext(root: PikoPathBreadcrumb, activate: Boolean = true): Long =
        contexts.openDuplicate(root, activate)

    fun openImportDraftContext(activate: Boolean = true): Long = contexts.openImportDraft(activate)

    fun switchContext(id: Long): Boolean {
        val context = contextsFlow.value.firstOrNull { it.id == id } ?: return false
        return if (context is WorkspaceContext.File) {
            switchTab(id)
            true
        } else contexts.activate(id)
    }

    fun moveContext(id: Long, targetIndex: Int): Boolean {
        val pinnedCount = _tabs.value.count { it.isPinned }
        val range = if (isTabPinned(id)) 0 until pinnedCount else pinnedCount until contextsFlow.value.size
        if (range.isEmpty() || !contexts.move(id, targetIndex.coerceIn(range.first, range.last))) return false
        val positions = contextsFlow.value.mapIndexed { index, context -> context.id to index }.toMap()
        _tabs.update { tabs -> tabs.sortedBy { positions[it.id] ?: Int.MAX_VALUE } }
        if (isTabPinned(id)) pinnedTabs.reorder(_tabs.value.mapNotNull { it.pinId }, expectedAccount = navigationAccount.value)
        publishTabs()
        return true
    }

    fun closeContext(id: Long): WorkspaceContext? {
        if (!contexts.canClose(id)) return null
        val context = contextsFlow.value.firstOrNull { it.id == id } ?: return null
        if (context is WorkspaceContext.File) {
            closeTab(id)
            return context.takeIf { contextsFlow.value.none { it.id == id } }
        }
        return contexts.close(id)?.also(onContextClosed)
    }

    /** 工作区文件浏览位置快照（含目标标签 ID、路径栈、浏览历史与所属账号），供 [returnTo] 完整还原临时跳转前的现场。 */
    class DriveLocation internal constructor(
        internal val owner: DriveWorkspace,
        internal val tabId: Long,
        internal val stack: List<PikoPathBreadcrumb>,
        internal val history: FolderHistory,
        internal val account: String?,
    ) : FileLocation

    fun enterWithToken(
        stack: List<PikoPathBreadcrumb>,
        preserveNonLibraryOrigin: Boolean = false,
    ): NavigationEntryToken {
        val tabId = _activeTabId.value
        val account = navigationAccount.value
        val existing = if (preserveNonLibraryOrigin && _folderStackFlow.value.library != null) {
            entrySnapshots.value.values.firstOrNull {
                it.tabId == tabId && it.account == account && it.previousStack.library == null
            }
        } else null
        val previousStack = existing?.previousStack ?: _folderStackFlow.value
        val previousHistory = existing?.previousHistory ?: _historyFlow.value
        val resolved = folderIndex.resolve(stack.ifEmpty { homeStack })
        updateFolderStack(resolved)
        val id = ++nextEntryId
        val snapshot = EntrySnapshot(tabId, account, _folderStackFlow.value, previousStack, previousHistory)
        entrySnapshots.update { snapshots -> snapshots.filterValues { it.tabId != tabId } + (id to snapshot) }
        return NavigationEntryToken(id, tabId, snapshot.enteredStack)
    }

    fun canReturnAcross(token: NavigationEntryToken): Boolean {
        val snapshot = entrySnapshots.value[token.id] ?: return false
        return snapshot.tabId == token.tabId && snapshot.account == navigationAccount.value &&
            snapshot.account == repository.currentAccount && _tabs.value.any { it.id == token.tabId }
    }

    fun isAtEntryRoot(token: NavigationEntryToken, currentStack: List<PikoPathBreadcrumb>): Boolean {
        return canReturnAcross(token) && folderIndex.resolve(currentStack) == folderIndex.resolve(token.enteredStack)
    }

    fun returnAcross(token: NavigationEntryToken): Boolean {
        if (!canReturnAcross(token)) return false
        val snapshot = entrySnapshots.getAndUpdate { it - token.id }[token.id] ?: return false
        switchTab(token.tabId)
        _folderStackFlow.value = folderIndex.resolve(repository.localMounts.restoredStack(snapshot.previousStack))
        _historyFlow.value = snapshot.previousHistory.retainingValid(_folderStackFlow.value, repository.localMounts::isMountedCached).resolved(folderIndex)
        forgetFoldersOutsideStack()
        publishTabs()
        return true
    }

    override fun currentLocation() = DriveLocation(this, _activeTabId.value, _folderStackFlow.value, _historyFlow.value, navigationAccount.value)

    /**
     * 回到 [location]，连历史一起：之后的浏览整段丢掉，后退与前进都不留它的痕迹，像是从没离开过。
     * 用在信息流的「继续刷」：从信息流跳去看一个文件，看完回到刷之前在的地方。
     * 那个标签期间被关掉了，就在活动标签后面重新开一个。
     */
    override fun returnTo(location: FileLocation) {
        if (location !is DriveLocation || location.owner !== this || location.account != navigationAccount.value || location.account != repository.currentAccount) return
        val tabId = if (_tabs.value.any { it.id == location.tabId }) location.tabId else openTab(location.stack)
        switchTab(tabId)
        _folderStackFlow.value = folderIndex.resolve(repository.localMounts.restoredStack(location.stack))
        _historyFlow.value = location.history.retainingValid(_folderStackFlow.value, repository.localMounts::isMountedCached).resolved(folderIndex)
        forgetFoldersOutsideStack()
        publishTabs()
    }

    /** 按显示顺序切到后一个（[step] 为 1）或前一个（-1），两头相接。 */
    fun cycleTab(step: Int) {
        val tabs = _tabs.value
        if (tabs.size <= 1) return
        val index = tabs.indexOfFirst { it.id == _activeTabId.value }
        switchTab(tabs[(index + step).mod(tabs.size)].id)
    }

    private val recentFolders = RecentFolders(cacheStore, workScope)

    /** 最近去过的文件夹（整条路径），新的在前，命令面板用，见 [RecentFolders]。 */
    override val recentFoldersFlow: StateFlow<List<List<PikoPathBreadcrumb>>> get() = recentFolders.flow

    override fun navigateThen(next: List<PikoPathBreadcrumb>, action: () -> Unit) {
        action()
    }

    /** 把栈换成 [requested]，换了才把原来的位置记进后退、清掉前进。 */
    private fun moveTo(requested: List<PikoPathBreadcrumb>) {
        // 调用方手上的栈可能是改名、移动之前拼的，进栈前先按索引改正，免得旧名字又写回来
        val account = repository.currentAccount
        val scoped = if (account == null) requested else accountScopedStack(account, requested)
        val next = folderIndex.resolve(scoped)
        val previous = _folderStackFlow.value
        if (next == previous) return
        canRestoreSavedTabs = false
        _folderStackFlow.value = next
        _historyFlow.update { it.visited(previous) }
        stackChanged()
    }

    override fun goBack(): Boolean {
        refreshFolderReferences()
        val history = _historyFlow.value
        val target = history.back.lastOrNull() ?: return false
        _historyFlow.value = FolderHistory(back = history.back.dropLast(1), forward = history.forward + listOf(_folderStackFlow.value))
        _folderStackFlow.value = target
        stackChanged()
        return true
    }

    override fun goForward(): Boolean {
        refreshFolderReferences()
        val history = _historyFlow.value
        val target = history.forward.lastOrNull() ?: return false
        _historyFlow.value = FolderHistory(back = history.back + listOf(_folderStackFlow.value), forward = history.forward.dropLast(1))
        _folderStackFlow.value = target
        stackChanged()
        return true
    }

    // 界面外发起的「跳到这个文件并标出它」。网盘页此时可能不在组合里，所以存成
    // 一次性的待办，由下一个 DriveScreenState 在初始化时取走
    private val pendingHighlight = MutableStateFlow<Set<String>>(emptySet())
    private val pendingByTab = MutableStateFlow<Map<Long, Set<String>>>(emptyMap())
    private val highlightRequests = MutableStateFlow(0L)

    /** 待高亮的条目。网盘页开着时也会有新请求进来，所以给一个可订阅的流，取用仍走 [takePendingHighlight]。 */
    override val pendingHighlights: StateFlow<Set<String>> = pendingHighlight.asStateFlow()

    override fun requestHighlight(ids: Set<String>) {
        requestHighlightForTab(_activeTabId.value, ids)
    }

    override fun takePendingHighlight(): Set<String> = takePendingForTab(_activeTabId.value)

    internal fun pendingForTab(id: Long): Set<String> = pendingByTab.value[id].orEmpty()

    internal fun requestHighlightForTab(id: Long, ids: Set<String>) {
        highlightRequests.update { it + 1 }
        pendingByTab.update { it + (id to ids) }
        if (id == _activeTabId.value) pendingHighlight.value = ids
        navigations.value.filter { it.tabId == id }.forEach { it.updateHighlights(ids) }
    }

    internal fun takePendingForTab(id: Long): Set<String> {
        val previous = pendingByTab.getAndUpdate { it - id }[id].orEmpty()
        if (id == _activeTabId.value) pendingHighlight.value = emptySet()
        navigations.value.filter { it.tabId == id }.forEach { it.updateHighlights(emptySet()) }
        return previous
    }

    private fun locationStacks(): List<List<PikoPathBreadcrumb>> {
        val active = _activeTabId.value
        val kept = _tabs.value.filter { it.id != active }.map { it.stack to it.history } + (_folderStackFlow.value to _historyFlow.value)
        return kept.flatMap { (stack, history) -> listOf(stack) + history.back + history.forward }
    }

    override fun refreshFolderReferences() {
        if (navigationAccount.value != repository.currentAccount) return
        val index = folderIndex
        val mounts = repository.localMounts
        _folderStackFlow.update { index.resolve(mounts.restoredStack(it)) }
        _historyFlow.update { it.retainingValid(_folderStackFlow.value, mounts::isMountedCached).resolved(index) }
        _tabs.update { tabs -> tabs.map { tab ->
            val stack = index.resolve(mounts.restoredStack(tab.stack))
            tab.copy(stack = stack, history = tab.history.retainingValid(stack, mounts::isMountedCached).resolved(index))
        } }
        // 截短了的（停在删掉的文件夹里）不留：那个文件夹已经去不了，留着的是它的上级，人并没有专门去过
        recentFolders.rewrite { stacks -> stacks.filter { stack -> stack.all { mounts.isMountedCached(it.id) } }
            .mapNotNull { stack -> index.resolve(stack).takeIf { it.lastOrNull()?.id == stack.lastOrNull()?.id } } }
        publishTabs()
    }

    override fun scrollAnchor(folderId: String): ScrollAnchor? = scrollAnchorForTab(_activeTabId.value, folderId)

    override fun saveScrollAnchor(folderId: String, anchor: ScrollAnchor) {
        saveScrollAnchorForTab(_activeTabId.value, folderId, anchor)
    }

    internal fun scrollAnchorForTab(id: Long, folderId: String): ScrollAnchor? = scrollAnchors.value[id]?.get(folderId)

    internal fun saveScrollAnchorForTab(id: Long, folderId: String, anchor: ScrollAnchor) {
        if (tabSnapshot(id)?.stack?.none { it.id == folderId } != false) return
        scrollAnchors.update { current -> current + (id to (current[id].orEmpty() + (folderId to anchor))) }
    }

    private fun stackChanged() {
        // 库不是文件夹，不进「最近去过」；库里的子文件夹的路径以库开头，从命令面板再打开时也回不到真实的上级
        if (_folderStackFlow.value.library == null && _folderStackFlow.value.archive == null &&
            _folderStackFlow.value.none { dev.piko.shared.data.ImportPreviewLocation.of(it.id) != null }
        ) recentFolders.visited(_folderStackFlow.value)
        forgetFoldersOutsideStack()
        publishTabs()
    }

    // 历史里的位置也留着：后退回去时首帧就是原来的滚动位置。别的标签停着的位置与它们的历史同样留着，切回去是即时的。
    // 列表本身不在这里丢：出了路径的目录照最近列过的留着，由 rememberListing 按数量淘汰
    private fun forgetFoldersOutsideStack() {
        val snapshots = entrySnapshots.value.values.groupBy { it.tabId }
        val kept = _tabs.value.associate { tab ->
            val current = requireNotNull(tabSnapshot(tab.id))
            val saved = snapshots[tab.id].orEmpty().flatMap { listOf(it.previousStack) + it.previousHistory.back + it.previousHistory.forward }
            tab.id to (listOf(current.stack) + current.history.back + current.history.forward + saved).flatten().mapTo(HashSet()) { it.id }
        }
        scrollAnchors.update { tabs -> tabs.filterKeys { it in kept }.mapValues { (id, anchors) -> anchors.filterKeys { it in kept.getValue(id) } } }
    }

    override fun pushFolder(id: String, name: String) {
        moveTo(_folderStackFlow.value + PikoPathBreadcrumb(id, name))
    }

    /** 换到一条完整的路径，记进历史：在网盘中显示、从星标或传输跳过去，后退能回到跳之前的地方。 */
    override fun updateFolderStack(stack: List<PikoPathBreadcrumb>) {
        if (stack.isNotEmpty()) moveTo(stack)
    }

    /** 启动时恢复上次退出时的位置。不记历史：后退不该退到恢复之前那一瞬的根目录。 */
    override fun restoreFolderStack(stack: List<PikoPathBreadcrumb>) {
        if (stack.isEmpty()) return
        val restored = repository.localMounts.restoredStack(stack)
        val account = repository.currentAccount
        val scoped = if (account == null) restored else accountScopedStack(account, restored)
        _folderStackFlow.value = folderIndex.resolve(scoped)
        _historyFlow.update { it.retainingValid(_folderStackFlow.value, repository.localMounts::isMountedCached) }
        stackChanged()
    }

    override fun popToBreadcrumb(index: Int): PikoPathBreadcrumb? {
        val stack = _folderStackFlow.value
        if (index !in 0 until stack.lastIndex) return null
        val child = stack[index + 1]
        moveTo(stack.take(index + 1))
        return child
    }

    /**
     * 直接跳到某个目录，中间层级不可知，栈只留根与目标两级。目标本身是根时只留根：
     * 秒传的保存目标可以是根目录，拼成两级会出现两个「网盘」，返回一次还停在原地。
     */
    override fun navigateToFolder(breadcrumb: PikoPathBreadcrumb) {
        val current = _folderStackFlow.value
        val currentIndex = current.indexOfLast { it.id == breadcrumb.id }
        if (currentIndex >= 0) moveTo(current.take(currentIndex + 1))
        else moveTo(if (breadcrumb.id.isEmpty()) listOf(ROOT_BREADCRUMB) else listOf(ROOT_BREADCRUMB, breadcrumb))
    }

    /** Saved paths from earlier versions start directly at My Drive; retain their folder with the account ancestor. */
    private fun accountScopedStack(account: String, stack: List<PikoPathBreadcrumb>): List<PikoPathBreadcrumb> {
        if (homeStack.firstOrNull()?.id != DriveLibrary.ACCOUNTS.id || stack.firstOrNull()?.id != ROOT_BREADCRUMB.id) return stack
        return AccountDriveLocation.pathToDriveRoot(account, accountDisplayName(account)) + stack.drop(1)
    }

    override fun popFolder(): PikoPathBreadcrumb? {
        val stack = _folderStackFlow.value
        if (stack.size <= 1) return null
        moveTo(stack.dropLast(1))
        return stack.last()
    }

    override fun removeRecentFolder(folderId: String) = recentFolders.remove(folderId)

    override val retainedPaths: List<List<PikoPathBreadcrumb>> get() = locationStacks()
    override val referencedPaths: List<List<PikoPathBreadcrumb>> get() = retainedPaths + recentFolders.flow.value

    override val saveTargetContext = SaveTargetContext(
        currentFolder = { saveFolder(folderStackFlow.value) },
        folders = folderStackFlow.map(::saveFolder).distinctUntilChanged(),
    )

    private fun saveFolder(stack: List<PikoPathBreadcrumb>) =
        stack.lastOrNull { isDriveFolderId(it.id) } ?: ROOT_BREADCRUMB

    init {
        contexts.isPinned = ::isTabPinned
        repository.registerFolderReferences(this)
        job.invokeOnCompletion { repository.unregisterFolderReferences(this) }
        workScope.launch(start = CoroutineStart.UNDISPATCHED) {
            repository.accountChanges.collect { account ->
                if (account != null) enterAccount(account) else {
                    clipboard.clear()
                    pendingHighlight.value = emptySet()
                    pendingByTab.value = emptyMap()
                    navigations.value.forEach { it.updateHighlights(emptySet()) }
                }
                pinnedTabs.switchAccount(account)
                repository.localMounts.all()
                recentFolders.switchAccount(account)
            }
        }
        workScope.launch {
            pinnedTabs.flow.collect {
                val account = navigationAccount.value ?: return@collect
                val records = pinnedTabs.awaitAccountReady(account) ?: return@collect
                if (account == repository.currentAccount) reconcilePinnedTabs(records)
            }
        }
        workScope.launch {
            // 挂载表和最近访问都异步恢复，先读挂载表，避免把尚未载入的有效挂载当成失效位置。
            repository.localMounts.all()
            combine(repository.localMounts.flow, recentFolders.flow) { _, _ -> Unit }.collect {
                refreshFolderReferences()
            }
        }
    }

    fun close() {
        entrySnapshots.value = emptyMap()
        contextsFlow.value.filterNot { it is WorkspaceContext.File }.forEach(onContextClosed)
        clipboard.clear()
        job.cancel()
        tabsSave?.cancel()
        repository.unregisterFolderReferences(this)
    }

    companion object {
        private const val TAG = "DriveWorkspace"
        private const val FIRST_TAB_ID = 1L
        private const val TABS_SAVE_DELAY_MS = 1_000L
    }
}

@Serializable
private class SavedCrumb(val id: String, val name: String)

@Serializable
private class SavedTabs(
    val tabs: List<List<SavedCrumb>>,
    val active: Int,
    val ids: List<Long> = emptyList(),
    val pinIds: List<String?> = emptyList(),
    val notes: List<String> = emptyList(),
)

private val tabsJson = Json { ignoreUnknownKeys = true }
