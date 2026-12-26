package dev.piko.shared.library

import kotlinx.serialization.Serializable

/** Media work classification across movies, episodic shows, anime, coded works, and unscraped folders. */
@Serializable
enum class WorkKind {
    MOVIE,
    TV,
    ANIME,
    AV,
    COLLECTION,
    OTHER,
}

/** High-level filter categories exposed to the Library poster wall. */
@Serializable
enum class LibraryCategory {
    ALL,
    MOVIE_TV,
    ANIME,
    CODED,
    COLLECTION,
}

/** Content routing mode for a user-configured Media Library folder section. */
@Serializable
enum class LibrarySectionKind {
    AUTO,
    MOVIE_TV,
    ANIME,
    CODED,
    COLLECTION,
}

/** A single Drive folder entry belonging to a [LibrarySection]. */
@Serializable
data class LibrarySectionFolder(
    val folderId: String,
    val folderName: String,
)

/** User-configured Media Library section aggregating one or more Drive folder subtrees. */
@Serializable
data class LibrarySection(
    val id: String,
    val name: String = "",
    val folders: List<LibrarySectionFolder> = emptyList(),
    val kind: LibrarySectionKind = LibrarySectionKind.AUTO,
    val iconKey: String? = null,
    val accentTone: String? = null,
    val folderId: String = "",
    val folderName: String = "",
) {
    /**
     * Effective folders in this section: returns deduplicated [folders] when non-empty,
     * otherwise wraps legacy [folderId]/[folderName] if non-blank.
     */
    val resolvedFolders: List<LibrarySectionFolder>
        get() {
            if (folders.isNotEmpty()) {
                val seen = HashSet<String>(folders.size)
                return buildList(folders.size) {
                    for (entry in folders) {
                        val cleanId = entry.folderId.trim()
                        if (seen.add(cleanId)) {
                            add(
                                LibrarySectionFolder(
                                    folderId = cleanId,
                                    folderName = entry.folderName.trim().ifEmpty { cleanId },
                                ),
                            )
                        }
                    }
                }
            }
            val legacyId = folderId.trim()
            val legacyName = folderName.trim()
            return if (legacyId.isNotEmpty() || legacyName.isNotEmpty()) {
                listOf(LibrarySectionFolder(folderId = legacyId, folderName = legacyName.ifEmpty { legacyId }))
            } else {
                emptyList()
            }
        }

    /** Human-readable section title: [name] if non-blank, else first resolved folder's name, else [id]. */
    val displayName: String
        get() = name.trim()
            .ifEmpty { resolvedFolders.firstOrNull()?.folderName?.trim().orEmpty() }
            .ifEmpty { id }

    /**
     * Migrates legacy single-folder fields into [folders] + [name], deduplicates folder IDs,
     * and clears legacy duplicate fields.
     */
    fun normalized(): LibrarySection {
        val resolved = resolvedFolders
        val resolvedName = name.trim()
            .ifEmpty { resolved.firstOrNull()?.folderName?.trim().orEmpty() }
            .ifEmpty { folderName.trim() }
        return LibrarySection(
            id = id.trim(),
            name = resolvedName,
            folders = resolved,
            kind = kind,
            iconKey = iconKey?.trim()?.takeIf { it.isNotEmpty() },
            accentTone = accentTone?.trim()?.takeIf { it.isNotEmpty() },
            folderId = "",
            folderName = "",
        )
    }
}

/** Diagnostic summary emitted at the end of a [LibraryCoordinator.scanAndScrape] pass. */
@Serializable
data class LibraryScanSummary(
    val scannedWorks: Int = 0,
    val matchedWorks: Int = 0,
    val failedWorks: Int = 0,
    val skippedNoProvider: Int = 0,
    val lastError: String? = null,
)

/** Maps a [WorkKind] to its primary [LibraryCategory] filter bucket. */
fun WorkKind.toLibraryCategory(): LibraryCategory = when (this) {
    WorkKind.MOVIE, WorkKind.TV -> LibraryCategory.MOVIE_TV
    WorkKind.ANIME -> LibraryCategory.ANIME
    WorkKind.AV -> LibraryCategory.CODED
    WorkKind.COLLECTION -> LibraryCategory.COLLECTION
    WorkKind.OTHER -> LibraryCategory.ALL
}

