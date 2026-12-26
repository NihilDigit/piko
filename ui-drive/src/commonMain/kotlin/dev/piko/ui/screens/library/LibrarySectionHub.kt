package dev.piko.ui.screens.library

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items as lazyItems
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Animation
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CollectionsBookmark
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderCopy
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.LiveTv
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.SearchOff
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Tag
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.ListItemDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.shared.library.LibrarySection
import dev.piko.shared.library.LibrarySectionKind
import dev.piko.ui.adaptive.isDesktopLayout
import dev.piko.ui.components.BarItem
import dev.piko.ui.components.CompactProgressIndicator
import dev.piko.ui.components.IslandHeaderSpace
import dev.piko.ui.components.IslandPage
import dev.piko.ui.components.IslandTitle
import dev.piko.ui.components.MetaRow
import dev.piko.ui.components.PikoEmptyState
import dev.piko.ui.components.PikoScaffold
import dev.piko.ui.components.PikoSheet
import dev.piko.ui.components.PikoTopBar
import dev.piko.ui.components.PinnedPriority
import dev.piko.ui.components.TooltipIconButton
import dev.piko.ui.components.onPointerHover
import dev.piko.ui.platform.captionExclusion
import dev.piko.ui.theme.LocalAppearance
import dev.piko.ui.theme.LocalFramed
import dev.piko.ui.theme.LocalPikoMotion
import dev.piko.ui.theme.LocalWindowVisible
import dev.piko.ui.theme.isEInk
import dev.piko.ui.theme.islandBorderColor
import dev.piko.ui.theme.islandHeader
import dev.piko.ui.theme.islandSurface
import dev.piko.ui.theme.tabular
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 元数据来源就绪概览，供媒体库大厅左侧状态与 Onboarding 面板展示。
 */
@Immutable
data class LibraryProviderStatus(
    val tmdbConfigured: Boolean = false,
    val metaTubeConfigured: Boolean = false,
    val bangumiAvailable: Boolean = true,
    val nfoEnabled: Boolean = true,
)

/**
 * 可选内置分区图标项；`key == null` 表示使用自动生成的 M3 Expressive 几何拼贴画布。
 */
@Immutable
internal data class SectionVisualOption(
    val key: String?,
    val label: () -> String,
    val icon: ImageVector,
)

internal val SectionVisualOptions: List<SectionVisualOption> = listOf(
    SectionVisualOption(null, { tr("几何拼贴", "Geometric", "ジオメトリ", "기하학", "幾何拼貼") }, Icons.Outlined.AutoAwesome),
    SectionVisualOption("movie", { tr("电影", "Movie", "映画", "영화", "電影") }, Icons.Outlined.Movie),
    SectionVisualOption("tv", { tr("剧集", "TV", "ドラマ", "드라마", "劇集") }, Icons.Outlined.LiveTv),
    SectionVisualOption("anime", { tr("动漫", "Anime", "アニメ", "애니", "動漫") }, Icons.Outlined.Animation),
    SectionVisualOption("catalog", { tr("编号", "Catalog", "品番", "품번", "編號") }, Icons.Outlined.Tag),
    SectionVisualOption("collection", { tr("合集", "Collection", "コレクション", "컬렉션", "合集") }, Icons.Outlined.CollectionsBookmark),
    SectionVisualOption("star", { tr("精选", "Starred", "お気に入り", "즐겨찾기", "精選") }, Icons.Outlined.StarOutline),
    SectionVisualOption("music", { tr("音乐", "Music", "音楽", "음악", "音樂") }, Icons.Outlined.MusicNote),
    SectionVisualOption("book", { tr("纪录", "Docs", "ドキュメンタリー", "다큐", "紀錄") }, Icons.AutoMirrored.Outlined.MenuBook),
    SectionVisualOption("rocket", { tr("科幻", "Sci-Fi", "SF", "SF", "科幻") }, Icons.Outlined.RocketLaunch),
    SectionVisualOption("folder", { tr("目录", "Folder", "フォルダー", "폴더", "目錄") }, Icons.Outlined.Folder),
)

internal fun sectionBuiltInIconOrNull(iconKey: String?): ImageVector? {
    val clean = iconKey?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return SectionVisualOptions.firstOrNull { it.key == clean }?.icon
}

/**
 * 可选 Expressive 分区色系（源自 EvenBetterReads HCT 四色色板）；`key == null` 表示按分区种子自动分配不重复色板。
 */
@Immutable
internal data class SectionToneOption(
    val key: String?,
    val label: () -> String,
    val swatchLight: Color? = null,
)

internal val SectionToneOptions: List<SectionToneOption> = listOf(
    SectionToneOption(null, { tr("自动", "Auto", "自動", "자동", "自動") }),
    SectionToneOption("terracotta", { tr("赤陶", "Terracotta", "テラコッタ", "테라코타", "赤陶") }, Color(0xFF9A3F26)),
    SectionToneOption("ocean", { tr("海蓝", "Ocean", "オーシャン", "오션", "海藍") }, Color(0xFF244E84)),
    SectionToneOption("sage", { tr("青苔", "Sage", "セージ", "세이지", "青苔") }, Color(0xFF3D5B27)),
    SectionToneOption("iris", { tr("鸢尾", "Iris", "アイリス", "아이리스", "鳶尾") }, Color(0xFF593D7C)),
    SectionToneOption("rose", { tr("绛梅", "Rose", "ローズ", "로즈", "絳梅") }, Color(0xFF86293C)),
    SectionToneOption("teal", { tr("湖青", "Teal", "ティール", "틸", "湖青") }, Color(0xFF175A62)),
    SectionToneOption("amber", { tr("暖珀", "Amber", "アンバー", "앰버", "暖珀") }, Color(0xFF7B4E14)),
    SectionToneOption("emerald", { tr("翠影", "Emerald", "エメラルド", "에메랄드", "翠影") }, Color(0xFF255B3F)),
)

@Immutable
internal data class SectionColorPalette(
    val bg: Color,
    val shapePrimary: Color,
    val shapeSecondary: Color,
    val shapeTertiary: Color,
    val onBg: Color,
    val onPrimaryShape: Color,
)

private data class DualSectionPalette(
    val key: String,
    val light: SectionColorPalette,
    val dark: SectionColorPalette,
)

