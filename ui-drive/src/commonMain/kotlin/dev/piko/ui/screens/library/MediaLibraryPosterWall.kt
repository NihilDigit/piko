package dev.piko.ui.screens.library

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FolderCopy
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SearchOff
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.ViewCarousel
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedToggleButton
import androidx.compose.material3.OutlinedToggleButtonDefaults
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.SplitButtonDefaults
import androidx.compose.material3.SplitButtonLayout
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.carousel.CarouselDefaults
import androidx.compose.material3.carousel.HorizontalMultiBrowseCarousel
import androidx.compose.material3.carousel.rememberCarouselState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.shared.library.LibrarySection
import dev.piko.ui.adaptive.isDesktopLayout
import dev.piko.ui.components.BarItem
import dev.piko.ui.components.IslandHeaderSpace
import dev.piko.ui.components.IslandPage
import dev.piko.ui.components.IslandTab
import dev.piko.ui.components.IslandTitle
import dev.piko.ui.components.MetaRow
import dev.piko.ui.components.PikoEmptyState
import dev.piko.ui.components.PikoLoadingIndicator
import dev.piko.ui.components.PikoScaffold
import dev.piko.ui.components.PikoTopBar
import dev.piko.ui.components.PinnedPriority
import dev.piko.ui.components.PosterSpoilerBlur
import dev.piko.ui.components.SpoilerThumbnail
import dev.piko.ui.components.TooltipIconButton
import dev.piko.ui.components.WatchProgressStrip
import dev.piko.ui.components.connectedToggleShapes
import dev.piko.ui.components.onPointerHover
import dev.piko.ui.components.verticalWheelScrollsRow
import dev.piko.ui.platform.captionExclusion
import dev.piko.ui.theme.LocalAppearance
import dev.piko.ui.theme.LocalFramed
import dev.piko.ui.theme.LocalPikoMotion
import dev.piko.ui.theme.LocalWindowVisible
import dev.piko.ui.theme.isEInk
import dev.piko.ui.theme.islandBorderColor
import dev.piko.ui.theme.tabular

/**
 * 沉浸式媒体资料库主入口：海报墙与作品详情页在同一沉浸空间内切换。
 * 严格按用户配置的媒体分区隔离展示，不混排全部目录。
 */
