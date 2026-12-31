package dev.piko.ui

import dev.piko.shared.sync.ArchivePasswordSync
import dev.piko.shared.sync.EncryptedSyncApplyOutcome
import dev.piko.shared.sync.EncryptedSyncStatus
import dev.piko.shared.sync.PikoSettingsSync
import dev.piko.shared.sync.PinnedTabSync
import dev.piko.shared.sync.SyncCipher
import dev.piko.shared.sync.SourceLedgerSync
import dev.piko.shared.sync.VaultTreeSync
import dev.piko.shared.download.DriveDownloadFolderSource
import dev.piko.ui.components.SegmentSession
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import dev.piko.data.auth.PikoUserPreferences
import dev.piko.data.repository.DriveRepository
import dev.piko.shared.data.VaultStore
import dev.piko.shared.data.AccountScopedPreferences
import dev.piko.shared.data.ArchivePasswordVault
import dev.piko.shared.data.InstantMagnetRepository
import dev.piko.shared.data.MoveHistory
import dev.piko.shared.data.OfflinePackTracker
import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.PikoTreeDatabaseFactory
import dev.piko.shared.data.PikoAccountRepository
import dev.piko.shared.data.PikoClientManager
import dev.piko.shared.data.AccountDriveLocation
import dev.piko.shared.data.DriveLibrary
import dev.piko.shared.data.PreviewTempFolder
import dev.piko.shared.data.TaskRepository
import dev.piko.shared.download.DownloadService
import dev.piko.shared.download.PikoDownloadCoordinator
import dev.piko.shared.media.MediaService
import dev.piko.shared.media.PikoMediaRepository
import dev.piko.shared.state.ArchiveBrowser
import dev.piko.shared.state.ArchiveExtractSession
import dev.piko.shared.state.FolderVaultSession
import dev.piko.shared.state.ClipFeedSession
import dev.piko.shared.state.DuplicateFinderState
import dev.piko.shared.state.DuplicateSession
import dev.piko.shared.state.InstantSaveRecords
import dev.piko.shared.state.InstantSession
import dev.piko.shared.state.InstantSheetState
import dev.piko.shared.state.launchOnAccountLeave
import dev.piko.shared.upload.PikoUploadCoordinator
import dev.piko.shared.upload.PikoUploadSources
import dev.piko.shared.net.PikPakDomainSelector
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFailure
import dev.piko.shared.library.LibraryCoordinator
import dev.piko.shared.library.LibraryMetadataHttp
import dev.piko.shared.media.subtitle.OnlineSubtitleService
import dev.piko.shared.scrape.MetaTubeService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.time.Clock

/**
 * 界面用到的进程级对象。各端在入口按自己的偏好、会话存储与下载实现拼好一份，
 * 经 [LocalPikoServices] 交给界面。这些对象的生命周期是进程，不是某个屏幕。
 */