private val CURATED_SECTION_PALETTES: List<DualSectionPalette> = listOf(
    DualSectionPalette(
        key = "terracotta",
        light = SectionColorPalette(
            bg = Color(0xFFF9DDD3),
            shapePrimary = Color(0xFF9A3F26),
            shapeSecondary = Color(0xFFD87A4A),
            shapeTertiary = Color(0xFFF2C14E),
            onBg = Color(0xFF3D160B),
            onPrimaryShape = Color(0xFFFFFFFF),
        ),
        dark = SectionColorPalette(
            bg = Color(0xFF3D1E15),
            shapePrimary = Color(0xFFFF9D80),
            shapeSecondary = Color(0xFFB85435),
            shapeTertiary = Color(0xFFE8B84B),
            onBg = Color(0xFFFFE6DE),
            onPrimaryShape = Color(0xFF3D160B),
        ),
    ),
    DualSectionPalette(
        key = "ocean",
        light = SectionColorPalette(
            bg = Color(0xFFDAE4FA),
            shapePrimary = Color(0xFF244E84),
            shapeSecondary = Color(0xFF7395C7),
            shapeTertiary = Color(0xFFD15238),
            onBg = Color(0xFF10233F),
            onPrimaryShape = Color(0xFFFFFFFF),
        ),
        dark = SectionColorPalette(
            bg = Color(0xFF1A2942),
            shapePrimary = Color(0xFF9EC0FF),
            shapeSecondary = Color(0xFF376199),
            shapeTertiary = Color(0xFFF0755B),
            onBg = Color(0xFFE4ECFF),
            onPrimaryShape = Color(0xFF10233F),
        ),
    ),
    DualSectionPalette(
        key = "sage",
        light = SectionColorPalette(
            bg = Color(0xFFDDECD0),
            shapePrimary = Color(0xFF3D5B27),
            shapeSecondary = Color(0xFF86A86C),
            shapeTertiary = Color(0xFFD99B26),
            onBg = Color(0xFF192B0D),
            onPrimaryShape = Color(0xFFFFFFFF),
        ),
        dark = SectionColorPalette(
            bg = Color(0xFF23311A),
            shapePrimary = Color(0xFFA8CF88),
            shapeSecondary = Color(0xFF4B6B35),
            shapeTertiary = Color(0xFFE5AE42),
            onBg = Color(0xFFE5F3D8),
            onPrimaryShape = Color(0xFF192B0D),
        ),
    ),
    DualSectionPalette(
        key = "iris",
        light = SectionColorPalette(
            bg = Color(0xFFE8DCF8),
            shapePrimary = Color(0xFF593D7C),
            shapeSecondary = Color(0xFF9D83BF),
            shapeTertiary = Color(0xFFC96482),
            onBg = Color(0xFF24143A),
            onPrimaryShape = Color(0xFFFFFFFF),
        ),
        dark = SectionColorPalette(
            bg = Color(0xFF2A1E3B),
            shapePrimary = Color(0xFFCFBDFE),
            shapeSecondary = Color(0xFF6F5594),
            shapeTertiary = Color(0xFFE883A0),
            onBg = Color(0xFFF0E6FF),
            onPrimaryShape = Color(0xFF24143A),
        ),
    ),
    DualSectionPalette(
        key = "rose",
        light = SectionColorPalette(
            bg = Color(0xFFF8DCE1),
            shapePrimary = Color(0xFF86293C),
            shapeSecondary = Color(0xFFC96B7C),
            shapeTertiary = Color(0xFFC98A3B),
            onBg = Color(0xFF3A0E18),
            onPrimaryShape = Color(0xFFFFFFFF),
        ),
        dark = SectionColorPalette(
            bg = Color(0xFF3A1921),
            shapePrimary = Color(0xFFFF9EAE),
            shapeSecondary = Color(0xFF9E3D50),
            shapeTertiary = Color(0xFFE2A557),
            onBg = Color(0xFFFFE5EA),
            onPrimaryShape = Color(0xFF3A0E18),
        ),
    ),
    DualSectionPalette(
        key = "teal",
        light = SectionColorPalette(
            bg = Color(0xFFCEEFEF),
            shapePrimary = Color(0xFF175A62),
            shapeSecondary = Color(0xFF66ACB4),
            shapeTertiary = Color(0xFFDDA14B),
            onBg = Color(0xFF0A2A2E),
            onPrimaryShape = Color(0xFFFFFFFF),
        ),
        dark = SectionColorPalette(
            bg = Color(0xFF163135),
            shapePrimary = Color(0xFF86CED7),
            shapeSecondary = Color(0xFF2C727B),
            shapeTertiary = Color(0xFFECB362),
            onBg = Color(0xFFDCF6F8),
            onPrimaryShape = Color(0xFF0A2A2E),
        ),
    ),
    DualSectionPalette(
        key = "amber",
        light = SectionColorPalette(
            bg = Color(0xFFF7E2C8),
            shapePrimary = Color(0xFF7B4E14),
            shapeSecondary = Color(0xFFC8924E),
            shapeTertiary = Color(0xFFB54B35),
            onBg = Color(0xFF331E05),
            onPrimaryShape = Color(0xFFFFFFFF),
        ),
        dark = SectionColorPalette(
            bg = Color(0xFF382612),
            shapePrimary = Color(0xFFF5B86E),
            shapeSecondary = Color(0xFF996626),
            shapeTertiary = Color(0xFFDF6E57),
            onBg = Color(0xFFFFECDA),
            onPrimaryShape = Color(0xFF331E05),
        ),
    ),
    DualSectionPalette(
        key = "emerald",
        light = SectionColorPalette(
            bg = Color(0xFFD4EFE0),
            shapePrimary = Color(0xFF255B3F),
            shapeSecondary = Color(0xFF6EA888),
            shapeTertiary = Color(0xFFCEA03D),
            onBg = Color(0xFF0D2B1B),
            onPrimaryShape = Color(0xFFFFFFFF),
        ),
        dark = SectionColorPalette(
            bg = Color(0xFF193225),
            shapePrimary = Color(0xFF94D1AE),
            shapeSecondary = Color(0xFF356E50),
            shapeTertiary = Color(0xFFE4B856),
            onBg = Color(0xFFDEF7E8),
            onPrimaryShape = Color(0xFF0D2B1B),
        ),
    ),
)

@Composable
internal fun resolveSectionPalette(
    seedKey: String,
    kind: LibrarySectionKind,
    accentTone: String?,
    sectionIndex: Int = -1,
): SectionColorPalette {
    val isEInk = LocalAppearance.current.isEInk
    if (isEInk) {
        return SectionColorPalette(
            bg = Color.White,
            shapePrimary = Color.Black,
            shapeSecondary = Color(0xFF666666),
            shapeTertiary = Color(0xFF222222),
            onBg = Color.Black,
            onPrimaryShape = Color.White,
        )
    }
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val normalizedTone = accentTone?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    val legacyMapped = when (normalizedTone) {
        "primary" -> "ocean"
        "tertiary" -> "iris"
        "secondary" -> "terracotta"
        "neutral" -> "teal"
        else -> normalizedTone
    }
    val chosen = legacyMapped?.let { key -> CURATED_SECTION_PALETTES.firstOrNull { it.key == key } }
        ?: if (sectionIndex >= 0 && kind == LibrarySectionKind.AUTO) {
            // Spread auto sections cleanly across distinct curated HCT palettes without adjacent collisions.
            CURATED_SECTION_PALETTES[(sectionIndex * 3 + 1) % CURATED_SECTION_PALETTES.size]
        } else {
            when (kind) {
                LibrarySectionKind.MOVIE_TV -> CURATED_SECTION_PALETTES[1] // ocean
                LibrarySectionKind.ANIME -> CURATED_SECTION_PALETTES[3] // iris
                LibrarySectionKind.CODED -> CURATED_SECTION_PALETTES[0] // terracotta
                LibrarySectionKind.COLLECTION -> CURATED_SECTION_PALETTES[2] // sage
                LibrarySectionKind.AUTO -> CURATED_SECTION_PALETTES[abs(seedKey.hashCode()) % CURATED_SECTION_PALETTES.size]
            }
        }
    return if (isDark) chosen.dark else chosen.light
}

/**
 * EvenBetterReads 风格 12 套精调构图 + 按分区序位/种子错开分配与微幅旋转变化，
 * 保证每个分区图形各不相同，同时每一张都保持克制的留白与主次比例（杜绝随机元素堆叠撞车）。
 */
