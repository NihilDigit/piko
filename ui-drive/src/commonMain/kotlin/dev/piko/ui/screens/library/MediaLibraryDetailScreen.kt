package dev.piko.ui.screens.library

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedToggleButton
import androidx.compose.material3.OutlinedToggleButtonDefaults
import androidx.compose.material3.SplitButtonDefaults
import androidx.compose.material3.SplitButtonLayout
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.ui.components.IslandHeaderSpace
import dev.piko.ui.components.IslandPage
import dev.piko.ui.components.IslandTitle
import dev.piko.ui.components.ListSpoilerBlur
import dev.piko.ui.components.MetaRow
import dev.piko.ui.components.PikoScaffold
import dev.piko.ui.components.PikoTopBar
import dev.piko.ui.components.SpoilerThumbnail
import dev.piko.ui.components.TooltipIconButton
import dev.piko.ui.components.WatchProgressStrip
import dev.piko.ui.components.connectedToggleShapes
import dev.piko.ui.components.verticalWheelScrollsRow
import dev.piko.ui.platform.captionExclusion
import dev.piko.ui.theme.LocalAppearance
import dev.piko.ui.theme.LocalPikoMotion
import dev.piko.ui.theme.isEInk
import dev.piko.ui.theme.islandBorderColor
import dev.piko.ui.theme.islandSurface
import dev.piko.ui.theme.tabular

private val DetailWideBreakpoint = 720.dp

/**
 * M3 Expressive 沉浸式作品详情页：
 * - 顶部全幅 Hero 背景图平滑过渡至 islandSurface；
 * - 左侧封面复用与海报墙一致的来源自适应比例（FC2 4:3，标准 2:3）；
 * - 右侧信息列采用 headlineMediumEmphasized 标题、零中点 MetaRow 与单一入口 SplitButtonLayout（播放 + 重新匹配/网盘定位）；
 * - 分季连体切换、分集横向卡片与 Piko 分段容器播放版本列表（Surface + Row + segmentedShapes）。
 */
