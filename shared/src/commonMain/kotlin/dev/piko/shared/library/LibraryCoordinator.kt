package dev.piko.shared.library

import dev.piko.data.auth.PikoUserPreferences
import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.VaultStore
import dev.piko.shared.data.isPikoInternalFolder
import dev.piko.shared.log.PikoLog
import dev.piko.shared.naming.FileKind
import dev.piko.shared.naming.fileKindOf
import dev.piko.shared.scrape.MetaTubeService
import io.github.nihildigit.pikpak.FileStat
import io.ktor.client.HttpClient
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Opaque wrapper for a platform [HttpClient] factory so downstream UI modules (like `:ui-core`)
 * can pass it into [LibraryCoordinator] without depending on Ktor APIs directly.
 */
class LibraryMetadataHttp(
    internal val createClient: () -> HttpClient,
)

/**
 * Search hit returned by [LibraryCoordinator.searchCandidates] and passed to [LibraryCoordinator.applyManualMatch].
 */
typealias MetadataSearchHit = MetadataCandidate

/**
 * Reactive source of indexed drive files for the active account.
 */
interface LibraryFileSource {
    val currentAccount: StateFlow<String?>
    val files: StateFlow<List<LibraryFileInput>>
    fun refresh() {}
}

/**
 * Bridges [PikoDriveRepository]'s per-account [dev.piko.shared.data.DriveTreeIndex] into [LibraryFileSource].
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class DriveTreeLibraryFileSource(
    private val driveRepository: PikoDriveRepository,
    scope: CoroutineScope,
    debounceMillis: Long = DEFAULT_DEBOUNCE_MILLIS,
) : LibraryFileSource {
    private val sourceScope = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Default)
    private val _currentAccount = MutableStateFlow(driveRepository.currentAccount)
    override val currentAccount: StateFlow<String?> = _currentAccount.asStateFlow()

    private val _files = MutableStateFlow<List<LibraryFileInput>>(emptyList())
    override val files: StateFlow<List<LibraryFileInput>> = _files.asStateFlow()

    private val refreshNonce = MutableStateFlow(0L)

    init {
        sourceScope.launch {
            driveRepository.accountChanges.collectLatest { account ->
                _currentAccount.value = account
                if (account == null) {
                    _files.value = emptyList()
                    return@collectLatest
                }
                combine(
                    driveRepository.driveTreeIndex.flow.map { it.revision }.distinctUntilChanged(),
                    refreshNonce,
                ) { rev, nonce -> rev to nonce }
                    .debounce(debounceMillis)
                    .collectLatest {
                        val snapshot = withContext(Dispatchers.Default) {
                            collectIndexedFiles(driveRepository)
                        }
                        if (_currentAccount.value == account) {
                            _files.value = snapshot
                        }
                    }
            }
        }
    }

    override fun refresh() {
        refreshNonce.value = refreshNonce.value + 1L
    }

    companion object {
        private const val DEFAULT_DEBOUNCE_MILLIS = 300L

        internal fun collectIndexedFiles(driveRepository: PikoDriveRepository): List<LibraryFileInput> {
            val tree = driveRepository.driveTreeIndex
            if (tree.isClosed) return emptyList()
            val state = tree.flow.value
            val out = LinkedHashMap<String, LibraryFileInput>()

            fun accept(file: FileStat) {
                if (file.trashed) return
                if (isPikoInternalFolder(file, file.parentId)) return
                if (VaultStore.looksLikeManifest(file) || VaultStore.isRecoveryFile(file)) return
                out[file.id] = file.toLibraryFileInput()
            }

            if (!tree.isPersistent) {
                for (entry in state.entries.values) {
                    accept(entry)
                }
            } else {
                val folderIds = LinkedHashSet<String>(state.entries.size + 1)
                folderIds.add("")
                for (folder in state.entries.values) {
                    if (!folder.trashed && !isPikoInternalFolder(folder, folder.parentId)) {
                        accept(folder)
                        if (folder.isFolder) {
                            folderIds.add(folder.id)
                        }
                    }
                }
                for (folderId in folderIds) {
                    val children = tree.children(folderId).files
                    for (child in children) {
                        accept(child)
                    }
                }
            }

            return out.values.toList()
        }

        internal fun FileStat.toLibraryFileInput(): LibraryFileInput {
            val kind = if (isFolder) null else fileKindOf(name)
            val video = !isFolder && (
                mimeType.startsWith("video/", ignoreCase = true) ||
                    kind == FileKind.VIDEO
                )
            val image = !isFolder && !video && (
                mimeType.startsWith("image/", ignoreCase = true) ||
                    kind == FileKind.IMAGE
                )
            val modifiedMillis = modifiedTime.takeIf { it.isNotBlank() }?.let { raw ->
                runCatching { Instant.parse(raw).toEpochMilliseconds() }.getOrDefault(0L)
            } ?: 0L
            return LibraryFileInput(
                fileId = id,
                parentId = parentId,
                name = name,
                isFolder = isFolder,
                gcid = hash.takeIf { it.isNotBlank() },
                sizeBytes = sizeBytes,
                mimeType = mimeType.takeIf { it.isNotBlank() },
                thumbnailUrl = thumbnailLink.takeIf { it.isNotBlank() },
                isVideo = video,
                isImage = image,
                modifiedAt = modifiedMillis,
            )
        }
    }
}

/**
 * Resolved set of configured [MetadataProvider]s for a scraping or search operation.
 */