@Composable
internal fun ExpressiveSectionCanvas(
    seedKey: String,
    sectionIndex: Int,
    palette: SectionColorPalette,
    hoverProgressProvider: () -> Float = { 0f },
    modifier: Modifier = Modifier,
) {
    val isEInk = LocalAppearance.current.isEInk
    val seed = remember(seedKey) {
        var h = -3750763034362895579L
        for (ch in seedKey) {
            h = h xor ch.code.toLong()
            h *= 1099511628211L
        }
        abs(h)
    }
    // Spread across 12 curated compositions by sectionIndex so visible sections never repeat.
    val composition = remember(seed, sectionIndex) {
        if (sectionIndex >= 0) {
            ((seed % 12L).toInt() + sectionIndex * 5) % 12
        } else {
            (seed % 12L).toInt()
        }
    }
    val spinDir = remember(seed) { if ((seed ushr 8) % 2L == 0L) 1f else -1f }
    val bg = palette.bg
    val c1 = if (isEInk) Color.Black.copy(alpha = 0.14f) else palette.shapePrimary
    val c2 = if (isEInk) Color.Black.copy(alpha = 0.08f) else palette.shapeSecondary
    val c3 = if (isEInk) Color.Black.copy(alpha = 0.22f) else palette.shapeTertiary

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val s = minOf(w, h)
        val p = hoverProgressProvider()
        val cx = w * 0.62f
        val cy = h * 0.44f

        when (composition) {
            0 -> {
                // 1. Sisyphe: calm halo + radiant 12-lobe sun + sweeping diagonal slope
                drawCircle(color = c2.copy(alpha = 0.36f), radius = s * 0.44f, center = Offset(cx + s * 0.14f, cy - s * 0.14f))
                val sun = Offset(cx - s * 0.04f, cy - s * 0.08f)
                translate(top = -p * s * 0.05f) {
                    rotate(degrees = p * 18f * spinDir, pivot = sun) {
                        drawPath(createScallopPath(sun.x, sun.y, s * 0.25f, s * 0.21f, lobes = 12), color = c3)
                    }
                }
                val slope = Path().apply {
                    moveTo(w * 0.12f, h * 0.96f)
                    quadraticTo(w * 0.54f, h * 0.56f, w * 1.04f, h * 0.30f)
                    lineTo(w * 1.04f, h * 0.96f)
                    close()
                }
                drawPath(slope, color = c1)
            }
            1 -> {
                // 2. La Nausée: organic 5-lobe puffy cloud + crisp concentric vinyl disc
                val puffy = Offset(cx - s * 0.10f, cy + s * 0.12f)
                rotate(degrees = -p * 10f * spinDir, pivot = puffy) {
                    scale(scale = 1f + p * 0.05f, pivot = puffy) {
                        drawPath(createScallopPath(puffy.x, puffy.y, s * 0.44f, s * 0.33f, lobes = 5, phaseDeg = -25f), color = c2.copy(alpha = 0.65f))
                    }
                }
                val disc = Offset(cx + s * 0.10f, cy - s * 0.06f)
                scale(scale = 1f + p * 0.06f, pivot = disc) {
                    drawCircle(color = c1, radius = s * 0.30f, center = disc)
                    drawCircle(color = c3, radius = s * 0.115f, center = disc)
                    drawCircle(color = bg, radius = s * 0.038f, center = disc)
                }
            }
            2 -> {
                // 3. Room of One's Own: luminous circle + grand Arch + keyhole negative space + jewel core
                drawCircle(color = c2.copy(alpha = 0.50f), radius = s * 0.28f, center = Offset(cx + s * 0.22f, cy - s * 0.18f))
                val archPivot = Offset(cx + s * 0.02f, cy + s * 0.08f)
                scale(scale = 1f + p * 0.03f, pivot = archPivot) {
                    drawPath(createArchPath(cx - s * 0.26f, h * 0.08f, s * 0.56f, h * 0.84f, bottomR = s * 0.10f), color = c1)
                    drawCircle(color = bg, radius = s * 0.12f, center = Offset(cx + s * 0.02f, h * 0.44f))
                    drawRoundRect(
                        color = bg,
                        topLeft = Offset(cx - s * 0.035f, h * 0.48f),
                        size = Size(s * 0.11f, h * 0.44f),
                        cornerRadius = CornerRadius(s * 0.055f, s * 0.055f),
                    )
                }
                val core = Offset(cx + s * 0.02f, h * 0.44f)
                scale(scale = 1f + p * 0.22f, pivot = core) {
                    drawCircle(color = c3, radius = s * 0.06f, center = core)
                }
            }
            3 -> {
                // 4. Math Philosophy: twin interlocking rounded hexagons + 3 stepping Peano dots
                val hex1 = Offset(cx - s * 0.10f, cy + s * 0.08f)
                val hex2 = Offset(cx + s * 0.12f, cy - s * 0.08f)
                rotate(degrees = -p * 8f, pivot = hex1) {
                    drawPath(createRoundedPolygonPath(hex1.x, hex1.y, s * 0.34f, sides = 6, cornerRatio = 0.24f, rotationDeg = 0f), color = c2.copy(alpha = 0.64f))
                }
                rotate(degrees = p * 8f, pivot = hex2) {
                    drawPath(createRoundedPolygonPath(hex2.x, hex2.y, s * 0.31f, sides = 6, cornerRatio = 0.24f, rotationDeg = 0f), color = c1)
                }
                translate(left = p * s * 0.04f) {
                    drawCircle(color = c3.copy(alpha = 0.72f), radius = s * 0.048f, center = Offset(cx - s * 0.20f, h * 0.86f))
                    drawCircle(color = c3.copy(alpha = 0.86f), radius = s * 0.064f, center = Offset(cx, h * 0.86f))
                    drawCircle(color = c3, radius = s * 0.084f, center = Offset(cx + s * 0.22f, h * 0.86f))
                }
            }
            4 -> {
                // 5. Vies Imaginaires: 4-leaf clover + rounded pentagon + twin jewel orbs
                val clover = Offset(cx - s * 0.06f, cy - s * 0.06f)
                val pent = Offset(cx + s * 0.16f, cy + s * 0.24f)
                rotate(degrees = p * 14f, pivot = clover) {
                    drawPath(createScallopPath(clover.x, clover.y, s * 0.32f, s * 0.19f, lobes = 4, phaseDeg = 15f), color = c1)
                }
                rotate(degrees = -p * 12f, pivot = pent) {
                    drawPath(createRoundedPolygonPath(pent.x, pent.y, s * 0.24f, sides = 5, cornerRatio = 0.28f, rotationDeg = -18f), color = c2.copy(alpha = 0.82f))
                }
                drawCircle(color = c3, radius = s * 0.095f, center = Offset(cx + s * 0.24f, cy - s * 0.24f))
                drawCircle(color = c3.copy(alpha = 0.85f), radius = s * 0.062f, center = Offset(cx - s * 0.22f, cy + s * 0.30f))
            }
            5 -> {
                // 6. Common Sense: rising half-sun above twin rounded horizon blocks
                val sunPivot = Offset(cx + s * 0.04f, cy + s * 0.06f)
                translate(top = -p * s * 0.06f) {
                    scale(scale = 1f + p * 0.06f, pivot = sunPivot) {
                        drawArc(
                            color = c3,
                            startAngle = 180f,
                            sweepAngle = 180f,
                            useCenter = true,
                            topLeft = Offset(cx - s * 0.30f, cy - s * 0.28f),
                            size = Size(s * 0.68f, s * 0.68f),
                        )
                    }
                }
                drawRoundRect(
                    color = c1,
                    topLeft = Offset(cx - s * 0.32f, cy + s * 0.12f),
                    size = Size(s * 0.34f, h * 0.42f),
                    cornerRadius = CornerRadius(s * 0.10f, s * 0.10f),
                )
                translate(top = p * s * 0.03f) {
                    drawRoundRect(
                        color = c2,
                        topLeft = Offset(cx + s * 0.08f, cy + s * 0.20f),
                        size = Size(s * 0.34f, h * 0.34f),
                        cornerRadius = CornerRadius(s * 0.10f, s * 0.10f),
                    )
                }
            }
            6 -> {
                // 7. Science & Hypothesis: Poincaré disc cleanly carved by negative-space circle + jewel orb
                val disc = Offset(cx + s * 0.04f, cy + s * 0.04f)
                scale(scale = 1f + p * 0.04f, pivot = disc) {
                    drawCircle(color = c1, radius = s * 0.42f, center = disc)
                }
                drawCircle(color = bg, radius = s * 0.26f, center = Offset(cx + s * 0.34f, cy - s * 0.24f))
                drawCircle(color = c2.copy(alpha = 0.82f), radius = s * 0.22f, center = Offset(cx - s * 0.22f, cy + s * 0.30f))
                val orb = Offset(cx - s * 0.06f, cy - s * 0.10f)
                scale(scale = 1f + p * 0.18f, pivot = orb) {
                    drawCircle(color = c3, radius = s * 0.09f, center = orb)
                }
            }
            7 -> {
                // 8. Ce Qu'on Voit: twin offset circles with glowing intersection core
                translate(left = p * s * 0.04f, top = p * s * 0.03f) {
                    drawCircle(color = c2.copy(alpha = 0.65f), radius = s * 0.33f, center = Offset(cx + s * 0.14f, cy + s * 0.14f))
                }
                translate(left = -p * s * 0.03f, top = -p * s * 0.03f) {
                    drawCircle(color = c1, radius = s * 0.31f, center = Offset(cx - s * 0.06f, cy - s * 0.10f))
                }
                val core = Offset(cx + s * 0.04f, cy + s * 0.02f)
                scale(scale = 1f + p * 0.14f, pivot = core) {
                    drawCircle(color = c3, radius = s * 0.115f, center = core)
                }
            }
            8 -> {
                // 9. Leisure Class: stepped minimalist podium + radiant 8-lobe medallion
                drawRoundRect(
                    color = c2.copy(alpha = 0.68f),
                    topLeft = Offset(cx - s * 0.34f, h * 0.72f),
                    size = Size(s * 0.74f, s * 0.18f),
                    cornerRadius = CornerRadius(s * 0.09f, s * 0.09f),
                )
                drawRoundRect(
                    color = c1.copy(alpha = 0.86f),
                    topLeft = Offset(cx - s * 0.22f, h * 0.50f),
                    size = Size(s * 0.50f, s * 0.18f),
                    cornerRadius = CornerRadius(s * 0.09f, s * 0.09f),
                )
                val badge = Offset(cx + s * 0.03f, h * 0.26f)
                rotate(degrees = p * 18f, pivot = badge) {
                    scale(scale = 1f + p * 0.10f, pivot = badge) {
                        drawPath(createScallopPath(badge.x, badge.y, s * 0.21f, s * 0.155f, lobes = 8, phaseDeg = 0f), color = c3)
                    }
                }
            }
            9 -> {
                // 10. Bartleby: architectural vertical screens + quiet floating pill
                drawRoundRect(
                    color = c1,
                    topLeft = Offset(cx - s * 0.30f, h * 0.06f),
                    size = Size(s * 0.16f, h * 0.84f),
                    cornerRadius = CornerRadius(s * 0.08f, s * 0.08f),
                )
                drawRoundRect(
                    color = c2.copy(alpha = 0.78f),
                    topLeft = Offset(cx - s * 0.08f, h * 0.06f),
                    size = Size(s * 0.16f, h * 0.84f),
                    cornerRadius = CornerRadius(s * 0.08f, s * 0.08f),
                )
                drawRoundRect(
                    color = c1,
                    topLeft = Offset(cx + s * 0.14f, h * 0.06f),
                    size = Size(s * 0.30f, h * 0.84f),
                    cornerRadius = CornerRadius(s * 0.14f, s * 0.14f),
                )
                val pillPivot = Offset(cx + s * 0.29f, h * 0.48f)
                scale(scale = 1f + p * 0.12f, pivot = pillPivot) {
                    drawRoundRect(
                        color = c3,
                        topLeft = Offset(pillPivot.x - s * 0.075f, pillPivot.y - s * 0.14f),
                        size = Size(s * 0.15f, s * 0.28f),
                        cornerRadius = CornerRadius(s * 0.075f, s * 0.075f),
                    )
                }
            }
            10 -> {
                // 11. Brumaire: classic upright rounded triangle + tilted shadow triangle + floating dot
                val t1 = Offset(cx - s * 0.08f, cy - s * 0.02f)
                val t2 = Offset(cx + s * 0.16f, cy + s * 0.16f)
                drawPath(createRoundedPolygonPath(t1.x, t1.y, s * 0.34f, sides = 3, cornerRatio = 0.20f, rotationDeg = -90f), color = c1)
                rotate(degrees = p * 12f, pivot = t2) {
                    drawPath(createRoundedPolygonPath(t2.x, t2.y, s * 0.30f, sides = 3, cornerRatio = 0.26f, rotationDeg = -58f), color = c2.copy(alpha = 0.80f))
                }
                val orb = Offset(cx + s * 0.20f, cy - s * 0.24f)
                scale(scale = 1f + p * 0.15f, pivot = orb) {
                    drawCircle(color = c3, radius = s * 0.10f, center = orb)
                }
            }
            else -> {
                // 12. Grundrisse: 10-lobe gear ring with cutout + rounded hexagon + live spark dot
                val hex = Offset(cx + s * 0.18f, cy + s * 0.22f)
                rotate(degrees = -p * 12f, pivot = hex) {
                    drawPath(createRoundedPolygonPath(hex.x, hex.y, s * 0.24f, sides = 6, cornerRatio = 0.24f, rotationDeg = 15f), color = c2.copy(alpha = 0.78f))
                }
                val wheel = Offset(cx - s * 0.04f, cy - s * 0.06f)
                rotate(degrees = p * 16f, pivot = wheel) {
                    drawPath(createScallopPath(wheel.x, wheel.y, s * 0.36f, s * 0.28f, lobes = 10, phaseDeg = 0f), color = c1)
                    drawCircle(color = bg, radius = s * 0.12f, center = wheel)
                }
                val spark = Offset(cx - s * 0.18f, cy + s * 0.30f)
                scale(scale = 1f + p * 0.20f, pivot = spark) {
                    drawCircle(color = c3, radius = s * 0.09f, center = spark)
                }
            }
        }
    }
}