@Composable
fun LibraryWorkDetailScreen(
    detail: LibraryWorkDetail,
    isSpoilerBlurred: Boolean,
    onBackClick: () -> Unit,
    onPlayVersion: (unitKey: String?, version: LibraryWorkVersionItem) -> Unit,
    onRematchMetadata: () -> Unit,
    onLocateInDrive: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val seasons = remember(detail.units) { resolveWorkSeasons(detail.units) }
    var selectedSeason by rememberSaveable(detail.workKey) { mutableStateOf(seasons.firstOrNull()) }
    val seasonUnits = remember(detail.units, selectedSeason) {
        resolveUnitsForSeason(detail.units, selectedSeason)
    }
    var selectedUnitKey by rememberSaveable(detail.workKey) {
        mutableStateOf(detail.resumeUnitKey ?: detail.units.firstOrNull()?.unitKey)
    }
    val availableVersions = remember(detail, selectedUnitKey) {
        resolveVersionsForSelection(detail, selectedUnitKey)
    }
    var selectedVersionId by rememberSaveable(detail.workKey, selectedUnitKey) {
        mutableStateOf(
            detail.resumeVersionId?.takeIf { id -> availableVersions.any { it.versionId == id } }
                ?: availableVersions.firstOrNull { it.isRecommended }?.versionId
                ?: availableVersions.firstOrNull()?.versionId,
        )
    }
    val primaryPlayTarget = remember(detail, selectedUnitKey, selectedVersionId) {
        resolvePrimaryPlayTarget(detail, selectedUnitKey, selectedVersionId)
    }

    var contentWidthPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val wide = with(density) { contentWidthPx.toDp() >= DetailWideBreakpoint }
    val scrollState = rememberScrollState()

    PikoScaffold(
        modifier = modifier.fillMaxSize(),
        island = IslandPage(header = {
            TooltipIconButton(
                icon = Icons.AutoMirrored.Outlined.ArrowBack,
                label = tr("返回媒体库", "Back to library", "ライブラリに戻る", "라이브러리로 돌아가기", "返回媒體庫"),
                onClick = onBackClick,
                modifier = Modifier.captionExclusion(),
            )
            IslandTitle(detail.title)
            IslandHeaderSpace()
        }),
        topBar = {
            PikoTopBar(
                title = detail.title,
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = tr("返回", "Back", "戻る", "뒤로", "返回"),
                        )
                    }
                },
                actions = emptyList(),
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .onSizeChanged { if (it.width > 0) contentWidthPx = it.width },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState),
            ) {
                WorkHeroSection(
                    detail = detail,
                    primaryPlayTarget = primaryPlayTarget,
                    isSpoilerBlurred = isSpoilerBlurred,
                    wide = wide,
                    onPlayClick = {
                        primaryPlayTarget.version?.let { version ->
                            onPlayVersion(primaryPlayTarget.unitKey, version)
                        }
                    },
                    onRematchMetadata = onRematchMetadata,
                    onLocateInDrive = onLocateInDrive,
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = if (wide) 28.dp else 16.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    if (!detail.overview.isNullOrBlank()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SectionHeading(tr("简介", "Overview", "あらすじ", "줄거리", "簡介"))
                            Text(
                                text = detail.overview,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (detail.actors.isNotEmpty()) {
                        WorkActorsSection(actors = detail.actors)
                    }

                    if (detail.units.isNotEmpty()) {
                        WorkUnitSelectorSection(
                            seasons = seasons,
                            selectedSeason = selectedSeason,
                            onSelectSeason = { season ->
                                selectedSeason = season
                                val nextUnits = resolveUnitsForSeason(detail.units, season)
                                if (nextUnits.none { it.unitKey == selectedUnitKey }) {
                                    selectedUnitKey = nextUnits.firstOrNull()?.unitKey
                                }
                            },
                            units = seasonUnits,
                            selectedUnitKey = selectedUnitKey,
                            isSpoilerBlurred = isSpoilerBlurred,
                            onSelectUnit = { unit -> selectedUnitKey = unit.unitKey },
                        )
                    }

                    if (availableVersions.isNotEmpty()) {
                        WorkVersionSwitcherSection(
                            versions = availableVersions,
                            selectedVersionId = primaryPlayTarget.version?.versionId,
                            onSelectVersion = { version -> selectedVersionId = version.versionId },
                        )
                    }

                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }
}

@Composable
private fun WorkHeroSection(
    detail: LibraryWorkDetail,
    primaryPlayTarget: PrimaryPlayTarget,
    isSpoilerBlurred: Boolean,
    wide: Boolean,
    onPlayClick: () -> Unit,
    onRematchMetadata: () -> Unit,
    onLocateInDrive: () -> Unit,
) {
    val surfaceFade = MaterialTheme.colorScheme.islandSurface
    val artworkSpec = remember(detail) { detail.resolveArtworkSpec() }
    val coverWidth = when {
        wide && artworkSpec.isLandscape -> 264.dp
        wide -> 184.dp
        artworkSpec.isLandscape -> 160.dp
        else -> 116.dp
    }

    Box(modifier = Modifier.fillMaxWidth()) {
        LibraryBackdropArtwork(
            backdropUrl = detail.backdropUrl.nonBlankArtwork() ?: detail.posterUrl.nonBlankArtwork(),
            isSpoilerBlurred = isSpoilerBlurred,
            fadeToColor = surfaceFade,
            stableId = "${detail.workKey}:backdrop",
            modifier = Modifier
                .fillMaxWidth()
                .height(if (wide) 316.dp else 228.dp),
        )

        if (wide) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp, vertical = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                LibraryPosterArtwork(
                    title = detail.title,
                    primaryUrl = artworkSpec.primaryUrl,
                    fallbackUrl = artworkSpec.fallbackUrl,
                    collageThumbnails = detail.collageThumbnails,
                    isUnscrapedCollection = detail.isUnscrapedCollection,
                    isSpoilerBlurred = isSpoilerBlurred,
                    shape = MaterialTheme.shapes.largeIncreased,
                    stableId = detail.workKey,
                    modifier = Modifier
                        .width(coverWidth)
                        .aspectRatio(artworkSpec.aspectRatio),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    HeroTitleAndMeta(detail = detail, wide = true)
                    PrimaryActionSplitButton(
                        target = primaryPlayTarget,
                        onPlayClick = onPlayClick,
                        onRematchMetadata = onRematchMetadata,
                        onLocateInDrive = onLocateInDrive,
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    LibraryPosterArtwork(
                        title = detail.title,
                        primaryUrl = artworkSpec.primaryUrl,
                        fallbackUrl = artworkSpec.fallbackUrl,
                        collageThumbnails = detail.collageThumbnails,
                        isUnscrapedCollection = detail.isUnscrapedCollection,
                        isSpoilerBlurred = isSpoilerBlurred,
                        shape = MaterialTheme.shapes.large,
                        stableId = detail.workKey,
                        modifier = Modifier
                            .width(coverWidth)
                            .aspectRatio(artworkSpec.aspectRatio),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HeroTitleAndMeta(detail = detail, wide = false)
                    }
                }
                PrimaryActionSplitButton(
                    target = primaryPlayTarget,
                    onPlayClick = onPlayClick,
                    onRematchMetadata = onRematchMetadata,
                    onLocateInDrive = onLocateInDrive,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HeroTitleAndMeta(
    detail: LibraryWorkDetail,
    wide: Boolean,
) {
    Text(
        text = detail.title,
        style = if (wide) {
            MaterialTheme.typography.headlineMediumEmphasized
        } else {
            MaterialTheme.typography.headlineSmallEmphasized
        },
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
    if (!detail.originalTitle.isNullOrBlank() && detail.originalTitle != detail.title) {
        Text(
            text = detail.originalTitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }

    val primaryMetaParts = remember(detail) {
        buildList {
            detail.releaseYear?.takeIf { it.isNotBlank() }?.let(::add)
            detail.studio?.takeIf { it.isNotBlank() }?.let(::add)
            detail.series?.takeIf { it.isNotBlank() && !it.equals(detail.studio, ignoreCase = true) }?.let(::add)
            if (detail.isUnscrapedCollection) {
                addAll(formatCollectionMediaParts(detail.videoCount, detail.imageCount))
            }
        }
    }
    if (primaryMetaParts.isNotEmpty()) {
        MetaRow(
            parts = primaryMetaParts,
            style = MaterialTheme.typography.labelLarge.tabular,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    val tagLabels = remember(detail, primaryMetaParts) {
        val used = primaryMetaParts.mapTo(HashSet()) { it.lowercase() }
        detail.tags
            .map { it.trim() }
            .filter { it.isNotEmpty() && used.add(it.lowercase()) }
            .take(6)
    }
    if (tagLabels.isNotEmpty()) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            tagLabels.forEach { text ->
                MetadataPill(text = text)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PrimaryActionSplitButton(
    target: PrimaryPlayTarget,
    onPlayClick: () -> Unit,
    onRematchMetadata: () -> Unit,
    onLocateInDrive: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val reduced = LocalPikoMotion.current.reduced
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "detail_play_split_chevron",
    )
    val isEInk = LocalAppearance.current.isEInk
    val primaryColors = if (isEInk) {
        ButtonDefaults.buttonColors(
            containerColor = Color.Black,
            contentColor = Color.White,
        )
    } else {
        ButtonDefaults.buttonColors()
    }

    Box(modifier = modifier) {
        SplitButtonLayout(
            leadingButton = {
                SplitButtonDefaults.LeadingButton(
                    onClick = onPlayClick,
                    enabled = target.version != null,
                    colors = primaryColors,
                    contentPadding = PaddingValues(start = 18.dp, end = 16.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(text = target.label, maxLines = 1)
                }
            },
            trailingButton = {
                SplitButtonDefaults.TrailingButton(
                    checked = expanded,
                    onCheckedChange = { expanded = it },
                    colors = primaryColors,
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.KeyboardArrowDown,
                        contentDescription = tr("更多操作", "More actions", "その他の操作", "추가 작업", "更多操作"),
                        modifier = Modifier
                            .size(20.dp)
                            .rotate(if (reduced) (if (expanded) 180f else 0f) else chevronRotation),
                    )
                }
            },
        )

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            DropdownMenuItem(
                text = {
                    Text(tr("重新匹配元数据", "Rematch metadata", "メタデータを再照合", "메타데이터 다시 일치", "重新比對中繼資料"))
                },
                leadingIcon = { Icon(Icons.Outlined.AutoFixHigh, contentDescription = null) },
                onClick = {
                    expanded = false
                    onRematchMetadata()
                },
            )
            DropdownMenuItem(
                text = {
                    Text(tr("在网盘中定位", "Show in Drive", "ドライブで表示", "드라이브에서 위치 보기", "在雲端硬碟中定位"))
                },
                leadingIcon = { Icon(Icons.Outlined.FolderOpen, contentDescription = null) },
                onClick = {
                    expanded = false
                    onLocateInDrive()
                },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkActorsSection(actors: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionHeading(tr("演职人员", "Cast & Crew", "出演者", "출연진", "演職人員"))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            actors.forEach { actor ->
                MetadataPill(text = actor, leadingPerson = true)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun WorkUnitSelectorSection(
    seasons: List<Int>,
    selectedSeason: Int?,
    onSelectSeason: (Int) -> Unit,
    units: List<LibraryWorkUnitItem>,
    selectedUnitKey: String?,
    isSpoilerBlurred: Boolean,
    onSelectUnit: (LibraryWorkUnitItem) -> Unit,
) {
    val isEInk = LocalAppearance.current.isEInk
    val colors = MaterialTheme.colorScheme
    val borderColor = colors.islandBorderColor
    val rowState = rememberLazyListState()

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionHeading(tr("选集与分盘", "Episodes & Parts", "エピソードとパート", "회차 및 파트", "選集與分盤"))

        if (seasons.size > 1) {
            val seasonScroll = rememberScrollState()
            val toggleColors = OutlinedToggleButtonDefaults.colors(
                containerColor = if (isEInk) Color.White else Color.Transparent,
                contentColor = if (isEInk) Color.Black else colors.onSurfaceVariant,
                checkedContainerColor = if (isEInk) Color.Black else colors.secondaryContainer,
                checkedContentColor = if (isEInk) Color.White else colors.onSecondaryContainer,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalWheelScrollsRow(seasonScroll)
                    .horizontalScroll(seasonScroll)
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                seasons.forEachIndexed { index, season ->
                    val active = season == selectedSeason
                    OutlinedToggleButton(
                        checked = active,
                        onCheckedChange = { if (!active) onSelectSeason(season) },
                        shapes = connectedToggleShapes(index, seasons.size),
                        colors = toggleColors,
                        border = if (isEInk) {
                            BorderStroke(1.dp, Color.Black)
                        } else {
                            OutlinedToggleButtonDefaults.border(enabled = true, checked = active)
                        },
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                        modifier = Modifier.heightIn(min = 36.dp),
                    ) {
                        Text(
                            text = formatSeasonLabel(season),
                            style = MaterialTheme.typography.labelLarge.tabular,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        LazyRow(
            state = rowState,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .verticalWheelScrollsRow(rowState),
        ) {
            items(items = units, key = { it.unitKey }) { unit ->
                val isSelected = unit.unitKey == selectedUnitKey
                val shape = MaterialTheme.shapes.large
                val containerColor = when {
                    isEInk -> Color.White
                    isSelected -> colors.secondaryContainer
                    else -> colors.surfaceContainerLow
                }
                val stroke = when {
                    isSelected -> BorderStroke(1.5.dp, colors.primary)
                    borderColor != null -> BorderStroke(1.dp, borderColor)
                    else -> null
                }
                Surface(
                    shape = shape,
                    color = containerColor,
                    border = stroke,
                    modifier = Modifier
                        .width(204.dp)
                        .clip(shape)
                        .clickable { onSelectUnit(unit) },
                ) {
                    Column {
                        if (unit.thumbnailUrl != null) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(16f / 9f),
                            ) {
                                SpoilerThumbnail(
                                    model = unit.thumbnailUrl,
                                    isBlurred = isSpoilerBlurred,
                                    blur = ListSpoilerBlur,
                                    showBlurIcon = true,
                                    modifier = Modifier.fillMaxSize(),
                                )
                                if (unit.watchProgress > 0.01f) {
                                    WatchProgressStrip(
                                        progress = unit.watchProgress.coerceIn(0f, 1f),
                                        modifier = Modifier.align(Alignment.BottomCenter),
                                    )
                                }
                            }
                        }
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            val badge = remember(unit) { formatUnitBadge(unit) }
                            val displayTitle = remember(unit, badge) { resolveUnitDisplayTitle(unit, badge) }
                            if (displayTitle != null) {
                                MetaRow(
                                    parts = listOfNotNull(badge, unit.durationLabel),
                                    style = MaterialTheme.typography.labelSmall.tabular,
                                    color = if (isSelected && !isEInk) {
                                        colors.onSecondaryContainer
                                    } else {
                                        colors.onSurfaceVariant
                                    },
                                )
                                Text(
                                    text = displayTitle,
                                    style = MaterialTheme.typography.titleSmallEmphasized,
                                    color = if (isSelected && !isEInk) {
                                        colors.onSecondaryContainer
                                    } else {
                                        colors.onSurface
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            } else {
                                Text(
                                    text = badge,
                                    style = MaterialTheme.typography.titleSmallEmphasized,
                                    color = if (isSelected && !isEInk) {
                                        colors.onSecondaryContainer
                                    } else {
                                        colors.onSurface
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (!unit.durationLabel.isNullOrBlank()) {
                                    MetaRow(
                                        parts = listOf(unit.durationLabel),
                                        style = MaterialTheme.typography.labelSmall.tabular,
                                        color = if (isSelected && !isEInk) {
                                            colors.onSecondaryContainer
                                        } else {
                                            colors.onSurfaceVariant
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

/**
 * 只读多版本切换器：采用 Piko 分段容器（Surface + Row + ListItemDefaults.segmentedShapes），
 * 零分割线、2.dp 间距，严禁在此提供删除或清理入口。
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun WorkVersionSwitcherSection(
    versions: List<LibraryWorkVersionItem>,
    selectedVersionId: String?,
    onSelectVersion: (LibraryWorkVersionItem) -> Unit,
) {
    val isEInk = LocalAppearance.current.isEInk
    val colors = MaterialTheme.colorScheme
    val borderColor = colors.islandBorderColor
    val isMultiVersion = versions.size > 1

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionHeading(
            if (isMultiVersion) {
                tr("播放版本", "Versions", "再生バージョン", "재생 버전", "播放版本")
            } else {
                tr("媒体文件", "Media file", "メディアファイル", "미디어 파일", "媒體檔案")
            },
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            versions.forEachIndexed { index, version ->
                val isSelected = isMultiVersion && version.versionId == selectedVersionId
                val shape = ListItemDefaults.segmentedShapes(
                    index = index,
                    count = versions.size,
                ).shape
                val containerColor = when {
                    isEInk -> Color.White
                    isSelected -> colors.secondaryContainer
                    else -> colors.surfaceContainerLow
                }
                val stroke = when {
                    isSelected -> BorderStroke(1.5.dp, colors.primary)
                    isEInk -> BorderStroke(1.dp, colors.outline)
                    borderColor != null -> BorderStroke(1.dp, borderColor)
                    else -> null
                }
                Surface(
                    shape = shape,
                    color = containerColor,
                    border = stroke,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .then(if (isMultiVersion) Modifier.clickable { onSelectVersion(version) } else Modifier),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.VideoFile,
                            contentDescription = null,
                            tint = if (isSelected) {
                                colors.primary
                            } else {
                                colors.onSurfaceVariant
                            },
                            modifier = Modifier.size(22.dp),
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val badges = remember(version) {
                                buildList {
                                    addAll(version.versionAttrs)
                                    if (version.role != LibraryVersionRole.MAIN) {
                                        add(version.role.label)
                                    }
                                    version.partIndex?.let { add("CD$it") }
                                    version.sizeLabel?.takeIf { it.isNotBlank() }?.let { add(it) }
                                }
                            }
                            if (badges.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    badges.forEach { badge ->
                                        MetadataPill(text = badge, compact = true)
                                    }
                                }
                            }
                            Text(
                                text = version.fileName,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isSelected && !isEInk) {
                                    colors.onSecondaryContainer
                                } else {
                                    colors.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (isSelected) {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = tr("已选择", "Selected", "選択中", "선택됨", "已選擇"),
                                tint = colors.primary,
                                modifier = Modifier.size(20.dp),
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
private fun SectionHeading(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMediumEmphasized,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
private fun MetadataPill(
    text: String,
    leadingPerson: Boolean = false,
    compact: Boolean = false,
) {
    val isEInk = LocalAppearance.current.isEInk
    val shape = RoundedCornerShape(8.dp)
    Surface(
        shape = shape,
        color = if (isEInk) Color.White else MaterialTheme.colorScheme.surfaceContainerHigh,
        border = if (isEInk) BorderStroke(1.dp, MaterialTheme.colorScheme.outline) else null,
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = if (compact) 8.dp else 10.dp,
                vertical = if (compact) 3.dp else 5.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leadingPerson) {
                Icon(
                    imageVector = Icons.Outlined.Person,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
            }
            Text(
                text = text,
                style = (if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium).tabular,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
