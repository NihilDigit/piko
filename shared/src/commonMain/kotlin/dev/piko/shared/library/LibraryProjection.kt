package dev.piko.shared.library

import kotlinx.serialization.Serializable

/**
 * Pure, repository-independent file descriptor consumed by [projectLibrary].
 */
@Serializable
data class LibraryFileInput(
    val fileId: String,
    val parentId: String,
    val name: String,
    val isFolder: Boolean = false,
    val gcid: String? = null,
    val sizeBytes: Long = 0L,
    val mimeType: String? = null,
    val thumbnailUrl: String? = null,
    val isVideo: Boolean = false,
    val isImage: Boolean = false,
    val modifiedAt: Long = 0L,
    val sectionId: String? = null,
    val sectionKind: LibrarySectionKind? = null,
)

/**
 * A single bound media file participating in a work, unit, or multi-version group.
 */
@Serializable
data class MultiVersionEntry(
    val fileId: String,
    val gcid: String?,
    val fileName: String,
    val sizeBytes: Long,
    val partIndex: Int?,
    val role: BindingRole,
    val versionAttrs: Set<String>,
    val source: BindingSource,
    val confidence: Float,
    val parentId: String,
)

/**
 * Strictly read-only view of multiple versions bound to the same work (or work unit).
 *
 * Never carries deletion selection state or auto-selects any version for deletion.
 */
@Serializable
data class MultiVersionGroup(
    val workKey: String,
    val unitKey: String? = null,
    val unitLabel: String? = null,
    val versions: List<MultiVersionEntry>,
    val isReadOnly: Boolean = true,
) {
    init {
        require(isReadOnly) { "MultiVersionGroup is strictly read-only" }
    }

    val versionCount: Int get() = versions.size
    val hasMultipleVersions: Boolean get() = versions.size > 1
}

/**
 * Read-only poster wall card projection for a scraped work or an on-the-fly unscraped folder collection.
 */
@Serializable
data class LibraryWorkCard(
    val canonicalKey: String,
    val title: String,
    val originalTitle: String? = null,
    val kind: WorkKind,
    val category: LibraryCategory,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val releaseDate: String? = null,
    val releaseYear: Int? = null,
    val studio: String? = null,
    val tags: List<String> = emptyList(),
    val actors: List<String> = emptyList(),
    val isUnscrapedCollection: Boolean = false,
    val videoCount: Int = 0,
    val imageCount: Int = 0,
    val collageThumbnails: List<String> = emptyList(),
    val versionCount: Int = 1,
    val unitCount: Int = 0,
    val primaryFileId: String? = null,
    val primaryParentId: String? = null,
    val updatedAt: Long = 0L,
    val sectionIds: Set<String> = emptySet(),
    val providerId: String? = null,
)

/**
 * Read-only episode/unit projection inside [LibraryWorkDetail].
 */
@Serializable
data class LibraryUnitDetail(
    val unitKey: String,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val title: String? = null,
    val parts: List<MultiVersionEntry> = emptyList(),
    val versions: MultiVersionGroup,
)

/**
 * Read-only detail projection for a selected media work or unscraped folder collection.
 */
@Serializable
data class LibraryWorkDetail(
    val metadata: WorkMetadata,
    val units: List<LibraryUnitDetail> = emptyList(),
    val mainVersions: MultiVersionGroup,
    val parts: List<MultiVersionEntry> = emptyList(),
    val extras: List<MultiVersionEntry> = emptyList(),
    val subtitles: List<MultiVersionEntry> = emptyList(),
    val primaryFileId: String? = null,
    val primaryParentId: String? = null,
    val isUnscrapedCollection: Boolean = false,
    val videoCount: Int = 0,
    val imageCount: Int = 0,
    val collageThumbnails: List<String> = emptyList(),
)

/**
 * Immutable read-only projection of the media library for UI rendering.
 */
data class LibraryProjection(
    val works: List<LibraryWorkCard>,
    val detailsByKey: Map<String, LibraryWorkDetail>,
    val multiVersionGroups: List<MultiVersionGroup>,
    val categoryCounts: Map<LibraryCategory, Int>,
) {
    fun filterByCategory(category: LibraryCategory): List<LibraryWorkCard> =
        if (category == LibraryCategory.ALL) works else works.filter { it.category == category }

    fun filterBySection(sectionId: String?): List<LibraryWorkCard> =
        if (sectionId.isNullOrBlank()) works else works.filter { sectionId in it.sectionIds }

    fun detailFor(canonicalKey: String): LibraryWorkDetail? = detailsByKey[canonicalKey]
}

private const val MAX_COLLAGE_THUMBNAILS = 4
private const val LOCAL_FOLDER_PROVIDER_ID = "local-folder"

private val AUXILIARY_MEDIA_FOLDER_NAMES: Set<String> = setOf(
    "scans", "scan", "booklet", "booklets", "fonts", "font",
    "cds", "cd", "ost", "soundtrack", "soundtracks", "music",
    "sp", "sps", "specials", "special", "extras", "extra",
    "bonus", "bonuses", "menu", "menus", "ncop", "nced", "op", "ed",
    "pv", "pvs", "cm", "cms", "sample", "samples", "trailer", "trailers",
    "sub", "subs", "subtitle", "subtitles",
    "artwork", "artworks", "cover", "covers", "images", "image", "img",
    "bk", "bdmv", "certificate", "auxdata", "featurettes",
    "扫图", "掃圖", "扫图合集", "掃圖合集",
    "特典", "映像特典", "特典映像", "音声特典",
    "字体", "字體", "字幕", "字幕包",
    "音乐", "音樂", "原声", "原聲", "原声带", "原聲帶",
    "画册", "畫冊", "设定集", "設定集", "菜单", "菜單",
    "预告", "預告", "样片", "樣片", "封面", "海报", "海報", "花絮",
)