private fun createScallopPath(
    cx: Float,
    cy: Float,
    outerR: Float,
    innerR: Float,
    lobes: Int,
    phaseDeg: Float = -90f,
): Path {
    val steps = maxOf(72, lobes * 16)
    val phase = phaseDeg * PI / 180.0
    val midR = (outerR + innerR) * 0.5
    val amp = (outerR - innerR) * 0.5
    return Path().apply {
        for (i in 0 until steps) {
            val theta = (i.toDouble() / steps.toDouble()) * PI * 2.0
            val r = midR + amp * cos(lobes * (theta - phase))
            val x = (cx + r * cos(theta)).toFloat()
            val y = (cy + r * sin(theta)).toFloat()
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
    }
}

private fun createRoundedPolygonPath(
    cx: Float,
    cy: Float,
    r: Float,
    sides: Int,
    cornerRatio: Float = 0.24f,
    rotationDeg: Float = -90f,
): Path {
    val rot = rotationDeg * PI / 180.0
    val verts = Array(sides) { i ->
        val a = rot + (i.toDouble() * PI * 2.0) / sides.toDouble()
        Offset((cx + r * cos(a)).toFloat(), (cy + r * sin(a)).toFloat())
    }
    return Path().apply {
        for (i in 0 until sides) {
            val prev = verts[(i - 1 + sides) % sides]
            val curr = verts[i]
            val next = verts[(i + 1) % sides]
            val p1x = curr.x + (prev.x - curr.x) * cornerRatio
            val p1y = curr.y + (prev.y - curr.y) * cornerRatio
            val p2x = curr.x + (next.x - curr.x) * cornerRatio
            val p2y = curr.y + (next.y - curr.y) * cornerRatio
            if (i == 0) moveTo(p1x, p1y) else lineTo(p1x, p1y)
            quadraticTo(curr.x, curr.y, p2x, p2y)
        }
        close()
    }
}

private fun createArchPath(
    x: Float,
    y: Float,
    w: Float,
    h: Float,
    bottomR: Float = 16f,
): Path {
    val r = w * 0.5f
    val br = minOf(bottomR, r, (h - r).coerceAtLeast(0f))
    return Path().apply {
        moveTo(x, y + r)
        arcTo(
            rect = androidx.compose.ui.geometry.Rect(x, y, x + w, y + w),
            startAngleDegrees = 180f,
            sweepAngleDegrees = 180f,
            forceMoveTo = false,
        )
        lineTo(x + w, y + h - br)
        quadraticTo(x + w, y + h, x + w - br, y + h)
        lineTo(x + br, y + h)
        quadraticTo(x, y + h, x, y + h - br)
        close()
    }
}

/**
 * 媒体库 Expressive 大厅：
 * - 宽屏采用 Supporting Pane 左右双栏：左侧导览、Onboarding、数据源状态与扫描控制；右侧 Expressive 色块分区入口墙。
 * - 窄屏自动切换为单列上下排布。
 * - 在大厅搜索框输入关键词时，右侧画布即时呈现跨全部分区的瀑布流搜索结果。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun MediaLibraryHubScreen(
    works: List<LibraryWorkCardItem>,
    sections: List<LibrarySection>,
    providerStatus: LibraryProviderStatus,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    showCarousel: Boolean,
    onToggleCarousel: (Boolean) -> Unit,
    isSpoilerBlurred: Boolean,
    scanFeedback: LibraryScanFeedback?,
    onDismissScanFeedback: (() -> Unit)?,
    isScanning: Boolean,
    scanProgress: Pair<Int, Int>?,
    onBackClick: (() -> Unit)?,
    onOpenSection: (LibrarySection) -> Unit,
    onEditSection: (LibrarySection) -> Unit,
    onDeleteSection: (sectionId: String) -> Unit,
    onScanSection: (sectionId: String) -> Unit,
    onScanAllSections: (() -> Unit)?,
    onCancelScan: (() -> Unit)?,
    onCreateSection: () -> Unit,
    onManageSections: () -> Unit,
    onSelectWork: (LibraryWorkCardItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val desktop = isDesktopLayout()
    val framed = LocalFramed.current
    var showCompactControlSheet by remember { mutableStateOf(false) }
    val workCountsBySection = remember(works, sections) {
        val counts = HashMap<String, Int>(sections.size)
        for (work in works) {
            for (secId in work.sectionIds) {
                counts[secId] = (counts[secId] ?: 0) + 1
            }
        }
        counts
    }
    val matchedWorksCount = remember(works) {
        works.count { !it.isUnscrapedCollection }
    }
    val totalFoldersCount = remember(sections) {
        sections.sumOf { it.resolvedFolders.size }
    }
    val globalSearchResults = remember(works, searchQuery) {
        if (searchQuery.isBlank()) {
            emptyList()
        } else {
            filterLibraryWorksBySection(
                works = works,
                activeSectionId = null,
                query = searchQuery,
                searchAllSections = true,
            )
        }
    }

    val titleText = tr("媒体库", "Media Library", "メディアライブラリ", "미디어 라이브러리", "媒體庫")

    PikoScaffold(
        modifier = modifier.fillMaxSize(),
        island = IslandPage(
            header = {
                IslandTitle(titleText)
                IslandHeaderSpace()
            },
        ),
        topBar = {
            PikoTopBar(
                title = titleText,
                navigationIcon = {
                    if (onBackClick != null) {
                        IconButton(onClick = onBackClick) {
                            Icon(
                                Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = tr("返回", "Back", "戻る", "뒤로", "返回"),
                            )
                        }
                    }
                },
                actions = listOf(
                    BarItem(key = "libraryControlSheet", priority = PinnedPriority) {
                        if (isScanning) {
                            IconButton(onClick = { showCompactControlSheet = true }) {
                                CompactProgressIndicator()
                            }
                        } else {
                            TooltipIconButton(
                                icon = Icons.Outlined.Tune,
                                label = tr("导入与刮削状态", "Import & scraping", "取り込みと取得状況", "가져오기 및 수집 상태", "匯入與刮削狀態"),
                                onClick = { showCompactControlSheet = true },
                            )
                        }
                    },
                ),
            )
        },
    ) { padding ->
        HubMainBody(
            desktop = desktop,
            framed = framed,
            sections = sections,
            totalWorks = works.size,
            matchedWorks = matchedWorksCount,
            totalFolders = totalFoldersCount,
            workCountsBySection = workCountsBySection,
            providerStatus = providerStatus,
            searchQuery = searchQuery,
            onSearchQueryChange = onSearchQueryChange,
            globalSearchResults = globalSearchResults,
            showCarousel = showCarousel,
            onToggleCarousel = onToggleCarousel,
            isSpoilerBlurred = isSpoilerBlurred,
            scanFeedback = scanFeedback,
            onDismissScanFeedback = onDismissScanFeedback,
            isScanning = isScanning,
            scanProgress = scanProgress,
            onOpenSection = onOpenSection,
            onEditSection = onEditSection,
            onDeleteSection = onDeleteSection,
            onScanSection = onScanSection,
            onScanAllSections = onScanAllSections,
            onCancelScan = onCancelScan,
            onCreateSection = onCreateSection,
            onManageSections = onManageSections,
            onSelectWork = onSelectWork,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        )
    }

    if (!desktop && showCompactControlSheet) {
        PikoSheet(
            onDismissRequest = { showCompactControlSheet = false },
            sideSheetTitle = tr("导入与刮削状态", "Import & scraping", "取り込みと取得状況", "가져오기 및 수집 상태", "匯入與刮削狀態"),
            maxHeightFraction = 0.85f,
        ) {
            LibraryHubControlColumn(
                sectionsCount = sections.size,
                totalWorks = works.size,
                matchedWorks = matchedWorksCount,
                totalFolders = totalFoldersCount,
                providerStatus = providerStatus,
                searchQuery = searchQuery,
                onSearchQueryChange = onSearchQueryChange,
                showSearchField = false,
                showCarousel = showCarousel,
                onToggleCarousel = onToggleCarousel,
                scanFeedback = scanFeedback,
                onDismissScanFeedback = onDismissScanFeedback,
                isScanning = isScanning,
                scanProgress = scanProgress,
                onScanAllSections = {
                    onScanAllSections?.invoke()
                },
                onCancelScan = onCancelScan,
                onCreateSection = {
                    showCompactControlSheet = false
                    onCreateSection()
                },
                onManageSections = {
                    showCompactControlSheet = false
                    onManageSections()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            )
        }
    }
}

@Composable
private fun HubMainBody(
    desktop: Boolean,
    framed: Boolean,
    sections: List<LibrarySection>,
    totalWorks: Int,
    matchedWorks: Int,
    totalFolders: Int,
    workCountsBySection: Map<String, Int>,
    providerStatus: LibraryProviderStatus,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    globalSearchResults: List<LibraryWorkCardItem>,
    showCarousel: Boolean,
    onToggleCarousel: (Boolean) -> Unit,
    isSpoilerBlurred: Boolean,
    scanFeedback: LibraryScanFeedback?,
    onDismissScanFeedback: (() -> Unit)?,
    isScanning: Boolean,
    scanProgress: Pair<Int, Int>?,
    onOpenSection: (LibrarySection) -> Unit,
    onEditSection: (LibrarySection) -> Unit,
    onDeleteSection: (sectionId: String) -> Unit,
    onScanSection: (sectionId: String) -> Unit,
    onScanAllSections: (() -> Unit)?,
    onCancelScan: (() -> Unit)?,
    onCreateSection: () -> Unit,
    onManageSections: () -> Unit,
    onSelectWork: (LibraryWorkCardItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isEInk = LocalAppearance.current.isEInk
    val colors = MaterialTheme.colorScheme
    val borderColor = colors.islandBorderColor

    if (desktop) {
        // Two-layer island: outer shell seamlessly continues islandHeader down the left control column;
        // only the right media-sections canvas is elevated as a bright inner islandSurface.
        val outerBg = if (isEInk) Color.White else if (framed) colors.islandHeader else colors.surfaceContainerLow
        val innerShape = RoundedCornerShape(20.dp)
        Row(
            modifier = modifier
                .background(outerBg)
                .padding(start = 16.dp, end = 12.dp, top = 4.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            LibraryHubControlColumn(
                sectionsCount = sections.size,
                totalWorks = totalWorks,
                matchedWorks = matchedWorks,
                totalFolders = totalFolders,
                providerStatus = providerStatus,
                searchQuery = searchQuery,
                onSearchQueryChange = onSearchQueryChange,
                showSearchField = sections.isNotEmpty(),
                showCarousel = showCarousel,
                onToggleCarousel = onToggleCarousel,
                scanFeedback = scanFeedback,
                onDismissScanFeedback = onDismissScanFeedback,
                isScanning = isScanning,
                scanProgress = scanProgress,
                onScanAllSections = onScanAllSections,
                onCancelScan = onCancelScan,
                onCreateSection = onCreateSection,
                onManageSections = onManageSections,
                modifier = Modifier
                    .width(276.dp)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 8.dp),
            )
            Surface(
                shape = innerShape,
                color = if (isEInk) Color.White else colors.islandSurface,
                border = if (isEInk) {
                    BorderStroke(1.dp, colors.outline)
                } else {
                    borderColor?.let { BorderStroke(1.dp, it) }
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            ) {
                HubSectionsCanvasPane(
                    sections = sections,
                    workCountsBySection = workCountsBySection,
                    searchQuery = searchQuery,
                    globalSearchResults = globalSearchResults,
                    isSpoilerBlurred = isSpoilerBlurred,
                    onOpenSection = onOpenSection,
                    onEditSection = onEditSection,
                    onDeleteSection = onDeleteSection,
                    onScanSection = onScanSection,
                    onCreateSection = onCreateSection,
                    onSelectWork = onSelectWork,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 20.dp, vertical = 18.dp),
                )
            }
        }
    } else {
        // Compact layout: 100% canvas-first; control column lives in top-bar PikoSheet.
        Column(
            modifier = modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (sections.isNotEmpty()) {
                LibrarySearchField(
                    query = searchQuery,
                    onQueryChange = onSearchQueryChange,
                    placeholder = tr("搜索全部分区作品", "Search all sections", "すべてのセクションを検索", "전체 섹션 검색", "搜尋全部分區作品"),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (isScanning) {
                HubCompactScanStrip(
                    scanProgress = scanProgress,
                    onCancelScan = onCancelScan,
                )
            } else if (scanFeedback != null) {
                LibraryScanFeedbackBanner(
                    feedback = scanFeedback,
                    onDismiss = onDismissScanFeedback,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            HubSectionsCanvasPane(
                sections = sections,
                workCountsBySection = workCountsBySection,
                searchQuery = searchQuery,
                globalSearchResults = globalSearchResults,
                isSpoilerBlurred = isSpoilerBlurred,
                onOpenSection = onOpenSection,
                onEditSection = onEditSection,
                onDeleteSection = onDeleteSection,
                onScanSection = onScanSection,
                onCreateSection = onCreateSection,
                onSelectWork = onSelectWork,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

/**
 * 媒体库控制台（宽屏左侧常驻栏与窄屏 PikoSheet 共用同一套 M3 Expressive 排版）：
 * 包含全库搜索、双列 KPI 指标卡、主操作按钮、分段快捷设置与元数据来源状态列表。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun LibraryHubControlColumn(
    sectionsCount: Int,
    totalWorks: Int,
    matchedWorks: Int,
    totalFolders: Int,
    providerStatus: LibraryProviderStatus,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    showSearchField: Boolean,
    showCarousel: Boolean,
    onToggleCarousel: (Boolean) -> Unit,
    scanFeedback: LibraryScanFeedback?,
    onDismissScanFeedback: (() -> Unit)?,
    isScanning: Boolean,
    scanProgress: Pair<Int, Int>?,
    onScanAllSections: (() -> Unit)?,
    onCancelScan: (() -> Unit)?,
    onCreateSection: () -> Unit,
    onManageSections: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isEInk = LocalAppearance.current.isEInk
    val colors = MaterialTheme.colorScheme
    val borderColor = colors.islandBorderColor
    val surfaceCardColor = if (isEInk) Color.White else colors.surfaceContainerLowest
    val cardBorder = if (isEInk) BorderStroke(1.dp, colors.outline) else borderColor?.let { BorderStroke(1.dp, it) }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (showSearchField) {
            LibrarySearchField(
                query = searchQuery,
                onQueryChange = onSearchQueryChange,
                placeholder = tr("搜索全部分区作品", "Search all sections", "すべてのセクションを検索", "전체 섹션 검색", "搜尋全部分區作品"),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (sectionsCount == 0) {
            // Focused Onboarding hero card when no sections exist yet
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = if (isEInk) Color.White else colors.primaryContainer,
                contentColor = if (isEInk) Color.Black else colors.onPrimaryContainer,
                border = if (isEInk) BorderStroke(1.dp, Color.Black) else null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = tr("开始整理你的媒体库", "Set up your Media Library", "メディアライブラリを始める", "미디어 라이브러리 시작하기", "開始整理你的媒體庫"),
                        style = MaterialTheme.typography.titleMediumEmphasized,
                    )
                    Text(
                        text = tr(
                            "点击右侧「新建媒体分区」，把网盘目录映射为独立分区，自动刮削海报与简介，每个分区均可自定义色块。",
                            "Choose \"New media section\" to map Drive folders into isolated sections with automatic metadata and custom tiles.",
                            "「新規セクション」からドライブのフォルダーを独立したセクションに整理し、ポスター取得と色ブロック設定を行えます。",
                            "\"새 미디어 섹션\"에서 드라이브 폴더를 독립 섹션으로 구성하고 자동 메타데이터와 커스텀 타일을 사용해 보세요.",
                            "點擊右側「新增媒體分區」，將雲端目錄對應為獨立分區，自動刮削海報與簡介，每個分區皆可自訂色塊。",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        } else {
            // 2-up Bento KPI metric tiles
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HubMetricTile(
                    value = totalWorks.toString(),
                    label = tr("已整理作品", "Works", "作品数", "작품", "已整理作品"),
                    detail = if (totalWorks > 0) {
                        tr("已匹配 $matchedWorks", "$matchedWorks matched", "$matchedWorks 一致", "${matchedWorks}편 일치", "已比對 $matchedWorks")
                    } else {
                        tr("等待扫描", "Not scanned", "未スキャン", "스캔 전", "等待掃描")
                    },
                    containerColor = if (isEInk) Color.White else colors.primaryContainer.copy(alpha = 0.55f),
                    contentColor = if (isEInk) Color.Black else colors.onPrimaryContainer,
                    border = if (isEInk) BorderStroke(1.dp, Color.Black) else null,
                    modifier = Modifier.weight(1f),
                )
                HubMetricTile(
                    value = sectionsCount.toString(),
                    label = tr("媒体分区", "Sections", "セクション", "섹션", "媒體分區"),
                    detail = tr("$totalFolders 个目录", "$totalFolders folders", "$totalFolders フォルダー", "폴더 ${totalFolders}개", "$totalFolders 個目錄"),
                    containerColor = surfaceCardColor,
                    contentColor = colors.onSurface,
                    border = cardBorder,
                    modifier = Modifier.weight(1f),
                )
            }

            // Primary action: single canonical full-width Scan All button (creating sections lives on the right canvas tile)
            if (isScanning) {
                HubCompactScanStrip(
                    scanProgress = scanProgress,
                    onCancelScan = onCancelScan,
                )
            } else {
                Button(
                    onClick = { onScanAllSections?.invoke() },
                    enabled = onScanAllSections != null,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(tr("扫描全部分区", "Scan all sections", "すべてスキャン", "전체 섹션 스캔", "掃描全部分區"), maxLines = 1)
                }
            }

            if (!isScanning && scanFeedback != null) {
                LibraryScanFeedbackBanner(
                    feedback = scanFeedback,
                    onDismiss = onDismissScanFeedback,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // Segmented quick actions group (zero-divider M3E segmented shapes)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = tr("视图与管理", "View & manage", "表示と管理", "보기 및 관리", "檢視與管理"),
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Surface(
                    shape = ListItemDefaults.segmentedShapes(index = 0, count = 2).shape,
                    color = surfaceCardColor,
                    border = cardBorder,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ListItemDefaults.segmentedShapes(index = 0, count = 2).shape)
                        .clickable(onClick = onManageSections),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.FolderCopy,
                            contentDescription = null,
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = tr("管理媒体分区", "Manage sections", "セクションを管理", "섹션 관리", "管理媒體分區"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = sectionsCount.toString(),
                            style = MaterialTheme.typography.labelMedium.tabular,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                Surface(
                    shape = ListItemDefaults.segmentedShapes(index = 1, count = 2).shape,
                    color = surfaceCardColor,
                    border = cardBorder,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ListItemDefaults.segmentedShapes(index = 1, count = 2).shape)
                        .clickable { onToggleCarousel(!showCarousel) },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AutoAwesome,
                            contentDescription = null,
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = tr("分区精选轮播", "Spotlight carousel", "カルーセル表示", "캐러셀 표시", "分區精選輪播"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = showCarousel,
                            onCheckedChange = onToggleCarousel,
                        )
                    }
                }
            }
        }

        // Segmented metadata sources status list
        val providerEntries = remember(providerStatus) {
            listOf(
                Triple(
                    "TMDB",
                    providerStatus.tmdbConfigured,
                    if (providerStatus.tmdbConfigured) {
                        tr("已配置", "Ready", "設定済み", "설정됨", "已設定")
                    } else {
                        tr("未配置密钥", "No key", "キー未設定", "키 없음", "未設定金鑰")
                    },
                ),
                Triple(
                    "Bangumi",
                    providerStatus.bangumiAvailable,
                    tr("内置可用", "Built-in", "内蔵利用可", "기본 사용", "內建可用"),
                ),
                Triple(
                    "MetaTube",
                    providerStatus.metaTubeConfigured,
                    if (providerStatus.metaTubeConfigured) {
                        tr("已连接", "Configured", "設定済み", "설정됨", "已設定")
                    } else {
                        tr("未配置", "Not set", "未設定", "미설정", "未設定")
                    },
                ),
                Triple(
                    ".nfo",
                    providerStatus.nfoEnabled,
                    if (providerStatus.nfoEnabled) {
                        tr("已开启", "Enabled", "有効", "사용", "已開啟")
                    } else {
                        tr("已关闭", "Disabled", "無効", "꺼짐", "已關閉")
                    },
                ),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = tr("元数据来源", "Metadata sources", "メタデータソース", "메타데이터 소스", "中繼資料來源"),
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                providerEntries.forEachIndexed { index, (name, ready, statusLabel) ->
                    val segShape = ListItemDefaults.segmentedShapes(index = index, count = providerEntries.size).shape
                    Surface(
                        shape = segShape,
                        color = surfaceCardColor,
                        border = cardBorder,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = if (ready) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                                contentDescription = null,
                                tint = if (isEInk) {
                                    Color.Black
                                } else if (ready) {
                                    colors.primary
                                } else {
                                    colors.onSurfaceVariant.copy(alpha = 0.55f)
                                },
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = name,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = statusLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (ready && !isEInk) colors.primary else colors.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HubMetricTile(
    value: String,
    label: String,
    detail: String,
    containerColor: Color,
    contentColor: Color,
    border: BorderStroke?,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = containerColor,
        contentColor = contentColor,
        border = border,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.headlineSmallEmphasized.tabular,
                maxLines = 1,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = contentColor.copy(alpha = 0.85f),
                maxLines = 1,
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.labelSmall.tabular,
                color = contentColor.copy(alpha = 0.65f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HubCompactScanStrip(
    scanProgress: Pair<Int, Int>?,
    onCancelScan: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val isEInk = LocalAppearance.current.isEInk
    val colors = MaterialTheme.colorScheme
    val reducedMotion = LocalPikoMotion.current.reduced || !LocalWindowVisible.current
    val (done, total) = scanProgress ?: (0 to 0)
    val progress = if (total > 0) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null
    val label = if (total > 0) {
        tr("正在刮削 $done / $total", "Scraping $done / $total", "取得中 $done / $total", "수집 중 $done / $total", "正在刮削 $done / $total")
    } else {
        tr("正在扫描分区目录", "Scanning section folders", "セクションをスキャン中", "섹션 폴더 스캔 중", "正在掃描分區目錄")
    }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = if (isEInk) Color.White else colors.surfaceContainerLowest,
        border = if (isEInk) BorderStroke(1.dp, Color.Black) else colors.islandBorderColor?.let { BorderStroke(1.dp, it) },
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge.tabular,
                    color = colors.primary,
                )
                if (onCancelScan != null) {
                    OutlinedButton(
                        onClick = onCancelScan,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    ) {
                        Icon(Icons.Outlined.Stop, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(tr("停止", "Stop", "停止", "중지", "停止"))
                    }
                }
            }
            if (reducedMotion) {
                if (progress != null) {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(progress = { 1f }, modifier = Modifier.fillMaxWidth())
                }
            } else {
                if (progress != null) {
                    LinearWavyProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun ProviderStatusPill(
    label: String,
    ready: Boolean,
) {
    val isEInk = LocalAppearance.current.isEInk
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = CircleShape,
        color = when {
            isEInk -> Color.White
            ready -> colors.secondaryContainer
            else -> colors.surfaceContainerHighest
        },
        contentColor = when {
            isEInk -> Color.Black
            ready -> colors.onSecondaryContainer
            else -> colors.onSurfaceVariant
        },
        border = if (isEInk) BorderStroke(1.dp, colors.outline) else null,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = if (ready) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HubSectionsCanvasPane(
    sections: List<LibrarySection>,
    workCountsBySection: Map<String, Int>,
    searchQuery: String,
    globalSearchResults: List<LibraryWorkCardItem>,
    isSpoilerBlurred: Boolean,
    onOpenSection: (LibrarySection) -> Unit,
    onEditSection: (LibrarySection) -> Unit,
    onDeleteSection: (sectionId: String) -> Unit,
    onScanSection: (sectionId: String) -> Unit,
    onCreateSection: () -> Unit,
    onSelectWork: (LibraryWorkCardItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (searchQuery.isNotBlank()) {
        if (globalSearchResults.isEmpty()) {
            Box(modifier = modifier, contentAlignment = Alignment.Center) {
                PikoEmptyState(
                    icon = Icons.Outlined.SearchOff,
                    title = tr("没有匹配的作品", "No matching works", "一致する作品がありません", "일치하는 작품이 없습니다", "沒有符合的作品"),
                    description = tr("换个关键词试试", "Try a different keyword", "別のキーワードをお試しください", "다른 키워드로 검색해 보세요", "換個關鍵字試試"),
                )
            }
        } else {
            val desktop = isDesktopLayout()
            val density = LocalDensity.current
            val spacing = if (desktop) 14.dp else 12.dp
            var containerWidthDp by remember { mutableFloatStateOf(0f) }
            val (portraitResults, landscapeResults) = remember(globalSearchResults) {
                globalSearchResults.partition { it.isPortraitPosterCard() }
            }
            val portraitRows = if (containerWidthDp > 1f && portraitResults.isNotEmpty()) {
                packUniformGridRows(
                    items = portraitResults,
                    availableWidthDp = containerWidthDp,
                    minColumnWidthDp = if (desktop) 168f else 140f,
                    spacingDp = spacing.value,
                    aspectRatio = UNIFORM_PORTRAIT_ASPECT_RATIO,
                    minColumns = 2,
                )
            } else {
                emptyList()
            }
            val landscapeRows = if (containerWidthDp > 1f && landscapeResults.isNotEmpty()) {
                packUniformGridRows(
                    items = landscapeResults,
                    availableWidthDp = containerWidthDp,
                    minColumnWidthDp = if (desktop) 240f else 180f,
                    spacingDp = spacing.value,
                    aspectRatio = UNIFORM_LANDSCAPE_ASPECT_RATIO,
                    minColumns = 1,
                )
            } else {
                emptyList()
            }
            LazyColumn(
                modifier = modifier.onSizeChanged { size ->
                    val nextDp = with(density) { size.width.toDp().value }
                    if (kotlin.math.abs(nextDp - containerWidthDp) > 0.5f) {
                        containerWidthDp = nextDp
                    }
                },
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(spacing),
            ) {
                if (portraitRows.isNotEmpty()) {
                    lazyItems(
                        items = portraitRows,
                        key = { row ->
                            "hub_search_portrait:${row.items.joinToString(",") { it.workKey }}"
                        },
                        contentType = { "portrait_row" },
                    ) { row ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(spacing),
                        ) {
                            row.items.forEach { item ->
                                LibraryWorkCard(
                                    item = item,
                                    isSpoilerBlurred = isSpoilerBlurred,
                                    onClick = { onSelectWork(item) },
                                    artworkHeightDp = row.artworkHeightDp.dp,
                                    modifier = Modifier.width(row.columnWidthDp.dp),
                                )
                            }
                        }
                    }
                }
                if (landscapeRows.isNotEmpty()) {
                    lazyItems(
                        items = landscapeRows,
                        key = { row ->
                            "hub_search_landscape:${row.items.joinToString(",") { it.workKey }}"
                        },
                        contentType = { "landscape_row" },
                    ) { row ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(spacing),
                        ) {
                            row.items.forEach { item ->
                                LibraryWorkCard(
                                    item = item,
                                    isSpoilerBlurred = isSpoilerBlurred,
                                    onClick = { onSelectWork(item) },
                                    artworkHeightDp = row.artworkHeightDp.dp,
                                    modifier = Modifier.width(row.columnWidthDp.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
        return
    }

    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 240.dp),
        modifier = modifier,
        contentPadding = PaddingValues(bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (sections.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    text = tr("媒体分区", "Sections", "セクション", "섹션", "媒體分區"),
                    style = MaterialTheme.typography.titleMediumEmphasized,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
                )
            }
        }
        items(
            count = sections.size,
            key = { index -> sections[index].id },
        ) { index ->
            val section = sections[index]
            ExpressiveSectionTile(
                section = section,
                workCount = workCountsBySection[section.id] ?: 0,
                sectionIndex = index,
                onClick = { onOpenSection(section) },
                onEdit = { onEditSection(section) },
                onScan = { onScanSection(section.id) },
                onDelete = { onDeleteSection(section.id) },
            )
        }
        item(key = "__create_section__") {
            CreateSectionExpressiveTile(onClick = onCreateSection)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ExpressiveSectionTile(
    section: LibrarySection,
    workCount: Int,
    sectionIndex: Int = -1,
    onClick: () -> Unit,
    onEdit: (() -> Unit)? = null,
    onScan: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val isEInk = LocalAppearance.current.isEInk
    val reducedMotion = LocalPikoMotion.current.reduced
    val seedKey = "${section.id}:${section.displayName}"
    val palette = resolveSectionPalette(seedKey, section.kind, section.accentTone, sectionIndex = sectionIndex)
    val builtInIcon = remember(section.iconKey) { sectionBuiltInIconOrNull(section.iconKey) }
    val shape = MaterialTheme.shapes.extraLarge
    var menuExpanded by remember { mutableStateOf(false) }
    var hovered by remember { mutableStateOf(false) }
    val hoverProgress by animateFloatAsState(
        targetValue = if (hovered && !reducedMotion) 1f else 0f,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "sectionTileHover",
    )
    val folders = section.resolvedFolders
    // DRY: omit folder summary when there is only 1 folder whose name already matches section.displayName.
    val folderSummary = remember(folders, section.displayName) {
        val showFolders = folders.size > 1 ||
            (folders.size == 1 && !folders.first().folderName.equals(section.displayName, ignoreCase = true))
        if (showFolders) folders.joinToString(separator = "，") { it.folderName } else ""
    }
    val countLabel = remember(workCount) {
        tr(
            "$workCount 部作品",
            "$workCount works",
            "$workCount 作品",
            "${workCount}편",
            "$workCount 部作品",
        )
    }

    Surface(
        shape = shape,
        color = palette.bg,
        contentColor = palette.onBg,
        border = when {
            isEInk -> BorderStroke(1.dp, Color.Black)
            hovered -> BorderStroke(1.5.dp, palette.shapePrimary.copy(alpha = 0.65f))
            else -> null
        },
        modifier = modifier
            .fillMaxWidth()
            .height(164.dp)
            .clip(shape)
            .onPointerHover { hovered = it }
            .clickable(onClick = onClick),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            // Dynamic geometric art anchored strictly in the top-right quadrant so bottom-left title stays 100% unobstructed
            if (builtInIcon == null) {
                ExpressiveSectionCanvas(
                    seedKey = seedKey,
                    sectionIndex = sectionIndex,
                    palette = palette,
                    hoverProgressProvider = { hoverProgress },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .fillMaxWidth(0.56f)
                        .fillMaxHeight(0.62f),
                )
            } else {
                // Solid M3E scallop medallion anchored cleanly in the top-right quadrant
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 12.dp, end = 14.dp)
                        .size(72.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val r = minOf(size.width, size.height) * 0.5f
                        val pivot = Offset(size.width * 0.5f, size.height * 0.5f)
                        rotate(degrees = hoverProgress * 18f, pivot = pivot) {
                            scale(scale = 1f + hoverProgress * 0.08f, pivot = pivot) {
                                drawPath(
                                    path = createScallopPath(pivot.x, pivot.y, r, r * 0.84f, lobes = 8),
                                    color = if (isEInk) Color.Black.copy(alpha = 0.12f) else palette.shapePrimary,
                                )
                            }
                        }
                    }
                    Icon(
                        imageVector = builtInIcon,
                        contentDescription = null,
                        tint = if (isEInk) Color.Black else palette.onPrimaryShape,
                        modifier = Modifier.size(30.dp),
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (isEInk) Color.White else palette.shapePrimary.copy(alpha = 0.14f),
                    contentColor = palette.onBg,
                    border = if (isEInk) BorderStroke(1.dp, Color.Black) else null,
                ) {
                    Text(
                        text = formatSectionKindLabel(section.kind),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = section.displayName,
                            style = MaterialTheme.typography.headlineSmallEmphasized,
                            color = palette.onBg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = countLabel,
                            style = MaterialTheme.typography.labelLarge.tabular,
                            color = palette.onBg.copy(alpha = 0.78f),
                            maxLines = 1,
                        )
                        if (folderSummary.isNotBlank()) {
                            Text(
                                text = folderSummary,
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.onBg.copy(alpha = 0.65f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    if (onEdit != null || onScan != null || onDelete != null) {
                        Spacer(Modifier.width(8.dp))
                        Box {
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .background(if (isEInk) Color.White else palette.shapePrimary.copy(alpha = 0.14f))
                                    .then(if (isEInk) Modifier.border(1.dp, Color.Black, CircleShape) else Modifier)
                                    .clickable { menuExpanded = true },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.MoreVert,
                                    contentDescription = tr("分区操作", "Section options", "セクション操作", "섹션 옵션", "分區操作"),
                                    tint = palette.onBg,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false },
                            ) {
                                if (onScan != null) {
                                    DropdownMenuItem(
                                        text = { Text(tr("扫描此分区", "Scan section", "このセクションをスキャン", "이 섹션 스캔", "掃描此分區")) },
                                        leadingIcon = { Icon(Icons.Outlined.Refresh, contentDescription = null) },
                                        onClick = {
                                            menuExpanded = false
                                            onScan()
                                        },
                                    )
                                }
                                if (onEdit != null) {
                                    DropdownMenuItem(
                                        text = { Text(tr("编辑外观与目录", "Edit section", "セクションを編集", "섹션 편집", "編輯外觀與目錄")) },
                                        leadingIcon = { Icon(Icons.Outlined.Edit, contentDescription = null) },
                                        onClick = {
                                            menuExpanded = false
                                            onEdit()
                                        },
                                    )
                                }
                                if (onDelete != null) {
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                tr("删除分区", "Delete section", "セクションを削除", "섹션 삭제", "刪除分區"),
                                                color = MaterialTheme.colorScheme.error,
                                            )
                                        },
                                        leadingIcon = {
                                            Icon(
                                                Icons.Outlined.DeleteOutline,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.error,
                                            )
                                        },
                                        onClick = {
                                            menuExpanded = false
                                            onDelete()
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CreateSectionExpressiveTile(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isEInk = LocalAppearance.current.isEInk
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.extraLarge
    var hovered by remember { mutableStateOf(false) }

    Surface(
        shape = shape,
        color = if (isEInk) Color.White else colors.surfaceContainerLow,
        contentColor = colors.onSurfaceVariant,
        border = BorderStroke(
            width = if (hovered) 1.5.dp else 1.dp,
            color = if (isEInk) Color.Black else if (hovered) colors.primary else colors.outlineVariant,
        ),
        modifier = modifier
            .fillMaxWidth()
            .height(168.dp)
            .clip(shape)
            .onPointerHover { hovered = it }
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(18.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Surface(
                shape = CircleShape,
                color = if (isEInk) Color.White else colors.secondaryContainer,
                contentColor = if (isEInk) Color.Black else colors.onSecondaryContainer,
                border = if (isEInk) BorderStroke(1.dp, Color.Black) else null,
            ) {
                Box(modifier = Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(24.dp))
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = tr("新建媒体分区", "New media section", "新規セクション", "새 미디어 섹션", "新增媒體分區"),
                style = MaterialTheme.typography.titleMediumEmphasized,
                color = colors.onSurface,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = tr("绑定网盘文件夹并自定义色块", "Bind folders and customize style", "フォルダーを登録して外観を設定", "폴더 연결 및 스타일 설정", "綁定雲端資料夾並自訂色塊"),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
