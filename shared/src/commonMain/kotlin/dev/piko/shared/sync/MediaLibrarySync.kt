package dev.piko.shared.sync

import dev.piko.shared.data.PikoClientProvider
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.runSuspendCatching
import dev.piko.shared.library.LibraryStore
import dev.piko.shared.library.MediaLibrarySyncPayload
import dev.piko.shared.log.PikoLog
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

/**
 * Syncs per-account Media Library sections (with LWW deletion tombstones) and explicit manual
 * metadata bindings to `.piko/media-library-<timestamp>.json`.
 */
class MediaLibrarySync(
    private val clients: PikoClientProvider,
    private val remote: RemoteSettingsStore,
    private val libraryStore: LibraryStore,
    private val scope: CoroutineScope,
    private val enabled: Flow<Boolean>,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    constructor(
        clients: PikoClientProvider,
        driveRepo: PikoDriveRepository,
        libraryStore: LibraryStore,
        scope: CoroutineScope,
        enabled: Flow<Boolean>,
    ) : this(
        clients = clients,
        remote = DriveSettingsStore(clients, driveRepo, FILE_PREFIX, TAG),
        libraryStore = libraryStore,
        scope = scope,
        enabled = enabled,
    )

    private val lock = Mutex()

    @OptIn(FlowPreview::class)
    fun start() {
        scope.launch {
            combine(clients.currentClient, enabled) { client, on -> client?.account.takeIf { on } }
                .distinctUntilChanged()
                .collectLatest { account ->
                    if (account == null) return@collectLatest
                    val before = libraryStore.exportSyncPayload()
                    var handled = syncSnapshot(account).getOrElse { before }
                    libraryStore.state
                        .map { libraryStore.exportSyncPayload(it) }
                        .distinctUntilChanged()
                        .debounce(PUSH_DELAY_MS)
                        .collect { payload ->
                            if (payload != handled) {
                                handled = syncSnapshot(account).getOrElse { payload }
                            }
                        }
                }
        }
    }

    suspend fun syncNow(): Boolean = syncSnapshot().isSuccess

    private suspend fun syncSnapshot(expectedAccount: String? = null): Result<MediaLibrarySyncPayload> = lock.withLock {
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
                PikoLog.w(TAG, "Media library sync failed", err)
            }
        }
    }

    private fun checkAccount(account: String) {
        if (clients.currentClient.value?.account != account) throw SyncAccountSwitchedException()
    }

    private suspend fun sync(account: String): MediaLibrarySyncPayload {
        checkAccount(account)
        libraryStore.switchAccount(account)
        libraryStore.ensureLoaded(account)
        checkAccount(account)
        val local = libraryStore.exportSyncPayload()
        val text = remote.read(account)
        checkAccount(account)
        val remotePayload = if (text != null) {
            decode(text) ?: run {
                PikoLog.w(TAG, "Remote media library file is malformed or uses an unsupported version; skipping sync to preserve remote file")
                return local
            }
        } else {
            MediaLibrarySyncPayload()
        }
        if (text == null && local.isEmpty) {
            return local
        }
        val merged = libraryStore.mergeRemoteSync(remotePayload, expectedAccount = account)
            ?: throw SyncAccountSwitchedException()
        val pushed = (text != null || !merged.isEmpty) && merged != remotePayload
        if (pushed) {
            checkAccount(account)
            remote.write(account, encode(merged), now())
            checkAccount(account)
        }
        PikoLog.i(
            TAG,
            "Media library synced: sections(local=${local.sections.size}, remote=${if (text == null) "none" else remotePayload.sections.size.toString()}, merged=${merged.sections.size}), " +
                "manualBindings=${merged.manualBindings.size}, pushed=$pushed",
        )
        return merged
    }

    internal companion object {
        const val FILE_PREFIX = "media-library-"
        const val PUSH_DELAY_MS = 1_500L
        const val TAG = "MediaLibrarySync"

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

        fun encode(payload: MediaLibrarySyncPayload): String =
            json.encodeToString(MediaLibrarySyncPayload.serializer(), payload)

        fun decode(text: String): MediaLibrarySyncPayload? = runCatching {
            val decoded = json.decodeFromString(MediaLibrarySyncPayload.serializer(), text)
            if (decoded.version in 1..MediaLibrarySyncPayload.CURRENT_VERSION) decoded else null
        }.getOrNull()
    }
}