private val AUXILIARY_MODIFIER_TOKENS: Set<String> = setOf(
    "flac", "mp3", "wav", "alac", "aac", "png", "jpg", "jpeg", "webp", "pdf",
    "hires", "lossless", "bd", "dvd", "vol", "disc", "disk", "pack", "and",
    "映像", "音声", "合集",
)

private val AUXILIARY_BRACKET_QUALIFIER_REGEX = Regex("""[\[\(【（][^\]\)】）]{1,48}[\]\)】）]""")
private val AUXILIARY_TOKEN_SPLIT_REGEX = Regex("""[\s._\-/&+]+""")
private val AUXILIARY_MULTI_SPACE_REGEX = Regex("""\s+""")
private val AUXILIARY_EXTRAS_SUFFIX_REGEX = Regex("""(?i)[._\-\s](?:extras?|bonus|featurettes?|specials?)(?:$|-[a-z0-9]+$)""")
private val UNIT_KEY_SEASON_EP_REGEX = Regex("""^S([0-9]{1,2})E([0-9]{1,4})$""")
private val UNIT_KEY_EP_ONLY_REGEX = Regex("""^E([0-9]{1,4})$""")

/**
 * Returns `true` when [folderName] is an auxiliary/junk subfolder commonly bundled inside
 * anime BD/DVD or movie releases (`Scans`, `Booklet`, `CDs`, `Fonts`, `SPs`, `Extras`,
 * `Subtitles`, `扫图`, `特典`, `字体`, `字幕`, `音乐`, `原声`, etc.).
 */
fun isAuxiliaryMediaFolder(folderName: String?): Boolean {
    val raw = folderName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val lower = raw.lowercase()
    if (lower in AUXILIARY_MEDIA_FOLDER_NAMES) return true
    if (AUXILIARY_EXTRAS_SUFFIX_REGEX.containsMatchIn(lower)) return true

    val stripped = AUXILIARY_BRACKET_QUALIFIER_REGEX.replace(lower, " ")
        .replace(AUXILIARY_MULTI_SPACE_REGEX, " ")
        .trim(' ', '-', '_', '.', '/', '&', '+')
    if (stripped.isEmpty()) return false
    if (stripped in AUXILIARY_MEDIA_FOLDER_NAMES) return true

    val tokens = stripped.split(AUXILIARY_TOKEN_SPLIT_REGEX).filter { it.isNotEmpty() }
    if (tokens.size <= 1) return false
    // Preserve multi-disc movie folders such as "CD 1" / "CD 2" while still filtering "CDs (FLAC)".
    if (tokens.size == 2 && tokens[0] == "cd" && tokens[1].all(Char::isDigit)) return false

    var hasAuxToken = false
    for (token in tokens) {
        when {
            token in AUXILIARY_MEDIA_FOLDER_NAMES -> hasAuxToken = true
            token in AUXILIARY_MODIFIER_TOKENS -> Unit
            token.all(Char::isDigit) -> Unit
            else -> return false
        }
    }
    return hasAuxToken
}

/**
 * Returns `true` when [folderId] or any of its known ancestor folders in [foldersById] is an
 * auxiliary subfolder, guarding against parent-child cycles.
 */
internal fun isInsideAuxiliaryFolder(
    folderId: String,
    foldersById: Map<String, LibraryFileInput>,
): Boolean {
    var currentId = folderId
    val visited = HashSet<String>()
    while (currentId.isNotEmpty() && visited.add(currentId)) {
        val folder = foldersById[currentId] ?: break
        if (isAuxiliaryMediaFolder(folder.name)) return true
        currentId = folder.parentId
    }
    return false
}

/**
 * Pure projection function that combines drive files, 3-layer metadata/units/bindings, and aliases
 * into a read-only [LibraryProjection].
 *
 * - Cross-provider aliases (`tmdb:` <-> `bgm:`, etc.) are collapsed into a single canonical work.
 * - High-frequency or small-file `gcid`s are guarded via [GcidGuard] so they never falsely cross-bind files.
 * - M:N `gcid <-> workKey` bindings are preserved: a single file may appear in multiple works, and a single
 *   work may aggregate multiple files (versions, CD1/CD2 split parts, episodes, extras, subtitles).
 * - Unbound folders containing videos or images are projected on-the-fly (non-persisted) as unscraped
 *   collections with accurate V/P (`videoCount` / `imageCount`) counts and up to 4 collage thumbnails.
 */
