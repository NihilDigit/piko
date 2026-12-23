package dev.piko.ui.screens.library

import androidx.compose.runtime.Immutable
import dev.piko.shared.i18n.tr

/**
 * 媒体资料库分区筛选类别。
 */
enum class LibraryCategory(private val labelText: () -> String) {
    ALL({ tr("全部", "All", "すべて", "전체", "全部") }),
    MOVIE_TV({ tr("影视", "Movies & TV", "映画とドラマ", "영화 및 TV", "影視") }),
    ANIME({ tr("动漫", "Anime", "アニメ", "애니메이션", "動漫") }),
    CODED({ tr("编号作品", "Catalog Works", "品番作品", "품번 작품", "編號作品") }),
    COLLECTION({ tr("合集", "Collections", "コレクション", "컬렉션", "合集") }),
    ;

    val label: String get() = labelText()
}

/**
 * 文件与作品的绑定角色，与领域层 BindingRole 一一对应。
 */
enum class LibraryVersionRole(private val labelText: () -> String) {
    MAIN({ tr("正片", "Main", "本編", "본편", "正片") }),
    EXTRA({ tr("特典", "Extra", "特典", "특전", "特典") }),
    TRAILER({ tr("预告", "Trailer", "予告編", "예고편", "預告") }),
    SAMPLE({ tr("样片", "Sample", "サンプル", "샘플", "樣片") }),
    SUBTITLE({ tr("字幕", "Subtitle", "字幕", "자막", "字幕") }),
    ;

    val label: String get() = labelText()
}

/**
 * 绑定来源：自动解析或用户手动指定。
 */
enum class LibraryBindingOrigin {
    AUTO,
    MANUAL,
}

/**
 * 海报墙单张作品卡片的只读视图投影。
 */
@Immutable
data class LibraryWorkCardItem(
    val workKey: String,
    val title: String,
    val originalTitle: String? = null,
    val category: LibraryCategory,
    val year: String? = null,
    val studio: String? = null,
    val posterUrl: Any? = null,
    val backdropUrl: Any? = null,
    val collageThumbnails: List<Any> = emptyList(),
    val isUnscrapedCollection: Boolean = false,
    val videoCount: Int = 0,
    val imageCount: Int = 0,
    val episodeCount: Int = 0,
    val versionCount: Int = 1,
    val watchProgress: Float = 0f,
    val primaryFileId: String? = null,
    val stableId: String? = null,
)

/**
 * 作品详情页的多版本条目投影（严格只读，不提供删除或清理动作）。
 */
@Immutable
data class LibraryWorkVersionItem(
    val versionId: String,
    val fileId: String,
    val fileName: String,
    val gcid: String? = null,
    val unitKey: String? = null,
    val partIndex: Int? = null,
    val role: LibraryVersionRole = LibraryVersionRole.MAIN,
    val versionAttrs: List<String> = emptyList(),
    val sizeLabel: String? = null,
    val origin: LibraryBindingOrigin = LibraryBindingOrigin.AUTO,
    val watchProgress: Float = 0f,
    val isRecommended: Boolean = false,
)

/**
 * 剧集、分季或分盘（CD1/CD2）单元投影。
 */
@Immutable
data class LibraryWorkUnitItem(
    val unitKey: String,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val partIndex: Int? = null,
    val title: String,
    val durationLabel: String? = null,
    val thumbnailUrl: Any? = null,
    val watchProgress: Float = 0f,
    val versions: List<LibraryWorkVersionItem> = emptyList(),
)

/**
 * 作品详情页的只读视图投影。
 */
@Immutable
data class LibraryWorkDetail(
    val workKey: String,
    val title: String,
    val originalTitle: String? = null,
    val overview: String? = null,
    val category: LibraryCategory,
    val releaseYear: String? = null,
    val releaseDate: String? = null,
    val studio: String? = null,
    val series: String? = null,
    val posterUrl: Any? = null,
    val backdropUrl: Any? = null,
    val collageThumbnails: List<Any> = emptyList(),
    val isUnscrapedCollection: Boolean = false,
    val videoCount: Int = 0,
    val imageCount: Int = 0,
    val actors: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val units: List<LibraryWorkUnitItem> = emptyList(),
    val versions: List<LibraryWorkVersionItem> = emptyList(),
    val resumeUnitKey: String? = null,
    val resumeVersionId: String? = null,
    val watchProgress: Float = 0f,
    val locateFileId: String? = null,
)

