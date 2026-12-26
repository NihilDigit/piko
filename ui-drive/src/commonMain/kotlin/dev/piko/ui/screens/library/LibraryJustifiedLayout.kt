package dev.piko.ui.screens.library

import androidx.compose.runtime.Immutable

internal const val UNIFORM_PORTRAIT_ASPECT_RATIO: Float = 2f / 3f
internal const val UNIFORM_LANDSCAPE_ASPECT_RATIO: Float = 3f / 2f

/**
 * 整齐等宽网格的一行：所有卡片宽度严格一致、列线完全对齐、封面严格等高。
 */
@Immutable
internal data class UniformGridRow<T>(
    val items: List<T>,
    val columnWidthDp: Float,
    val artworkHeightDp: Float,
    val totalColumns: Int,
)

/**
 * 两档固定卡片形态判定：
 * - `true`：TMDB、Bangumi、TVMaze、NFO 与实体 DVD 单体 -> 2:3 竖版海报卡
 * - `false`：其余所有作品（无码数字厂牌、FC2、素人、未刮削合集） -> 3:2 横版卡
 */
internal fun LibraryWorkCardItem.isPortraitPosterCard(): Boolean {
    val spec = resolveArtworkSpec()
    return !isUnscrapedCollection && !spec.isLandscape && !spec.adaptToDecodedAspectRatio
}

/**
 * 将同形态作品排布为严格等宽对齐的网格行：
 * 零空洞、竖线完全对齐、列宽克制（桌面竖版约 168dp 6~7 列，横版约 240dp 4~5 列，视觉面积均衡）。
 */
internal fun <T> packUniformGridRows(
    items: List<T>,
    availableWidthDp: Float,
    minColumnWidthDp: Float,
    spacingDp: Float,
    aspectRatio: Float,
    minColumns: Int = 1,
): List<UniformGridRow<T>> {
    if (items.isEmpty() || availableWidthDp <= 1f || minColumnWidthDp <= 1f || aspectRatio <= 0f) {
        return emptyList()
    }
    val computedCols = ((availableWidthDp + spacingDp) / (minColumnWidthDp + spacingDp)).toInt()
    val columns = computedCols.coerceAtLeast(minColumns)
    val colWidth = ((availableWidthDp - spacingDp * (columns - 1)) / columns).coerceAtLeast(1f)
    val artworkHeight = (colWidth / aspectRatio).coerceAtLeast(48f)

    return items.chunked(columns).map { rowItems ->
        UniformGridRow(
            items = rowItems,
            columnWidthDp = colWidth,
            artworkHeightDp = artworkHeight,
            totalColumns = columns,
        )
    }
}
