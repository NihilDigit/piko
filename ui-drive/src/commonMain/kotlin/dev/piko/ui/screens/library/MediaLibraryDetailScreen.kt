package dev.piko.ui.screens.library

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Movie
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
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.LocalUriHandler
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
import dev.piko.ui.components.onPointerHover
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
    seriesMembers: List<LibrarySeriesMemberItem> = emptyList(),
    onSelectSeriesWork: ((workKey: String) -> Unit)? = null,
    onEnsureSeasonUnits: ((workKey: String, seasonNumber: Int) -> Unit)? = null,
) {
    val uriHandler = LocalUriHandler.current
    val openExternalUrl: (String) -> Unit = remember(uriHandler) {
        { url -> runCatching { uriHandler.openUri(url) } }
    }
    val seasons = remember(detail.units) { resolveWorkSeasons(detail.units) }
    var selectedSeason by rememberSaveable(detail.workKey) { mutableStateOf(seasons.firstOrNull()) }
    LaunchedEffect(detail.workKey, selectedSeason, onEnsureSeasonUnits) {
        onEnsureSeasonUnits?.invoke(detail.workKey, selectedSeason ?: 1)
    }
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
    val contentWidthDp = with(density) { contentWidthPx.toDp() }
    val wide = contentWidthDp >= DetailWideBreakpoint
    val episodeColumns = if (contentWidthDp >= 900.dp) 2 else 1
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
                    onOpenExternalUrl = openExternalUrl,
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = if (wide) 28.dp else 16.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    if (seriesMembers.size > 1 && onSelectSeriesWork != null) {
                        WorkSeriesSwitcherSection(
                            seriesMembers = seriesMembers,
                            activeWorkKey = detail.workKey,
                            isSpoilerBlurred = isSpoilerBlurred,
                            columns = episodeColumns,
                            onSelectSeriesWork = onSelectSeriesWork,
                        )
                    }

                    if (!wide && !detail.overview.isNullOrBlank()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SectionHeading(tr("简介", "Overview", "あらすじ", "줄거리", "簡介"))
                            Text(
                                text = detail.overview,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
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
                            wide = wide,
                            columns = episodeColumns,
                            onSelectUnit = { unit ->
                                selectedUnitKey = unit.unitKey
                                val unitVersions = resolveVersionsForSelection(detail, unit.unitKey)
                                val targetVersion = unitVersions.firstOrNull { it.isRecommended }
                                    ?: unitVersions.firstOrNull()
                                if (targetVersion != null) {
                                    selectedVersionId = targetVersion.versionId
                                    onPlayVersion(unit.unitKey, targetVersion)
                                }
                            },
                        )
                    }

                    if (detail.actors.isNotEmpty()) {
                        WorkActorsSection(
                            workKey = detail.workKey,
                            providerId = detail.providerId,
                            actors = detail.actors,
                            onOpenExternalUrl = openExternalUrl,
                        )
                    }

                    if (availableVersions.isNotEmpty()) {
                        WorkVersionSwitcherSection(
                            workKey = detail.workKey,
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
    onOpenExternalUrl: (String) -> Unit,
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
            var overviewExpanded by rememberSaveable(detail.workKey) { mutableStateOf(false) }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp, vertical = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalAlignment = Alignment.Top,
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
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    HeroTitleAndMeta(
                        detail = detail,
                        wide = true,
                        onOpenExternalUrl = onOpenExternalUrl,
                    )
                    if (!detail.overview.isNullOrBlank()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = detail.overview,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = if (overviewExpanded) Int.MAX_VALUE else 4,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { overviewExpanded = !overviewExpanded },
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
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
                        HeroTitleAndMeta(
                            detail = detail,
                            wide = false,
                            onOpenExternalUrl = onOpenExternalUrl,
                        )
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
    onOpenExternalUrl: (String) -> Unit,
) {
    val workExternalUrl = remember(detail.workKey, detail.providerId) {
        buildExternalMetadataUrl(detail.workKey, detail.providerId)
    }
    val providerLabel = remember(detail.workKey, detail.providerId) {
        providerDisplayLabel(detail.workKey, detail.providerId)
    }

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
        modifier = if (workExternalUrl != null) {
            Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable { onOpenExternalUrl(workExternalUrl) }
        } else {
            Modifier
        },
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
    if (tagLabels.isNotEmpty() || (providerLabel != null && workExternalUrl != null)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (providerLabel != null && workExternalUrl != null) {
                MetadataPill(
                    text = providerLabel,
                    trailingExternal = true,
                    onClick = { onOpenExternalUrl(workExternalUrl) },
                )
            }
            tagLabels.forEach { text ->
                val tagUrl = remember(detail.workKey, detail.providerId, text) {
                    buildExternalTagUrl(detail.workKey, detail.providerId, text)
                }
                MetadataPill(
                    text = text,
                    onClick = tagUrl?.let { url -> { onOpenExternalUrl(url) } },
                )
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

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun WorkSeriesSwitcherSection(
    seriesMembers: List<LibrarySeriesMemberItem>,
    activeWorkKey: String,
    isSpoilerBlurred: Boolean,
    columns: Int,
    onSelectSeriesWork: (String) -> Unit,
) {
    val isEInk = LocalAppearance.current.isEInk
    val colors = MaterialTheme.colorScheme
    val borderColor = colors.islandBorderColor
    val useCardGrid = seriesMembers.size > 4 || seriesMembers.any { it.title.length > 18 }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionHeading(tr("系列条目", "Series entries", "シリーズ作品", "시리즈 작품", "系列條目"))
        if (!useCardGrid) {
            val scrollState = rememberScrollState()
            val toggleColors = OutlinedToggleButtonDefaults.colors(
                containerColor = if (isEInk) Color.White else Color.Transparent,
                contentColor = if (isEInk) Color.Black else colors.onSurfaceVariant,
                checkedContainerColor = if (isEInk) Color.Black else colors.secondaryContainer,
                checkedContentColor = if (isEInk) Color.White else colors.onSecondaryContainer,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalWheelScrollsRow(scrollState)
                    .horizontalScroll(scrollState)
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                seriesMembers.forEachIndexed { index, member ->
                    val active = member.workKey == activeWorkKey
                    OutlinedToggleButton(
                        checked = active,
                        onCheckedChange = { if (!active) onSelectSeriesWork(member.workKey) },
                        shapes = connectedToggleShapes(index, seriesMembers.size),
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
                            text = member.title,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        } else {
            val effectiveColumns = columns.coerceAtLeast(1)
            val rows = remember(seriesMembers, effectiveColumns) { seriesMembers.chunked(effectiveColumns) }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                rows.forEach { rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        rowItems.forEach { member ->
                            val active = member.workKey == activeWorkKey
                            var hovered by remember(member.workKey) { mutableStateOf(false) }
                            val shape = MaterialTheme.shapes.large
                            val containerColor = when {
                                isEInk -> Color.White
                                active -> colors.secondaryContainer.copy(alpha = 0.72f)
                                hovered -> colors.surfaceContainer
                                else -> colors.surfaceContainerLow
                            }
                            val stroke = when {
                                active -> BorderStroke(1.5.dp, colors.primary)
                                isEInk -> BorderStroke(1.dp, colors.outline)
                                borderColor != null -> BorderStroke(1.dp, borderColor)
                                else -> null
                            }
                            val metaParts = remember(member) {
                                buildList {
                                    member.year?.takeIf { it.isNotBlank() }?.let(::add)
                                    if (member.episodeCount > 1) {
                                        add(
                                            tr(
                                                "共 ${member.episodeCount} 集",
                                                "${member.episodeCount} eps",
                                                "全 ${member.episodeCount} 話",
                                                "총 ${member.episodeCount}화",
                                                "共 ${member.episodeCount} 集",
                                            ),
                                        )
                                    }
                                }
                            }
                            Surface(
                                shape = shape,
                                color = containerColor,
                                border = stroke,
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(shape)
                                    .onPointerHover { hovered = it }
                                    .clickable { if (!active) onSelectSeriesWork(member.workKey) },
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .width(116.dp)
                                            .aspectRatio(3f / 2f)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(if (isEInk) Color.White else colors.surfaceContainerHigh),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (member.thumbnailUrl != null) {
                                            SpoilerThumbnail(
                                                model = member.thumbnailUrl,
                                                isBlurred = isSpoilerBlurred,
                                                blur = ListSpoilerBlur,
                                                showBlurIcon = true,
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                        } else {
                                            Icon(
                                                imageVector = Icons.Outlined.Movie,
                                                contentDescription = null,
                                                tint = colors.onSurfaceVariant.copy(alpha = 0.55f),
                                                modifier = Modifier.size(24.dp),
                                            )
                                        }
                                    }
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 66.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = member.title,
                                            style = MaterialTheme.typography.titleSmallEmphasized,
                                            color = if (active && !isEInk) {
                                                colors.onSecondaryContainer
                                            } else {
                                                colors.onSurface
                                            },
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (metaParts.isNotEmpty()) {
                                            MetaRow(
                                                parts = metaParts,
                                                style = MaterialTheme.typography.labelSmall.tabular,
                                                color = if (active && !isEInk) {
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
                        repeat(effectiveColumns - rowItems.size) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkActorsSection(
    workKey: String,
    providerId: String?,
    actors: List<String>,
    onOpenExternalUrl: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionHeading(tr("演职人员", "Cast & Crew", "出演者", "출연진", "演職人員"))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            actors.forEach { actor ->
                val personUrl = remember(workKey, providerId, actor) {
                    buildExternalPersonUrl(workKey, providerId, actor)
                }
                MetadataPill(
                    text = actor,
                    leadingPerson = true,
                    onClick = personUrl?.let { url -> { onOpenExternalUrl(url) } },
                )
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
    wide: Boolean,
    columns: Int = 1,
    onSelectUnit: (LibraryWorkUnitItem) -> Unit,
) {
    val isEInk = LocalAppearance.current.isEInk
    val colors = MaterialTheme.colorScheme
    val borderColor = colors.islandBorderColor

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

        val effectiveColumns = columns.coerceAtLeast(1)
        val unitRows = remember(units, effectiveColumns) { units.chunked(effectiveColumns) }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            unitRows.forEach { rowUnits ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    rowUnits.forEach { unit ->
                        WorkEpisodeRowCard(
                            unit = unit,
                            isSelected = unit.unitKey == selectedUnitKey,
                            isSpoilerBlurred = isSpoilerBlurred,
                            wide = wide,
                            twoColumn = effectiveColumns > 1,
                            isEInk = isEInk,
                            borderColor = borderColor,
                            onClick = { onSelectUnit(unit) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    repeat(effectiveColumns - rowUnits.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun WorkEpisodeRowCard(
    unit: LibraryWorkUnitItem,
    isSelected: Boolean,
    isSpoilerBlurred: Boolean,
    wide: Boolean,
    twoColumn: Boolean,
    isEInk: Boolean,
    borderColor: Color?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    var hovered by remember(unit.unitKey) { mutableStateOf(false) }
    val shape = MaterialTheme.shapes.large
    val containerColor = when {
        isEInk -> Color.White
        isSelected -> colors.secondaryContainer.copy(alpha = 0.72f)
        hovered -> colors.surfaceContainer
        else -> colors.surfaceContainerLow
    }
    val stroke = when {
        isSelected -> BorderStroke(1.5.dp, colors.primary)
        isEInk -> BorderStroke(1.dp, colors.outline)
        borderColor != null -> BorderStroke(1.dp, borderColor)
        else -> null
    }
    val thumbWidth = when {
        twoColumn -> 160.dp
        wide -> 184.dp
        else -> 128.dp
    }
    val badge = remember(unit) { formatUnitBadge(unit) }
    val displayTitle = remember(unit, badge) { resolveUnitDisplayTitle(unit, badge) }
    val metaParts = remember(unit, badge) {
        buildList {
            add(badge)
            unit.airDate?.takeIf { it.isNotBlank() }?.let(::add)
            unit.durationLabel?.takeIf { it.isNotBlank() }?.let(::add)
        }
    }

    Surface(
        shape = shape,
        color = containerColor,
        border = stroke,
        modifier = modifier
            .clip(shape)
            .onPointerHover { hovered = it }
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .width(thumbWidth)
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (isEInk) Color.White else colors.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                if (unit.thumbnailUrl != null) {
                    SpoilerThumbnail(
                        model = unit.thumbnailUrl,
                        isBlurred = isSpoilerBlurred,
                        blur = ListSpoilerBlur,
                        showBlurIcon = true,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Outlined.Movie,
                        contentDescription = null,
                        tint = colors.onSurfaceVariant.copy(alpha = 0.55f),
                        modifier = Modifier.size(28.dp),
                    )
                }

                if (hovered || isSelected) {
                    Surface(
                        shape = CircleShape,
                        color = if (isEInk) Color.Black else Color.Black.copy(alpha = 0.62f),
                        contentColor = Color.White,
                        modifier = Modifier.size(34.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Filled.PlayArrow,
                                contentDescription = tr("播放", "Play", "再生", "재생", "播放"),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }

                if (unit.watchProgress > 0.01f) {
                    WatchProgressStrip(
                        progress = unit.watchProgress.coerceIn(0f, 1f),
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = if (twoColumn) 86.dp else 0.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MetaRow(
                    parts = metaParts,
                    style = MaterialTheme.typography.labelSmall.tabular,
                    color = if (isSelected && !isEInk) {
                        colors.onSecondaryContainer
                    } else {
                        colors.onSurfaceVariant
                    },
                )
                Text(
                    text = displayTitle ?: badge,
                    style = MaterialTheme.typography.titleSmallEmphasized,
                    color = if (isSelected && !isEInk) {
                        colors.onSecondaryContainer
                    } else {
                        colors.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!unit.overview.isNullOrBlank()) {
                    Text(
                        text = unit.overview,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isSelected && !isEInk) {
                            colors.onSecondaryContainer.copy(alpha = 0.85f)
                        } else {
                            colors.onSurfaceVariant
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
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
    workKey: String,
    versions: List<LibraryWorkVersionItem>,
    selectedVersionId: String?,
    onSelectVersion: (LibraryWorkVersionItem) -> Unit,
) {
    val isEInk = LocalAppearance.current.isEInk
    val colors = MaterialTheme.colorScheme
    val borderColor = colors.islandBorderColor
    val isMultiVersion = versions.size > 1
    var expanded by rememberSaveable(workKey) { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "detail_media_files_chevron",
    )

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val headerShape = MaterialTheme.shapes.large
        Surface(
            shape = headerShape,
            color = if (isEInk) Color.White else colors.surfaceContainerLow,
            border = if (isEInk) {
                BorderStroke(1.dp, colors.outline)
            } else {
                borderColor?.let { BorderStroke(1.dp, it) }
            },
            modifier = Modifier
                .fillMaxWidth()
                .clip(headerShape)
                .clickable { expanded = !expanded },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Outlined.VideoFile,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = if (isMultiVersion) {
                        tr("播放版本与媒体文件", "Versions & files", "バージョンとファイル", "버전 및 파일", "播放版本與媒體檔案")
                    } else {
                        tr("媒体文件", "Media files", "メディアファイル", "미디어 파일", "媒體檔案")
                    },
                    style = MaterialTheme.typography.titleSmallEmphasized,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                MetadataPill(text = "${versions.size}", compact = true)
                Icon(
                    imageVector = Icons.Outlined.KeyboardArrowDown,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier
                        .size(20.dp)
                        .rotate(if (LocalPikoMotion.current.reduced) (if (expanded) 180f else 0f) else chevronRotation),
                )
            }
        }
        AnimatedVisibility(visible = expanded) {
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
    trailingExternal: Boolean = false,
    compact: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val isEInk = LocalAppearance.current.isEInk
    val shape = RoundedCornerShape(8.dp)
    val containerColor = when {
        isEInk -> Color.White
        trailingExternal -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = when {
        isEInk -> Color.Black
        trailingExternal -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = shape,
        color = containerColor,
        border = if (isEInk) BorderStroke(1.dp, MaterialTheme.colorScheme.outline) else null,
        modifier = if (onClick != null) {
            Modifier.clip(shape).clickable(onClick = onClick)
        } else {
            Modifier
        },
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
                    tint = contentColor,
                    modifier = Modifier.size(14.dp),
                )
            }
            Text(
                text = text,
                style = (if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium).tabular,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (trailingExternal) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }
}
