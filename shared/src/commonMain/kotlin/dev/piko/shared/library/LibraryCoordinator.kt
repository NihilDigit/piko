package dev.piko.shared.library

import dev.piko.data.auth.PikoUserPreferences
import dev.piko.shared.data.DriveTreeIndex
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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
    fun updateSections(sections: List<LibrarySection>) {}
    suspend fun ensureSectionsIndexed(sections: List<LibrarySection>) {}
}

/**
 * Bridges [PikoDriveRepository]'s per-account [dev.piko.shared.data.DriveTreeIndex] into [LibraryFileSource],
 * strictly scoped to user-configured [LibrarySection] subtrees.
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

    private val _sections = MutableStateFlow<List<LibrarySection>>(emptyList())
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
                    _sections,
                    refreshNonce,
                ) { rev, sections, nonce -> Triple(rev, sections, nonce) }
                    .debounce(debounceMillis)
                    .collectLatest { (_, sections, _) ->
                        val snapshot = if (sections.isEmpty()) {
                            emptyList()
                        } else {
                            withContext(Dispatchers.Default) {
                                collectScopedIndexedFiles(driveRepository, sections)
                            }
                        }
                        if (_currentAccount.value == account) {
                            _files.value = snapshot
                        }
                    }
            }
        }
    }

    override fun updateSections(sections: List<LibrarySection>) {
        if (_sections.value == sections) return
        _sections.value = sections
        if (sections.isEmpty()) {
            _files.value = emptyList()
        } else {
            sourceScope.launch {
                ensureSectionsIndexed(sections)
            }
        }
    }

    override fun refresh() {
        refreshNonce.value = refreshNonce.value + 1L
        val current = _sections.value
        if (current.isNotEmpty()) {
            sourceScope.launch {
                ensureSectionsIndexed(current)
            }
        }
    }

    override suspend fun ensureSectionsIndexed(sections: List<LibrarySection>) {
        if (sections.isEmpty()) return
        val account = _currentAccount.value ?: return
        val tree = driveRepository.driveTreeIndex
        if (tree.isClosed) return

        val semaphore = Semaphore(INDEX_CONCURRENCY)
        var listedFolders = 0
        for (section in sections) {
            var frontier = section.resolvedFolders.map { it.folderId }.distinct()
            val visited = HashSet<String>()
            while (frontier.isNotEmpty() && listedFolders < MAX_INDEX_FOLDERS_PER_PASS) {
                currentCoroutineContext().ensureActive()
                val batch = frontier.filter { visited.add(it) }
                if (batch.isEmpty()) break

                val alreadyComplete = mutableListOf<String>()
                val toList = mutableListOf<String>()
                for (folderId in batch) {
                    val existing = tree.children(folderId)
                    if (existing.coverage == DriveTreeIndex.FolderCoverage.COMPLETE) {
                        alreadyComplete.add(folderId)
                    } else if (listedFolders + toList.size < MAX_INDEX_FOLDERS_PER_PASS) {
                        toList.add(folderId)
                    }
                }
                listedFolders += toList.size

                val fetchedChildren: List<List<FileStat>> = if (toList.isEmpty()) {
                    emptyList()
                } else {
                    coroutineScope {
                        toList.map { folderId ->
                            async {
                                semaphore.withPermit {
                                    currentCoroutineContext().ensureActive()
                                    val fallback = tree.children(folderId).files
                                    driveRepository.listAllFiles(folderId)
                                        .onFailure { err ->
                                            if (err is CancellationException) throw err
                                            PikoLog.w(TAG, "Failed to list library section folder=$folderId: ${err::class.simpleName}")
                                        }
                                        .getOrElse { fallback }
                                }
                            }
                        }.awaitAll()
                    }
                }

                val nextFrontier = mutableListOf<String>()
                fun enqueueChildren(children: List<FileStat>) {
                    for (child in children) {
                        if (!child.isFolder || child.trashed || isPikoInternalFolder(child, child.parentId)) continue
                        if (section.kind != LibrarySectionKind.COLLECTION && isAuxiliaryMediaFolder(child.name)) continue
                        if (child.id !in visited) {
                            nextFrontier.add(child.id)
                        }
                    }
                }
                for (folderId in alreadyComplete) {
                    enqueueChildren(tree.children(folderId).files)
                }
                for (children in fetchedChildren) {
                    enqueueChildren(children)
                }
                frontier = nextFrontier
            }
        }
        // Publish immediately so callers (like runScanAndScrape) do not read a stale pre-debounce snapshot.
        val snapshot = withContext(Dispatchers.Default) {
            collectScopedIndexedFiles(driveRepository, sections)
        }
        if (_currentAccount.value == account) {
            _files.value = snapshot
        }
        if (listedFolders > 0) {
            refreshNonce.value = refreshNonce.value + 1L
        }
    }

    companion object {
        private const val TAG = "DriveTreeLibrarySource"
        private const val DEFAULT_DEBOUNCE_MILLIS = 300L
        private const val MAX_INDEX_FOLDERS_PER_PASS = 500
        private const val INDEX_CONCURRENCY = 4

        internal fun collectScopedIndexedFiles(
            driveRepository: PikoDriveRepository,
            sections: List<LibrarySection>,
        ): List<LibraryFileInput> {
            if (sections.isEmpty()) return emptyList()
            val tree = driveRepository.driveTreeIndex
            if (tree.isClosed) return emptyList()
            val entries = tree.flow.value.entries
            val out = LinkedHashMap<String, LibraryFileInput>()

            for (section in sections) {
                val resolvedFolders = section.resolvedFolders
                if (resolvedFolders.isEmpty()) continue
                val queue = ArrayDeque<String>()
                for (folder in resolvedFolders) {
                    if (folder.folderId.isNotEmpty()) {
                        val rootEntry = entries[folder.folderId]
                        out[folder.folderId] = rootEntry?.toLibraryFileInput(section.id, section.kind)
                            ?: LibraryFileInput(
                                fileId = folder.folderId,
                                parentId = "",
                                name = folder.folderName,
                                isFolder = true,
                                sectionId = section.id,
                                sectionKind = section.kind,
                            )
                    }
                    queue.addLast(folder.folderId)
                }

                val visited = HashSet<String>()
                while (queue.isNotEmpty()) {
                    val folderId = queue.removeFirst()
                    if (!visited.add(folderId)) continue
                    val children = tree.children(folderId).files
                    for (child in children) {
                        if (child.trashed) continue
                        if (isPikoInternalFolder(child, child.parentId)) continue
                        if (VaultStore.looksLikeManifest(child) || VaultStore.isRecoveryFile(child)) continue
                        out[child.id] = child.toLibraryFileInput(section.id, section.kind)
                        if (child.isFolder) {
                            queue.addLast(child.id)
                        }
                    }
                }
            }

            return out.values.toList()
        }

        internal fun FileStat.toLibraryFileInput(
            sectionId: String? = null,
            sectionKind: LibrarySectionKind? = null,
        ): LibraryFileInput {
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
                sectionId = sectionId,
                sectionKind = sectionKind,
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
    val tvMaze: MetadataProvider? = null,
) {
    fun all(): List<MetadataProvider> = listOfNotNull(metaTube, tmdb, bangumi, tvMaze)

    fun byId(providerId: String): MetadataProvider? = when (providerId.lowercase()) {
        MetaTubeMetadataProvider.PROVIDER_ID -> metaTube
        TmdbMetadataProvider.PROVIDER_ID -> tmdb
        BangumiMetadataProvider.PROVIDER_ID -> bangumi
        TvMazeMetadataProvider.PROVIDER_ID -> tvMaze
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
    private val metadataHttpClient: (() -> HttpClient)? = null,
) {
    /** Per-account metadata and section store shared with [dev.piko.shared.sync.MediaLibrarySync]. */
    val libraryStore: LibraryStore get() = store
    private constructor(
        fileSource: LibraryFileSource,
        store: LibraryStore,
        preferences: PikoUserPreferences,
        scope: CoroutineScope,
        metaTubeService: MetaTubeService?,
        sharedHttpProvider: (() -> HttpClient)?,
        requestDelayMillis: Long,
    ) : this(
        fileSource = fileSource,
        store = store,
        preferences = preferences,
        scope = scope,
        providerResolver = defaultProviderResolver(preferences, metaTubeService, sharedHttpProvider),
        requestDelayMillis = requestDelayMillis,
        metadataHttpClient = sharedHttpProvider,
    )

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
        metaTubeService = metaTubeService,
        sharedHttpProvider = lazyHttpProvider(metadataHttp),
        requestDelayMillis = requestDelayMillis,
    )

    private val coordinatorScope = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Default)
    private val seasonFetchLock = Mutex()
    private val attemptedSeasonKeys = HashSet<String>()

    private val _projection = MutableStateFlow(EMPTY_PROJECTION)
    val projection: StateFlow<LibraryProjection> = _projection.asStateFlow()

    /**
     * Lazily enriches episode metadata (titles, descriptions, air dates, and TMDB 16:9 stills)
     * for TMDB TV and Bangumi works when the user opens a detail page or switches seasons.
     */
    suspend fun ensureSeasonUnitsLoaded(
        workKey: String,
        seasonNumber: Int,
        language: String = "zh-CN",
    ) {
        val effectiveSeason = seasonNumber.coerceAtLeast(1)
        when {
            workKey.startsWith("tmdb:tv:") -> {
                val tvId = workKey.removePrefix("tmdb:tv:").trim()
                if (tvId.isEmpty()) return

                val existing = store.state.value.unitsByWorkKey[workKey].orEmpty()
                    .filter { it.seasonNumber == effectiveSeason }
                if (existing.isNotEmpty() && existing.any { !it.title.isNullOrBlank() || !it.stillUrl.isNullOrBlank() }) {
                    return
                }

                val fetchKey = "$workKey:S$effectiveSeason"
                val shouldFetch = seasonFetchLock.withLock { attemptedSeasonKeys.add(fetchKey) }
                if (!shouldFetch) return

                val tmdb = (providerResolver().tmdb as? TmdbMetadataProvider) ?: run {
                    seasonFetchLock.withLock { attemptedSeasonKeys.remove(fetchKey) }
                    return
                }
                val fetched = tmdb.fetchSeasonUnits(tvId = tvId, seasonNumber = effectiveSeason, language = language)
                    .getOrNull()
                if (fetched.isNullOrEmpty()) {
                    seasonFetchLock.withLock { attemptedSeasonKeys.remove(fetchKey) }
                    return
                }
                store.upsertUnits(workKey = workKey, units = fetched)
            }
            workKey.startsWith("bgm:") || workKey.startsWith("bangumi:") -> {
                val subjectId = workKey.removePrefix("bgm:").removePrefix("bangumi:").trim()
                if (subjectId.isEmpty()) return

                val providers = providerResolver()
                var currentUnits = store.state.value.unitsByWorkKey[workKey].orEmpty()
                val needsBgmUnits = currentUnits.isEmpty() ||
                    currentUnits.none { !it.title.isNullOrBlank() || !it.overview.isNullOrBlank() }

                if (needsBgmUnits) {
                    val bgmFetchKey = "$workKey:bgm"
                    val shouldFetchBgm = seasonFetchLock.withLock { attemptedSeasonKeys.add(bgmFetchKey) }
                    if (shouldFetchBgm) {
                        val bgm = providers.bangumi as? BangumiMetadataProvider
                        val fetched = bgm?.fetchSubjectUnits(subjectId = subjectId, seasonNumber = effectiveSeason)
                            ?.getOrNull()
                        if (!fetched.isNullOrEmpty()) {
                            store.upsertUnits(workKey = workKey, units = fetched)
                            currentUnits = store.state.value.unitsByWorkKey[workKey].orEmpty()
                        } else {
                            seasonFetchLock.withLock { attemptedSeasonKeys.remove(bgmFetchKey) }
                        }
                    }
                }

                // Cross-enrich Bangumi anime episodes with TMDB 16:9 HD episode stills when TMDB is configured.
                val needsStills = currentUnits.isEmpty() || currentUnits.any { it.stillUrl.isNullOrBlank() }
                if (!needsStills) return

                val tmdb = providers.tmdb as? TmdbMetadataProvider ?: return
                val inferredSeason = currentUnits.firstNotNullOfOrNull { it.seasonNumber } ?: effectiveSeason
                val stillFetchKey = "$workKey:tmdbStills:S$inferredSeason"
                val shouldFetchStills = seasonFetchLock.withLock { attemptedSeasonKeys.add(stillFetchKey) }
                if (!shouldFetchStills) return

                val meta = store.state.value.metadataByKey[workKey] ?: return
                val baseTitle = stripTrailingSeasonSuffix(meta.title)
                val baseOriginal = meta.originalTitle?.let(::stripTrailingSeasonSuffix)
                val searchQuery = baseOriginal?.takeIf { it.isNotBlank() } ?: baseTitle
                if (searchQuery.isBlank()) return

                val candidates = tmdb.search(
                    MetadataQuery(
                        title = searchQuery,
                        year = if (inferredSeason == 1) meta.releaseYear else null,
                        kind = WorkKind.TV,
                        language = language,
                    ),
                ).getOrNull().orEmpty()
                val tvCandidate = candidates.firstOrNull { it.externalId.startsWith("tv:") }
                    ?: (if (baseTitle != searchQuery && baseTitle.isNotBlank()) {
                        tmdb.search(
                            MetadataQuery(
                                title = baseTitle,
                                year = if (inferredSeason == 1) meta.releaseYear else null,
                                kind = WorkKind.TV,
                                language = language,
                            ),
                        ).getOrNull().orEmpty().firstOrNull { it.externalId.startsWith("tv:") }
                    } else {
                        null
                    })
                    ?: return

                val tvId = tvCandidate.externalId.removePrefix("tv:").trim()
                if (tvId.isEmpty()) return

                val tmdbEpisodes = tmdb.fetchSeasonUnits(
                    tvId = tvId,
                    seasonNumber = inferredSeason,
                    language = language,
                ).getOrNull().orEmpty()
                if (tmdbEpisodes.isEmpty()) return

                val tmdbByEp = tmdbEpisodes.mapNotNull { ep -> ep.episodeNumber?.let { it to ep } }.toMap()
                val enriched = if (currentUnits.isNotEmpty()) {
                    currentUnits.mapNotNull { unit ->
                        val epNum = unit.episodeNumber ?: return@mapNotNull null
                        val tmdbEp = tmdbByEp[epNum] ?: return@mapNotNull null
                        val still = tmdbEp.stillUrl?.takeIf(String::isNotBlank)
                        val fallbackTitle = if (unit.title.isNullOrBlank()) tmdbEp.title else null
                        val fallbackOverview = if (unit.overview.isNullOrBlank()) tmdbEp.overview else null
                        if (still == null && fallbackTitle == null && fallbackOverview == null) {
                            null
                        } else {
                            WorkUnit(
                                unitKey = unit.unitKey,
                                workKey = workKey,
                                seasonNumber = unit.seasonNumber,
                                episodeNumber = unit.episodeNumber,
                                title = fallbackTitle,
                                overview = fallbackOverview,
                                airDate = null,
                                stillUrl = still,
                            )
                        }
                    }
                } else {
                    tmdbEpisodes.mapNotNull { tmdbEp ->
                        val still = tmdbEp.stillUrl?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                        tmdbEp.copy(
                            workKey = workKey,
                            unitKey = WorkUnit.canonicalUnitKey(inferredSeason, tmdbEp.episodeNumber),
                            seasonNumber = inferredSeason,
                            stillUrl = still,
                        )
                    }
                }
                if (enriched.isNotEmpty()) {
                    store.upsertUnits(workKey = workKey, units = enriched)
                }
            }
        }
    }

    private fun stripTrailingSeasonSuffix(raw: String): String {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return ""
        return ANIME_SEASON_SUFFIX_REGEX.replace(cleaned, "").trim().ifEmpty { cleaned }
    }

    private val _sections = MutableStateFlow<List<LibrarySection>>(store.state.value.sections)
    val sections: StateFlow<List<LibrarySection>> = _sections.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _scanProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val scanProgress: StateFlow<Pair<Int, Int>?> = _scanProgress.asStateFlow()

    private val _lastScanSummary = MutableStateFlow<LibraryScanSummary?>(null)
    val lastScanSummary: StateFlow<LibraryScanSummary?> = _lastScanSummary.asStateFlow()

    private val scanLock = Mutex()
    private val negativeCacheLock = Mutex()
    private val negativeQueryCache = HashSet<String>()
    private var activeScanJob: Job? = null
    private var activeScanToken: Long = 0L

    init {
        coordinatorScope.launch {
            var lastAccount: String? = fileSource.currentAccount.value
            fileSource.currentAccount.collectLatest { account ->
                if (account != lastAccount) {
                    lastAccount = account
                    cancelScan()
                    negativeCacheLock.withLock { negativeQueryCache.clear() }
                    _lastScanSummary.value = null
                }
                store.switchAccount(account)
            }
        }
        coordinatorScope.launch {
            store.state.map { it.sections }.distinctUntilChanged().collectLatest { currentSections ->
                _sections.value = currentSections
                fileSource.updateSections(currentSections)
            }
        }
        coordinatorScope.launch {
            combine(fileSource.files, store.state) { files, snapshot ->
                files to snapshot
            }.collectLatest { (files, snapshot) ->
                if (snapshot.sections.isEmpty()) {
                    _projection.value = EMPTY_PROJECTION
                    return@collectLatest
                }
                val projected = withContext(Dispatchers.Default) {
                    val scopedFiles = scopeFilesToSections(files, snapshot.sections)
                    if (scopedFiles.isEmpty()) {
                        EMPTY_PROJECTION
                    } else {
                        projectLibrary(
                            files = scopedFiles,
                            metadataByKey = snapshot.metadataByKey,
                            unitsByWorkKey = snapshot.unitsByWorkKey,
                            bindings = snapshot.bindings,
                            aliases = snapshot.aliases,
                            sectionRootFolderIds = snapshot.sections.flatMapTo(HashSet()) { sec ->
                                sec.resolvedFolders.map { it.folderId }
                            },
                            sections = snapshot.sections,
                        )
                    }
                }
                _projection.value = projected
            }
        }
    }

    /** Adds or updates a single-folder Media Library section for the active account and triggers indexing. */
    suspend fun addSection(
        folderId: String,
        folderName: String,
        kind: LibrarySectionKind = LibrarySectionKind.AUTO,
    ): LibrarySection {
        val added = store.addSection(folderId, folderName, kind)
        val updated = store.state.value.sections
        _sections.value = updated
        fileSource.updateSections(updated)
        store.flush()
        return added
    }

    /** Adds or updates a multi-folder Media Library section for the active account and triggers indexing. */
    suspend fun addSection(
        name: String,
        folders: List<LibrarySectionFolder>,
        kind: LibrarySectionKind = LibrarySectionKind.AUTO,
        id: String? = null,
        iconKey: String? = null,
        accentTone: String? = null,
    ): LibrarySection {
        val added = store.addSection(
            name = name,
            folders = folders,
            kind = kind,
            id = id,
            iconKey = iconKey,
            accentTone = accentTone,
        )
        val updated = store.state.value.sections
        _sections.value = updated
        fileSource.updateSections(updated)
        store.flush()
        return added
    }

    /** Updates an existing Media Library section's name, folders, kind, and visual style. */
    suspend fun updateSection(
        id: String,
        name: String? = null,
        folders: List<LibrarySectionFolder>? = null,
        kind: LibrarySectionKind? = null,
        iconKey: String? = null,
        updateIconKey: Boolean = false,
        accentTone: String? = null,
        updateAccentTone: Boolean = false,
    ): LibrarySection? {
        val updatedSection = store.updateSection(
            id = id,
            name = name,
            folders = folders,
            kind = kind,
            iconKey = iconKey,
            updateIconKey = updateIconKey,
            accentTone = accentTone,
            updateAccentTone = updateAccentTone,
        )
            ?: return null
        val updated = store.state.value.sections
        _sections.value = updated
        fileSource.updateSections(updated)
        store.flush()
        return updatedSection
    }

    /** Removes a configured Media Library folder section by [id]. */
    suspend fun removeSection(id: String) {
        if (store.removeSection(id)) {
            val updated = store.state.value.sections
            _sections.value = updated
            fileSource.updateSections(updated)
            store.flush()
        }
    }

    /** Updates the scraping routing [kind] of an existing Media Library section. */
    suspend fun updateSectionKind(id: String, kind: LibrarySectionKind) {
        if (store.updateSectionKind(id, kind)) {
            val updated = store.state.value.sections
            _sections.value = updated
            fileSource.updateSections(updated)
            store.flush()
        }
    }

    /** Verifies TMDB connectivity and API key / Bearer token validity. */
    suspend fun testTmdbConnection(
        apiKey: String,
        mirrorUrl: String = TmdbMetadataProvider.DEFAULT_BASE_URL,
    ): Result<String> {
        val http = metadataHttpClient?.invoke()
            ?: return Result.failure(IllegalStateException("HTTP 客户端未配置"))
        val provider = TmdbMetadataProvider(
            http = http,
            apiKey = apiKey,
            baseUrl = mirrorUrl.trim().ifEmpty { TmdbMetadataProvider.DEFAULT_BASE_URL },
        )
        return provider.testConnection()
    }

    /** Verifies Bangumi connectivity and optional Bearer token validity. */
    suspend fun testBangumiConnection(
        token: String = "",
        mirrorUrl: String = BangumiMetadataProvider.DEFAULT_BASE_URL,
    ): Result<String> {
        val http = metadataHttpClient?.invoke()
            ?: return Result.failure(IllegalStateException("HTTP 客户端未配置"))
        val provider = BangumiMetadataProvider(
            http = http,
            baseUrl = mirrorUrl.trim().ifEmpty { BangumiMetadataProvider.DEFAULT_BASE_URL },
            accessToken = token,
        )
        return provider.testConnection()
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
     * When [sectionId] is non-null, only that section is indexed and scraped; otherwise all sections are scanned.
     * Cancels any previously running scan before starting the new one.
     */
    fun scanAndScrape(
        sectionId: String? = null,
        limit: Int = DEFAULT_SCAN_LIMIT,
    ): Job {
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
                runScanAndScrape(sectionId = sectionId, limit = effectiveLimit)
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
            WorkKind.ANIME -> listOfNotNull(providers.bangumi, providers.tmdb, providers.tvMaze)
            WorkKind.MOVIE -> listOfNotNull(providers.tmdb, providers.bangumi)
            WorkKind.TV -> listOfNotNull(providers.tmdb, providers.tvMaze, providers.bangumi)
            else -> buildList {
                if (parsedClue.avCode != null) providers.metaTube?.let(::add)
                providers.tmdb?.let(::add)
                providers.bangumi?.let(::add)
                providers.tvMaze?.let(::add)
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
                    extractorVersion = LibraryClueExtractor.EXTRACTOR_VERSION,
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

    private suspend fun runScanAndScrape(
        sectionId: String? = null,
        limit: Int,
    ) {
        store.ensureLoaded()
        val snapshot = store.state.value
        val targetSections = if (sectionId.isNullOrBlank()) {
            snapshot.sections
        } else {
            val cleanId = sectionId.trim()
            snapshot.sections.filter { it.id == cleanId }
        }
        if (targetSections.isEmpty()) {
            _lastScanSummary.value = LibraryScanSummary()
            return
        }

        fileSource.ensureSectionsIndexed(targetSections)
        val files = scopeFilesToSections(fileSource.files.value, targetSections)
        if (files.isEmpty()) {
            _lastScanSummary.value = LibraryScanSummary()
            return
        }

        val foldersById = files.filter { it.isFolder }.associateBy { it.fileId }
        val blacklistedGcids = GcidGuard.detectBlacklistedGcids(files)
        val fileSizesByFileId = files.filterNot { it.isFolder }.associate { it.fileId to it.sizeBytes }

        val upToDateAutoIdentities = HashSet<String>()
        val staleAutoIdentities = HashSet<String>()
        val manualIdentities = HashSet<String>()
        for (binding in snapshot.bindings) {
            val idKey = binding.fileIdentityKey ?: continue
            when {
                binding.source == BindingSource.MANUAL -> manualIdentities.add(idKey)
                binding.extractorVersion >= LibraryClueExtractor.EXTRACTOR_VERSION -> upToDateAutoIdentities.add(idKey)
                else -> staleAutoIdentities.add(idKey)
            }
        }
        staleAutoIdentities.removeAll(manualIdentities)
        staleAutoIdentities.removeAll(upToDateAutoIdentities)

        data class FileWithClue(
            val file: LibraryFileInput,
            val clue: ExtractedMediaClue,
            val sectionKind: LibrarySectionKind,
            val identityKey: String,
        )

        val sectionRootFolderIds = targetSections.flatMapTo(HashSet()) { sec ->
            sec.resolvedFolders.map { it.folderId }
        }
        val auxStaleIdentities = HashSet<String>()
        val groupedTargets = LinkedHashMap<String, MutableList<FileWithClue>>()
        for (file in files) {
            if (file.isFolder || !file.isVideo) continue
            val sectionKind = file.sectionKind ?: LibrarySectionKind.AUTO
            if (sectionKind == LibrarySectionKind.COLLECTION) continue

            val normalizedGcid = file.gcid?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()
            val gcidUsable = normalizedGcid != null &&
                normalizedGcid !in blacklistedGcids &&
                file.sizeBytes >= GcidGuard.DEFAULT_MIN_FILE_SIZE_BYTES
            val identityKey = if (gcidUsable) "gcid:$normalizedGcid" else "file:${file.fileId}"

            if (isInsideAuxiliaryFolder(file.parentId, foldersById)) {
                if (identityKey in staleAutoIdentities) {
                    auxStaleIdentities.add(identityKey)
                }
                continue
            }

            if (identityKey in manualIdentities || identityKey in upToDateAutoIdentities) continue

            // Loose files sitting directly inside a section root (e.g. /Dramas/Show - 01.mkv) must NOT
            // inherit the section folder name ("Dramas") as their parent work title.
            val isLooseInSectionRoot = file.parentId in sectionRootFolderIds
            val parentFolder = if (isLooseInSectionRoot) null else foldersById[file.parentId]
            val grandParentFolder = parentFolder
                ?.takeUnless { it.parentId in sectionRootFolderIds }
                ?.let { foldersById[it.parentId] }
            val clue = LibraryClueExtractor.extract(
                file = file,
                parentFolderName = parentFolder?.name,
                grandParentFolderName = grandParentFolder?.name,
            )
            val compositeKey = scrapeBatchKey(sectionKind, clue) ?: continue
            groupedTargets.getOrPut(compositeKey) { mutableListOf() }.add(
                FileWithClue(file, clue, sectionKind, identityKey),
            )
        }

        if (auxStaleIdentities.isNotEmpty()) {
            store.pruneStaleAutoBindings(auxStaleIdentities, LibraryClueExtractor.EXTRACTOR_VERSION)
        }

        val workBatches = groupedTargets.values
            .sortedByDescending { batch ->
                val rep = batch.firstOrNull { it.clue.role == BindingRole.MAIN } ?: batch.first()
                when {
                    !rep.clue.avCode.isNullOrBlank() -> 2
                    rep.clue.confidence >= 0.5f -> 1
                    else -> 0
                }
            }
            .take(limit)
        if (workBatches.isEmpty()) {
            if (auxStaleIdentities.isNotEmpty()) store.flush()
            _lastScanSummary.value = LibraryScanSummary()
            return
        }

        val providers = providerResolver()
        val total = workBatches.size
        val semaphore = Semaphore(SCRAPE_CONCURRENCY)
        val progressLock = Mutex()
        var done = 0
        var scannedWorks = 0
        var matchedWorks = 0
        var failedWorks = 0
        var skippedNoProvider = 0
        var lastError: String? = null
        _scanProgress.value = 0 to total

        suspend fun persistBatchMatch(
            targetBatch: List<FileWithClue>,
            fetched: MetadataFetchResult,
        ) {
            val batchStaleIds = targetBatch.mapNotNullTo(HashSet()) { item ->
                item.identityKey.takeIf { it in staleAutoIdentities }
            }
            if (batchStaleIds.isNotEmpty()) {
                store.pruneStaleAutoBindings(batchStaleIds, LibraryClueExtractor.EXTRACTOR_VERSION)
            }
            val bindings = targetBatch.map { (file, clue, _, _) ->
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
                    extractorVersion = LibraryClueExtractor.EXTRACTOR_VERSION,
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

        coroutineScope {
            workBatches.map { batch ->
                async {
                    semaphore.withPermit {
                        currentCoroutineContext().ensureActive()
                        val representative = batch.firstOrNull { it.clue.role == BindingRole.MAIN } ?: batch.first()
                        val distinctSeasons = batch.mapNotNull { it.clue.seasonNumber }.distinct()
                        val isMultiSeasonBatch = distinctSeasons.size > 1
                        val (orderedProviders, effectiveKind) = resolveProvidersForSection(
                            sectionKind = representative.sectionKind,
                            clue = representative.clue,
                            providers = providers,
                            isMultiSeasonBatch = isMultiSeasonBatch,
                        )
                        if (orderedProviders.isEmpty()) {
                            progressLock.withLock {
                                skippedNoProvider++
                                done++
                                _scanProgress.value = done to total
                            }
                            return@withPermit
                        }

                        // Multi-season batches (e.g. Silicon Valley S01..S06 or Yuru Camp S1 + S2):
                        // 1. Try series-level providers (TMDB, TVMaze) on the whole batch first so all seasons
                        //    bind cleanly to one series work with proper SxxEyy units.
                        // 2. For season-split providers (Bangumi), split by seasonNumber so S02..S06 are NEVER
                        //    attached to Season 1 (e.g. "硅谷 第一季 共 53 集").
                        val seriesProviders = orderedProviders.filter { it.providerId != BangumiMetadataProvider.PROVIDER_ID }
                        val seasonSplitProviders = orderedProviders.filter { it.providerId == BangumiMetadataProvider.PROVIDER_ID }

                        var matchedAny = false
                        var batchError: String? = null

                        if (isMultiSeasonBatch && seasonSplitProviders.isNotEmpty()) {
                            if (seriesProviders.isNotEmpty()) {
                                val seriesAttempt = scrapeOneWork(
                                    clue = representative.clue.copy(seasonNumber = null),
                                    effectiveKind = effectiveKind,
                                    orderedProviders = seriesProviders,
                                    isEpisodic = true,
                                )
                                if (seriesAttempt.error != null) batchError = seriesAttempt.error
                                val seriesFetched = seriesAttempt.result
                                if (seriesFetched != null && seriesFetched.metadata.title.isNotBlank()) {
                                    persistBatchMatch(batch, seriesFetched)
                                    matchedAny = true
                                }
                            }
                            if (!matchedAny) {
                                val bySeason = batch.groupBy { it.clue.seasonNumber ?: 1 }
                                for ((seasonNum, seasonFiles) in bySeason) {
                                    val seasonRep = seasonFiles.firstOrNull { it.clue.role == BindingRole.MAIN } ?: seasonFiles.first()
                                    val seasonAttempt = scrapeOneWork(
                                        clue = seasonRep.clue.copy(seasonNumber = seasonNum),
                                        effectiveKind = effectiveKind,
                                        orderedProviders = seasonSplitProviders,
                                        isEpisodic = true,
                                    )
                                    if (seasonAttempt.error != null) batchError = seasonAttempt.error
                                    val seasonFetched = seasonAttempt.result
                                    if (seasonFetched != null && seasonFetched.metadata.title.isNotBlank()) {
                                        persistBatchMatch(seasonFiles, seasonFetched)
                                        matchedAny = true
                                    } else if (seasonAttempt.error == null) {
                                        val staleIds = seasonFiles.mapNotNullTo(HashSet()) { it.identityKey.takeIf { id -> id in staleAutoIdentities } }
                                        if (staleIds.isNotEmpty()) {
                                            store.pruneStaleAutoBindings(staleIds, LibraryClueExtractor.EXTRACTOR_VERSION)
                                        }
                                    }
                                }
                            }
                        } else {
                            val isEpisodic = batch.any { it.clue.episodeNumber != null || it.clue.seasonNumber != null } || batch.size > 1
                            val attempt = scrapeOneWork(
                                clue = representative.clue,
                                effectiveKind = effectiveKind,
                                orderedProviders = orderedProviders,
                                isEpisodic = isEpisodic,
                            )
                            batchError = attempt.error
                            val fetched = attempt.result
                            if (fetched != null && fetched.metadata.title.isNotBlank()) {
                                persistBatchMatch(batch, fetched)
                                matchedAny = true
                            } else if (attempt.error == null) {
                                val batchStaleIds = batch.mapNotNullTo(HashSet()) { item ->
                                    item.identityKey.takeIf { it in staleAutoIdentities }
                                }
                                if (batchStaleIds.isNotEmpty()) {
                                    store.pruneStaleAutoBindings(batchStaleIds, LibraryClueExtractor.EXTRACTOR_VERSION)
                                }
                            }
                        }

                        progressLock.withLock {
                            scannedWorks++
                            if (matchedAny) {
                                matchedWorks++
                            } else if (batchError != null) {
                                failedWorks++
                                lastError = batchError
                            }
                            done++
                            _scanProgress.value = done to total
                        }
                        if (requestDelayMillis > 0L) {
                            delay(requestDelayMillis)
                        }
                    }
                }
            }.awaitAll()
        }
        store.flush()
        _lastScanSummary.value = LibraryScanSummary(
            scannedWorks = scannedWorks,
            matchedWorks = matchedWorks,
            failedWorks = failedWorks,
            skippedNoProvider = skippedNoProvider,
            lastError = lastError,
        )
    }

    private data class ScrapeAttempt(
        val result: MetadataFetchResult? = null,
        val error: String? = null,
    )

    private fun resolveProvidersForSection(
        sectionKind: LibrarySectionKind,
        clue: ExtractedMediaClue,
        providers: ConfiguredMetadataProviders,
        isMultiSeasonBatch: Boolean = false,
    ): Pair<List<MetadataProvider>, WorkKind?> {
        val hasCjkTitle = (listOfNotNull(clue.title) + clue.alternateTitles).any { text ->
            text.any { ch -> ch in '\u4E00'..'\u9FFF' || ch in '\u3040'..'\u30FF' || ch in '\uAC00'..'\uD7AF' }
        }
        return when (sectionKind) {
            LibrarySectionKind.ANIME -> listOfNotNull(providers.bangumi, providers.tmdb, providers.tvMaze) to WorkKind.ANIME
            LibrarySectionKind.MOVIE_TV -> {
                val movieOrTv = clue.kindHint.takeIf { it == WorkKind.MOVIE || it == WorkKind.TV }
                val list = if (movieOrTv == WorkKind.MOVIE) {
                    listOfNotNull(providers.tmdb, providers.bangumi)
                } else if (hasCjkTitle && !isMultiSeasonBatch) {
                    listOfNotNull(providers.tmdb, providers.bangumi, providers.tvMaze)
                } else {
                    listOfNotNull(providers.tmdb, providers.tvMaze, providers.bangumi)
                }
                list to movieOrTv
            }
            LibrarySectionKind.CODED -> listOfNotNull(providers.metaTube) to WorkKind.AV
            LibrarySectionKind.COLLECTION -> emptyList<MetadataProvider>() to WorkKind.COLLECTION
            LibrarySectionKind.AUTO -> when (clue.kindHint) {
                WorkKind.AV -> listOfNotNull(providers.metaTube) to WorkKind.AV
                // In AUTO sections, BDRip/fansub naming can belong to live-action dramas (e.g. Legal High / 胜者即是正义),
                // so pass null kind to let Bangumi search both anime (2) and real (6) instead of restricting to anime-only.
                WorkKind.ANIME -> listOfNotNull(providers.bangumi, providers.tmdb, providers.tvMaze) to null
                WorkKind.MOVIE -> listOfNotNull(providers.tmdb, providers.bangumi) to WorkKind.MOVIE
                WorkKind.TV -> {
                    val ordered = if (hasCjkTitle && !isMultiSeasonBatch) {
                        listOfNotNull(providers.tmdb, providers.bangumi, providers.tvMaze)
                    } else {
                        listOfNotNull(providers.tmdb, providers.tvMaze, providers.bangumi)
                    }
                    ordered to WorkKind.TV
                }
                else -> listOfNotNull(providers.tmdb, providers.bangumi, providers.tvMaze) to null
            }
        }
    }

    private suspend fun scrapeOneWork(
        clue: ExtractedMediaClue,
        effectiveKind: WorkKind?,
        orderedProviders: List<MetadataProvider>,
        isEpisodic: Boolean = clue.episodeNumber != null || clue.seasonNumber != null,
    ): ScrapeAttempt {
        val candidateTitles = buildList {
            val primary = clue.title?.trim()?.takeIf { it.isNotEmpty() }
            if (primary != null) {
                add(primary)
                // For long Romaji/English subtitle titles (e.g. "Steins;Gate Fuka Ryouiki no Deja vu"),
                // try a compact head + tail variant ("Steins;Gate Deja vu") before falling back to
                // broader folder-level alternate titles.
                val words = primary.split(WHITESPACE_REGEX).filter { it.isNotBlank() }
                val isLatinOnly = primary.none { ch ->
                    ch in '\u4E00'..'\u9FFF' || ch in '\u3040'..'\u30FF' || ch in '\uAC00'..'\uD7AF'
                }
                if (isLatinOnly && words.size >= 4) {
                    val compactVariant = "${words.first()} ${words.takeLast(2).joinToString(" ")}"
                    if (none { it.equals(compactVariant, ignoreCase = true) }) {
                        add(compactVariant)
                    }
                }
            }
            for (alt in clue.alternateTitles) {
                val trimmed = alt.trim()
                if (trimmed.isNotEmpty() && none { it.equals(trimmed, ignoreCase = true) }) {
                    add(trimmed)
                }
            }
            if (isEmpty() && !clue.avCode.isNullOrBlank()) {
                add(clue.avCode)
            }
        }
        if (candidateTitles.isEmpty()) return ScrapeAttempt()

        var lastError: String? = null

        for (provider in orderedProviders) {
            currentCoroutineContext().ensureActive()
            for (titleCandidate in candidateTitles) {
                currentCoroutineContext().ensureActive()
                val query = MetadataQuery(
                    title = titleCandidate,
                    year = clue.year,
                    kind = effectiveKind,
                    code = clue.avCode,
                    seasonNumber = clue.seasonNumber,
                    isEpisodic = isEpisodic,
                )
                val negKey = negativeCacheKey(provider.providerId, query)
                val isCachedNegative = negativeCacheLock.withLock { negKey in negativeQueryCache }
                if (isCachedNegative) continue

                val searchResult = provider.search(query)
                if (searchResult.isFailure) {
                    val err = searchResult.exceptionOrNull()!!
                    if (err is CancellationException) throw err
                    val detail = err.message ?: err::class.simpleName ?: "error"
                    lastError = "${provider.providerId}: $detail"
                    negativeCacheLock.withLock { negativeQueryCache.add(negKey) }
                    PikoLog.w(TAG, "Scrape search failed on provider=${provider.providerId} query='${query.title}': $detail")
                    continue
                }
                val candidates = searchResult.getOrNull().orEmpty()
                var best = MetadataTitleMatcher.selectBestCandidate(query, candidates)
                if (best == null && provider.providerId == TmdbMetadataProvider.PROVIDER_ID) {
                    val isLatinOnly = query.title.none { ch ->
                        ch in '\u4E00'..'\u9FFF' || ch in '\u3040'..'\u30FF' || ch in '\uAC00'..'\uD7AF'
                    }
                    if (isLatinOnly && !query.language.equals("en-US", ignoreCase = true)) {
                        val enCandidates = provider.search(query.copy(language = "en-US")).getOrNull().orEmpty()
                        best = MetadataTitleMatcher.selectBestCandidate(query, enCandidates)
                    }
                }
                if (best == null) {
                    negativeCacheLock.withLock { negativeQueryCache.add(negKey) }
                    continue
                }
                val detailResult = provider.fetchDetail(best.externalId, best.kind)
                if (detailResult.isFailure) {
                    val err = detailResult.exceptionOrNull()!!
                    if (err is CancellationException) throw err
                    val detail = err.message ?: err::class.simpleName ?: "error"
                    lastError = "${provider.providerId}: $detail"
                    PikoLog.w(TAG, "Scrape detail failed on provider=${provider.providerId} id=${best.externalId}: $detail")
                }
                val detail = detailResult.getOrNull()
                if (detail != null && detail.metadata.title.isNotBlank()) {
                    return ScrapeAttempt(result = detail)
                }
                return ScrapeAttempt(
                    result = MetadataFetchResult(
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
                    ),
                )
            }
        }
        return ScrapeAttempt(result = null, error = lastError)
    }

    companion object {
        private const val TAG = "LibraryCoordinator"
        const val DEFAULT_SCAN_LIMIT = 100
        const val DEFAULT_REQUEST_DELAY_MILLIS = 0L
        private const val SCRAPE_CONCURRENCY = 4
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val ANIME_SEASON_SUFFIX_REGEX = Regex(
            """(?i)\s*(?:第[0-9一二三四五六七八九十百]+[季部期]|season\s*[0-9]+|s[0-9]{1,2}|[0-9]+(?:nd|rd|th)\s*season|\b(?:ii|iii|iv)\b|\s+[2-9])$""",
        )

        private fun scrapeBatchKey(sectionKind: LibrarySectionKind, clue: ExtractedMediaClue): String? {
            if (!clue.avCode.isNullOrBlank()) {
                return "${sectionKind.name}:av:${clue.avCode.uppercase()}"
            }
            if (sectionKind == LibrarySectionKind.CODED) return null
            val title = clue.title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val normTitle = title.lowercase().replace(WHITESPACE_REGEX, " ")
            val yearPart = clue.year?.toString().orEmpty()
            return "${sectionKind.name}:$normTitle:$yearPart"
        }

        private fun negativeCacheKey(providerId: String, query: MetadataQuery): String {
            val normTitle = query.title.trim().lowercase().replace(WHITESPACE_REGEX, " ")
            val normCode = query.code?.trim()?.uppercase().orEmpty()
            return "${providerId.lowercase()}|${query.kind?.name.orEmpty()}|$normCode|$normTitle|${query.year ?: ""}|${query.seasonNumber ?: ""}"
        }

        private val EMPTY_PROJECTION = LibraryProjection(
            works = emptyList(),
            detailsByKey = emptyMap(),
            multiVersionGroups = emptyList(),
            categoryCounts = LibraryCategory.entries.associateWith { 0 },
        )

        /**
         * Recursively filters and tags [files] to ONLY those residing under the configured [sections]'
         * folder subtrees, guarding against parent-child cycles.
         */
        internal fun scopeFilesToSections(
            files: List<LibraryFileInput>,
            sections: List<LibrarySection>,
        ): List<LibraryFileInput> {
            if (sections.isEmpty() || files.isEmpty()) return emptyList()
            val byId = HashMap<String, LibraryFileInput>(files.size)
            val childrenByParent = HashMap<String, MutableList<LibraryFileInput>>()
            for (file in files) {
                byId[file.fileId] = file
                childrenByParent.getOrPut(file.parentId) { mutableListOf() }.add(file)
            }

            val sectionsById = sections.associateBy { it.id }
            val out = LinkedHashMap<String, LibraryFileInput>()

            for (section in sections) {
                val resolvedFolders = section.resolvedFolders
                if (resolvedFolders.isEmpty()) continue
                val queue = ArrayDeque<String>()
                for (folder in resolvedFolders) {
                    if (folder.folderId.isNotEmpty()) {
                        val rootFolder = byId[folder.folderId] ?: LibraryFileInput(
                            fileId = folder.folderId,
                            parentId = "",
                            name = folder.folderName,
                            isFolder = true,
                        )
                        out[folder.folderId] = rootFolder.copy(sectionId = section.id, sectionKind = section.kind)
                    }
                    queue.addLast(folder.folderId)
                }

                val visited = HashSet<String>()
                while (queue.isNotEmpty()) {
                    val folderId = queue.removeFirst()
                    if (!visited.add(folderId)) continue
                    val children = childrenByParent[folderId].orEmpty()
                    for (child in children) {
                        out[child.fileId] = child.copy(sectionId = section.id, sectionKind = section.kind)
                        if (child.isFolder) {
                            queue.addLast(child.fileId)
                        }
                    }
                }
            }

            // Preserve any files already tagged with an active section (e.g. from DriveTreeLibraryFileSource).
            for (file in files) {
                val secId = file.sectionId ?: continue
                val sec = sectionsById[secId] ?: continue
                if (file.fileId !in out) {
                    out[file.fileId] = file.copy(sectionId = sec.id, sectionKind = sec.kind)
                }
            }

            return out.values.toList()
        }

        private fun lazyHttpProvider(metadataHttp: LibraryMetadataHttp?): (() -> HttpClient)? {
            val holder = metadataHttp ?: return null
            val shared = lazy { holder.createClient() }
            return { shared.value }
        }

        private fun defaultProviderResolver(
            preferences: PikoUserPreferences,
            metaTubeService: MetaTubeService?,
            sharedHttpProvider: (() -> HttpClient)?,
        ): suspend () -> ConfiguredMetadataProviders {
            return {
                val metaTubeUrl = preferences.metaTubeUrlFlow.first().trim()
                val metaTubeProvider = if (metaTubeService != null && metaTubeUrl.isNotEmpty()) {
                    MetaTubeMetadataProvider(metaTubeService)
                } else {
                    null
                }
                val http = sharedHttpProvider?.invoke()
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
                val tvMazeProvider = if (http != null) {
                    TvMazeMetadataProvider(http = http)
                } else {
                    null
                }
                ConfiguredMetadataProviders(
                    metaTube = metaTubeProvider,
                    tmdb = tmdbProvider,
                    bangumi = bangumiProvider,
                    tvMaze = tvMazeProvider,
                )
            }
        }
    }
}