@Stable
class PikoServices(
    platformPreferences: PikoUserPreferences,
    val clientManager: PikoClientManager,
    val downloadManager: DownloadService,
    val mediaRepository: MediaService,
    uploadSources: PikoUploadSources,
    /** 记下的文件夹内容跨进程保留在这里，见 FolderContentMemory。 */
    val cacheStore: PikoCacheStore? = null,
    /** 压缩包密码同步进网盘前的加密，两端都传 JvmSyncCipher；为 null 时不同步它们（截图环境）。 */
    syncCipher: SyncCipher? = null,
    /** 用户自己部署的 MetaTube，两端优先经 [metaTubeFactory] 按账号隔离偏好构造；均为 null 时设置里没有刮削一组（截图环境）。 */
    metaTube: MetaTubeService? = null,
    metaTubeFactory: ((PikoUserPreferences, CoroutineScope) -> MetaTubeService)? = null,
    /** 播放器在线字幕检索服务（迅雷 / SubtitleCat），两端传入；为 null 时隐藏在线字幕入口（iOS / 截图环境）。 */
    val onlineSubtitles: OnlineSubtitleService? = null,
    /** 媒体库远程元数据（TMDB / Bangumi）使用的 HTTP 客户端工厂。 */
    libraryMetadataHttp: LibraryMetadataHttp? = null,
    localFileAccess: (((String) -> Unit) -> dev.piko.shared.data.LocalFileAccess)? = null,
    treeDatabaseFactory: PikoTreeDatabaseFactory? = null,
    durableDatabaseFactory: PikoTreeDatabaseFactory? = null,
    val storyboardCache: dev.piko.shared.media.storyboard.StoryboardCache = dev.piko.shared.media.storyboard.InMemoryStoryboardCache(),
    cacheManager: dev.piko.shared.media.cache.PikoCacheManager? = null,
) {
    val memoryGovernor = dev.piko.shared.memory.PikoMemoryGovernor.Shared
    val workloadGovernor = dev.piko.shared.runtime.PikoWorkloadGovernor.Shared
    val appPresence = dev.piko.shared.runtime.AppPresence()

    private val appNoticesChannel = Channel<String>(Channel.BUFFERED)
    val appNotices: Flow<String> = appNoticesChannel.receiveAsFlow()
    fun postAppNotice(message: String) {
        appNoticesChannel.trySend(message)
    }

    // 不随任何界面结束的后台工作：离线任务的跟踪与 Piko-Temp 的清理
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val accountNavigationScope = CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Main.immediate)

    /** 统一缓存管理引擎（图片、播放分块、雪碧图、信息流、目录树统计与 LRU+TTL 自动清理）。 */
    val cacheManager: dev.piko.shared.media.cache.PikoCacheManager = cacheManager
        ?: dev.piko.shared.media.cache.PikoCacheManager(
            backends = mapOf(
                dev.piko.shared.media.cache.CacheCategory.PLAYBACK to downloadManager.fileCachePool.asCacheBackend(),
                dev.piko.shared.media.cache.CacheCategory.STORYBOARD to storyboardCache.asCacheBackend(),
            ),
            scope = backgroundScope,
        )

    /** 平台偏好，其中记着文件夹 ID 与 MetaTube 地址/令牌的几项换成按账号存的，见 AccountScopedPreferences。 */
    val preferences: PikoUserPreferences =
        cacheStore?.let { AccountScopedPreferences(platformPreferences, clientManager, it) } ?: platformPreferences

    /** 进程级 MetaTube 服务，必须绑定按账号隔离后的 [preferences] 而非未包装的底层平台偏好。 */
    val metaTube: MetaTubeService? = metaTubeFactory?.invoke(preferences, backgroundScope) ?: metaTube

    val driveRepository: DriveRepository = DriveRepository(
        clientManager,
        preferences,
        cacheStore,
        treeDatabaseFactory = treeDatabaseFactory,
        durableDatabaseFactory = durableDatabaseFactory,
    ).also {
        val repository = it
        it.localMounts.access = localFileAccess?.invoke { folder ->
            repository.applyChange(dev.piko.shared.data.DriveChange.ContentsChanged(setOf(folder)))
        }
        (mediaRepository as? PikoMediaRepository)?.let { repo ->
            repo.localMounts = it.localMounts
            repo.metadataSink = it.metadataSink
        }
    }
    val presentationStores = dev.piko.ui.workbench.AccountPresentationStores()
    val fileExecutionScopes = dev.piko.shared.state.AccountExecutionScopes(
        driveRepository, CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Main.immediate),
    )
    val fileWrites = dev.piko.shared.state.FileWriteSession(
        driveRepository, CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Main.immediate),
    )
    val historyEdits = dev.piko.shared.state.HistoryMutations(
        driveRepository, CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Main.immediate),
    )
    val vaultEntryEdits = dev.piko.shared.state.VaultEntryMutations(
        driveRepository, CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Main.immediate),
    )
    val driveWorkspace by lazy {
        dev.piko.shared.presentation.DriveWorkspace(
            driveRepository,
            cacheStore,
            backgroundScope,
            homeStack = listOf(DriveLibrary.ACCOUNTS.crumb),
            accountDisplayName = { account -> clientManager.accounts.value.find(account)?.displayName ?: account },
        )
    }

    /** Switch accounts and open that account's virtual My Drive location. This scope survives the screen replacement. */
    fun openDriveAccount(account: String) {
        accountNavigationScope.launch {
            clientManager.switchTo(account)
                .onSuccess {
                    driveWorkspace.bindActivatedAccount(account)
                    val displayName = clientManager.accounts.value.find(account)?.displayName ?: account
                    driveWorkspace.updateFolderStack(AccountDriveLocation.pathToDriveRoot(account, displayName))
                }
                .onFailure { clientManager.beginAddingAccount(account) }
        }
    }

    /** Open an account's virtual folder above My Drive so actions there resolve to that account's root. */
    fun openDriveAccountFolder(account: String) {
        accountNavigationScope.launch {
            clientManager.switchTo(account)
                .onSuccess {
                    driveWorkspace.bindActivatedAccount(account)
                    val displayName = clientManager.accounts.value.find(account)?.displayName ?: account
                    driveWorkspace.updateFolderStack(AccountDriveLocation.pathToAccountFolder(account, displayName))
                }
                .onFailure { clientManager.beginAddingAccount(account) }
        }
    }
    val libraryCoordinator: LibraryCoordinator = LibraryCoordinator(
        driveRepository = driveRepository,
        preferences = preferences,
        cacheStore = cacheStore,
        metaTubeService = this.metaTube,
        scope = backgroundScope,
        metadataHttp = libraryMetadataHttp,
    )
    val saveTargets = dev.piko.shared.state.SaveTargetBinding({ driveRepository.currentAccount }, driveRepository.accountChanges)
    private val _openDriveRequested = MutableStateFlow(false)
    val openDriveRequested: StateFlow<Boolean> = _openDriveRequested.asStateFlow()
    fun requestOpenDrive() {
        _openDriveRequested.value = true
        driveRepository.refreshActiveListings()
        onAppForegrounded()
    }
    fun consumeOpenDriveRequest() { _openDriveRequested.value = false }
    @Immutable
    class FileHighlightRequest internal constructor(val account: String, val ids: Set<String>)
    private val _fileHighlightRequested = MutableStateFlow<FileHighlightRequest?>(null)
    val fileHighlightRequested: StateFlow<FileHighlightRequest?> = _fileHighlightRequested.asStateFlow()
    fun requestFileHighlight(ids: Set<String>) {
        val account = driveRepository.currentAccount ?: return
        _fileHighlightRequested.value = FileHighlightRequest(account, ids.toSet())
    }
    fun consumeFileHighlight(request: FileHighlightRequest) { _fileHighlightRequested.compareAndSet(request, null) }
    val accountRepository: PikoAccountRepository = PikoAccountRepository(clientManager, driveRepository, backgroundScope)
    val instantMagnetRepository: InstantMagnetRepository = InstantMagnetRepository(clientManager)
    val taskRepository: TaskRepository = TaskRepository(clientManager, driveRepository, instantMagnetRepository)

    val previewTempFolder = PreviewTempFolder(clientManager, driveRepository, instantMagnetRepository, backgroundScope)

    init {
        // 打开归档条目时借的对象放进 Piko-Temp：取到直链就删，偶有删不掉的也随 Piko-Temp 一起清走
        (mediaRepository as? PikoMediaRepository)?.leaseFolder = { owner -> previewTempFolder.folderId(owner).getOrThrow() }
        // 绑定默认文件夹下载源，使在递归列目录（Listing）阶段退出的文件夹下载可在下次冷启动后自动接续展开
        downloadManager.bindDefaultFolderSource(DriveDownloadFolderSource(driveRepository))
        this.cacheManager.startPeriodicMaintenance()
    }

    val vaultStore: VaultStore get() = driveRepository.vault

    val offlinePacks = OfflinePackTracker(instantMagnetRepository, driveRepository, preferences)

    private var taskCenterAccount: String? = null
    private var taskCenterState: dev.piko.shared.state.TransfersState? = null
    internal fun taskCenterFor(account: String): dev.piko.shared.state.TransfersState {
        if (taskCenterAccount != account || taskCenterState == null) {
            taskCenterAccount = account
            taskCenterState = dev.piko.shared.state.TransfersState(
                downloadManager, taskRepository, offlinePacks, fileExecutionScopes.forAccount(account),
                driveRepository, uploadManager, instantSaveRecords, account, archiveExtractSession,
                folderVaultSession, listsServerWork = true, fileWrites = fileWrites,
                receiving = receivingActivity,
            )
        }
        return requireNotNull(taskCenterState)
    }

    val taskCenter: dev.piko.shared.state.TransfersState
        get() = taskCenterFor(requireNotNull(driveRepository.currentAccount))

    val moveHistory = MoveHistory(preferences, driveRepository, backgroundScope)

    /** 部分设置同步到网盘的 .piko 文件夹，登录后自己开始，见 PikoSettingsSync。 */
    val settingsSync = PikoSettingsSync(clientManager, driveRepository, preferences, cacheStore, backgroundScope, preferences.settingsSyncFlow)
        .also { it.start() }
    private val vaultTreeSync = VaultTreeSync(clientManager, driveRepository, backgroundScope, preferences.settingsSyncFlow)
        .also { it.start() }
    private val vaultStarSync = dev.piko.shared.sync.VaultStarSync(clientManager, driveRepository, backgroundScope, preferences.settingsSyncFlow)
        .also { it.start() }
    private val sourceLedgerSync = SourceLedgerSync(clientManager, driveRepository, backgroundScope, preferences.settingsSyncFlow)
        .also { it.start() }
    val vaultOpsSync = dev.piko.shared.sync.VaultOpsSync(clientManager, driveRepository, backgroundScope, preferences.settingsSyncFlow)
        .also { it.start() }
    val pinnedTabSync = PinnedTabSync(clientManager, driveRepository, driveWorkspace.pinnedTabs, backgroundScope, preferences.settingsSyncFlow)
        .also { it.start() }
    val mediaLibrarySync = dev.piko.shared.sync.MediaLibrarySync(
        clientManager,
        driveRepository,
        libraryCoordinator.libraryStore,
        backgroundScope,
        preferences.settingsSyncFlow,
    ).also { it.start() }
    val subtitleCalibrations = dev.piko.shared.data.SubtitleCalibrationProfileStore(cacheStore, backgroundScope)
        .also { it.switchAccount(clientManager.currentClient.value?.account) }
    val subtitleCalibrationSync = dev.piko.shared.sync.SubtitleCalibrationSync(
        clientManager,
        driveRepository,
        subtitleCalibrations,
        backgroundScope,
        preferences.settingsSyncFlow,
    ).also { it.start() }
    val driveSubtitleSaver = dev.piko.shared.media.subtitle.DriveSubtitleSaver(driveRepository)

    // 进程刚启动时各 Sync.start() 已经发起了首轮同步，初始化为当前时刻可避免开屏窗口首次获得焦点时立刻重复跑第二轮同步
    @Volatile
    private var lastForegroundSyncMs = Clock.System.now().toEpochMilliseconds()

    /** 设置页「立即同步」：一并拉取与推送偏好设置、固定标签、归档树、归档星标、引用账本与来源账本。 */
    suspend fun syncAllNow() {
        kotlinx.coroutines.coroutineScope {
            launch { settingsSync.syncNow() }
            launch { pinnedTabSync.syncNow() }
            launch { mediaLibrarySync.syncNow() }
            launch { subtitleCalibrationSync.syncNow() }
            launch { vaultTreeSync.syncNow() }
            launch { vaultStarSync.syncNow() }
            launch { vaultOpsSync.syncNow() }
            launch { sourceLedgerSync.syncNow() }
            launch { archivePasswordSync?.syncNow() }
            launch { metaTubeSync?.syncNow() }
        }
    }

    fun onWindowFocusChanged(windowId: String, focused: Boolean) {
        if (appPresence.onWindowFocusChanged(windowId, focused)) {
            onAppForegrounded()
        }
    }

    fun onWindowClosed(windowId: String) {
        appPresence.onWindowClosed(windowId)
    }

    /** 窗口重新获得焦点或应用回到前台时轻量增量拉取固定标签与设置（60 秒冷却防抖），无需重启应用即可跨端实时同步。 */
    fun onAppForegrounded() {
        val now = Clock.System.now().toEpochMilliseconds()
        if (now - lastForegroundSyncMs < FOREGROUND_SYNC_COOLDOWN_MS) return
        lastForegroundSyncMs = now
        backgroundScope.launch {
            workloadGovernor.awaitBackgroundSyncAllowed()
            workloadGovernor.awaitNoUrgentPlayback()
            if (clientManager.currentClient.value != null && preferences.settingsSyncFlow.first()) {
                io.github.nihildigit.pikpak.withApiPriority(io.github.nihildigit.pikpak.ApiRequestPriority.BACKGROUND) {
                    pinnedTabSync.syncNow()
                    mediaLibrarySync.syncNow()
                    subtitleCalibrationSync.syncNow()
                    vaultOpsSync.syncIfEnabled()
                    settingsSync.syncNow()
                    metaTubeSync?.syncNow()
                }
            }
        }
    }
    /** 当前账号存过的压缩包密码，解压、浏览压缩包与设置页共用这一个，见 ArchivePasswordVault。 */
    val archivePasswords = ArchivePasswordVault(clientManager, clientManager.archivePasswordStore, preferences)
        .also { it.start(backgroundScope) }

    private val archivePasswordSync = syncCipher?.let {
        ArchivePasswordSync(clientManager, driveRepository, archivePasswords, it, backgroundScope, preferences.settingsSyncFlow).also { sync -> sync.start() }
    }

    private val metaTubeSync = syncCipher?.let {
        dev.piko.shared.sync.MetaTubeSync(clientManager, driveRepository, preferences, cacheStore, it, backgroundScope, preferences.settingsSyncFlow)
            .also { sync -> sync.start() }
    }

    /** 解压密码与 MetaTube 加密同步的综合状态（供设置页提示配置口令或处理密钥不匹配）。 */
    val encryptedSyncStatus: StateFlow<EncryptedSyncStatus> =
        if (archivePasswordSync != null && metaTubeSync != null) {
            kotlinx.coroutines.flow.combine(archivePasswordSync.status, metaTubeSync.status) { a, b ->
                when {
                    a == EncryptedSyncStatus.LockedKeyMismatch || b == EncryptedSyncStatus.LockedKeyMismatch ->
                        EncryptedSyncStatus.LockedKeyMismatch
                    a == EncryptedSyncStatus.CorruptOrUnsupported || b == EncryptedSyncStatus.CorruptOrUnsupported ->
                        EncryptedSyncStatus.CorruptOrUnsupported
                    a == EncryptedSyncStatus.LockedNoKey || b == EncryptedSyncStatus.LockedNoKey ->
                        EncryptedSyncStatus.LockedNoKey
                    a == EncryptedSyncStatus.Unlocked || b == EncryptedSyncStatus.Unlocked ->
                        EncryptedSyncStatus.Unlocked
                    else -> EncryptedSyncStatus.Idle
                }
            }.let { combined ->
                kotlinx.coroutines.flow.MutableStateFlow(EncryptedSyncStatus.Idle).also { out ->
                    backgroundScope.launch { combined.collect { out.value = it } }
                }
            }
        } else {
            MutableStateFlow(EncryptedSyncStatus.Idle)
        }

    val supportsEncryptedSync: Boolean get() = archivePasswordSync != null

    suspend fun hasSyncPassphraseForCurrentAccount(): Boolean {
        val account = clientManager.currentClient.value?.account ?: return false
        return clientManager.hasSyncPassphrase(account)
    }

    suspend fun updateSyncPassphrase(passphrase: String): PassphraseUpdateResult {
        val account = clientManager.currentClient.value?.account ?: return PassphraseUpdateResult.Failed
        return try {
            if (passphrase.isEmpty()) {
                clientManager.setSyncPassphrase(account, "")
                val (archiveOut, metaTubeOut) = coroutineScope {
                    val a = async { archivePasswordSync?.applyPassphrase(account, "", null) ?: EncryptedSyncApplyOutcome.UNLOCKED }
                    val m = async { metaTubeSync?.applyPassphrase(account, "", null) ?: EncryptedSyncApplyOutcome.UNLOCKED }
                    a.await() to m.await()
                }
                return if (archiveOut == EncryptedSyncApplyOutcome.UNLOCKED && metaTubeOut == EncryptedSyncApplyOutcome.UNLOCKED) {
                    PassphraseUpdateResult.SavedAndSynced
                } else {
                    PassphraseUpdateResult.SavedOffline
                }
            }

            val previousPassphrase = clientManager.rawSyncPassphrase(account)
            val previousKey = clientManager.syncKeyFor(account)
            val isKeyRotation = previousKey != null && previousKey.secret != passphrase
            val (archiveCheck, metaTubeCheck) = coroutineScope {
                val a = async { archivePasswordSync?.checkPassphrase(account, passphrase, previousKey) ?: EncryptedSyncApplyOutcome.UNLOCKED }
                val m = async { metaTubeSync?.checkPassphrase(account, passphrase, previousKey) ?: EncryptedSyncApplyOutcome.UNLOCKED }
                a.await() to m.await()
            }
            if (archiveCheck == EncryptedSyncApplyOutcome.KEY_MISMATCH || metaTubeCheck == EncryptedSyncApplyOutcome.KEY_MISMATCH) {
                return PassphraseUpdateResult.KeyMismatch
            }
            // 从已有密钥轮换到新口令时，若离线或远端不可达（DEFERRED），不得覆盖本机旧密钥，否则重启后将丢失自动迁移能力
            if (isKeyRotation && (archiveCheck != EncryptedSyncApplyOutcome.UNLOCKED || metaTubeCheck != EncryptedSyncApplyOutcome.UNLOCKED)) {
                return PassphraseUpdateResult.Failed
            }

            clientManager.setSyncPassphrase(account, passphrase)
            val archiveOut = archivePasswordSync?.applyPassphrase(account, passphrase, previousKey) ?: EncryptedSyncApplyOutcome.UNLOCKED
            if (isKeyRotation && archiveOut != EncryptedSyncApplyOutcome.UNLOCKED) {
                clientManager.setSyncPassphrase(account, previousPassphrase.orEmpty())
                return if (archiveOut == EncryptedSyncApplyOutcome.KEY_MISMATCH) {
                    PassphraseUpdateResult.KeyMismatch
                } else {
                    PassphraseUpdateResult.Failed
                }
            }
            val metaTubeOut = metaTubeSync?.applyPassphrase(account, passphrase, previousKey) ?: EncryptedSyncApplyOutcome.UNLOCKED
            when {
                archiveOut == EncryptedSyncApplyOutcome.KEY_MISMATCH || metaTubeOut == EncryptedSyncApplyOutcome.KEY_MISMATCH -> {
                    if (archiveOut != EncryptedSyncApplyOutcome.UNLOCKED && metaTubeOut != EncryptedSyncApplyOutcome.UNLOCKED) {
                        clientManager.setSyncPassphrase(account, previousPassphrase.orEmpty())
                    }
                    PassphraseUpdateResult.KeyMismatch
                }
                archiveOut == EncryptedSyncApplyOutcome.DEFERRED || metaTubeOut == EncryptedSyncApplyOutcome.DEFERRED ->
                    PassphraseUpdateResult.SavedOffline
                else -> PassphraseUpdateResult.SavedAndSynced
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            PikoLog.w(TAG, "Failed to update sync passphrase: ${e::class.simpleName}")
            PassphraseUpdateResult.Failed
        }
    }

    suspend fun resetEncryptedSyncRemote(): Boolean {
        val account = clientManager.currentClient.value?.account ?: return false
        return coroutineScope {
            val archiveOk = async { archivePasswordSync?.resetRemoteWithCurrentKey(account) ?: true }
            val metaTubeOk = async { metaTubeSync?.resetRemoteWithCurrentKey(account) ?: true }
            archiveOk.await() && metaTubeOk.await()
        }
    }

    /** API 走哪个根域名：用户固定的，或登录后测速自动挑的（冷启动先沿用上次测通的域名），见 PikPakDomainSelector。 */
    val domainSelector = PikPakDomainSelector(clientManager, preferences, backgroundScope, cacheStore).also { it.start() }

    val uploadManager = PikoUploadCoordinator(clientManager, preferences, uploadSources, driveRepository, backgroundScope)

    val instantSaveRecords = InstantSaveRecords(clientManager, cacheStore, backgroundScope)
    // 主线程且与进程同寿：会话在这个作用域上改 Compose 状态，离开网盘页后解压仍要继续。
    // 这些进程级 Compose 状态持有者须在全局快照中预创建，避免首次在 snapshotFlow 的只读快照或未提交的组合快照里惰性实例化后跨快照读取崩溃。
    val archiveExtractSession: ArchiveExtractSession = ArchiveExtractSession(
        clientProvider = clientManager,
        driveRepository = driveRepository,
        vault = archivePasswords,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    )

    val receivingActivity = dev.piko.shared.presentation.ReceivingActivity(
        instantSaveRecords, uploadManager, instantMagnetRepository.offlineSubmissions, archiveExtractSession, offlinePacks, backgroundScope,
    )

    val instantSession: InstantSession = InstantSession(
        newScope = { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) },
        newState = { scope, magnet ->
            InstantSheetState(
                instantMagnetRepository,
                driveRepository,
                preferences,
                previewTempFolder,
                offlinePacks,
                instantSaveRecords,
                scope,
                magnet,
                saveTargetContext = saveTargets.context,
            )
        },
        newStateForDraft = { scope, saveScope, magnet, target ->
            InstantSheetState(
                instantMagnetRepository, driveRepository, preferences, previewTempFolder,
                offlinePacks, instantSaveRecords, scope, magnet,
                saveTargetContext = target, saveScope = saveScope,
            )
        },
    )

    val addLink by lazy { dev.piko.shared.presentation.AddLinkViewModel(instantSession) }

    /** 挂在进程级服务上，网盘页被压栈页临时盖住而离开组合时状态不丢；主动关掉面板即结束会话，见 [SegmentSession]。 */
    val segmentSession: SegmentSession by lazy { SegmentSession() }

    val duplicateSessions = androidx.compose.runtime.mutableStateListOf<DuplicateSession>()

    fun newDuplicateSession(): DuplicateSession =
        DuplicateSession(
            newScope = { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) },
            newState = { scope, root -> DuplicateFinderState(clientManager, driveRepository, scope, root) },
        ).also(duplicateSessions::add)

    fun releaseDuplicateSession(session: DuplicateSession) {
        session.end()
        duplicateSessions.remove(session)
    }

    val duplicateSession: DuplicateSession by lazy { newDuplicateSession() }

    // 网盘页重建后，进过的压缩包的密码与列过的层还在，见 ArchiveBrowser
    val archiveBrowser: ArchiveBrowser by lazy {
        ArchiveBrowser(clientManager, archivePasswords, scratchFolder = { owner -> previewTempFolder.folderId(owner) })
    }

    // 主线程且与进程同寿：离开网盘页后归档仍要继续（在全局快照中预创建，避免被 snapshotFlow 首次触发）
    val folderVaultSession: FolderVaultSession = FolderVaultSession(
        driveRepository, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    ).also { session ->
        session.conflictReason = { targets ->
            val commands = dev.piko.shared.presentation.FileCommands(driveRepository, fileWrites, vault = session, receiving = receivingActivity)
            (commands.vaultAvailability(targets) as? dev.piko.shared.presentation.ActionAvailability.Blocked)?.reason
        }
    }

    // 点进行中的系统通知要看传输页。应用可能正冷启动、还没登录，所以是待办而不是事件，由主界面组合时取走，
    // 外部通知要求打开任务页，主界面出现后再消费。
    private val _openTransfersRequested = MutableStateFlow(false)
    val openTransfersRequested: StateFlow<Boolean> = _openTransfersRequested.asStateFlow()

    fun requestOpenTransfers() {
        _openTransfersRequested.value = true
    }

    fun consumeOpenTransfersRequest() {
        _openTransfersRequested.value = false
    }

    // 切到传输页时一并给的提示（如刚存下默认下载画质）。发出时传输页还没组合出来，SharedFlow 没有订阅者会丢掉，
    // 所以用 Channel 存着，等传输页取走
    private val transfersNotices = Channel<String>(Channel.BUFFERED)
    val transfersNotice: Flow<String> = transfersNotices.receiveAsFlow()

    fun noticeOnTransfers(message: String) {
        transfersNotices.trySend(message)
    }

    // 主线程且与进程同寿：打开完整播放器时随机片段页可能被销毁，队列要留着回来接着看
    val clipFeedSession: ClipFeedSession by lazy {
        ClipFeedSession(clientManager, driveRepository, mediaRepository, cacheStore, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), preferences)
    }

    init {
        backgroundScope.launch {
            clientManager.currentClient.collect { client ->
                subtitleCalibrations.switchAccount(client?.account)
            }
        }
        val mainSessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        // 登录或切号瞬间在主线程全局快照里预热 taskCenter，避免首次在 snapshotFlow 的只读快照或未提交的组合快照中创建 TransfersState
        mainSessionScope.launch {
            clientManager.currentClient.collect { client ->
                if (client != null) taskCenterFor(client.account)
            }
        }
        // 未完成的添加链接、查重、解压、片段下载、信息流与归档都属于上一个账号：保存目标、文件 ID 都是那边的。
        // 主线程上当场结束，会话的状态只在主线程上改
        mainSessionScope.launchOnAccountLeave(clientManager) { left ->
            val transition = if (clientManager.currentClient.value == null) "Signed out" else "Switched account"
            PikoLog.i(TAG, "$transition: ending process-scoped sessions for previous account")
            presentationStores.leave(left)
            if (taskCenterAccount == left) { taskCenterAccount = null; taskCenterState = null }
            fileWrites.clear(left)
            historyEdits.clear(left)
            vaultEntryEdits.clear(left)
            instantSaveRecords.clearAttempts(left)
            instantMagnetRepository.offlineSubmissions.clear(left)
            driveRepository.localMounts.access?.cancelPending()
            driveRepository.enterAccount(clientManager.currentClient.value?.account)
            subtitleCalibrations.switchAccount(clientManager.currentClient.value?.account)
            _fileHighlightRequested.value?.takeIf { it.account == left }?.let(::consumeFileHighlight)
            instantSession.clear()
            duplicateSessions.toList().forEach { it.end() }
            duplicateSessions.clear()
            archiveExtractSession.clear(left)
            archiveBrowser.clear()
            segmentSession.end()
            clipFeedSession.endAccount(left)
            folderVaultSession.cancel()
            dev.piko.shared.media.proxy.ExternalPlayerStreams.closeAll()
            dev.piko.shared.media.proxy.HtmlDocumentProxySessions.closeAll()
        }
        backgroundScope.launch {
            val cleanedAccounts = mutableSetOf<String>()
            clientManager.currentClient.collectLatest { client ->
                if (client == null) return@collectLatest
                coroutineScope {
                    // 等目标账号的持久化库与各账号钩子初始化完毕后再触发恢复，避免换号瞬间读到上一账号或空状态
                    driveRepository.durableStore?.readyState?.first { it?.account == client.account }
                    // 触发惰性会话实例化，使未进入任务页/网盘页时服务端解压恢复亦能随账号就绪启动
                    withContext(Dispatchers.Main.immediate) { archiveExtractSession }
                    val pendingInstantJobs = driveRepository.workJournal
                        ?.loadInProgressInstantSaveJobs(client.account)
                        .orEmpty()
                    val hasReusablePreviews = pendingInstantJobs.any { (_, payload) -> payload.reusableIds.isNotEmpty() }
                    if (!hasReusablePreviews && cleanedAccounts.add(client.account)) {
                        previewTempFolder.clear(client).logFailure(TAG, "Failed to clean up Piko-Temp after sign-in")
                    }
                    launch {
                        runCatching {
                            dev.piko.shared.state.InstantSaveRecovery.resumeInProgress(
                                client = client,
                                driveRepo = driveRepository,
                                instantRepo = instantMagnetRepository,
                                saveRecords = instantSaveRecords,
                            )
                            if (hasReusablePreviews && cleanedAccounts.add(client.account)) {
                                previewTempFolder.clear(client).logFailure(TAG, "Failed to clean up Piko-Temp after instant-save recovery")
                            }
                        }.logFailure(TAG, "Failed to resume durable instant-save jobs")
                    }
                    // 换号或退出登录时 collectLatest 取消它，换成新账号的记录重来
                    offlinePacks.run(client.account)
                }
            }
        }
    }
}

private const val TAG = "Services"
private const val FOREGROUND_SYNC_COOLDOWN_MS = 60_000L

enum class PassphraseUpdateResult {
    SavedAndSynced,
    KeyMismatch,
    SavedOffline,
    Failed,
}

val LocalPikoServices = staticCompositionLocalOf<PikoServices> {
    error("PikoServices 未提供，入口要用 PikoApp 包一层")
}