/**
 * 主播放按钮解析结果。
 */
@Immutable
data class PrimaryPlayTarget(
    val label: String,
    val isResume: Boolean,
    val unitKey: String?,
    val version: LibraryWorkVersionItem?,
)

/**
 * 按分区与搜索关键词筛选海报墙作品列表。
 */
fun filterLibraryWorks(
    works: List<LibraryWorkCardItem>,
    category: LibraryCategory,
    query: String,
): List<LibraryWorkCardItem> {
    val trimmed = query.trim()
    return works.filter { item ->
        val categoryMatches = category == LibraryCategory.ALL || item.category == category
        if (!categoryMatches) return@filter false
        if (trimmed.isEmpty()) return@filter true
        item.title.contains(trimmed, ignoreCase = true) ||
            (item.originalTitle?.contains(trimmed, ignoreCase = true) == true) ||
            (item.studio?.contains(trimmed, ignoreCase = true) == true) ||
            (item.year?.contains(trimmed, ignoreCase = true) == true)
    }
}

/**
 * 提取作品下所有有序季号；无分季信息时返回空列表。
 */
fun resolveWorkSeasons(units: List<LibraryWorkUnitItem>): List<Int> =
    units.mapNotNull { it.seasonNumber }.distinct().sorted()

/**
 * 返回指定季号下的单元列表；季号为空时返回全部单元。
 */
fun resolveUnitsForSeason(
    units: List<LibraryWorkUnitItem>,
    seasonNumber: Int?,
): List<LibraryWorkUnitItem> =
    if (seasonNumber == null) units else units.filter { it.seasonNumber == seasonNumber }

/**
 * 解析当前选中单元（或整部作品）的可用播放版本列表（严格只读）。
 */
fun resolveVersionsForSelection(
    detail: LibraryWorkDetail,
    selectedUnitKey: String?,
): List<LibraryWorkVersionItem> {
    if (selectedUnitKey != null) {
        val unit = detail.units.firstOrNull { it.unitKey == selectedUnitKey }
        if (unit != null && unit.versions.isNotEmpty()) {
            return unit.versions
        }
        val filtered = detail.versions.filter { it.unitKey == selectedUnitKey }
        if (filtered.isNotEmpty()) {
            return filtered
        }
    }
    if (detail.versions.isNotEmpty()) return detail.versions
    return detail.units.firstOrNull()?.versions.orEmpty()
}

/**
 * 计算主播放按钮的文案与目标版本：存在未播完进度时显示「继续观看」，否则显示「立即播放」。
 */
fun resolvePrimaryPlayTarget(
    detail: LibraryWorkDetail,
    selectedUnitKey: String?,
    selectedVersionId: String?,
): PrimaryPlayTarget {
    val effectiveUnitKey = selectedUnitKey
        ?: detail.resumeUnitKey
        ?: detail.units.firstOrNull()?.unitKey
    val versions = resolveVersionsForSelection(detail, effectiveUnitKey)
    val selectedVersion = versions.firstOrNull { it.versionId == selectedVersionId }
        ?: versions.firstOrNull { it.versionId == detail.resumeVersionId }
        ?: versions.firstOrNull { it.isRecommended }
        ?: versions.firstOrNull()
    val unitProgress = detail.units.firstOrNull { it.unitKey == effectiveUnitKey }?.watchProgress ?: 0f
    val versionProgress = selectedVersion?.watchProgress ?: 0f
    val isResume = versionProgress > 0.01f ||
        unitProgress > 0.01f ||
        detail.watchProgress > 0.01f ||
        detail.resumeUnitKey != null
    val label = if (isResume) {
        tr("继续观看", "Continue watching", "続きを再生", "이어서 시청", "繼續觀看")
    } else {
        tr("立即播放", "Play now", "今すぐ再生", "지금 재생", "立即播放")
    }
    return PrimaryPlayTarget(
        label = label,
        isResume = isResume,
        unitKey = effectiveUnitKey,
        version = selectedVersion,
    )
}

