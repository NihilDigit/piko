package dev.piko.ui.screens.instant

import dev.piko.data.repository.FileCategory
import dev.piko.data.repository.NaturalOrder
import dev.piko.data.repository.fileCategory
import dev.piko.data.repository.isPlayableVideo
import dev.piko.shared.i18n.tr
import dev.piko.shared.naming.ImportExclusionReason
import dev.piko.shared.presentation.ImportSourceNode
import dev.piko.shared.presentation.visibleImportSources
import io.github.nihildigit.pikpak.imageThumbnailUrlOf
import io.github.nihildigit.pikpak.videoThumbnailUrlOf

/** 导入主工作区的文件管理视图模式。 */
enum class ImportViewMode {
    /** 平铺列表（默认）：按大小降序等排序，让大体积主体文件自然上浮。 */
    FLAT,

    /** 原始目录树：适合浏览结构清晰的合集。 */
    TREE,
}

/** 平铺列表的排序方式。 */
enum class ImportSortMode {
    /** 按体积降序（默认）。 */
    SIZE_DESC,

    /** 按名称自然顺序。 */
    NAME,

    /** 按文件类别分组，组内按体积降序。 */
    TYPE,
}

/** 正向类别筛选标签（严格对应视频、图片、压缩包、字幕、其他）。 */
enum class ImportFileCategory {
    VIDEO,
    IMAGE,
    ARCHIVE,
    SUBTITLE,
    OTHER,
}

val ImportFileCategory.label: String
    get() = when (this) {
        ImportFileCategory.VIDEO -> tr("视频", "Video", "動画", "동영상", "影片")
        ImportFileCategory.IMAGE -> tr("图片", "Image", "画像", "이미지", "圖片")
        ImportFileCategory.ARCHIVE -> tr("压缩包", "Archive", "圧縮ファイル", "압축 파일", "壓縮檔")
        ImportFileCategory.SUBTITLE -> tr("字幕", "Subtitles", "字幕", "자막", "字幕")
        ImportFileCategory.OTHER -> tr("其他", "Other", "その他", "기타", "其他")
    }

fun String.importFileCategory(): ImportFileCategory = when (fileCategory()) {
    FileCategory.VIDEO -> ImportFileCategory.VIDEO
    FileCategory.IMAGE -> ImportFileCategory.IMAGE
    FileCategory.ARCHIVE -> ImportFileCategory.ARCHIVE
    FileCategory.SUBTITLE -> ImportFileCategory.SUBTITLE
    FileCategory.AUDIO, FileCategory.DOCUMENT -> ImportFileCategory.OTHER
}

val ImportSortMode.label: String
    get() = when (this) {
        ImportSortMode.SIZE_DESC -> tr("按大小降序", "Size (largest first)", "サイズ降順", "크기 내림차순", "依大小降冪")
        ImportSortMode.NAME -> tr("按名称", "Name", "名前順", "이름순", "依名稱")
        ImportSortMode.TYPE -> tr("按类型", "Type", "種類順", "유형순", "依類型")
    }

val ImportExclusionReason.label: String
    get() = when (this) {
        ImportExclusionReason.AD_KEYWORD -> tr("推广关键词", "Ad keyword", "広告キーワード", "광고 키워드", "推廣關鍵字")
        ImportExclusionReason.JUNK_EXTENSION -> tr("不推荐文件类型", "Unwanted file type", "不要なファイル形式", "권장하지 않는 파일 형식", "不建議檔案類型")
    }

internal data class ImportFlatEntry(
    val sourceKey: String,
    val index: Int,
    val name: String,
    val relativeDir: String,
    val path: String,
    val size: Long,
    val gcid: String?,
    val thumbnailUrl: String?,
    val isInstantReady: Boolean,
    val category: ImportFileCategory,
    val exclusionReason: ImportExclusionReason?,
)

internal fun resolvedThumbnailUrl(name: String, gcid: String?, explicitThumbnail: String?): String? {
    val explicit = explicitThumbnail?.takeIf { it.isNotBlank() }
    if (explicit != null) return explicit
    val hash = gcid?.takeIf { it.isNotBlank() } ?: return null
    return when {
        name.isPlayableVideo() -> videoThumbnailUrlOf(hash)
        name.fileCategory() == FileCategory.IMAGE -> imageThumbnailUrlOf(hash)
        else -> null
    }
}

/** 动态统计当前文件集合中实际存在的正向类别及数量，按固定展示顺序返回。 */
internal fun presentImportCategories(entries: List<ImportFlatEntry>): List<Pair<ImportFileCategory, Int>> {
    if (entries.isEmpty()) return emptyList()
    val counts = IntArray(ImportFileCategory.entries.size)
    entries.forEach { counts[it.category.ordinal]++ }
    return ImportFileCategory.entries.mapNotNull { category ->
        val count = counts[category.ordinal]
        if (count > 0) category to count else null
    }
}

/** 按正向类别筛选、关键词搜索与排序方式产出平铺列表。 */
internal fun filterAndSortImportEntries(
    entries: List<ImportFlatEntry>,
    activeCategories: Set<ImportFileCategory>,
    query: String,
    sort: ImportSortMode,
): List<ImportFlatEntry> {
    val trimmed = query.trim()
    val filtered = entries.filter { entry ->
        (activeCategories.isEmpty() || entry.category in activeCategories) &&
            (trimmed.isEmpty() || entry.name.contains(trimmed, ignoreCase = true) || entry.path.contains(trimmed, ignoreCase = true))
    }
    return when (sort) {
        ImportSortMode.SIZE_DESC -> filtered.sortedWith(
            compareByDescending<ImportFlatEntry> { it.size }
                .thenComparator { a, b -> NaturalOrder.compare(a.name, b.name) },
        )
        ImportSortMode.NAME -> filtered.sortedWith(
            Comparator<ImportFlatEntry> { a, b -> NaturalOrder.compare(a.name, b.name) }
                .thenComparator { a, b -> NaturalOrder.compare(a.path, b.path) },
        )
        ImportSortMode.TYPE -> filtered.sortedWith(
            compareBy<ImportFlatEntry> { it.category.ordinal }
                .thenByDescending { it.size }
                .thenComparator { a, b -> NaturalOrder.compare(a.name, b.name) },
        )
    }
}

/**
 * 过滤原始目录树：
 * - 无类别筛选且无搜索词时，严格遵循文件夹展开/收起状态；
 * - 有类别筛选或搜索词时，保留所有命中文件及其祖先文件夹以便查看上下文。
 */
internal fun filterImportTreeSources(
    nodes: List<ImportSourceNode>,
    expanded: Set<String>,
    query: String,
    activeCategories: Set<ImportFileCategory>,
    categoryByFile: Map<Pair<String, Int>, ImportFileCategory>,
): List<ImportSourceNode> {
    if (activeCategories.isEmpty()) {
        return visibleImportSources(nodes, expanded, query)
    }
    val trimmed = query.trim()
    val matchedBySource = HashMap<String, MutableSet<Int>>()
    for (entry in nodes) {
        val fileIndex = entry.node.fileIndex ?: continue
        val cat = categoryByFile[entry.sourceKey to fileIndex] ?: continue
        if (cat !in activeCategories) continue
        if (trimmed.isNotEmpty() && !entry.node.name.contains(trimmed, ignoreCase = true)) continue
        matchedBySource.getOrPut(entry.sourceKey) { HashSet() } += fileIndex
    }
    return nodes.filter { entry ->
        val matched = matchedBySource[entry.sourceKey] ?: return@filter false
        entry.node.indices.any { it in matched }
    }
}
