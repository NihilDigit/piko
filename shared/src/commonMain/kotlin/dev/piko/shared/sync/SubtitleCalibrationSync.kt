package dev.piko.shared.sync

import dev.piko.shared.data.PikoClientProvider
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.SubtitleCalibrationProfileStore
import dev.piko.shared.data.SubtitleCalibrationSnapshot
import dev.piko.shared.data.runSuspendCatching
import dev.piko.shared.log.PikoLog
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 第一层字幕时间轴记忆云同步：独立普通 JSON LWW 账本（`.piko/subtitle-timings-<时间戳>.json`），
 * 与 `DriveSettingsStore` 共用 `.piko` 列表缓存并跟随常规设置同步开关；
 * 仅同步 `drive:` / `gcid:` / `embedded:` / `extracted:` 标识，过滤本机 `local:` 路径。
 */
class SubtitleCalibrationSync(
    private val clients: PikoClientProvider,
    private val remote: RemoteSettingsStore,
    private val store: SubtitleCalibrationProfileStore,
    private val scope: CoroutineScope,
    private val enabled: Flow<Boolean>,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    constructor(
        clients: PikoClientProvider,
        driveRepo: PikoDriveRepository,
        store: SubtitleCalibrationProfileStore,
        scope: CoroutineScope,
        enabled: Flow<Boolean>,
    ) : this(clients, DriveSettingsStore(clients, driveRepo, FILE_PREFIX, TAG), store, scope, enabled)

    private val lock = Mutex()

    @OptIn(FlowPreview::class)
    fun start() {
        scope.launch {
            combine(clients.currentClient, enabled) { client, on -> client?.account.takeIf { on } }
                .distinctUntilChanged()
                .collectLatest { account ->
                    if (account == null) return@collectLatest
                    val before = store.flow.value
                    var handled = syncSnapshot(account).getOrElse { before }
                    store.flow.debounce(PUSH_DELAY_MS).collect { snapshot ->
                        if (SubtitleCalibrationProfileStore.encodeForCloud(snapshot) !=
                            SubtitleCalibrationProfileStore.encodeForCloud(handled)
                        ) {
                            handled = syncSnapshot(account).getOrElse { snapshot }
                        }
                    }
                }
        }
    }

    suspend fun syncNow(): Boolean = syncSnapshot().isSuccess

    private suspend fun syncSnapshot(expectedAccount: String? = null): Result<SubtitleCalibrationSnapshot> = lock.withLock {
        val account = clients.currentClient.value?.account
            ?: return@withLock Result.failure(IllegalStateException("No active account"))
        if (expectedAccount != null && account != expectedAccount) {
            PikoLog.d(TAG, "Skipped sync: active account changed")
            return@withLock Result.failure(SyncAccountSwitchedException())
        }
        runSuspendCatching { sync(account) }.onFailure { err ->
            if (err is SyncAccountSwitchedException) {
                PikoLog.d(TAG, "Skipped sync: active account changed")
            } else {
                PikoLog.w(TAG, "Subtitle calibration sync failed", err)
            }
        }
    }

    private fun checkAccount(account: String) {
        if (clients.currentClient.value?.account != account) throw SyncAccountSwitchedException()
    }

    private suspend fun sync(account: String): SubtitleCalibrationSnapshot {
        checkAccount(account)
        store.switchAccount(account)
        val local = store.awaitAccountReady(account) ?: throw SyncAccountSwitchedException()
        checkAccount(account)
        val text = remote.read(account)
        checkAccount(account)
        val remoteSnapshot = if (text != null) {
            SubtitleCalibrationProfileStore.decode(text) ?: run {
                PikoLog.w(TAG, "Remote subtitle timings file is malformed or uses an unsupported version; skipping sync to preserve remote file")
                return local
            }
        } else {
            SubtitleCalibrationSnapshot()
        }
        val merged = store.mergeAndSnapshot(remoteSnapshot, now(), expectedAccount = account)
            ?: throw SyncAccountSwitchedException()
        val encodedMerged = SubtitleCalibrationProfileStore.encodeForCloud(merged)
        val encodedRemote = SubtitleCalibrationProfileStore.encodeForCloud(remoteSnapshot)
        val pushed = encodedMerged != encodedRemote
        if (pushed) {
            checkAccount(account)
            remote.write(account, encodedMerged, now())
            checkAccount(account)
        }
        PikoLog.i(
            TAG,
            "Subtitle calibrations synced: active=${merged.profiles.count { !it.isDeleted }}, " +
                "tombstones=${merged.profiles.count { it.isDeleted }}, pushed=$pushed",
        )
        return merged
    }

    private companion object {
        const val FILE_PREFIX = "subtitle-timings-"
        const val PUSH_DELAY_MS = 1_500L
        const val TAG = "SubtitleCalibrationSync"
    }
}