/**
 * 仅已刮削且存在多个独立版本的作品展示版本数徽章；未刮削合集卡片永不展示。
 */
fun shouldShowVersionBadge(item: LibraryWorkCardItem): Boolean =
    !item.isUnscrapedCollection && item.versionCount > 1

/**
 * 未刮削合集的视频与图片数量片段，供 MetaRow 纯间距排版（禁用中点）。
 */
fun formatCollectionMediaParts(videoCount: Int, imageCount: Int): List<String> = buildList {
    if (videoCount > 0) {
        add(tr("${videoCount} 个视频", "$videoCount videos", "${videoCount} 本の動画", "동영상 ${videoCount}개", "${videoCount} 個影片"))
    }
    if (imageCount > 0) {
        add(tr("${imageCount} 张图片", "$imageCount photos", "${imageCount} 枚の画像", "사진 ${imageCount}장", "${imageCount} 張圖片"))
    }
}

/**
 * 海报墙卡片副标题元数据片段，供 MetaRow 纯间距排版（禁用中点）。
 */
fun formatWorkCardMetaParts(item: LibraryWorkCardItem): List<String> = buildList {
    if (item.isUnscrapedCollection) {
        addAll(formatCollectionMediaParts(item.videoCount, item.imageCount))
        if (isEmpty()) {
            add(LibraryCategory.COLLECTION.label)
        }
        return@buildList
    }
    item.year?.takeIf { it.isNotBlank() }?.let { add(it) }
    if (item.episodeCount > 1) {
        add(tr("共 ${item.episodeCount} 集", "${item.episodeCount} episodes", "全 ${item.episodeCount} 話", "총 ${item.episodeCount}화", "共 ${item.episodeCount} 集"))
    } else {
        item.studio?.takeIf { it.isNotBlank() }?.let { add(it) }
    }
    if (isEmpty()) {
        add(item.category.label)
    }
}

/**
 * 生成分集或分盘的简洁编号标签。
 */
fun formatUnitBadge(unit: LibraryWorkUnitItem): String = when {
    unit.episodeNumber != null -> tr(
        "第 ${unit.episodeNumber} 集",
        "Ep ${unit.episodeNumber}",
        "第 ${unit.episodeNumber} 話",
        "${unit.episodeNumber}화",
        "第 ${unit.episodeNumber} 集",
    )
    unit.partIndex != null -> "CD${unit.partIndex}"
    else -> unit.title
}

/**
 * 解析分集卡片的副标题文本：若标题为空或与编号标签重复（忽略大小写），返回 null 以避免重复显示。
 */
fun resolveUnitDisplayTitle(
    unit: LibraryWorkUnitItem,
    badge: String = formatUnitBadge(unit),
): String? {
    val trimmedTitle = unit.title.trim()
    val trimmedBadge = badge.trim()
    if (trimmedTitle.isEmpty()) return null
    if (trimmedTitle.equals(trimmedBadge, ignoreCase = true)) return null
    return trimmedTitle
}

/**
 * 构建详情页 Hero 区域的元数据标签芯片列表，按忽略大小写规则去重，避免年份与标签重复显示。
 */
fun buildDetailMetadataChipLabels(detail: LibraryWorkDetail): List<String> {
    val seen = HashSet<String>()
    val out = ArrayList<String>()
    fun addUnique(raw: String?) {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (seen.add(trimmed.lowercase())) {
            out.add(trimmed)
        }
    }
    addUnique(detail.releaseYear)
    addUnique(detail.studio)
    addUnique(detail.series)
    if (detail.isUnscrapedCollection) {
        formatCollectionMediaParts(detail.videoCount, detail.imageCount).forEach(::addUnique)
    }
    var addedTags = 0
    for (tag in detail.tags) {
        if (addedTags >= 6) break
        val trimmed = tag.trim()
        if (trimmed.isNotEmpty() && seen.add(trimmed.lowercase())) {
            out.add(trimmed)
            addedTags++
        }
    }
    return out
}

/**
 * 生成季号标签。
 */
fun formatSeasonLabel(seasonNumber: Int): String = tr(
    "第 $seasonNumber 季",
    "Season $seasonNumber",
    "シーズン $seasonNumber",
    "시즌 $seasonNumber",
    "第 $seasonNumber 季",
)
