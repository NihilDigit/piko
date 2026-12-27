package dev.piko.shared.library

import dev.piko.shared.util.putIfAbsentCompat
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
 * A member entry inside a collapsed multi-part/multi-season series card (e.g. TV S1 + S2 + OVA/Movie).
 */
@Serializable
data class LibrarySeriesMember(
    val workKey: String,
    val title: String,
    val releaseYear: Int? = null,
    val unitCount: Int = 0,
    val thumbnailUrl: String? = null,
)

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
    val categoryFolderIdBySection: Map<String, String> = emptyMap(),
    val seriesMembers: List<LibrarySeriesMember> = emptyList(),
)

/**
 * A user-created grouping/category subfolder inside a [LibrarySection]
 * (e.g. `FC2(制作商)/卖家A/` or `Dramas/美剧/`), excluding work-internal folders like `Season 1` / `OVA` / `SP`.
 */
data class LibrarySubfolder(
    val folderId: String,
    val name: String,
    val sectionId: String,
    val parentFolderId: String? = null,
    val workCount: Int,
    val coverThumbnails: List<String> = emptyList(),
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
    val overview: String? = null,
    val airDate: String? = null,
    val stillUrl: String? = null,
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
    val subfoldersBySection: Map<String, List<LibrarySubfolder>> = emptyMap(),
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
            bucket.putIfAbsentCompat(normalizedUnit.unitKey, normalizedUnit)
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
            val rawUnitKey = resolved.binding.unitKey?.trim()?.takeIf { it.isNotEmpty() }
            if (rawUnitKey != null) {
                val (parsedSeason, parsedEpisode) = parseUnitKeyFallback(rawUnitKey)
                val unitMeta = unitMetadataMap[rawUnitKey]
                    ?: parsedEpisode?.let { ep ->
                        val targetSeason = parsedSeason ?: 1
                        unitMetadataMap[WorkUnit.canonicalUnitKey(targetSeason, ep)]
                            ?: unitMetadataMap.values.firstOrNull { candidate ->
                                candidate.episodeNumber == ep &&
                                    (parsedSeason == null || candidate.seasonNumber == parsedSeason)
                            }
                    }
                val resolvedSeason = unitMeta?.seasonNumber ?: parsedSeason
                val resolvedEpisode = unitMeta?.episodeNumber ?: parsedEpisode
                val normalizedUnitKey = if (resolvedEpisode != null) {
                    WorkUnit.canonicalUnitKey(resolvedSeason, resolvedEpisode)
                } else {
                    rawUnitKey
                }
                mainByUnit.getOrPut(normalizedUnitKey) { mutableListOf() }.add(entry)
            } else {
                unitlessMain.add(entry)
            }
        }

        val unitDetails = mainByUnit.entries.map { (uKey, uEntries) ->
            val (parsedSeason, parsedEpisode) = parseUnitKeyFallback(uKey)
            val unitMeta = unitMetadataMap[uKey]
                ?: parsedEpisode?.let { ep ->
                    val targetSeason = parsedSeason ?: 1
                    unitMetadataMap[WorkUnit.canonicalUnitKey(targetSeason, ep)]
                        ?: unitMetadataMap.values.firstOrNull { candidate ->
                            candidate.episodeNumber == ep &&
                                (parsedSeason == null || candidate.seasonNumber == parsedSeason)
                        }
                }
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
            val fallbackThumb = versionList.firstNotNullOfOrNull { entry ->
                filesById[entry.fileId]?.thumbnailUrl?.takeIf(String::isNotBlank)
            }
            LibraryUnitDetail(
                unitKey = uKey,
                seasonNumber = unitMeta?.seasonNumber ?: parsedSeason,
                episodeNumber = unitMeta?.episodeNumber ?: parsedEpisode,
                title = unitMeta?.title,
                overview = unitMeta?.overview?.takeIf(String::isNotBlank),
                airDate = unitMeta?.airDate?.takeIf(String::isNotBlank),
                stillUrl = unitMeta?.stillUrl?.takeIf(String::isNotBlank) ?: fallbackThumb,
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

        val sortedVideos = mediaFiles
            .filter { it.isVideo }
            .sortedWith(compareBy<LibraryFileInput> { naturalSortKey(it.name) }.thenBy { it.fileId })
        val sortedOthers = mediaFiles
            .filterNot { it.isVideo }
            .sortedWith(compareBy<LibraryFileInput> { naturalSortKey(it.name) }.thenBy { it.fileId })
        val orderedMedia = sortedVideos + sortedOthers

        val entries = orderedMedia.map { file ->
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
        val unscrapedUnits = if (sortedVideos.size > 1) {
            sortedVideos.mapIndexed { index, file ->
                val epNum = index + 1
                val uKey = WorkUnit.canonicalUnitKey(seasonNumber = null, episodeNumber = epNum)
                val entry = MultiVersionEntry(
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
                val cleanTitle = file.name.substringBeforeLast('.').trim().ifEmpty { file.name }
                LibraryUnitDetail(
                    unitKey = uKey,
                    seasonNumber = null,
                    episodeNumber = epNum,
                    title = cleanTitle,
                    stillUrl = file.thumbnailUrl?.takeIf(String::isNotBlank),
                    parts = emptyList(),
                    versions = MultiVersionGroup(
                        workKey = canonicalKey,
                        unitKey = uKey,
                        unitLabel = cleanTitle,
                        versions = listOf(entry),
                        isReadOnly = true,
                    ),
                )
            }
        } else {
            emptyList()
        }
        val mainGroup = MultiVersionGroup(
            workKey = canonicalKey,
            unitKey = null,
            unitLabel = null,
            versions = if (unscrapedUnits.isNotEmpty()) {
                unscrapedUnits.first().versions.versions
            } else {
                entries
            },
            isReadOnly = true,
        )
        val metadata = WorkMetadata(
            canonicalKey = canonicalKey,
            title = title,
            kind = kind,
            providerId = LOCAL_FOLDER_PROVIDER_ID,
            updatedAt = latestModified,
        )
        val primaryFile = sortedVideos.firstOrNull() ?: orderedMedia.first()

        val detail = LibraryWorkDetail(
            metadata = metadata,
            units = unscrapedUnits,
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

    val seriesCollapsedWorks = collapseSeriesWorks(
        works = sortedWorks,
        metadataByKey = canonicalMetadata,
        foldersById = foldersById,
        sections = sections,
    )

    val collapsedWorks = collapseLeafFolderWorks(
        works = seriesCollapsedWorks,
        foldersById = foldersById,
        sections = sections,
    )

    val (enrichedWorks, subfoldersBySection) = computeSectionSubfolders(
        sections = sections,
        works = collapsedWorks,
        foldersById = foldersById,
    )

    val counts = buildMap {
        put(LibraryCategory.ALL, enrichedWorks.size)
        for (cat in LibraryCategory.entries) {
            if (cat != LibraryCategory.ALL) {
                put(cat, enrichedWorks.count { it.category == cat })
            }
        }
    }

    return LibraryProjection(
        works = enrichedWorks,
        detailsByKey = detailsByKey,
        multiVersionGroups = multiVersionGroups,
        categoryCounts = counts,
        subfoldersBySection = subfoldersBySection,
    )
}

private val WORK_INTERNAL_FOLDER_REGEX = Regex(
    """(?i)^(?:season\s*[0-9]+|s[0-9]{1,2}|第[0-9一二三四五六七八九十百]+[季部话集]|(?:disc|cd|bd|dvd|vol\.?|part)\s*[0-9]*(?:\s*[-~～]\s*[0-9]+)?|tv|ova|oad|sp|sps|specials?|extras?|bonus|bdmv|video_ts|certificate|scans?|booklets?|cds|ost|fonts?|menus?|subs?|subtitles?)$""",
)

private val RELEASE_PACK_PREFIX_REGEX = Regex("""^\s*[\[\(【][^\]\)】]{2,32}[\]\)】]""")
private val RELEASE_PACK_TOKEN_REGEX = Regex(
    """(?i)(?:\bbdrip\b|\bbdmv\b|\bweb-?dl\b|\bwebrip\b|\bbluray\b|\bblu-ray\b|\b1080p\b|\b2160p\b|\b720p\b|\b4k\b|\bhevc\b|\bx265\b|\bx264\b|\b10bit\b|\bma10p\b|\bflac\b|\bhi10p\b|tv全集|全集|\+sp\b|\+ova\b|\+剧场|剧场版|complete\s*collection)""",
)
private val SERIES_SUFFIX_REGEX = Regex(
    """(?i)(?:\s*(?:第[0-9一二三四五六七八九十百]+[季部期篇]|season\s*[0-9]+|s[0-9]{1,2}|[0-9]+(?:nd|rd|th)\s*season|part\s*[0-9]+|剧场版.*|劇場版.*|特别篇.*|特別篇.*|番外篇.*|总集篇.*|ova.*|oad.*|sp\b.*|special.*|the\s+movie.*|movie.*|[0-9]+β.*|\b(?:ii|iii|iv)\b|\s+[2-9])$)""",
)
private val NON_ALNUM_CJK_REGEX = Regex("""[^0-9a-zA-Z\u4e00-\u9fff\u3040-\u30ff\uac00-\ud7af]+""")
private val NATURAL_DIGITS_REGEX = Regex("""[0-9]+""")

/** Zero-pads numeric runs so `heydouga4017-240-3.wmv` sorts before `heydouga4017-240-19.wmv`. */
private fun naturalSortKey(raw: String): String =
    NATURAL_DIGITS_REGEX.replace(raw.lowercase()) { m ->
        m.value.padStart(8, '0')
    }

private fun isWorkInternalFolderName(name: String): Boolean {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return true
    return WORK_INTERNAL_FOLDER_REGEX.matches(trimmed)
}

internal fun isReleasePackFolderName(name: String): Boolean {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return false
    return RELEASE_PACK_PREFIX_REGEX.containsMatchIn(trimmed) || RELEASE_PACK_TOKEN_REGEX.containsMatchIn(trimmed)
}

private fun normalizeSeriesStem(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    var cleaned = raw.trim()
    val colonIdx = cleaned.indexOfAny(charArrayOf(':', '：'))
    if (colonIdx > 0) {
        val beforeColon = cleaned.substring(0, colonIdx).trim()
        if (beforeColon.length >= 3) {
            cleaned = beforeColon
        }
    }
    var prev: String
    do {
        prev = cleaned
        cleaned = SERIES_SUFFIX_REGEX.replace(cleaned, "").trim()
    } while (cleaned != prev && cleaned.isNotEmpty())
    return NON_ALNUM_CJK_REGEX.replace(cleaned.lowercase(), "")
}

private fun hasCjk(text: String): Boolean = text.any { ch ->
    ch in '\u4e00'..'\u9fff' || ch in '\u3040'..'\u30ff' || ch in '\uac00'..'\ud7af'
}

private fun isStrongSeriesStem(stem: String): Boolean =
    if (hasCjk(stem)) stem.length >= 3 else stem.length >= 6

private fun sharesTitleFranchise(a: LibraryWorkCard, b: LibraryWorkCard): Boolean {
    val stemsA = listOfNotNull(
        normalizeSeriesStem(a.title).takeIf { isStrongSeriesStem(it) },
        normalizeSeriesStem(a.originalTitle).takeIf { isStrongSeriesStem(it) },
    )
    val stemsB = listOfNotNull(
        normalizeSeriesStem(b.title).takeIf { isStrongSeriesStem(it) },
        normalizeSeriesStem(b.originalTitle).takeIf { isStrongSeriesStem(it) },
    )
    if (stemsA.isEmpty() || stemsB.isEmpty()) return false
    for (sa in stemsA) {
        for (sb in stemsB) {
            if (sa == sb) return true
            val shorter = if (sa.length <= sb.length) sa else sb
            val longer = if (sa.length <= sb.length) sb else sa
            if (isStrongSeriesStem(shorter) && longer.startsWith(shorter)) {
                return true
            }
        }
    }
    return false
}

/**
 * Collapses related anime / TV / movie entries belonging to the same franchise into a single
 * poster wall card (metadata-first: `series`, franchise title stem, and release-pack co-location
 * for spin-offs), keeping every member work's full detail intact in [LibraryProjection.detailsByKey].
 */
private fun collapseSeriesWorks(
    works: List<LibraryWorkCard>,
    metadataByKey: Map<String, WorkMetadata>,
    foldersById: Map<String, LibraryFileInput>,
    sections: List<LibrarySection>,
): List<LibraryWorkCard> {
    if (works.size < 2) return works

    val sectionRootIds = sections.flatMapTo(HashSet()) { sec -> sec.resolvedFolders.map { it.folderId } }
    val eligible = works.indices.filter { idx ->
        val w = works[idx]
        !w.isUnscrapedCollection && (w.category == LibraryCategory.ANIME || w.category == LibraryCategory.MOVIE_TV)
    }
    if (eligible.size < 2) return works

    val parent = IntArray(works.size) { it }
    fun find(x: Int): Int {
        var r = x
        while (parent[r] != r) r = parent[r]
        var curr = x
        while (parent[curr] != r) {
            val next = parent[curr]
            parent[curr] = r
            curr = next
        }
        return r
    }
    fun union(a: Int, b: Int) {
        val ra = find(a)
        val rb = find(b)
        if (ra != rb) parent[rb] = ra
    }

    fun sharesSectionScope(a: LibraryWorkCard, b: LibraryWorkCard): Boolean {
        if (sections.isEmpty()) return true
        if (a.sectionIds.isEmpty() && b.sectionIds.isEmpty()) return true
        return a.sectionIds.any { it in b.sectionIds }
    }

    fun releasePackFolderIdFor(work: LibraryWorkCard): String? {
        var curr = work.primaryParentId ?: return null
        val visited = HashSet<String>()
        var depth = 0
        while (curr.isNotEmpty() && curr !in sectionRootIds && visited.add(curr) && depth < 4) {
            val folder = foldersById[curr] ?: break
            if (isReleasePackFolderName(folder.name)) return curr
            curr = folder.parentId
            depth += 1
        }
        return null
    }

    // 1. Explicit metadata `series` field grouping.
    val bySeriesMeta = HashMap<String, MutableList<Int>>()
    for (idx in eligible) {
        val meta = metadataByKey[works[idx].canonicalKey]
        val seriesKey = normalizeSeriesStem(meta?.series)
        if (isStrongSeriesStem(seriesKey)) {
            bySeriesMeta.getOrPut(seriesKey) { mutableListOf() }.add(idx)
        }
    }
    for (group in bySeriesMeta.values) {
        if (group.size < 2) continue
        for (i in 1 until group.size) {
            if (sharesSectionScope(works[group[0]], works[group[i]])) {
                union(group[0], group[i])
            }
        }
    }

    // 2. Release-pack folder co-location (handles spin-offs like 房间露营△ inside [VCB-Studio] Yuru Camp).
    val byReleasePack = HashMap<String, MutableList<Int>>()
    for (idx in eligible) {
        val packId = releasePackFolderIdFor(works[idx]) ?: continue
        byReleasePack.getOrPut(packId) { mutableListOf() }.add(idx)
    }
    for (group in byReleasePack.values) {
        if (group.size in 2..16) {
            for (i in 1 until group.size) {
                if (sharesSectionScope(works[group[0]], works[group[i]])) {
                    union(group[0], group[i])
                }
            }
        }
    }

    // 3. Metadata title / originalTitle franchise stem grouping (e.g. 命运石之门 + 命运石之门23β).
    for (i in eligible.indices) {
        val idxA = eligible[i]
        val workA = works[idxA]
        for (j in i + 1 until eligible.size) {
            val idxB = eligible[j]
            if (find(idxA) == find(idxB)) continue
            val workB = works[idxB]
            if (!sharesSectionScope(workA, workB)) continue
            if (sharesTitleFranchise(workA, workB)) {
                union(idxA, idxB)
            }
        }
    }

    val groupsByRoot = LinkedHashMap<Int, MutableList<Int>>()
    for (idx in works.indices) {
        groupsByRoot.getOrPut(find(idx)) { mutableListOf() }.add(idx)
    }

    val result = ArrayList<LibraryWorkCard>(groupsByRoot.size)
    for (memberIndices in groupsByRoot.values) {
        if (memberIndices.size == 1) {
            result.add(works[memberIndices[0]])
            continue
        }
        val groupWorks = memberIndices.map { works[it] }
        val primary = groupWorks.minWith(
            compareByDescending<LibraryWorkCard> { !it.posterUrl.isNullOrBlank() }
                .thenBy { it.releaseYear ?: Int.MAX_VALUE }
                .thenByDescending { it.unitCount >= 6 }
                .thenBy { it.title.length }
                .thenBy { it.title.lowercase() },
        )
        val orderedMembers = (listOf(primary) + groupWorks
            .filter { it.canonicalKey != primary.canonicalKey }
            .sortedWith(
                compareBy<LibraryWorkCard> { it.releaseYear ?: Int.MAX_VALUE }
                    .thenBy { it.title.lowercase() },
            )).map { member ->
            LibrarySeriesMember(
                workKey = member.canonicalKey,
                title = member.title,
                releaseYear = member.releaseYear,
                unitCount = member.unitCount,
                thumbnailUrl = member.backdropUrl?.takeIf(String::isNotBlank)
                    ?: member.posterUrl?.takeIf(String::isNotBlank)
                    ?: member.collageThumbnails.firstOrNull { it.isNotBlank() },
            )
        }
        val mergedSections = groupWorks.flatMapTo(LinkedHashSet()) { it.sectionIds }
        result.add(
            primary.copy(
                unitCount = groupWorks.sumOf { it.unitCount },
                updatedAt = groupWorks.maxOf { it.updatedAt },
                sectionIds = mergedSections,
                seriesMembers = orderedMembers,
            ),
        )
    }

    return result.sortedWith(
        compareByDescending<LibraryWorkCard> { it.updatedAt }
            .thenBy { it.isUnscrapedCollection }
            .thenBy { it.title.lowercase() },
    )
}

/**
 * Rule B (Structure + Metadata) leaf-folder aggregation:
 * A non-root folder whose direct child folders (if any) are strictly work-internal folders
 * (e.g. `CD01~03`, `Disc 1`, `Season 1`, `OVA`, `SP`) is a leaf folder and acts as a single
 * collapsed unit card — EXCEPT when all works inside are unrelated scraped TMDB/Bangumi
 * movies or TV shows (already de-duplicated by [collapseSeriesWorks]), in which case it
 * remains a user category subfolder for drill-down.
 */
private fun collapseLeafFolderWorks(
    works: List<LibraryWorkCard>,
    foldersById: Map<String, LibraryFileInput>,
    sections: List<LibrarySection>,
): List<LibraryWorkCard> {
    if (sections.isEmpty() || works.size < 2 || foldersById.isEmpty()) return works

    val sectionRootIds = sections.flatMapTo(HashSet()) { sec -> sec.resolvedFolders.map { it.folderId } }
    val childFoldersByParent = HashMap<String, MutableList<LibraryFileInput>>()
    for (folder in foldersById.values) {
        if (folder.parentId.isNotEmpty()) {
            childFoldersByParent.getOrPut(folder.parentId) { mutableListOf() }.add(folder)
        }
    }

    val workIndicesUnderFolder = HashMap<String, LinkedHashSet<Int>>()
    works.forEachIndexed { idx, work ->
        var curr = work.primaryParentId ?: return@forEachIndexed
        val visited = HashSet<String>()
        while (curr.isNotEmpty() && curr !in sectionRootIds && visited.add(curr)) {
            workIndicesUnderFolder.getOrPut(curr) { LinkedHashSet() }.add(idx)
            curr = foldersById[curr]?.parentId ?: break
        }
    }

    fun isEffectiveLeafCollection(folderId: String): Boolean {
        if (folderId.isEmpty() || folderId in sectionRootIds) return false
        val folder = foldersById[folderId] ?: return false
        if (isWorkInternalFolderName(folder.name)) return false
        if ((workIndicesUnderFolder[folderId]?.size ?: 0) < 2) return false
        val children = childFoldersByParent[folderId].orEmpty()
        // A child folder is a real sub-category only if it is not work-internal AND owns >= 2 works.
        // Single-work wrapper folders (<= 1 work) and internal folders (CD01~03, Season 1) pass through.
        return children.none { child ->
            !isWorkInternalFolderName(child.name) && (workIndicesUnderFolder[child.fileId]?.size ?: 0) >= 2
        }
    }

    fun owningLeafFolderId(work: LibraryWorkCard): String? {
        var curr = work.primaryParentId ?: return null
        val visited = HashSet<String>()
        while (curr.isNotEmpty() && curr !in sectionRootIds && visited.add(curr)) {
            if (isEffectiveLeafCollection(curr)) return curr
            curr = foldersById[curr]?.parentId ?: return null
        }
        return null
    }

    val worksByLeafFolder = LinkedHashMap<String, MutableList<Int>>()
    works.forEachIndexed { idx, work ->
        val leafId = owningLeafFolderId(work) ?: return@forEachIndexed
        worksByLeafFolder.getOrPut(leafId) { mutableListOf() }.add(idx)
    }

    val collapsedIndices = HashSet<Int>()
    val replacements = HashMap<Int, LibraryWorkCard>()

    for ((leafId, indices) in worksByLeafFolder) {
        if (indices.size < 2) continue
        val leafFolder = foldersById[leafId] ?: continue
        val groupWorks = indices.map { works[it] }

        // Rule B exception: unrelated scraped movies/TV/anime in a clean category leaf folder
        // (e.g. `Dramas/悬疑电影/`) stay separate so the folder acts as a drill-down category.
        val allIndependentCatalog = !isReleasePackFolderName(leafFolder.name) && groupWorks.all {
            !it.isUnscrapedCollection && (it.category == LibraryCategory.MOVIE_TV || it.category == LibraryCategory.ANIME)
        }
        if (allIndependentCatalog) continue

        val primaryIdx = indices.minWith(
            compareBy<Int> { works[it].isUnscrapedCollection }
                .thenByDescending { !works[it].posterUrl.isNullOrBlank() || !works[it].backdropUrl.isNullOrBlank() }
                .thenBy { works[it].releaseYear ?: Int.MAX_VALUE }
                .thenBy { works[it].title.lowercase() },
        )
        val primary = works[primaryIdx]

        val orderedMembers = buildList {
            val seenKeys = HashSet<String>()
            fun appendWork(w: LibraryWorkCard) {
                if (w.seriesMembers.isNotEmpty()) {
                    for (m in w.seriesMembers) {
                        if (seenKeys.add(m.workKey)) add(m)
                    }
                } else if (seenKeys.add(w.canonicalKey)) {
                    add(
                        LibrarySeriesMember(
                            workKey = w.canonicalKey,
                            title = w.title,
                            releaseYear = w.releaseYear,
                            unitCount = w.unitCount,
                            thumbnailUrl = w.backdropUrl?.takeIf(String::isNotBlank)
                                ?: w.posterUrl?.takeIf(String::isNotBlank)
                                ?: w.collageThumbnails.firstOrNull { it.isNotBlank() },
                        ),
                    )
                }
            }
            appendWork(primary)
            groupWorks
                .filter { it.canonicalKey != primary.canonicalKey }
                .sortedWith(
                    compareBy<LibraryWorkCard> { it.isUnscrapedCollection }
                        .thenBy { it.releaseYear ?: Int.MAX_VALUE }
                        .thenBy { it.title.lowercase() },
                )
                .forEach(::appendWork)
        }

        val cleanFolderTitle = leafFolder.name.trim()
            .takeIf { it.isNotEmpty() && !isReleasePackFolderName(it) }
        val mergedCollage = groupWorks
            .flatMap { w ->
                buildList {
                    w.posterUrl?.takeIf(String::isNotBlank)?.let(::add)
                    w.backdropUrl?.takeIf(String::isNotBlank)?.let(::add)
                    addAll(w.collageThumbnails.filter(String::isNotBlank))
                }
            }
            .distinct()
            .take(MAX_COLLAGE_THUMBNAILS)

        replacements[primaryIdx] = primary.copy(
            title = cleanFolderTitle ?: primary.title,
            unitCount = groupWorks.sumOf { it.unitCount },
            videoCount = groupWorks.sumOf { it.videoCount },
            imageCount = groupWorks.sumOf { it.imageCount },
            updatedAt = groupWorks.maxOf { it.updatedAt },
            sectionIds = groupWorks.flatMapTo(LinkedHashSet()) { it.sectionIds },
            collageThumbnails = if (mergedCollage.isNotEmpty()) mergedCollage else primary.collageThumbnails,
            seriesMembers = orderedMembers,
        )
        for (idx in indices) {
            if (idx != primaryIdx) collapsedIndices.add(idx)
        }
    }

    if (collapsedIndices.isEmpty()) return works

    return works.mapIndexedNotNull { idx, work ->
        if (idx in collapsedIndices) null else replacements[idx] ?: work
    }.sortedWith(
        compareByDescending<LibraryWorkCard> { it.updatedAt }
            .thenBy { it.isUnscrapedCollection }
            .thenBy { it.title.lowercase() },
    )
}

/**
 * Extracts user-created category subfolders (up to depth 2 under each section root) while strictly
 * excluding work-internal nested folders (`Season 1`, `OVA`, `SP`, `Disc 1`, etc.) and single-work shells.
 */
private fun computeSectionSubfolders(
    sections: List<LibrarySection>,
    works: List<LibraryWorkCard>,
    foldersById: Map<String, LibraryFileInput>,
): Pair<List<LibraryWorkCard>, Map<String, List<LibrarySubfolder>>> {
    if (sections.isEmpty() || works.isEmpty()) return works to emptyMap()

    val unscrapedFolderIds = works.mapNotNullTo(HashSet()) { work ->
        if (work.canonicalKey.startsWith("folder:")) work.canonicalKey.removePrefix("folder:") else null
    }
    val categoryByWorkIndex = Array(works.size) { HashMap<String, String>() }
    val subfoldersBySection = LinkedHashMap<String, List<LibrarySubfolder>>()

    for (section in sections) {
        val rootIds = section.resolvedFolders.mapTo(HashSet()) { it.folderId }
        if (rootIds.isEmpty()) continue

        val worksUnderFolder = LinkedHashMap<String, LinkedHashSet<Int>>()
        val parentCategoryCandidate = HashMap<String, String?>()

        works.forEachIndexed { workIdx, work ->
            if (section.id !in work.sectionIds) return@forEachIndexed
            val startParent = work.primaryParentId ?: return@forEachIndexed
            val chain = ArrayList<String>()
            var curr = startParent
            val visited = HashSet<String>()
            var reachedRoot = false
            while (visited.add(curr)) {
                if (curr in rootIds) {
                    reachedRoot = true
                    break
                }
                if (curr.isEmpty()) break
                chain.add(curr)
                val folder = foldersById[curr] ?: break
                curr = folder.parentId
            }
            if (!reachedRoot || chain.isEmpty()) return@forEachIndexed
            chain.reverse()
            val maxDepth = minOf(chain.size, 2)
            for (d in 0 until maxDepth) {
                val fid = chain[d]
                if (fid in unscrapedFolderIds) break
                val fname = foldersById[fid]?.name.orEmpty()
                if (isWorkInternalFolderName(fname) || isReleasePackFolderName(fname)) break
                worksUnderFolder.getOrPut(fid) { LinkedHashSet() }.add(workIdx)
                parentCategoryCandidate.putIfAbsentCompat(fid, if (d == 0) null else chain[d - 1])
            }
        }

        val qualifyingIds = worksUnderFolder.entries
            .filter { (_, indices) -> indices.size >= 2 }
            .mapTo(LinkedHashSet()) { it.key }

        if (qualifyingIds.isEmpty()) continue

        val sectionSubfolders = qualifyingIds.mapNotNull { fid ->
            val folder = foldersById[fid] ?: return@mapNotNull null
            val workIndices = worksUnderFolder[fid].orEmpty()
            val rawParent = parentCategoryCandidate[fid]
            val effectiveParent = rawParent?.takeIf { it in qualifyingIds }
            val covers = workIndices.asSequence()
                .mapNotNull { idx ->
                    val w = works[idx]
                    w.posterUrl?.takeIf(String::isNotBlank)
                        ?: w.backdropUrl?.takeIf(String::isNotBlank)
                        ?: w.collageThumbnails.firstOrNull { it.isNotBlank() }
                }
                .distinct()
                .take(4)
                .toList()
            LibrarySubfolder(
                folderId = fid,
                name = folder.name,
                sectionId = section.id,
                parentFolderId = effectiveParent,
                workCount = workIndices.size,
                coverThumbnails = covers,
            )
        }.sortedBy { it.name.lowercase() }

        if (sectionSubfolders.isNotEmpty()) {
            subfoldersBySection[section.id] = sectionSubfolders
            val depthMap = sectionSubfolders.associate { sf ->
                sf.folderId to if (sf.parentFolderId == null) 1 else 2
            }
            for ((fid, workIndices) in worksUnderFolder) {
                if (fid !in qualifyingIds) continue
                val d = depthMap[fid] ?: 1
                for (workIdx in workIndices) {
                    val prev = categoryByWorkIndex[workIdx][section.id]
                    val prevDepth = prev?.let { depthMap[it] } ?: 0
                    if (d >= prevDepth) {
                        categoryByWorkIndex[workIdx][section.id] = fid
                    }
                }
            }
        }
    }

    val updatedWorks = works.mapIndexed { idx, work ->
        val map = categoryByWorkIndex[idx]
        if (map.isEmpty()) work else work.copy(categoryFolderIdBySection = map)
    }
    return updatedWorks to subfoldersBySection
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