@Composable
fun MediaLibraryScreen(
    works: List<LibraryWorkCardItem>,
    detailFor: (workKey: String) -> LibraryWorkDetail?,
    isSpoilerBlurred: Boolean,
    sections: List<LibrarySection> = emptyList(),
    activeSectionId: String? = null,
    onSelectSection: (String) -> Unit = {},
    showCarousel: Boolean = false,
    onToggleCarousel: (Boolean) -> Unit = {},
    scanFeedback: LibraryScanFeedback? = null,
    onDismissScanFeedback: (() -> Unit)? = null,
    isLoading: Boolean = false,
    isScanning: Boolean = false,
    scanProgress: Pair<Int, Int>? = null,
    selectedWorkKey: String? = null,
    onSelectedWorkKeyChange: ((String?) -> Unit)? = null,
    onBackClick: (() -> Unit)? = null,
    onScanActiveSection: ((sectionId: String?) -> Unit)? = null,
    onScanAllSections: (() -> Unit)? = null,
    onCancelScan: (() -> Unit)? = null,
    onManageSections: (() -> Unit)? = null,
    onAddSection: (() -> Unit)? = null,
    onPlayVersion: (detail: LibraryWorkDetail, unitKey: String?, version: LibraryWorkVersionItem) -> Unit,
    onRematchMetadata: (detail: LibraryWorkDetail) -> Unit,
    onLocateInDrive: (fileId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var searchAllSections by rememberSaveable { mutableStateOf(false) }
    var internalSelectedWorkKey by rememberSaveable { mutableStateOf<String?>(null) }
    val activeWorkKey = if (onSelectedWorkKeyChange != null) selectedWorkKey else internalSelectedWorkKey
    val setActiveWorkKey: (String?) -> Unit = onSelectedWorkKeyChange ?: { internalSelectedWorkKey = it }

    LaunchedEffect(searchQuery) {
        if (searchQuery.isBlank() && searchAllSections) {
            searchAllSections = false
        }
    }

    val activeDetail = activeWorkKey?.let(detailFor)
    if (activeDetail != null) {
        BackHandler { setActiveWorkKey(null) }
        LibraryWorkDetailScreen(
            detail = activeDetail,
            isSpoilerBlurred = isSpoilerBlurred,
            onBackClick = { setActiveWorkKey(null) },
            onPlayVersion = { unitKey, version -> onPlayVersion(activeDetail, unitKey, version) },
            onRematchMetadata = { onRematchMetadata(activeDetail) },
            onLocateInDrive = {
                val targetId = activeDetail.locateFileId
                    ?: activeDetail.versions.firstOrNull()?.fileId
                    ?: activeDetail.units.firstOrNull()?.versions?.firstOrNull()?.fileId
                if (!targetId.isNullOrBlank()) {
                    onLocateInDrive(targetId)
                }
            },
            modifier = modifier,
        )
    } else {
        MediaLibraryPosterWall(
            works = works,
            sections = sections,
            activeSectionId = activeSectionId,
            onSelectSection = onSelectSection,
            searchQuery = searchQuery,
            onSearchQueryChange = { searchQuery = it },
            searchAllSections = searchAllSections,
            onSearchAllSectionsChange = { searchAllSections = it },
            showCarousel = showCarousel,
            onToggleCarousel = onToggleCarousel,
            isSpoilerBlurred = isSpoilerBlurred,
            scanFeedback = scanFeedback,
            onDismissScanFeedback = onDismissScanFeedback,
            isLoading = isLoading,
            isScanning = isScanning,
            scanProgress = scanProgress,
            onBackClick = onBackClick,
            onScanActiveSection = onScanActiveSection,
            onScanAllSections = onScanAllSections,
            onCancelScan = onCancelScan,
            onManageSections = onManageSections,
            onAddSection = onAddSection,
            onSelectWork = { setActiveWorkKey(it.workKey) },
            modifier = modifier,
        )
    }
}

/**
 * M3 Expressive 媒体库海报墙：
 * - 宽窗口使用 IslandTab 承接各媒体分区 + 页眉搜索框与 SplitButtonLayout；
 * - 窄窗口使用零分割线 PrimaryScrollableTabRow + PikoTopBar；
 * - 主体采用 LazyVerticalStaggeredGrid 按来源自适应 2:3 / 4:3 封面比例，顶部支持可选 M3E Carousel。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
@Composable
fun MediaLibraryPosterWall(
    works: List<LibraryWorkCardItem>,
    sections: List<LibrarySection>,
    activeSectionId: String?,
    onSelectSection: (String) -> Unit,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    searchAllSections: Boolean,
    onSearchAllSectionsChange: (Boolean) -> Unit,
    showCarousel: Boolean,
    onToggleCarousel: (Boolean) -> Unit,
    isSpoilerBlurred: Boolean,
    scanFeedback: LibraryScanFeedback? = null,
    onDismissScanFeedback: (() -> Unit)? = null,
    isLoading: Boolean = false,
    isScanning: Boolean = false,
    scanProgress: Pair<Int, Int>? = null,
    onBackClick: (() -> Unit)? = null,
    onScanActiveSection: ((sectionId: String?) -> Unit)? = null,
    onScanAllSections: (() -> Unit)? = null,
    onCancelScan: (() -> Unit)? = null,
    onManageSections: (() -> Unit)? = null,
    onAddSection: (() -> Unit)? = null,
    onSelectWork: (LibraryWorkCardItem) -> Unit,
    modifier: Modifier = Modifier,
    gridState: LazyStaggeredGridState = rememberLazyStaggeredGridState(),
) {
    val desktop = isDesktopLayout()
    val framed = LocalFramed.current
    var compactSearchOpen by rememberSaveable { mutableStateOf(false) }
    var compactOverflowOpen by remember { mutableStateOf(false) }

    val activeSection = remember(sections, activeSectionId) {
        resolveActiveSection(sections, activeSectionId)
    }
    val effectiveSectionId = activeSection?.id
    val filteredWorks = remember(works, effectiveSectionId, searchQuery, searchAllSections) {
        filterLibraryWorksBySection(
            works = works,
            activeSectionId = effectiveSectionId,
            query = searchQuery,
            searchAllSections = searchAllSections,
        )
    }
    val featuredWorks = remember(filteredWorks) {
        selectFeaturedCarouselWorks(filteredWorks)
    }
    val shouldShowCarousel = showCarousel && searchQuery.isBlank() && featuredWorks.size >= 3

    val titleText = tr("媒体库", "Media Library", "メディアライブラリ", "미디어 라이브러리", "媒體庫")

    BackHandler(enabled = !framed && (compactSearchOpen || searchQuery.isNotEmpty())) {
        if (searchQuery.isNotEmpty()) {
            onSearchQueryChange("")
        } else {
            compactSearchOpen = false
        }
    }

    val islandTabs: (@Composable androidx.compose.foundation.layout.RowScope.() -> Unit)? =
        if (sections.isNotEmpty()) {
            {
                val tabScroll = rememberScrollState()
                Row(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalWheelScrollsRow(tabScroll)
                        .horizontalScroll(tabScroll),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    sections.forEachIndexed { index, section ->
                        val active = section.id == effectiveSectionId
                        val nextActive = sections.getOrNull(index + 1)?.id == effectiveSectionId
                        IslandTab(
                            active = active,
                            first = index == 0,
                            showDivider = index < sections.lastIndex && !nextActive,
                            onClick = { onSelectSection(section.id) },
                            modifier = Modifier.captionExclusion(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = sectionKindIcon(section.kind, selected = active),
                                    contentDescription = null,
                                    tint = if (active) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = section.displayName,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (active) {
                                        MaterialTheme.colorScheme.onSurface
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                if (onManageSections != null) {
                    Spacer(Modifier.width(4.dp))
                    TooltipIconButton(
                        icon = Icons.Outlined.Add,
                        label = tr("管理媒体分区", "Manage media sections", "メディアセクションを管理", "미디어 섹션 관리", "管理媒體分區"),
                        onClick = onManageSections,
                        modifier = Modifier.captionExclusion(),
                    )
                }
            }
        } else {
            null
        }

    PikoScaffold(
        modifier = modifier.fillMaxSize(),
        island = IslandPage(
            tabs = islandTabs,
            firstTabActive = sections.firstOrNull()?.id == effectiveSectionId,
            header = {
                if (sections.isEmpty()) {
                    IslandTitle(titleText)
                } else {
                    LibrarySearchField(
                        query = searchQuery,
                        onQueryChange = onSearchQueryChange,
                        modifier = Modifier.width(240.dp).captionExclusion(),
                    )
                    if (searchQuery.isNotBlank() && sections.size > 1) {
                        Spacer(Modifier.width(8.dp))
                        SearchScopeToggleGroup(
                            searchAllSections = searchAllSections,
                            onSearchAllSectionsChange = onSearchAllSectionsChange,
                            modifier = Modifier.captionExclusion(),
                        )
                    }
                }
                IslandHeaderSpace()
                LibraryScanSplitButton(
                    isScanning = isScanning,
                    hasActiveSection = effectiveSectionId != null,
                    hasSections = sections.isNotEmpty(),
                    showCarousel = showCarousel,
                    onScanCurrent = { onScanActiveSection?.invoke(effectiveSectionId) },
                    onCancelScan = { onCancelScan?.invoke() },
                    onScanAll = { onScanAllSections?.invoke() },
                    onManageSections = { onManageSections?.invoke() },
                    onToggleCarousel = { onToggleCarousel(!showCarousel) },
                    modifier = Modifier.captionExclusion(),
                )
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
                actions = buildList {
                    if (!compactSearchOpen && searchQuery.isEmpty() && sections.isNotEmpty()) {
                        add(
                            BarItem(key = "librarySearch", priority = PinnedPriority) {
                                TooltipIconButton(
                                    icon = Icons.Outlined.Search,
                                    label = tr("搜索作品", "Search library", "作品を検索", "작품 검색", "搜尋作品"),
                                    onClick = { compactSearchOpen = true },
                                )
                            },
                        )
                    }
                    if (sections.isNotEmpty() && (onScanActiveSection != null || onCancelScan != null)) {
                        add(
                            BarItem(key = "libraryScan", priority = 2) {
                                if (isScanning) {
                                    TooltipIconButton(
                                        icon = Icons.Outlined.Stop,
                                        label = tr("停止扫描", "Stop scan", "スキャンを停止", "스캔 중지", "停止掃描"),
                                        onClick = { onCancelScan?.invoke() },
                                    )
                                } else {
                                    TooltipIconButton(
                                        icon = Icons.Outlined.Refresh,
                                        label = tr("扫描当前分区", "Scan section", "現在のセクションをスキャン", "현재 섹션 스캔", "掃描目前分區"),
                                        onClick = { onScanActiveSection?.invoke(effectiveSectionId) },
                                    )
                                }
                            },
                        )
                    }
                    add(
                        BarItem(key = "libraryMore", priority = 1) {
                            Box {
                                TooltipIconButton(
                                    icon = Icons.Outlined.MoreVert,
                                    label = tr("更多操作", "More options", "その他の操作", "더 보기", "更多操作"),
                                    onClick = { compactOverflowOpen = true },
                                )
                                LibraryActionsDropdownMenu(
                                    expanded = compactOverflowOpen,
                                    onDismissRequest = { compactOverflowOpen = false },
                                    isScanning = isScanning,
                                    hasSections = sections.isNotEmpty(),
                                    showCarousel = showCarousel,
                                    onScanAll = { onScanAllSections?.invoke() },
                                    onManageSections = { onManageSections?.invoke() },
                                    onToggleCarousel = { onToggleCarousel(!showCarousel) },
                                )
                            }
                        },
                    )
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (!framed && sections.isNotEmpty()) {
                CompactSectionTabRow(
                    sections = sections,
                    activeSectionId = effectiveSectionId,
                    onSelectSection = onSelectSection,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (!framed && (compactSearchOpen || searchQuery.isNotEmpty())) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LibrarySearchField(
                        query = searchQuery,
                        onQueryChange = { next ->
                            onSearchQueryChange(next)
                            if (next.isEmpty()) compactSearchOpen = false
                        },
                        onCancel = {
                            if (searchQuery.isNotEmpty()) {
                                onSearchQueryChange("")
                            } else {
                                compactSearchOpen = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (searchQuery.isNotBlank() && sections.size > 1) {
                        SearchScopeToggleGroup(
                            searchAllSections = searchAllSections,
                            onSearchAllSectionsChange = onSearchAllSectionsChange,
                        )
                    }
                }
            }

            AnimatedVisibility(visible = isScanning) {
                LibraryScanProgressStrip(
                    scanProgress = scanProgress,
                    onCancel = onCancelScan,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (!isScanning && scanFeedback != null) {
                LibraryScanFeedbackBanner(
                    feedback = scanFeedback,
                    onDismiss = onDismissScanFeedback,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    isLoading && works.isEmpty() -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            PikoLoadingIndicator()
                        }
                    }
                    sections.isEmpty() && onAddSection != null -> {
                        MediaLibraryNoSectionsEmptyState(
                            onAddSection = onAddSection,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    filteredWorks.isEmpty() -> {
                        val hasSearch = searchQuery.isNotBlank()
                        PikoEmptyState(
                            title = if (hasSearch) {
                                tr("未找到匹配作品", "No matching works", "一致する作品がありません", "일치하는 작품이 없습니다", "找不到相符作品")
                            } else {
                                tr("当前分区为空", "This section is empty", "このセクションは空です", "이 섹션이 비어 있습니다", "目前分區為空")
                            },
                            description = if (hasSearch) {
                                if (!searchAllSections && sections.size > 1) {
                                    tr(
                                        "当前分区未找到匹配结果，可切换至全部分区搜索或调整关键词",
                                        "No matches in this section. Switch to all sections or adjust your query.",
                                        "現在のセクションでは見つかりませんでした。全セクション検索に切り替えるか検索語を変更してください。",
                                        "현재 섹션에서 찾지 못했습니다. 전체 섹션 검색으로 전환하거나 검색어를 바꿔 보세요.",
                                        "目前分區找不到相符結果，可切換至全部分區搜尋或調整關鍵字",
                                    )
                                } else {
                                    tr(
                                        "尝试调整搜索关键词",
                                        "Try adjusting your search query",
                                        "検索語を調整してください",
                                        "검색어를 조정해 보세요",
                                        "嘗試調整搜尋關鍵字",
                                    )
                                }
                            } else {
                                tr(
                                    "点击上方「扫描当前分区」刮削海报，或在分区管理中确认已绑定的网盘文件夹",
                                    "Scan this section to scrape posters, or check the bound folders in section settings.",
                                    "上の「現在のセクションをスキャン」でポスターを取得するか、登録フォルダーを確認してください。",
                                    "상단의 '현재 섹션 스캔'으로 포스터를 수집하거나 연결된 폴더를 확인하세요.",
                                    "點擊上方「掃描目前分區」刮削海報，或在分區管理中確認已綁定的雲端資料夾",
                                )
                            },
                            icon = if (hasSearch) Icons.Outlined.SearchOff else Icons.Outlined.Movie,
                            actionText = when {
                                hasSearch && !searchAllSections && sections.size > 1 ->
                                    tr("搜索全部分区", "Search all sections", "全セクションを検索", "전체 섹션 검색", "搜尋全部分區")
                                hasSearch ->
                                    tr("清除搜索", "Clear search", "検索をクリア", "검색 지우기", "清除搜尋")
                                !isScanning && onScanActiveSection != null && effectiveSectionId != null ->
                                    tr("扫描当前分区", "Scan this section", "このセクションをスキャン", "현재 섹션 스캔", "掃描目前分區")
                                else -> null
                            },
                            onActionClick = when {
                                hasSearch && !searchAllSections && sections.size > 1 -> {
                                    { onSearchAllSectionsChange(true) }
                                }
                                hasSearch -> {
                                    { onSearchQueryChange("") }
                                }
                                !isScanning && onScanActiveSection != null && effectiveSectionId != null -> {
                                    { onScanActiveSection(effectiveSectionId) }
                                }
                                else -> null
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    else -> {
                        val minColumnWidth = if (desktop) 180.dp else 148.dp
                        val spacing = if (desktop) 16.dp else 12.dp
                        LazyVerticalStaggeredGrid(
                            columns = StaggeredGridCells.Adaptive(minSize = minColumnWidth),
                            state = gridState,
                            contentPadding = PaddingValues(
                                horizontal = if (desktop) 20.dp else 16.dp,
                                vertical = 12.dp,
                            ),
                            horizontalArrangement = Arrangement.spacedBy(spacing),
                            verticalItemSpacing = spacing,
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            if (shouldShowCarousel) {
                                item(
                                    key = "library_featured_carousel",
                                    span = StaggeredGridItemSpan.FullLine,
                                    contentType = "carousel",
                                ) {
                                    FeaturedWorksCarousel(
                                        works = featuredWorks,
                                        isSpoilerBlurred = isSpoilerBlurred,
                                        desktop = desktop,
                                        onSelectWork = onSelectWork,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(bottom = 8.dp),
                                    )
                                }
                            }
                            items(
                                items = filteredWorks,
                                key = { it.workKey },
                                contentType = { item ->
                                    val spec = item.resolveArtworkSpec()
                                    if (spec.isLandscape) "landscape" else "portrait"
                                },
                            ) { item ->
                                LibraryWorkCard(
                                    item = item,
                                    isSpoilerBlurred = isSpoilerBlurred,
                                    onClick = { onSelectWork(item) },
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
private fun LibraryScanSplitButton(
    isScanning: Boolean,
    hasActiveSection: Boolean,
    hasSections: Boolean,
    showCarousel: Boolean,
    onScanCurrent: () -> Unit,
    onCancelScan: () -> Unit,
    onScanAll: () -> Unit,
    onManageSections: () -> Unit,
    onToggleCarousel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val reduced = LocalPikoMotion.current.reduced
    val chevronRotation by animateFloatAsState(
        targetValue = if (menuExpanded) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "library_scan_split_chevron",
    )
    val isEInk = LocalAppearance.current.isEInk
    val colors = MaterialTheme.colorScheme
    val tonalColors = if (isEInk) {
        ButtonDefaults.filledTonalButtonColors(
            containerColor = Color.White,
            contentColor = Color.Black,
        )
    } else {
        ButtonDefaults.filledTonalButtonColors()
    }
    val eInkBorder = if (isEInk) BorderStroke(1.dp, colors.outline) else null

    Box(modifier = modifier) {
        SplitButtonLayout(
            leadingButton = {
                SplitButtonDefaults.TonalLeadingButton(
                    onClick = { if (isScanning) onCancelScan() else onScanCurrent() },
                    enabled = isScanning || hasActiveSection,
                    colors = tonalColors,
                    border = eInkBorder,
                    contentPadding = PaddingValues(start = 12.dp, end = 10.dp),
                    modifier = Modifier.height(36.dp),
                ) {
                    Icon(
                        imageVector = if (isScanning) Icons.Outlined.Stop else Icons.Outlined.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (isScanning) {
                            tr("停止扫描", "Stop scan", "スキャンを停止", "스캔 중지", "停止掃描")
                        } else {
                            tr("扫描当前分区", "Scan section", "現在のセクションをスキャン", "현재 섹션 스캔", "掃描目前分區")
                        },
                        maxLines = 1,
                    )
                }
            },
            trailingButton = {
                SplitButtonDefaults.TonalTrailingButton(
                    checked = menuExpanded,
                    onCheckedChange = { menuExpanded = it },
                    colors = if (isEInk && menuExpanded) {
                        ButtonDefaults.filledTonalButtonColors(
                            containerColor = Color.Black,
                            contentColor = Color.White,
                        )
                    } else {
                        tonalColors
                    },
                    border = eInkBorder,
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    modifier = Modifier.height(36.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.KeyboardArrowDown,
                        contentDescription = tr("更多扫描与显示选项", "More scan and display options", "その他のオプション", "추가 옵션", "更多掃描與顯示選項"),
                        modifier = Modifier
                            .size(18.dp)
                            .rotate(if (reduced) (if (menuExpanded) 180f else 0f) else chevronRotation),
                    )
                }
            },
        )

        LibraryActionsDropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            isScanning = isScanning,
            hasSections = hasSections,
            showCarousel = showCarousel,
            onScanAll = onScanAll,
            onManageSections = onManageSections,
            onToggleCarousel = onToggleCarousel,
        )
    }
}

@Composable
private fun LibraryActionsDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    isScanning: Boolean,
    hasSections: Boolean,
    showCarousel: Boolean,
    onScanAll: () -> Unit,
    onManageSections: () -> Unit,
    onToggleCarousel: () -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
    ) {
        DropdownMenuItem(
            text = {
                Text(tr("扫描全部分区", "Scan all sections", "全セクションをスキャン", "전체 섹션 스캔", "掃描全部分區"))
            },
            leadingIcon = { Icon(Icons.Outlined.Sync, contentDescription = null) },
            enabled = !isScanning && hasSections,
            onClick = {
                onDismissRequest()
                onScanAll()
            },
        )
        DropdownMenuItem(
            text = {
                Text(tr("管理媒体分区", "Manage media sections", "メディアセクションを管理", "미디어 섹션 관리", "管理媒體分區"))
            },
            leadingIcon = { Icon(Icons.Outlined.FolderCopy, contentDescription = null) },
            onClick = {
                onDismissRequest()
                onManageSections()
            },
        )
        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
        DropdownMenuItem(
            text = {
                Text(tr("显示顶部精选轮播", "Show featured carousel", "上部の注目カルーセルを表示", "상단 추천 캐러셀 표시", "顯示頂部精選輪播"))
            },
            leadingIcon = { Icon(Icons.Outlined.ViewCarousel, contentDescription = null) },
            trailingIcon = if (showCarousel) {
                {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            } else {
                null
            },
            onClick = {
                onDismissRequest()
                onToggleCarousel()
            },
        )
    }
}

@Composable
private fun CompactSectionTabRow(
    sections: List<LibrarySection>,
    activeSectionId: String?,
    onSelectSection: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val isEInk = LocalAppearance.current.isEInk
    val selectedIndex = sections.indexOfFirst { it.id == activeSectionId }.coerceAtLeast(0)

    PrimaryScrollableTabRow(
        selectedTabIndex = selectedIndex,
        modifier = modifier,
        containerColor = Color.Transparent,
        contentColor = if (isEInk) Color.Black else colors.primary,
        edgePadding = 12.dp,
        divider = {},
    ) {
        sections.forEach { section ->
            val selected = section.id == activeSectionId
            Tab(
                selected = selected,
                onClick = { if (!selected) onSelectSection(section.id) },
                selectedContentColor = if (isEInk) Color.Black else colors.primary,
                unselectedContentColor = if (isEInk) Color.Black else colors.onSurfaceVariant,
                text = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = sectionKindIcon(section.kind, selected = selected),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = section.displayName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                        )
                    }
                },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SearchScopeToggleGroup(
    searchAllSections: Boolean,
    onSearchAllSectionsChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val isEInk = LocalAppearance.current.isEInk
    val toggleColors = OutlinedToggleButtonDefaults.colors(
        containerColor = if (isEInk) Color.White else Color.Transparent,
        contentColor = if (isEInk) Color.Black else colors.onSurfaceVariant,
        checkedContainerColor = if (isEInk) Color.Black else colors.secondaryContainer,
        checkedContentColor = if (isEInk) Color.White else colors.onSecondaryContainer,
    )
    val options = listOf(
        false to tr("当前分区", "This section", "現在のセクション", "현재 섹션", "目前分區"),
        true to tr("全部分区", "All sections", "全セクション", "전체 섹션", "全部分區"),
    )
    Row(
        modifier = modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEachIndexed { index, (isAll, label) ->
            val checked = searchAllSections == isAll
            OutlinedToggleButton(
                checked = checked,
                onCheckedChange = { if (!checked) onSearchAllSectionsChange(isAll) },
                shapes = connectedToggleShapes(index, options.size),
                colors = toggleColors,
                border = if (isEInk) {
                    BorderStroke(1.dp, Color.Black)
                } else {
                    OutlinedToggleButtonDefaults.border(enabled = true, checked = checked)
                },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                modifier = Modifier.heightIn(min = 32.dp),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun FeaturedWorksCarousel(
    works: List<LibraryWorkCardItem>,
    isSpoilerBlurred: Boolean,
    desktop: Boolean,
    onSelectWork: (LibraryWorkCardItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduced = LocalPikoMotion.current.reduced
    val itemHeight = if (desktop) 196.dp else 172.dp
    val preferredWidth = if (desktop) 300.dp else 248.dp

    if (reduced) {
        val listState = rememberLazyListState()
        LazyRow(
            state = listState,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = modifier
                .fillMaxWidth()
                .height(itemHeight)
                .verticalWheelScrollsRow(listState),
        ) {
            items(items = works, key = { "carousel:${it.workKey}" }) { item ->
                FeaturedCarouselItemCard(
                    item = item,
                    isSpoilerBlurred = isSpoilerBlurred,
                    onClick = { onSelectWork(item) },
                    modifier = Modifier
                        .width(preferredWidth)
                        .height(itemHeight)
                        .clip(MaterialTheme.shapes.extraLarge),
                )
            }
        }
    } else {
        val carouselState = rememberCarouselState { works.size }
        HorizontalMultiBrowseCarousel(
            state = carouselState,
            preferredItemWidth = preferredWidth,
            itemSpacing = 12.dp,
            flingBehavior = CarouselDefaults.singleAdvanceFlingBehavior(state = carouselState),
            modifier = modifier
                .fillMaxWidth()
                .height(itemHeight),
        ) { index ->
            val item = works[index]
            FeaturedCarouselItemCard(
                item = item,
                isSpoilerBlurred = isSpoilerBlurred,
                onClick = { onSelectWork(item) },
                modifier = Modifier
                    .fillMaxSize()
                    .maskClip(MaterialTheme.shapes.extraLarge),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun FeaturedCarouselItemCard(
    item: LibraryWorkCardItem,
    isSpoilerBlurred: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isEInk = LocalAppearance.current.isEInk
    val artworkSpec = remember(item) { item.resolveArtworkSpec() }
    val imageModel = item.backdropUrl.nonBlankArtwork()
        ?: artworkSpec.primaryUrl
        ?: item.posterUrl.nonBlankArtwork()
    val metaParts = remember(item) { formatWorkCardMetaParts(item) }

    Box(
        modifier = modifier
            .background(if (isEInk) Color.White else MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(if (isEInk) Modifier.border(1.dp, Color.Black, MaterialTheme.shapes.extraLarge) else Modifier)
            .clickable(onClick = onClick),
    ) {
        if (imageModel != null) {
            SpoilerThumbnail(
                model = imageModel,
                isBlurred = isSpoilerBlurred,
                blur = PosterSpoilerBlur,
                showBlurIcon = true,
                stableId = "${item.stableId ?: item.workKey}:carousel",
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.48f to Color.Black.copy(alpha = 0.18f),
                        1f to Color.Black.copy(alpha = 0.78f),
                    ),
                ),
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleMediumEmphasized,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            MetaRow(
                parts = metaParts,
                style = MaterialTheme.typography.labelSmall.tabular,
                color = Color.White.copy(alpha = 0.85f),
            )
        }
    }
}

/**
 * 海报墙作品卡片：按元数据来源自适应封面比例（FC2 4:3、标准 2:3），支持桌面端悬停播放胶囊。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LibraryWorkCard(
    item: LibraryWorkCardItem,
    isSpoilerBlurred: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isEInk = LocalAppearance.current.isEInk
    val borderColor = MaterialTheme.colorScheme.islandBorderColor
    val cardShape = MaterialTheme.shapes.largeIncreased
    val artworkSpec = remember(item) { item.resolveArtworkSpec() }
    val metaParts = remember(item) { formatWorkCardMetaParts(item) }
    var hovered by remember { mutableStateOf(false) }

    Surface(
        shape = cardShape,
        color = if (isEInk) Color.White else MaterialTheme.colorScheme.surfaceContainerLow,
        border = if (isEInk) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
        } else {
            borderColor?.let { BorderStroke(1.dp, it) }
        },
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .onPointerHover { hovered = it }
            .clickable(onClick = onClick),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(artworkSpec.aspectRatio),
            ) {
                LibraryPosterArtwork(
                    title = item.title,
                    primaryUrl = artworkSpec.primaryUrl,
                    fallbackUrl = artworkSpec.fallbackUrl,
                    collageThumbnails = item.collageThumbnails,
                    isUnscrapedCollection = item.isUnscrapedCollection,
                    isSpoilerBlurred = isSpoilerBlurred,
                    shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                    stableId = item.stableId ?: item.workKey,
                    modifier = Modifier.fillMaxSize(),
                )

                if (shouldShowVersionBadge(item)) {
                    Surface(
                        color = if (isEInk) Color.White else Color.Black.copy(alpha = 0.68f),
                        contentColor = if (isEInk) Color.Black else Color.White,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp)
                            .then(
                                if (isEInk) Modifier.border(1.dp, Color.Black, RoundedCornerShape(8.dp)) else Modifier,
                            ),
                    ) {
                        Text(
                            text = tr(
                                "${item.versionCount} 个版本",
                                "${item.versionCount} versions",
                                "${item.versionCount} バージョン",
                                "${item.versionCount}개 버전",
                                "${item.versionCount} 個版本",
                            ),
                            style = MaterialTheme.typography.labelSmall.tabular,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(10.dp),
                ) {
                    androidx.compose.animation.AnimatedVisibility(
                        visible = hovered,
                        enter = fadeIn(animationSpec = MaterialTheme.motionScheme.fastEffectsSpec()),
                        exit = fadeOut(animationSpec = MaterialTheme.motionScheme.fastEffectsSpec()),
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = if (isEInk) Color.Black else MaterialTheme.colorScheme.primaryContainer,
                            contentColor = if (isEInk) Color.White else MaterialTheme.colorScheme.onPrimaryContainer,
                            border = if (isEInk) BorderStroke(1.dp, Color.White) else null,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.PlayArrow,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = tr("查看", "Open", "開く", "열기", "檢視"),
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }

                if (item.watchProgress > 0.01f) {
                    WatchProgressStrip(
                        progress = item.watchProgress.coerceIn(0f, 1f),
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmallEmphasized,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                MetaRow(
                    parts = metaParts,
                    style = MaterialTheme.typography.bodySmall.tabular,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LibraryScanProgressStrip(
    scanProgress: Pair<Int, Int>?,
    onCancel: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val staticMode = LocalPikoMotion.current.reduced || !LocalWindowVisible.current
    val done = scanProgress?.first ?: 0
    val total = scanProgress?.second ?: 0
    val statusText = if (total > 0) {
        tr(
            "正在刮削元数据 $done / $total",
            "Scraping metadata $done / $total",
            "メタデータを取得中 $done / $total",
            "메타데이터 수집 중 $done / $total",
            "正在刮削中繼資料 $done / $total",
        )
    } else {
        tr(
            "正在扫描媒体分区",
            "Scanning media section",
            "メディアセクションをスキャン中",
            "미디어 섹션 스캔 중",
            "正在掃描媒體分區",
        )
    }

    Column(modifier = modifier) {
        if (total > 0) {
            val fraction = (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            if (staticMode) {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearWavyProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else if (staticMode) {
            LinearProgressIndicator(
                progress = { 0.5f },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            LinearWavyProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelMedium.tabular,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (onCancel != null) {
                TextButton(
                    onClick = onCancel,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = tr("停止", "Stop", "停止", "중지", "停止"),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun LibrarySearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    onCancel: (() -> Unit)? = null,
) {
    val isEInk = LocalAppearance.current.isEInk
    val shape = CircleShape
    Row(
        modifier = modifier
            .height(36.dp)
            .clip(shape)
            .background(if (isEInk) Color.White else MaterialTheme.colorScheme.surfaceContainerHighest)
            .then(if (isEInk) Modifier.border(1.dp, MaterialTheme.colorScheme.outline, shape) else Modifier)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Outlined.Search,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (query.isEmpty()) {
                Text(
                    text = tr("搜索作品标题", "Search titles", "作品名を検索", "작품 제목 검색", "搜尋作品標題"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (query.isNotEmpty() || onCancel != null) {
            IconButton(
                onClick = {
                    if (onCancel != null) onCancel() else onQueryChange("")
                },
                modifier = Modifier.size(24.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = tr("清除搜索", "Clear search", "検索をクリア", "검색 지우기", "清除搜尋"),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}