fun projectLibrary(
    files: List<LibraryFileInput>,
    metadataByKey: Map<String, WorkMetadata>,
    unitsByWorkKey: Map<String, List<WorkUnit>> = emptyMap(),
    bindings: List<WorkBinding> = emptyList(),
    aliases: List<WorkKeyAlias> = emptyList(),
    gcidMinFileSizeBytes: Long = GcidGuard.DEFAULT_MIN_FILE_SIZE_BYTES,
    gcidMaxFrequency: Int = GcidGuard.DEFAULT_MAX_FREQUENCY,
    explicitGcidBlacklist: Set<String> = emptySet(),
    sectionRootFolderIds: Set<String> = emptySet(),
    sections: List<LibrarySection> = emptyList(),
): LibraryProjection {
    val aliasResolver = WorkKeyAliasResolver(aliases)
    val blacklistedGcids = GcidGuard.detectBlacklistedGcids(
        files = files,
        minFileSizeBytes = gcidMinFileSizeBytes,
        maxFrequency = gcidMaxFrequency,
        explicitBlacklist = explicitGcidBlacklist,
    )

    val foldersById = LinkedHashMap<String, LibraryFileInput>()
    val filesById = LinkedHashMap<String, LibraryFileInput>()
    val filesByGcid = HashMap<String, MutableList<LibraryFileInput>>()

    for (item in files) {
        if (item.isFolder) {
            foldersById[item.fileId] = item
        } else {
            filesById[item.fileId] = item
            val gcid = item.gcid?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()
            if (gcid != null && gcid !in blacklistedGcids && item.sizeBytes >= gcidMinFileSizeBytes) {
                filesByGcid.getOrPut(gcid) { mutableListOf() }.add(item)
            }
        }
    }

    val rootFolderToSectionIds = HashMap<String, LinkedHashSet<String>>()
    val activeSectionIds = HashSet<String>(sections.size)
    val effectiveSectionRootFolderIds = HashSet<String>(sectionRootFolderIds)
    for (section in sections) {
        val secId = section.id.trim()
        if (secId.isEmpty()) continue
        activeSectionIds.add(secId)
        for (folder in section.resolvedFolders) {
            effectiveSectionRootFolderIds.add(folder.folderId)
            rootFolderToSectionIds.getOrPut(folder.folderId) { LinkedHashSet() }.add(secId)
        }
    }

    val folderSectionIdsCache = HashMap<String, Set<String>>()
    fun sectionIdsForFolder(folderId: String): Set<String> {
        folderSectionIdsCache[folderId]?.let { return it }
        val result = LinkedHashSet<String>()
        var currentId = folderId
        val visited = HashSet<String>()
        while (visited.add(currentId)) {
            rootFolderToSectionIds[currentId]?.let(result::addAll)
            if (currentId.isEmpty()) break
            val folder = foldersById[currentId] ?: break
            if (sections.isEmpty()) {
                folder.sectionId?.takeIf { it.isNotBlank() }?.let(result::add)
            }
            currentId = folder.parentId
        }
        val immutable = if (result.isEmpty()) emptySet() else result.toSet()
        folderSectionIdsCache[folderId] = immutable
        return immutable
    }

    fun sectionIdsForFile(file: LibraryFileInput): Set<String> {
        val fromHierarchy = sectionIdsForFolder(file.parentId)
        val tagged = file.sectionId?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            tagged == null -> fromHierarchy
            sections.isEmpty() -> if (tagged in fromHierarchy) fromHierarchy else fromHierarchy + tagged
            fromHierarchy.isEmpty() && tagged in activeSectionIds -> setOf(tagged)
            else -> fromHierarchy
        }
    }

    // Merge metadata entries whose keys alias to the same canonicalKey (prefer entry matching canonicalKey or newest updatedAt).
    val canonicalMetadata = LinkedHashMap<String, WorkMetadata>()
    for ((rawKey, meta) in metadataByKey) {
        val canonicalKey = aliasResolver.resolve(meta.canonicalKey.ifBlank { rawKey })
        val normalized = if (meta.canonicalKey == canonicalKey) meta else meta.copy(canonicalKey = canonicalKey)
        val existing = canonicalMetadata[canonicalKey]
        canonicalMetadata[canonicalKey] = when {
            existing == null -> normalized
            rawKey == canonicalKey && existing.canonicalKey != canonicalKey -> mergeMetadataPreferringPrimary(normalized, existing)
            normalized.updatedAt > existing.updatedAt -> mergeMetadataPreferringPrimary(normalized, existing)
            else -> mergeMetadataPreferringPrimary(existing, normalized)
        }
    }

    // Merge units by canonical workKey.
    val canonicalUnitsByWork = HashMap<String, LinkedHashMap<String, WorkUnit>>()
    for ((rawWorkKey, unitList) in unitsByWorkKey) {
        val canonicalWorkKey = aliasResolver.resolve(rawWorkKey)
        val bucket = canonicalUnitsByWork.getOrPut(canonicalWorkKey) { LinkedHashMap() }
        for (unit in unitList) {
            val normalizedUnit = if (unit.workKey == canonicalWorkKey) unit else unit.copy(workKey = canonicalWorkKey)
            bucket.putIfAbsent(normalizedUnit.unitKey, normalizedUnit)
        }
    }

    // Resolve bindings to concrete files (preserving M:N).
    data class ResolvedBoundFile(
        val binding: WorkBinding,
        val file: LibraryFileInput,
    )

    val boundByWorkKey = LinkedHashMap<String, MutableList<ResolvedBoundFile>>()
    val boundFileIds = HashSet<String>()

    for (rawBinding in bindings) {
        val fallbackFile = rawBinding.normalizedFallbackFileId?.let { filesById[it] }
        val sanitized = GcidGuard.sanitizeBinding(
            binding = rawBinding,
            fileSizeBytes = fallbackFile?.sizeBytes,
            blacklistedGcids = blacklistedGcids,
            minFileSizeBytes = gcidMinFileSizeBytes,
        ) ?: continue

        val canonicalWorkKey = aliasResolver.resolve(sanitized.workKey)
        val resolvedBinding = if (canonicalWorkKey == sanitized.workKey) {
            sanitized
        } else {
            sanitized.copy(workKey = canonicalWorkKey)
        }

        val matchedFiles: List<LibraryFileInput> = when {
            resolvedBinding.normalizedGcid != null -> {
                val byGcid = filesByGcid[resolvedBinding.normalizedGcid].orEmpty()
                if (byGcid.isNotEmpty()) byGcid else listOfNotNull(fallbackFile)
            }
            fallbackFile != null -> listOf(fallbackFile)
            else -> emptyList()
        }

        if (matchedFiles.isEmpty()) continue
        val list = boundByWorkKey.getOrPut(canonicalWorkKey) { mutableListOf() }
        for (file in matchedFiles) {
            // Avoid exact duplicate (fileId, unitKey, partIndex, role) within the same work.
            val alreadyPresent = list.any {
                it.file.fileId == file.fileId &&
                    it.binding.unitKey == resolvedBinding.unitKey &&
                    it.binding.partIndex == resolvedBinding.partIndex &&
                    it.binding.role == resolvedBinding.role
            }
            if (!alreadyPresent) {
                list.add(ResolvedBoundFile(resolvedBinding, file))
                boundFileIds.add(file.fileId)
            }
        }
    }

    val works = mutableListOf<LibraryWorkCard>()
    val detailsByKey = LinkedHashMap<String, LibraryWorkDetail>()
    val multiVersionGroups = mutableListOf<MultiVersionGroup>()

    // 1. Project all scraped works that have at least one bound file in the library.
    for ((workKey, resolvedFiles) in boundByWorkKey) {
        val explicitMeta = canonicalMetadata[workKey]
        val meta = explicitMeta ?: WorkMetadata(
            canonicalKey = workKey,
            title = resolvedFiles.first().file.name,
            kind = WorkKind.OTHER,
            providerId = "unknown",
        )
        val workSectionIds = LinkedHashSet<String>()
        for (resolved in resolvedFiles) {
            workSectionIds.addAll(sectionIdsForFile(resolved.file))
        }
        val entries = resolvedFiles.map { (binding, file) ->
            MultiVersionEntry(
                fileId = file.fileId,
                gcid = file.gcid,
                fileName = file.name,
                sizeBytes = file.sizeBytes,
                partIndex = binding.partIndex,
                role = binding.role,
                versionAttrs = binding.versionAttrs,
                source = binding.source,
                confidence = binding.confidence,
                parentId = file.parentId,
            )
        }

        val mainEntries = deduplicateVersionEntries(
            entries.filter { it.role == BindingRole.MAIN },
            foldersById,
        )
        val extraEntries = deduplicateVersionEntries(
            entries.filter {
                it.role == BindingRole.EXTRA || it.role == BindingRole.TRAILER || it.role == BindingRole.SAMPLE
            },
            foldersById,
        )
        val subtitleEntries = deduplicateVersionEntries(
            entries.filter { it.role == BindingRole.SUBTITLE },
            foldersById,
        )

        // Group main entries by unitKey when episodic units exist.
        val unitMetadataMap = canonicalUnitsByWork[workKey].orEmpty()
        val mainByUnit = LinkedHashMap<String, MutableList<MultiVersionEntry>>()
        val unitlessMain = mutableListOf<MultiVersionEntry>()

        for (resolved in resolvedFiles) {
            if (resolved.binding.role != BindingRole.MAIN) continue
            val entry = MultiVersionEntry(
                fileId = resolved.file.fileId,
                gcid = resolved.file.gcid,
                fileName = resolved.file.name,
                sizeBytes = resolved.file.sizeBytes,
                partIndex = resolved.binding.partIndex,
                role = resolved.binding.role,
                versionAttrs = resolved.binding.versionAttrs,
                source = resolved.binding.source,
                confidence = resolved.binding.confidence,
                parentId = resolved.file.parentId,
            )
            val uKey = resolved.binding.unitKey?.trim()?.takeIf { it.isNotEmpty() }
            if (uKey != null) {
                mainByUnit.getOrPut(uKey) { mutableListOf() }.add(entry)
            } else {
                unitlessMain.add(entry)
            }
        }

        val unitDetails = mainByUnit.entries.map { (uKey, uEntries) ->
            val unitMeta = unitMetadataMap[uKey]
            val versionList = deduplicateVersionEntries(uEntries, foldersById)
            val sortedParts = versionList.filter { it.partIndex != null }.sortedBy { it.partIndex }
            val group = MultiVersionGroup(
                workKey = workKey,
                unitKey = uKey,
                unitLabel = unitMeta?.title ?: uKey,
                versions = versionList,
                isReadOnly = true,
            )
            if (group.hasMultipleVersions && sortedParts.size < versionList.size) {
                multiVersionGroups.add(group)
            }
            val (parsedSeason, parsedEpisode) = parseUnitKeyFallback(uKey)
            LibraryUnitDetail(
                unitKey = uKey,
                seasonNumber = unitMeta?.seasonNumber ?: parsedSeason,
                episodeNumber = unitMeta?.episodeNumber ?: parsedEpisode,
                title = unitMeta?.title,
                parts = sortedParts,
                versions = group,
            )
        }.sortedWith(
            compareBy<LibraryUnitDetail>(
                { it.seasonNumber ?: Int.MAX_VALUE },
                { it.episodeNumber ?: Int.MAX_VALUE },
                { it.unitKey },
            ),
        )

        val sortedUnitlessMain = deduplicateVersionEntries(unitlessMain, foldersById)
        val topLevelParts = sortedUnitlessMain.filter { it.partIndex != null }.sortedBy { it.partIndex }
        val mainVersions = MultiVersionGroup(
            workKey = workKey,
            unitKey = null,
            unitLabel = null,
            versions = if (sortedUnitlessMain.isNotEmpty()) {
                sortedUnitlessMain
            } else {
                unitDetails.firstOrNull()?.versions?.versions.orEmpty()
            },
            isReadOnly = true,
        )
        // A work with CD1/CD2 split parts of the same release isn't a multi-version duplicate unless
        // multiple entries share the same partIndex (or have no partIndex).
        val distinctPartBuckets = sortedUnitlessMain.groupBy { it.partIndex }
        val hasTrueMultiVersionAtRoot = distinctPartBuckets.values.any { it.size > 1 }
        if (hasTrueMultiVersionAtRoot) {
            multiVersionGroups.add(mainVersions)
        }

        val primaryEntry = mainVersions.versions.firstOrNull() ?: mainEntries.firstOrNull() ?: entries.firstOrNull()
        val seenWorkFileIds = HashSet<String>()
        val seenWorkGcids = HashSet<String>()
        var videoCount = 0
        var imageCount = 0
        for (resolved in resolvedFiles) {
            val file = resolved.file
            if (!seenWorkFileIds.add(file.fileId)) continue
            val normGcid = file.gcid?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()
            if (normGcid != null && !seenWorkGcids.add(normGcid)) continue
            if (file.isVideo) videoCount++
            if (file.isImage) imageCount++
        }
        val thumbnails = resolvedFiles.mapNotNull { it.file.thumbnailUrl?.takeIf(String::isNotBlank) }
            .distinct()
            .take(MAX_COLLAGE_THUMBNAILS)

        val effectiveVersionCount = when {
            unitDetails.isNotEmpty() -> unitDetails.maxOf { it.versions.versionCount }
            topLevelParts.isNotEmpty() -> distinctPartBuckets.values.maxOfOrNull { it.size } ?: 1
            else -> mainVersions.versionCount.coerceAtLeast(1)
        }

        val detail = LibraryWorkDetail(
            metadata = meta,
            units = unitDetails,
            mainVersions = mainVersions,
            parts = topLevelParts,
            extras = extraEntries,
            subtitles = subtitleEntries,
            primaryFileId = primaryEntry?.fileId,
            primaryParentId = primaryEntry?.parentId,
            isUnscrapedCollection = false,
            videoCount = videoCount,
            imageCount = imageCount,
            collageThumbnails = thumbnails,
        )
        detailsByKey[workKey] = detail

        works.add(
            LibraryWorkCard(
                canonicalKey = workKey,
                title = meta.title,
                originalTitle = meta.originalTitle,
                kind = meta.kind,
                category = meta.kind.toLibraryCategory(),
                posterUrl = meta.posterUrl,
                backdropUrl = meta.backdropUrl,
                releaseDate = meta.releaseDate,
                releaseYear = meta.releaseYear,
                studio = meta.studio,
                tags = meta.tags,
                actors = meta.actors,
                isUnscrapedCollection = false,
                videoCount = videoCount,
                imageCount = imageCount,
                collageThumbnails = thumbnails,
                versionCount = effectiveVersionCount,
                unitCount = unitDetails.size,
                primaryFileId = primaryEntry?.fileId,
                primaryParentId = primaryEntry?.parentId,
                updatedAt = meta.updatedAt,
                sectionIds = workSectionIds.toSet(),
                providerId = explicitMeta?.providerId?.takeIf { it.isNotBlank() },
            ),
        )
    }

    // Track distinct bound video files per (parentId -> workKey) so folders whose majority/main
    // videos are already bound to a scraped work never reuse the raw pack folder name for residual files.
    val boundVideosByParentAndWork = HashMap<String, HashMap<String, MutableSet<String>>>()
    for ((workKey, resolvedFiles) in boundByWorkKey) {
        for (resolved in resolvedFiles) {
            if (!resolved.file.isVideo) continue
            boundVideosByParentAndWork
                .getOrPut(resolved.file.parentId) { HashMap() }
                .getOrPut(workKey) { HashSet() }
                .add(resolved.file.fileId)
        }
    }

    // 2. Non-persisted on-the-fly projection for unscraped works/collections with V/P counts.
    val unboundMediaByParent = LinkedHashMap<String, MutableList<LibraryFileInput>>()
    val nonCollectionUnbound = mutableListOf<LibraryFileInput>()
    for (file in filesById.values) {
        if (file.fileId in boundFileIds) continue
        if (!file.isVideo && !file.isImage) continue
        if (isInsideAuxiliaryFolder(file.parentId, foldersById)) continue
        val effectiveSectionKind = foldersById[file.parentId]?.sectionKind ?: file.sectionKind
        if (effectiveSectionKind == LibrarySectionKind.COLLECTION) {
            unboundMediaByParent.getOrPut(file.parentId) { mutableListOf() }.add(file)
        } else {
            nonCollectionUnbound.add(file)
        }
    }

    // Deduplicate non-COLLECTION unbound files by normalized gcid before building unscraped folder cards,
    // preferring the shorter-path copy so duplicate pack folders (e.g. "...[MKV]" and "...[MKV](1)")
    // never spawn duplicate unscraped cards.
    if (nonCollectionUnbound.isNotEmpty()) {
        val pathCache = HashMap<String, Pair<Int, Int>>()
        fun pathOf(parentId: String): Pair<Int, Int> =
            pathCache.getOrPut(parentId) { folderPathMetrics(parentId, foldersById) }

        val prioritized = nonCollectionUnbound.sortedWith(
            compareBy<LibraryFileInput>(
                { pathOf(it.parentId).first },
                { pathOf(it.parentId).second },
                { it.name.length },
                { it.name.lowercase() },
                { it.fileId },
            ),
        )
        val seenUnboundGcids = HashSet<String>()
        val winningFileIds = HashSet<String>(prioritized.size)
        for (file in prioritized) {
            val normGcid = file.gcid?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()
            if (normGcid != null && normGcid !in blacklistedGcids && !seenUnboundGcids.add(normGcid)) {
                continue
            }
            winningFileIds.add(file.fileId)
        }
        for (file in nonCollectionUnbound) {
            if (file.fileId in winningFileIds) {
                unboundMediaByParent.getOrPut(file.parentId) { mutableListOf() }.add(file)
            }
        }
    }

    fun emitUnscrapedCard(
        canonicalKey: String,
        title: String,
        folderId: String,
        mediaFiles: List<LibraryFileInput>,
        kind: WorkKind = WorkKind.COLLECTION,
        fallbackModifiedAt: Long = 0L,
    ) {
        if (canonicalKey in detailsByKey) return
        val videoCount = mediaFiles.count { it.isVideo }
        val imageCount = mediaFiles.count { it.isImage }
        val thumbnails = mediaFiles.mapNotNull { it.thumbnailUrl?.takeIf(String::isNotBlank) }
            .distinct()
            .take(MAX_COLLAGE_THUMBNAILS)
        val latestModified = mediaFiles.maxOfOrNull { it.modifiedAt } ?: fallbackModifiedAt

        val entries = mediaFiles.map { file ->
            MultiVersionEntry(
                fileId = file.fileId,
                gcid = file.gcid,
                fileName = file.name,
                sizeBytes = file.sizeBytes,
                partIndex = null,
                role = BindingRole.MAIN,
                versionAttrs = emptySet(),
                source = BindingSource.AUTO,
                confidence = 0f,
                parentId = file.parentId,
            )
        }
        val mainGroup = MultiVersionGroup(
            workKey = canonicalKey,
            unitKey = null,
            unitLabel = null,
            versions = entries,
            isReadOnly = true,
        )
        val metadata = WorkMetadata(
            canonicalKey = canonicalKey,
            title = title,
            kind = kind,
            providerId = LOCAL_FOLDER_PROVIDER_ID,
            updatedAt = latestModified,
        )
        val primaryFile = mediaFiles.firstOrNull { it.isVideo } ?: mediaFiles.first()

        val detail = LibraryWorkDetail(
            metadata = metadata,
            units = emptyList(),
            mainVersions = mainGroup,
            parts = emptyList(),
            extras = emptyList(),
            subtitles = emptyList(),
            primaryFileId = primaryFile.fileId,
            primaryParentId = folderId,
            isUnscrapedCollection = true,
            videoCount = videoCount,
            imageCount = imageCount,
            collageThumbnails = thumbnails,
        )
        detailsByKey[canonicalKey] = detail

        val unscrapedSectionIds = LinkedHashSet<String>()
        unscrapedSectionIds.addAll(sectionIdsForFolder(folderId))
        for (file in mediaFiles) {
            unscrapedSectionIds.addAll(sectionIdsForFile(file))
        }

        works.add(
            LibraryWorkCard(
                canonicalKey = canonicalKey,
                title = title,
                kind = kind,
                category = kind.toLibraryCategory(),
                posterUrl = thumbnails.firstOrNull(),
                isUnscrapedCollection = true,
                videoCount = videoCount,
                imageCount = imageCount,
                collageThumbnails = thumbnails,
                versionCount = 1,
                unitCount = 0,
                primaryFileId = primaryFile.fileId,
                primaryParentId = folderId,
                updatedAt = latestModified,
                sectionIds = unscrapedSectionIds.toSet(),
                providerId = null,
            ),
        )
    }

    fun attachResidualExtrasToWork(
        workKey: String,
        extraPairs: List<Pair<LibraryFileInput, ExtractedMediaClue>>,
    ) {
        if (extraPairs.isEmpty()) return
        val existingDetail = detailsByKey[workKey] ?: return
        val newEntries = extraPairs.map { (file, clue) ->
            val extraRole = when (clue.role) {
                BindingRole.TRAILER, BindingRole.SAMPLE -> clue.role
                else -> BindingRole.EXTRA
            }
            MultiVersionEntry(
                fileId = file.fileId,
                gcid = file.gcid,
                fileName = file.name,
                sizeBytes = file.sizeBytes,
                partIndex = clue.partIndex,
                role = extraRole,
                versionAttrs = clue.versionAttrs,
                source = BindingSource.AUTO,
                confidence = 0f,
                parentId = file.parentId,
            )
        }
        val mergedExtras = deduplicateVersionEntries(existingDetail.extras + newEntries, foldersById)
        val addedCount = (mergedExtras.size - existingDetail.extras.size).coerceAtLeast(0)
        if (addedCount == 0) return

        val updatedVideoCount = existingDetail.videoCount + addedCount
        detailsByKey[workKey] = existingDetail.copy(
            extras = mergedExtras,
            videoCount = updatedVideoCount,
        )
        val cardIndex = works.indexOfFirst { it.canonicalKey == workKey }
        if (cardIndex >= 0) {
            val extraSectionIds = LinkedHashSet<String>(works[cardIndex].sectionIds)
            for ((file, _) in extraPairs) {
                extraSectionIds.addAll(sectionIdsForFile(file))
            }
            works[cardIndex] = works[cardIndex].copy(
                videoCount = updatedVideoCount,
                sectionIds = extraSectionIds.toSet(),
            )
        }
    }

    for ((folderId, mediaFiles) in unboundMediaByParent) {
        val folder = foldersById[folderId]
        val videoCount = mediaFiles.count { it.isVideo }
        val effectiveSectionKind = folder?.sectionKind
            ?: mediaFiles.firstNotNullOfOrNull { it.sectionKind }
        if (effectiveSectionKind != LibrarySectionKind.COLLECTION && videoCount == 0) continue

        // Loose video files sitting directly inside a non-COLLECTION section root (e.g. /Dramas/Show - 01.mkv)
        // must be projected individually (grouped by their own extracted title) rather than lumped into a single
        // folder card named after the section root ("Dramas").
        val isNonCollectionSectionRoot = effectiveSectionKind != LibrarySectionKind.COLLECTION &&
            folderId in effectiveSectionRootFolderIds
        if (isNonCollectionSectionRoot) {
            val looseVideos = mediaFiles.filter { it.isVideo }
            val looseImages = mediaFiles.filter { it.isImage }
            val groupedLoose = LinkedHashMap<String, Pair<String, MutableList<LibraryFileInput>>>()
            for (video in looseVideos) {
                val clue = LibraryClueExtractor.extract(video)
                val groupKey = clue.scrapeGroupKey ?: "file:${video.fileId}"
                val displayTitle = clue.title?.takeIf { it.isNotBlank() } ?: video.name.substringBeforeLast('.')
                groupedLoose.getOrPut(groupKey) { displayTitle to mutableListOf() }.second.add(video)
            }
            val attachImages = groupedLoose.size == 1 && looseImages.isNotEmpty()
            for ((groupKey, pair) in groupedLoose) {
                val (groupTitle, groupVideos) = pair
                val combined = if (attachImages) groupVideos + looseImages else groupVideos
                emitUnscrapedCard(
                    canonicalKey = "loose:$folderId:$groupKey",
                    title = groupTitle,
                    folderId = folderId,
                    mediaFiles = combined,
                    fallbackModifiedAt = folder?.modifiedAt ?: 0L,
                )
            }
            continue
        }

        // When a non-COLLECTION folder's majority/main videos are already bound to a scraped work,
        // never reuse the raw pack folder name to spawn a stray unscraped card for leftover files:
        // group leftover videos with a distinct clean title under their own title, and attach
        // untitled/extra leftover videos under the dominant work's extras.
        val dominantBoundEntry = if (effectiveSectionKind != LibrarySectionKind.COLLECTION) {
            boundVideosByParentAndWork[folderId]?.maxByOrNull { it.value.size }
        } else {
            null
        }
        val dominantWorkKey = dominantBoundEntry?.key
        val dominantBoundCount = dominantBoundEntry?.value?.size ?: 0
        if (dominantWorkKey != null && dominantBoundCount >= videoCount && dominantWorkKey in detailsByKey) {
            val dominantMeta = detailsByKey[dominantWorkKey]?.metadata
            val groupedResidual = LinkedHashMap<String, Pair<String, MutableList<LibraryFileInput>>>()
            val extrasForDominant = mutableListOf<Pair<LibraryFileInput, ExtractedMediaClue>>()

            for (video in mediaFiles) {
                if (!video.isVideo) continue
                val clue = LibraryClueExtractor.extract(video)
                val cleanTitle = clue.title?.trim()?.takeIf { it.isNotEmpty() }
                val matchesDominantTitle = cleanTitle != null && (
                    cleanTitle.equals(dominantMeta?.title, ignoreCase = true) ||
                        (!dominantMeta?.originalTitle.isNullOrBlank() && cleanTitle.equals(dominantMeta.originalTitle, ignoreCase = true))
                    )
                if (cleanTitle == null || clue.role != BindingRole.MAIN || matchesDominantTitle) {
                    extrasForDominant.add(video to clue)
                } else {
                    val groupKey = clue.scrapeGroupKey ?: "file:${video.fileId}"
                    groupedResidual.getOrPut(groupKey) { cleanTitle to mutableListOf() }.second.add(video)
                }
            }

            attachResidualExtrasToWork(dominantWorkKey, extrasForDominant)
            for ((groupKey, pair) in groupedResidual) {
                val (groupTitle, groupVideos) = pair
                emitUnscrapedCard(
                    canonicalKey = "residual:$folderId:$groupKey",
                    title = groupTitle,
                    folderId = folderId,
                    mediaFiles = groupVideos,
                    fallbackModifiedAt = folder?.modifiedAt ?: 0L,
                )
            }
            continue
        }

        val canonicalKey = "folder:$folderId"
        val title = folder?.name?.takeIf { it.isNotBlank() } ?: mediaFiles.first().name
        emitUnscrapedCard(
            canonicalKey = canonicalKey,
            title = title,
            folderId = folderId,
            mediaFiles = mediaFiles,
            fallbackModifiedAt = folder?.modifiedAt ?: 0L,
        )
    }

    val sortedWorks = works.sortedWith(
        compareByDescending<LibraryWorkCard> { it.updatedAt }
            .thenBy { it.isUnscrapedCollection }
            .thenBy { it.title.lowercase() },
    )

    val counts = buildMap {
        put(LibraryCategory.ALL, sortedWorks.size)
        for (cat in LibraryCategory.entries) {
            if (cat != LibraryCategory.ALL) {
                put(cat, sortedWorks.count { it.category == cat })
            }
        }
    }

    return LibraryProjection(
        works = sortedWorks,
        detailsByKey = detailsByKey,
        multiVersionGroups = multiVersionGroups,
        categoryCounts = counts,
    )
}

