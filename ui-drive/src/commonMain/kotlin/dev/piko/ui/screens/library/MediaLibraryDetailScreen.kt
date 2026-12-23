package dev.piko.ui.screens.library

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.ui.components.BarItem
import dev.piko.ui.components.IslandHeaderSpace
import dev.piko.ui.components.IslandPage
import dev.piko.ui.components.IslandTitle
import dev.piko.ui.components.ListSpoilerBlur
import dev.piko.ui.components.MetaRow
import dev.piko.ui.components.PikoScaffold
import dev.piko.ui.components.PikoTopBar
import dev.piko.ui.components.PinnedPriority
import dev.piko.ui.components.SpoilerThumbnail
import dev.piko.ui.components.TooltipIconButton
import dev.piko.ui.components.WatchProgressStrip
import dev.piko.ui.components.verticalWheelScrollsRow
import dev.piko.ui.platform.captionExclusion
import dev.piko.ui.theme.LocalAppearance
import dev.piko.ui.theme.isEInk
import dev.piko.ui.theme.islandBorderColor
import dev.piko.ui.theme.islandSurface
import dev.piko.ui.theme.tabular

private val DetailWideBreakpoint = 720.dp

/**
 * 沉浸式作品详情页：
 * - Hero 背景与海报卡片（严格遵循防窥模糊模式）
 * - 元数据标签芯片（年份、厂牌、系列、标签、演员，零中点排版）
 * - 主填充按钮「立即播放 / 继续观看」
 * - 干净的分季 / 分集 / 分盘选择器与只读多版本切换器（4K / 中字等）
 * - 溢出菜单承载「重新匹配元数据」与唯一文件管理逃生舱「在网盘中定位」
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

    var overflowExpanded by remember { mutableStateOf(false) }
    var contentWidthPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val wide = with(density) { contentWidthPx.toDp() >= DetailWideBreakpoint }
    val scrollState = rememberScrollState()

    val overflowMenu: @Composable () -> Unit = {
        Box {
            TooltipIconButton(
                icon = Icons.Outlined.MoreVert,
                label = tr("更多操作", "More options", "その他の操作", "더 보기", "更多操作"),
                onClick = { overflowExpanded = true },
                modifier = Modifier.captionExclusion(),
            )
            DropdownMenu(
                expanded = overflowExpanded,
                onDismissRequest = { overflowExpanded = false },
            ) {
                DropdownMenuItem(
                    text = {
                        Text(tr("重新匹配元数据", "Rematch metadata", "メタデータを再照合", "메타데이터 다시 일치", "重新比對中繼資料"))
                    },
                    leadingIcon = { Icon(Icons.Outlined.AutoFixHigh, contentDescription = null) },
                    onClick = {
                        overflowExpanded = false
                        onRematchMetadata()
                    },
                )
                DropdownMenuItem(
                    text = {
                        Text(tr("在网盘中定位", "Show in Drive", "ドライブで表示", "드라이브에서 위치 보기", "在雲端硬碟中定位"))
                    },
                    leadingIcon = { Icon(Icons.Outlined.FolderOpen, contentDescription = null) },
                    onClick = {
                        overflowExpanded = false
                        onLocateInDrive()
                    },
                )
            }
        }
    }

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
            overflowMenu()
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
                actions = listOf(
                    BarItem(key = "detailOverflow", priority = PinnedPriority) {
                        overflowMenu()
                    },
                ),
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
) {
    val surfaceFade = MaterialTheme.colorScheme.islandSurface
    Box(modifier = Modifier.fillMaxWidth()) {
        LibraryBackdropArtwork(
            backdropUrl = detail.backdropUrl ?: detail.posterUrl,
            isSpoilerBlurred = isSpoilerBlurred,
            fadeToColor = surfaceFade,
            stableId = "${detail.workKey}:backdrop",
            modifier = Modifier
                .fillMaxWidth()
                .height(if (wide) 300.dp else 220.dp),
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
                    posterUrl = detail.posterUrl,
                    collageThumbnails = detail.collageThumbnails,
                    isUnscrapedCollection = detail.isUnscrapedCollection,
                    isSpoilerBlurred = isSpoilerBlurred,
                    stableId = detail.workKey,
                    modifier = Modifier
                        .width(176.dp)
                        .aspectRatio(2f / 3f),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    HeroTitleAndMeta(detail = detail)
                    PrimaryPlayButton(
                        target = primaryPlayTarget,
                        onClick = onPlayClick,
                        fillWidth = false,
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
                        posterUrl = detail.posterUrl,
                        collageThumbnails = detail.collageThumbnails,
                        isUnscrapedCollection = detail.isUnscrapedCollection,
                        isSpoilerBlurred = isSpoilerBlurred,
                        stableId = detail.workKey,
                        modifier = Modifier
                            .width(116.dp)
                            .aspectRatio(2f / 3f),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HeroTitleAndMeta(detail = detail)
                    }
                }
                PrimaryPlayButton(
                    target = primaryPlayTarget,
                    onClick = onPlayClick,
                    fillWidth = true,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HeroTitleAndMeta(detail: LibraryWorkDetail) {
    Text(
        text = detail.title,
        style = MaterialTheme.typography.headlineSmall,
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

    val chipLabels = remember(detail) { buildDetailMetadataChipLabels(detail) }
    if (chipLabels.isNotEmpty()) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            chipLabels.forEach { text ->
                MetadataPill(text = text)
            }
        }
    }
}

@Composable
private fun PrimaryPlayButton(
    target: PrimaryPlayTarget,
    onClick: () -> Unit,
    fillWidth: Boolean,
) {
    Button(
        onClick = onClick,
        enabled = target.version != null,
        shape = CircleShape,
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp),
        modifier = if (fillWidth) Modifier.fillMaxWidth() else Modifier,
    ) {
        Icon(
            imageVector = Icons.Filled.PlayArrow,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(text = target.label)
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
    val borderColor = MaterialTheme.colorScheme.islandBorderColor
    val rowState = rememberLazyListState()

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionHeading(tr("选集与分盘", "Episodes & Parts", "エピソードとパート", "회차 및 파트", "選集與分盤"))

        if (seasons.size > 1) {
            val seasonScroll = rememberScrollState()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalWheelScrollsRow(seasonScroll)
                    .horizontalScroll(seasonScroll),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                seasons.forEach { season ->
                    val active = season == selectedSeason
                    FilterChip(
                        selected = active,
                        onClick = { onSelectSeason(season) },
                        shape = if (active) CircleShape else RoundedCornerShape(12.dp),
                        leadingIcon = if (active) {
                            {
                                Icon(
                                    Icons.Filled.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(FilterChipDefaults.IconSize),
                                )
                            }
                        } else {
                            null
                        },
                        label = { Text(formatSeasonLabel(season), style = MaterialTheme.typography.labelLarge.tabular) },
                    )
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
                val shape = MaterialTheme.shapes.medium
                val containerColor = when {
                    isEInk -> Color.White
                    isSelected -> MaterialTheme.colorScheme.secondaryContainer
                    else -> MaterialTheme.colorScheme.surfaceContainerLow
                }
                val stroke = when {
                    isSelected -> BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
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
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isSelected && !isEInk) {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                                Text(
                                    text = displayTitle,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (isSelected && !isEInk) {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            } else {
                                Text(
                                    text = badge,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (isSelected && !isEInk) {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (!unit.durationLabel.isNullOrBlank()) {
                                    MetaRow(
                                        parts = listOf(unit.durationLabel),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isSelected && !isEInk) {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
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
 * 只读多版本切换器：供用户按画质、字幕或封装挑选播放版本，严禁在此提供删除或清理入口。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkVersionSwitcherSection(
    versions: List<LibraryWorkVersionItem>,
    selectedVersionId: String?,
    onSelectVersion: (LibraryWorkVersionItem) -> Unit,
) {
    val isEInk = LocalAppearance.current.isEInk
    val borderColor = MaterialTheme.colorScheme.islandBorderColor
    val isMultiVersion = versions.size > 1

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionHeading(
            if (isMultiVersion) {
                tr("播放版本", "Versions", "再生バージョン", "재생 버전", "播放版本")
            } else {
                tr("媒体文件", "Media file", "メディアファイル", "미디어 파일", "媒體檔案")
            },
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            versions.forEach { version ->
                val isSelected = isMultiVersion && version.versionId == selectedVersionId
                val shape = MaterialTheme.shapes.medium
                val containerColor = when {
                    isEInk -> Color.White
                    isSelected -> MaterialTheme.colorScheme.secondaryContainer
                    else -> MaterialTheme.colorScheme.surfaceContainerLow
                }
                val stroke = when {
                    isSelected -> BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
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
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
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
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (isSelected) {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = tr("已选择", "Selected", "選択中", "선택됨", "已選擇"),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeading(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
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