data class ConfiguredMetadataProviders(
    val metaTube: MetadataProvider? = null,
    val tmdb: MetadataProvider? = null,
    val bangumi: MetadataProvider? = null,
) {
    fun all(): List<MetadataProvider> = listOfNotNull(metaTube, tmdb, bangumi)

    fun byId(providerId: String): MetadataProvider? = when (providerId.lowercase()) {
        MetaTubeMetadataProvider.PROVIDER_ID -> metaTube
        TmdbMetadataProvider.PROVIDER_ID -> tmdb
        BangumiMetadataProvider.PROVIDER_ID -> bangumi
        else -> all().firstOrNull { it.providerId.equals(providerId, ignoreCase = true) }
    }
}

/**
 * Process/service-level coordinator for the Media Library & Metadata Sources MVP.
 *
 * - Reactively combines the active account's indexed files with [LibraryStore] to emit [projection].
 * - Runs cancellable background scraping via [scanAndScrape] respecting rate limits, [BindingSource.MANUAL]
 *   override immunity, and non-destructive metadata merging.
 * - Exposes [searchCandidates] and [applyManualMatch] for the UI's "重新匹配元数据" workflow.
 */
class LibraryCoordinator(
    private val fileSource: LibraryFileSource,
    private val store: LibraryStore,
    private val preferences: PikoUserPreferences,
    scope: CoroutineScope,
    private val providerResolver: suspend () -> ConfiguredMetadataProviders,
    private val requestDelayMillis: Long = DEFAULT_REQUEST_DELAY_MILLIS,
    private val clockMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    constructor(
        driveRepository: PikoDriveRepository,
        preferences: PikoUserPreferences,
        cacheStore: PikoCacheStore?,
        metaTubeService: MetaTubeService?,
        scope: CoroutineScope,
        metadataHttp: LibraryMetadataHttp? = null,
        requestDelayMillis: Long = DEFAULT_REQUEST_DELAY_MILLIS,
    ) : this(
        fileSource = DriveTreeLibraryFileSource(driveRepository, scope),
        store = LibraryStore(
            cacheStore = cacheStore,
            scope = scope,
            initialAccount = driveRepository.currentAccount,
        ),
        preferences = preferences,
        scope = scope,
        providerResolver = defaultProviderResolver(preferences, metaTubeService, metadataHttp?.createClient),
        requestDelayMillis = requestDelayMillis,
    )

    private val coordinatorScope = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Default)

    private val _projection = MutableStateFlow(EMPTY_PROJECTION)
    val projection: StateFlow<LibraryProjection> = _projection.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _scanProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val scanProgress: StateFlow<Pair<Int, Int>?> = _scanProgress.asStateFlow()

    private val scanLock = Mutex()
    private var activeScanJob: Job? = null
    private var activeScanToken: Long = 0L

    init {
        coordinatorScope.launch {
            var lastAccount: String? = fileSource.currentAccount.value
            fileSource.currentAccount.collectLatest { account ->
                if (account != lastAccount) {
                    lastAccount = account
                    cancelScan()
                }
                store.switchAccount(account)
            }
        }
        coordinatorScope.launch {
            combine(fileSource.files, store.state) { files, snapshot ->
                files to snapshot
            }.collectLatest { (files, snapshot) ->
                val projected = withContext(Dispatchers.Default) {
                    projectLibrary(
                        files = files,
                        metadataByKey = snapshot.metadataByKey,
                        unitsByWorkKey = snapshot.unitsByWorkKey,
                        bindings = snapshot.bindings,
                        aliases = snapshot.aliases,
                    )
                }
                _projection.value = projected
            }
        }
    }

    /** Triggers a fresh snapshot read from the underlying file source. */
    fun refreshFiles() {
        fileSource.refresh()
    }

    /** Cancels any active background scan and resets scan indicators. */
    fun cancelScan() {
        val jobToCancel: Job?
        if (scanLock.tryLock()) {
            try {
                jobToCancel = activeScanJob
                activeScanJob = null
                activeScanToken++
                _isScanning.value = false
                _scanProgress.value = null
            } finally {
                scanLock.unlock()
            }
            jobToCancel?.cancel()
        } else {
            coordinatorScope.launch {
                val job = scanLock.withLock {
                    val existing = activeScanJob
                    activeScanJob = null
                    activeScanToken++
                    _isScanning.value = false
                    _scanProgress.value = null
                    existing
                }
                job?.cancel()
            }
        }
    }

    /**
     * Starts a cancellable background scan & scrape pass over unbound video files (capped at [limit] unique works).
     * Cancels any previously running scan before starting the new one.
     */
    fun scanAndScrape(limit: Int = DEFAULT_SCAN_LIMIT): Job {
        val effectiveLimit = limit.coerceAtLeast(1)
        val launched = coordinatorScope.launch {
            val token = scanLock.withLock {
                activeScanJob?.cancel()
                val nextToken = ++activeScanToken
                activeScanJob = currentCoroutineContext()[Job]
                _isScanning.value = true
                _scanProgress.value = 0 to 0
                nextToken
            }
            try {
                runScanAndScrape(effectiveLimit)
            } finally {
                withContext(NonCancellable) {
                    scanLock.withLock {
                        if (activeScanToken == token) {
                            activeScanJob = null
                            _isScanning.value = false
                            _scanProgress.value = null
                        }
                    }
                }
            }
        }
        return launched
    }

    /**
     * Searches configured metadata providers for candidate matches (used by "重新匹配元数据").
     */
    suspend fun searchCandidates(
        query: String,
        kind: WorkKind? = null,
    ): List<MetadataSearchHit> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val providers = providerResolver()
        val parsedClue = LibraryClueExtractor.extract(
            LibraryFileInput(fileId = "query", parentId = "", name = "$trimmed.mp4", isVideo = true),
        )
        val searchQuery = MetadataQuery(
            title = parsedClue.title ?: trimmed,
            year = parsedClue.year,
            kind = kind,
            code = parsedClue.avCode,
        )

        val targets: List<MetadataProvider> = when (kind) {
            WorkKind.AV -> listOfNotNull(providers.metaTube)
            WorkKind.ANIME -> listOfNotNull(providers.bangumi, providers.tmdb)
            WorkKind.MOVIE, WorkKind.TV -> listOfNotNull(providers.tmdb, providers.bangumi)
            else -> buildList {
                if (parsedClue.avCode != null) providers.metaTube?.let(::add)
                providers.tmdb?.let(::add)
                providers.bangumi?.let(::add)
                if (parsedClue.avCode == null) providers.metaTube?.let(::add)
            }.distinctBy { it.providerId }
        }
        if (targets.isEmpty()) return emptyList()

        val hits = coroutineScope {
            targets.map { provider ->
                async {
                    provider.search(searchQuery)
                        .onFailure { err ->
                            PikoLog.w(TAG, "Metadata search failed on provider=${provider.providerId}: ${err::class.simpleName}")
                        }
                        .getOrDefault(emptyList())
                }
            }.awaitAll().flatten()
        }

        val deduped = LinkedHashMap<String, MetadataSearchHit>()
        for (hit in hits) {
            val prev = deduped[hit.canonicalKey]
            if (prev == null || hit.score > prev.score) {
                deduped[hit.canonicalKey] = hit
            }
        }
        return deduped.values.sortedByDescending { it.score }
    }

    /**
     * Applies a user-selected [candidate] as a [BindingSource.MANUAL] binding for the supplied
     * [gcids] and [fallbackFileIds], fetching full details from the candidate's provider when available.
     */
    suspend fun applyManualMatch(
        gcids: List<String>,
        fallbackFileIds: List<String>,
        candidate: MetadataSearchHit,
    ): Result<WorkMetadata> {
        if (candidate.canonicalKey.isBlank() || candidate.title.isBlank()) {
            return Result.failure(IllegalArgumentException("Invalid metadata candidate"))
        }

        val providers = providerResolver()
        val provider = providers.byId(candidate.providerId)
        val fetched = if (provider != null) {
            provider.fetchDetail(candidate.externalId, candidate.kind)
                .onFailure { err ->
                    PikoLog.w(TAG, "Manual match detail fetch failed on provider=${candidate.providerId}: ${err::class.simpleName}")
                }
                .getOrNull()
        } else {
            null
        }

        val now = clockMillis()
        val metadata = fetched?.metadata?.takeIf { it.title.isNotBlank() } ?: WorkMetadata(
            canonicalKey = candidate.canonicalKey,
            title = candidate.title.trim(),
            originalTitle = candidate.originalTitle?.trim()?.takeIf { it.isNotEmpty() },
            releaseDate = candidate.releaseDate?.trim()?.takeIf { it.isNotEmpty() },
            posterUrl = candidate.posterUrl?.trim()?.takeIf { it.isNotEmpty() },
            kind = candidate.kind,
            providerId = candidate.providerId,
            updatedAt = now,
        )
        val units = fetched?.units.orEmpty()
        val aliases = fetched?.aliases.orEmpty()

        val indexedFiles = fileSource.files.value
        val filesById = indexedFiles.associateBy { it.fileId }
        val foldersById = indexedFiles.filter { it.isFolder }.associateBy { it.fileId }
        val blacklistedGcids = GcidGuard.detectBlacklistedGcids(indexedFiles)
        val fileSizesByFileId = indexedFiles.filterNot { it.isFolder }.associate { it.fileId to it.sizeBytes }

        val maxCount = maxOf(gcids.size, fallbackFileIds.size)
        val bindings = ArrayList<WorkBinding>(maxCount)
        for (i in 0 until maxCount) {
            val rawGcid = gcids.getOrNull(i)?.trim()?.takeIf { it.isNotEmpty() }
            val rawFileId = fallbackFileIds.getOrNull(i)?.trim()?.takeIf { it.isNotEmpty() }
            if (rawGcid == null && rawFileId == null) continue

            val matchedFile = rawFileId?.let { filesById[it] }
            val clue = matchedFile?.let { file ->
                LibraryClueExtractor.extract(file, foldersById[file.parentId]?.name)
            }
            bindings.add(
                WorkBinding(
                    gcid = rawGcid,
                    fallbackFileId = rawFileId,
                    workKey = metadata.canonicalKey,
                    unitKey = clue?.unitKey,
                    partIndex = clue?.partIndex,
                    role = clue?.role ?: BindingRole.MAIN,
                    versionAttrs = clue?.versionAttrs.orEmpty(),
                    source = BindingSource.MANUAL,
                    confidence = 1.0f,
                ),
            )
        }

        store.applyManualBindings(
            metadata = metadata,
            units = units,
            bindings = bindings,
            aliases = aliases,
            fileSizesByFileId = fileSizesByFileId,
            blacklistedGcids = blacklistedGcids,
        )
        store.flush()
        return Result.success(metadata)
    }

    private suspend fun runScanAndScrape(limit: Int) {
        store.ensureLoaded()
        val files = fileSource.files.value
        if (files.isEmpty()) return

        val snapshot = store.state.value
        val foldersById = files.filter { it.isFolder }.associateBy { it.fileId }
        val blacklistedGcids = GcidGuard.detectBlacklistedGcids(files)
        val fileSizesByFileId = files.filterNot { it.isFolder }.associate { it.fileId to it.sizeBytes }

        val boundIdentities = HashSet<String>()
        val manualIdentities = HashSet<String>()
        for (binding in snapshot.bindings) {
            val idKey = binding.fileIdentityKey ?: continue
            boundIdentities.add(idKey)
            if (binding.source == BindingSource.MANUAL) {
                manualIdentities.add(idKey)
            }
        }

        data class FileWithClue(val file: LibraryFileInput, val clue: ExtractedMediaClue)

        val groupedTargets = LinkedHashMap<String, MutableList<FileWithClue>>()
        for (file in files) {
            if (file.isFolder || !file.isVideo) continue
            val normalizedGcid = file.gcid?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()
            val gcidUsable = normalizedGcid != null &&
                normalizedGcid !in blacklistedGcids &&
                file.sizeBytes >= GcidGuard.DEFAULT_MIN_FILE_SIZE_BYTES
            val identityKey = if (gcidUsable) "gcid:$normalizedGcid" else "file:${file.fileId}"
            if (identityKey in manualIdentities || identityKey in boundIdentities) continue

            val clue = LibraryClueExtractor.extract(file, foldersById[file.parentId]?.name)
            val groupKey = clue.scrapeGroupKey ?: continue
            groupedTargets.getOrPut(groupKey) { mutableListOf() }.add(FileWithClue(file, clue))
        }

        val workBatches = groupedTargets.values.take(limit)
        if (workBatches.isEmpty()) return

        val providers = providerResolver()
        if (providers.all().isEmpty()) return

        val total = workBatches.size
        var done = 0
        _scanProgress.value = 0 to total

        for ((index, batch) in workBatches.withIndex()) {
            currentCoroutineContext().ensureActive()
            val representative = batch.first().clue
            val fetched = scrapeOneWork(representative, providers)
            if (fetched != null && fetched.metadata.title.isNotBlank()) {
                val bindings = batch.map { (file, clue) ->
                    WorkBinding(
                        gcid = file.gcid,
                        fallbackFileId = file.fileId,
                        workKey = fetched.metadata.canonicalKey,
                        unitKey = clue.unitKey,
                        partIndex = clue.partIndex,
                        role = clue.role,
                        versionAttrs = clue.versionAttrs,
                        source = BindingSource.AUTO,
                        confidence = clue.confidence,
                    )
                }
                store.upsertWork(
                    metadata = fetched.metadata,
                    units = fetched.units,
                    bindings = bindings,
                    aliases = fetched.aliases,
                    fileSizesByFileId = fileSizesByFileId,
                    blacklistedGcids = blacklistedGcids,
                )
            }
            done++
            _scanProgress.value = done to total
            if (requestDelayMillis > 0L && index + 1 < total) {
                delay(requestDelayMillis)
            }
        }
        store.flush()
    }

    private suspend fun scrapeOneWork(
        clue: ExtractedMediaClue,
        providers: ConfiguredMetadataProviders,
    ): MetadataFetchResult? {
        val query = MetadataQuery(
            title = clue.title ?: clue.avCode.orEmpty(),
            year = clue.year,
            kind = clue.kindHint,
            code = clue.avCode,
        )
        val orderedProviders: List<MetadataProvider> = when (clue.kindHint) {
            WorkKind.AV -> listOfNotNull(providers.metaTube)
            WorkKind.ANIME -> listOfNotNull(providers.bangumi, providers.tmdb)
            WorkKind.MOVIE -> listOfNotNull(providers.tmdb)
            WorkKind.TV -> listOfNotNull(providers.tmdb, providers.bangumi)
            else -> listOfNotNull(providers.tmdb, providers.bangumi)
        }

        for (provider in orderedProviders) {
            currentCoroutineContext().ensureActive()
            val candidates = provider.search(query)
                .onFailure { err ->
                    PikoLog.d(TAG, "Scrape search failed on provider=${provider.providerId}: ${err::class.simpleName}")
                }
                .getOrNull()
                .orEmpty()
            val best = candidates.firstOrNull { it.title.isNotBlank() } ?: continue
            val detail = provider.fetchDetail(best.externalId, best.kind)
                .onFailure { err ->
                    PikoLog.d(TAG, "Scrape detail failed on provider=${provider.providerId}: ${err::class.simpleName}")
                }
                .getOrNull()
            if (detail != null && detail.metadata.title.isNotBlank()) {
                return detail
            }
            return MetadataFetchResult(
                metadata = WorkMetadata(
                    canonicalKey = best.canonicalKey,
                    title = best.title.trim(),
                    originalTitle = best.originalTitle?.trim()?.takeIf { it.isNotEmpty() },
                    releaseDate = best.releaseDate?.trim()?.takeIf { it.isNotEmpty() },
                    posterUrl = best.posterUrl?.trim()?.takeIf { it.isNotEmpty() },
                    kind = best.kind,
                    providerId = best.providerId,
                    updatedAt = clockMillis(),
                ),
            )
        }
        return null
    }

    companion object {
        private const val TAG = "LibraryCoordinator"
        const val DEFAULT_SCAN_LIMIT = 50
        const val DEFAULT_REQUEST_DELAY_MILLIS = 250L

        private val EMPTY_PROJECTION = LibraryProjection(
            works = emptyList(),
            detailsByKey = emptyMap(),
            multiVersionGroups = emptyList(),
            categoryCounts = LibraryCategory.entries.associateWith { 0 },
        )

        private fun defaultProviderResolver(
            preferences: PikoUserPreferences,
            metaTubeService: MetaTubeService?,
            newHttpClient: (() -> HttpClient)?,
        ): suspend () -> ConfiguredMetadataProviders {
            val sharedHttp by lazy { newHttpClient?.invoke() }
            return {
                val metaTubeUrl = preferences.metaTubeUrlFlow.first().trim()
                val metaTubeProvider = if (metaTubeService != null && metaTubeUrl.isNotEmpty()) {
                    MetaTubeMetadataProvider(metaTubeService)
                } else {
                    null
                }
                val http = sharedHttp
                val tmdbKey = preferences.tmdbApiKeyFlow.first().trim()
                val tmdbMirror = preferences.tmdbMirrorUrlFlow.first().trim()
                val tmdbProvider = if (http != null && tmdbKey.isNotEmpty()) {
                    TmdbMetadataProvider(
                        http = http,
                        apiKey = tmdbKey,
                        baseUrl = tmdbMirror.ifEmpty { TmdbMetadataProvider.DEFAULT_BASE_URL },
                    )
                } else {
                    null
                }
                val bgmToken = preferences.bangumiTokenFlow.first().trim()
                val bgmMirror = preferences.bangumiMirrorUrlFlow.first().trim()
                val bangumiProvider = if (http != null) {
                    BangumiMetadataProvider(
                        http = http,
                        baseUrl = bgmMirror.ifEmpty { BangumiMetadataProvider.DEFAULT_BASE_URL },
                        accessToken = bgmToken,
                    )
                } else {
                    null
                }
                ConfiguredMetadataProviders(
                    metaTube = metaTubeProvider,
                    tmdb = tmdbProvider,
                    bangumi = bangumiProvider,
                )
            }
        }
    }
}