private fun mergeMetadataPreferringPrimary(primary: WorkMetadata, secondary: WorkMetadata): WorkMetadata =
    primary.copy(
        title = primary.title.ifBlank { secondary.title },
        originalTitle = primary.originalTitle?.takeIf(String::isNotBlank) ?: secondary.originalTitle,
        overview = primary.overview?.takeIf(String::isNotBlank) ?: secondary.overview,
        releaseDate = primary.releaseDate?.takeIf(String::isNotBlank) ?: secondary.releaseDate,
        posterUrl = primary.posterUrl?.takeIf(String::isNotBlank) ?: secondary.posterUrl,
        backdropUrl = primary.backdropUrl?.takeIf(String::isNotBlank) ?: secondary.backdropUrl,
        actors = primary.actors.ifEmpty { secondary.actors },
        tags = (primary.tags + secondary.tags).distinct(),
        studio = primary.studio?.takeIf(String::isNotBlank) ?: secondary.studio,
        series = primary.series?.takeIf(String::isNotBlank) ?: secondary.series,
        kind = if (primary.kind != WorkKind.OTHER) primary.kind else secondary.kind,
        updatedAt = maxOf(primary.updatedAt, secondary.updatedAt),
    )

private fun parseUnitKeyFallback(unitKey: String): Pair<Int?, Int?> {
    UNIT_KEY_SEASON_EP_REGEX.matchEntire(unitKey)?.let { m ->
        return m.groupValues[1].toIntOrNull() to m.groupValues[2].toIntOrNull()
    }
    UNIT_KEY_EP_ONLY_REGEX.matchEntire(unitKey)?.let { m ->
        return null to m.groupValues[1].toIntOrNull()
    }
    return null to null
}