/** Role of a file bound to a media work. */
@Serializable
enum class BindingRole {
    MAIN,
    EXTRA,
    TRAILER,
    SAMPLE,
    SUBTITLE,
}

/** Provenance of a [WorkBinding]: automatic extraction or explicit user override. */
@Serializable
enum class BindingSource {
    AUTO,
    MANUAL,
}

/**
 * Layer 1: Canonical media work metadata independent of individual drive file paths.
 *
 * [canonicalKey] follows provider-prefixed conventions such as `tmdb:movie:550`, `tmdb:tv:1399`,
 * `bgm:12345`, `av:SSIS-123`, `nfo:<id>`, or `folder:<folderId>` for on-the-fly unscraped collections.
 */
@Serializable
data class WorkMetadata(
    val canonicalKey: String,
    val title: String,
    val originalTitle: String? = null,
    val overview: String? = null,
    val releaseDate: String? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val actors: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val studio: String? = null,
    val series: String? = null,
    val kind: WorkKind = WorkKind.OTHER,
    val providerId: String,
    val updatedAt: Long = 0L,
) {
    /** Leading 4-digit release year parsed from [releaseDate], or null if unavailable. */
    val releaseYear: Int?
        get() {
            val raw = releaseDate?.trim() ?: return null
            if (raw.length < 4) return null
            val prefix = raw.substring(0, 4)
            return if (prefix.all { it in '0'..'9' }) prefix.toIntOrNull() else null
        }
}

/**
 * Layer 2: Episodic unit belonging to a [WorkMetadata] (e.g., TV season/episode or anime episode).
 */
@Serializable
data class WorkUnit(
    val unitKey: String,
    val workKey: String,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val title: String? = null,
    val overview: String? = null,
    val airDate: String? = null,
    val stillUrl: String? = null,
) : Comparable<WorkUnit> {
    override fun compareTo(other: WorkUnit): Int = compareValuesBy(
        this,
        other,
        { it.seasonNumber ?: Int.MAX_VALUE },
        { it.episodeNumber ?: Int.MAX_VALUE },
        { it.unitKey },
    )

    companion object {
        /** Builds a stable normalized unit key such as `S01E02` or `E05`. */
        fun canonicalUnitKey(seasonNumber: Int?, episodeNumber: Int?): String = buildString {
            if (seasonNumber != null) {
                append('S')
                append(seasonNumber.toString().padStart(2, '0'))
            }
            if (episodeNumber != null) {
                append('E')
                append(episodeNumber.toString().padStart(2, '0'))
            }
            if (isEmpty()) append("UNIT")
        }
    }
}

/**
 * Layer 3: M:N binding connecting a content hash ([gcid]) or fallback drive file ID ([fallbackFileId])
 * to a canonical [workKey] and optional [unitKey] / split [partIndex] (e.g. CD1=1, CD2=2).
 */
@Serializable
data class WorkBinding(
    val gcid: String? = null,
    val fallbackFileId: String? = null,
    val workKey: String,
    val unitKey: String? = null,
    val partIndex: Int? = null,
    val role: BindingRole = BindingRole.MAIN,
    val versionAttrs: Set<String> = emptySet(),
    val source: BindingSource = BindingSource.AUTO,
    val confidence: Float = 1.0f,
    val extractorVersion: Int = 1,
) {
    /** Normalized content identity preferring [gcid] when present, falling back to [fallbackFileId]. */
    val normalizedGcid: String?
        get() = gcid?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()

    val normalizedFallbackFileId: String?
        get() = fallbackFileId?.trim()?.takeIf { it.isNotEmpty() }

    /** Stable identity string for matching bindings to files. */
    val fileIdentityKey: String?
        get() = normalizedGcid?.let { "gcid:$it" } ?: normalizedFallbackFileId?.let { "file:$it" }

    val hasFileIdentity: Boolean
        get() = normalizedGcid != null || normalizedFallbackFileId != null
}

/**
 * Cross-provider alias mapping a secondary key (e.g. `bgm:12345`) onto a unified [canonicalKey]
 * (e.g. `tmdb:tv:67890`).
 */
@Serializable
data class WorkKeyAlias(
    val aliasKey: String,
    val canonicalKey: String,
    val providerId: String? = null,
    val createdAt: Long = 0L,
)