private fun folderPathMetrics(
    parentId: String,
    foldersById: Map<String, LibraryFileInput>,
): Pair<Int, Int> {
    var depth = 0
    var charLength = 0
    var currentId = parentId
    val visited = HashSet<String>()
    while (currentId.isNotEmpty() && visited.add(currentId)) {
        val folder = foldersById[currentId] ?: break
        depth++
        charLength += folder.name.length
        currentId = folder.parentId
    }
    return depth to charLength
}

/**
 * Deduplicates [MultiVersionEntry] items within a unit or work by [MultiVersionEntry.fileId] and by
 * normalized content hash ([MultiVersionEntry.gcid]): identical byte copies in different folders are
 * duplicates, not distinct playback versions. Keeps the highest-priority copy (MANUAL > higher
 * confidence > shorter folder path > shorter file name) before sorting for playback display.
 */
private fun deduplicateVersionEntries(
    entries: List<MultiVersionEntry>,
    foldersById: Map<String, LibraryFileInput>,
): List<MultiVersionEntry> {
    if (entries.size <= 1) return entries
    val pathCache = HashMap<String, Pair<Int, Int>>()
    fun pathOf(parentId: String): Pair<Int, Int> =
        pathCache.getOrPut(parentId) { folderPathMetrics(parentId, foldersById) }

    val prioritized = entries.sortedWith(
        compareBy<MultiVersionEntry>(
            { if (it.source == BindingSource.MANUAL) 0 else 1 },
        ).thenByDescending { it.confidence }
            .thenBy { pathOf(it.parentId).first }
            .thenBy { pathOf(it.parentId).second }
            .thenBy { it.fileName.length }
            .thenBy { it.fileName.lowercase() }
            .thenBy { it.fileId },
    )

    val seenFileIds = HashSet<String>(prioritized.size)
    val seenGcids = HashSet<String>(prioritized.size)
    val unique = ArrayList<MultiVersionEntry>(prioritized.size)
    for (entry in prioritized) {
        if (!seenFileIds.add(entry.fileId)) continue
        val normGcid = entry.gcid?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()
        if (normGcid != null && !seenGcids.add(normGcid)) continue
        unique.add(entry)
    }
    return sortVersionEntries(unique)
}

private fun sortVersionEntries(entries: List<MultiVersionEntry>): List<MultiVersionEntry> =
    entries.sortedWith(
        compareBy<MultiVersionEntry>(
            { it.partIndex ?: Int.MAX_VALUE },
            { if (it.source == BindingSource.MANUAL) 0 else 1 },
        ).thenByDescending { it.confidence }
            .thenByDescending { it.sizeBytes }
            .thenBy { it.fileName.lowercase() },
    )
