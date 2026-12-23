package dev.piko.ui.screens.library

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FolderCopy
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SearchOff
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.shared.library.LibrarySection
import dev.piko.ui.adaptive.isDesktopLayout
import dev.piko.ui.components.BarItem
import dev.piko.ui.components.CompactProgressIndicator
import dev.piko.ui.components.IslandHeaderSpace
import dev.piko.ui.components.IslandPage
import dev.piko.ui.components.IslandTitle
import dev.piko.ui.components.MetaRow
import dev.piko.ui.components.PikoEmptyState
import dev.piko.ui.components.PikoLoadingIndicator
import dev.piko.ui.components.PikoScaffold
import dev.piko.ui.components.PikoTopBar
import dev.piko.ui.components.PinnedPriority
import dev.piko.ui.components.TooltipIconButton
import dev.piko.ui.components.WatchProgressStrip
import dev.piko.ui.components.verticalWheelScrollsRow
import dev.piko.ui.platform.LocalPikoPlatform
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
 * 遵循纯粹观影消费空间定位：隐藏路径地址栏、多选复选框与重型文件管理命令栏。
 */
@Composable
fun MediaLibraryScreen(
    works: List<LibraryWorkCardItem>,
    detailFor: (workKey: String) -> LibraryWorkDetail?,
    isSpoilerBlurred: Boolean,
    sections: List<LibrarySection> = emptyList(),
    scanFeedback: LibraryScanFeedback? = null,
    onDismissScanFeedback: (() -> Unit)? = null,
    isLoading: Boolean = false,
    isScanning: Boolean = false,
    scanProgress: Pair<Int, Int>? = null,
    categoryCounts: Map<LibraryCategory, Int> = emptyMap(),
    selectedWorkKey: String? = null,
    onSelectedWorkKeyChange: ((String?) -> Unit)? = null,
    onBackClick: (() -> Unit)? = null,
    onRefresh: (() -> Unit)? = null,
    onCancelScan: (() -> Unit)? = null,
    onManageSections: (() -> Unit)? = null,
    onAddSection: (() -> Unit)? = null,
    onPlayVersion: (detail: LibraryWorkDetail, unitKey: String?, version: LibraryWorkVersionItem) -> Unit,
    onRematchMetadata: (detail: LibraryWorkDetail) -> Unit,
    onLocateInDrive: (fileId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedCategory by rememberSaveable { mutableStateOf(LibraryCategory.ALL) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var internalSelectedWorkKey by rememberSaveable { mutableStateOf<String?>(null) }
    val activeWorkKey = if (onSelectedWorkKeyChange != null) selectedWorkKey else internalSelectedWorkKey
    val setActiveWorkKey: (String?) -> Unit = onSelectedWorkKeyChange ?: { internalSelectedWorkKey = it }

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
            selectedCategory = selectedCategory,
            onSelectCategory = { selectedCategory = it },
            searchQuery = searchQuery,
            onSearchQueryChange = { searchQuery = it },
            categoryCounts = categoryCounts,
            isSpoilerBlurred = isSpoilerBlurred,
            sections = sections,
            scanFeedback = scanFeedback,
            onDismissScanFeedback = onDismissScanFeedback,
            isLoading = isLoading,
            isScanning = isScanning,
            scanProgress = scanProgress,
            onBackClick = onBackClick,
            onRefresh = onRefresh,
            onCancelScan = onCancelScan,
            onManageSections = onManageSections,
            onAddSection = onAddSection,
            onSelectWork = { setActiveWorkKey(it.workKey) },
            modifier = modifier,
        )
    }
}

/**
 * 沉浸式海报墙视图：自适应多列海报网格、分区筛选芯片与轻量标题搜索。
 */
@Composable
fun MediaLibraryPosterWall(
    works: List<LibraryWorkCardItem>,
    selectedCategory: LibraryCategory,
    onSelectCategory: (LibraryCategory) -> Unit,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    isSpoilerBlurred: Boolean,
    sections: List<LibrarySection> = emptyList(),
    scanFeedback: LibraryScanFeedback? = null,
    onDismissScanFeedback: (() -> Unit)? = null,
    categoryCounts: Map<LibraryCategory, Int> = emptyMap(),
    isLoading: Boolean = false,
    isScanning: Boolean = false,
    scanProgress: Pair<Int, Int>? = null,
    onBackClick: (() -> Unit)? = null,
    onRefresh: (() -> Unit)? = null,
    onCancelScan: (() -> Unit)? = null,
    onManageSections: (() -> Unit)? = null,
    onAddSection: (() -> Unit)? = null,
    onSelectWork: (LibraryWorkCardItem) -> Unit,
    modifier: Modifier = Modifier,
    gridState: LazyGridState = rememberLazyGridState(),
) {
    val desktop = isDesktopLayout()
    val framed = LocalFramed.current
    var compactSearchOpen by rememberSaveable { mutableStateOf(false) }
    val filteredWorks = remember(works, selectedCategory, searchQuery) {
        filterLibraryWorks(works, selectedCategory, searchQuery)
    }

    val titleText = tr("媒体库", "Media Library", "メディアライブラリ", "미디어 라이브러리", "媒體庫")

    BackHandler(enabled = !framed && (compactSearchOpen || searchQuery.isNotEmpty())) {
        if (searchQuery.isNotEmpty()) {
            onSearchQueryChange("")
        } else {
            compactSearchOpen = false
        }
    }

    PikoScaffold(
        modifier = modifier.fillMaxSize(),
        island = IslandPage(header = {
            IslandTitle(titleText)
            IslandHeaderSpace()
            LibrarySearchField(
                query = searchQuery,
                onQueryChange = onSearchQueryChange,
                modifier = Modifier.width(220.dp).captionExclusion(),
            )
            if (onManageSections != null) {
                Spacer(Modifier.width(4.dp))
                TooltipIconButton(
                    icon = Icons.Outlined.FolderCopy,
                    label = tr("管理文件夹", "Manage folders", "フォルダーを管理", "폴더 관리", "管理資料夾"),
                    onClick = onManageSections,
                    modifier = Modifier.captionExclusion(),
                )
            }
            if (onRefresh != null) {
                Spacer(Modifier.width(4.dp))
                if (isScanning) {
                    Box(
                        modifier = Modifier.size(40.dp).captionExclusion(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CompactProgressIndicator(size = 18.dp)
                    }
                } else {
                    TooltipIconButton(
                        icon = Icons.Outlined.Refresh,
                        label = tr("扫描并刮削媒体库", "Scan and scrape library", "ライブラリをスキャンして取得", "라이브러리 스캔 및 메타데이터 수집", "掃描並刮削媒體庫"),
                        onClick = onRefresh,
                        modifier = Modifier.captionExclusion(),
                    )
                }
            }
        }),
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
                    if (!compactSearchOpen && searchQuery.isEmpty()) {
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
                    if (onManageSections != null) {
                        add(
                            BarItem(key = "libraryManageSections", priority = 2) {
                                TooltipIconButton(
                                    icon = Icons.Outlined.FolderCopy,
                                    label = tr("管理文件夹", "Manage folders", "フォルダーを管理", "폴더 관리", "管理資料夾"),
                                    onClick = onManageSections,
                                )
                            },
                        )
                    }
                    if (onRefresh != null) {
                        add(
                            BarItem(key = "libraryRefresh", priority = 1) {
                                if (isScanning) {
                                    Box(
                                        modifier = Modifier.size(40.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        CompactProgressIndicator(size = 18.dp)
                                    }
                                } else {
                                    TooltipIconButton(
                                        icon = Icons.Outlined.Refresh,
                                        label = tr("扫描并刮削媒体库", "Scan and scrape library", "ライブラリをスキャンして取得", "라이브러리 스캔 및 메타데이터 수집", "掃描並刮削媒體庫"),
                                        onClick = onRefresh,
                                    )
                                }
                            },
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (!framed && (compactSearchOpen || searchQuery.isNotEmpty())) {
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
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }

            if (sections.isNotEmpty() || works.isNotEmpty()) {
                LibraryCategoryFilterBar(
                    selected = selectedCategory,
                    counts = categoryCounts,
                    onSelect = onSelectCategory,
                    modifier = Modifier.fillMaxWidth(),
                )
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
                    sections.isEmpty() && works.isEmpty() && onAddSection != null -> {
                        MediaLibraryNoSectionsEmptyState(
                            onAddSection = onAddSection,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    filteredWorks.isEmpty() -> {
                        val hasFilter = selectedCategory != LibraryCategory.ALL || searchQuery.isNotBlank()
                        PikoEmptyState(
                            title = if (hasFilter) {
                                tr("未找到匹配作品", "No matching works", "一致する作品がありません", "일치하는 작품이 없습니다", "找不到相符作品")
                            } else {
                                tr("媒体库为空", "Media library is empty", "メディアライブラリが空です", "미디어 라이브러리가 비어 있습니다", "媒體庫目前為空")
                            },
                            description = if (hasFilter) {
                                tr("尝试切换分区或调整搜索关键词", "Try switching categories or adjusting your search", "カテゴリを切り替えるか、検索語を調整してください", "카테고리를 바꾸거나 검색어를 조정해 보세요", "嘗試切換分區或調整搜尋關鍵字")
                            } else {
                                tr("刮削元数据或浏览包含影视与合集的目录后，作品将自动呈现在此", "Works will appear here once metadata is scraped or media collections are indexed", "メタデータを取得するか、メディアコレクションを読み込むとここに表示されます", "메타데이터를 가져오거나 미디어 컬렉션이 색인되면 여기에 표시됩니다", "刮削中繼資料或索引包含影視與合集的目錄後，作品將自動呈現於此")
                            },
                            icon = if (hasFilter) Icons.Outlined.SearchOff else Icons.Outlined.Movie,
                            actionText = if (hasFilter) {
                                tr("查看全部", "Show all", "すべて表示", "전체 보기", "檢視全部")
                            } else {
                                null
                            },
                            onActionClick = if (hasFilter) {
                                {
                                    onSelectCategory(LibraryCategory.ALL)
                                    onSearchQueryChange("")
                                }
                            } else {
                                null
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    else -> {
                        val minColumnWidth = if (desktop) 172.dp else 140.dp
                        val spacing = if (desktop) 16.dp else 12.dp
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(minSize = minColumnWidth),
                            state = gridState,
                            contentPadding = PaddingValues(
                                horizontal = if (desktop) 20.dp else 16.dp,
                                vertical = 12.dp,
                            ),
                            horizontalArrangement = Arrangement.spacedBy(spacing),
                            verticalArrangement = Arrangement.spacedBy(spacing),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(
                                items = filteredWorks,
                                key = { it.workKey },
                                contentType = { if (it.isUnscrapedCollection) "collection" else "work" },
                            ) { item ->
                                LibraryWorkCard(
                                    item = item,
                                    isSpoilerBlurred = isSpoilerBlurred,
                                    onClick = { onSelectWork(item) },
                                )
                            }
                        }
                        LocalPikoPlatform.current.ListScrollbar(
                            gridState,
                            Modifier.align(Alignment.CenterEnd),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 分区筛选芯片栏：严格遵循 M3 Expressive FilterChip（未选 12dp 圆角、选中全圆角配对勾图标、8dp 间距）。
 */
@Composable
fun LibraryCategoryFilterBar(
    selected: LibraryCategory,
    counts: Map<LibraryCategory, Int>,
    onSelect: (LibraryCategory) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    Row(
        modifier = modifier
            .verticalWheelScrollsRow(scrollState)
            .horizontalScroll(scrollState)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LibraryCategory.entries.forEach { category ->
            val isSelected = category == selected
            val count = counts[category]
            val shape = if (isSelected) CircleShape else RoundedCornerShape(12.dp)
            FilterChip(
                selected = isSelected,
                onClick = { onSelect(category) },
                shape = shape,
                leadingIcon = if (isSelected) {
                    {
                        Icon(
                            imageVector = Icons.Filled.Check,
                            contentDescription = null,
                            modifier = Modifier.size(FilterChipDefaults.IconSize),
                        )
                    }
                } else {
                    null
                },
                label = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = category.label,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (count != null && count > 0) {
                            Text(
                                text = count.toString(),
                                style = MaterialTheme.typography.labelSmall.tabular,
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                            )
                        }
                    }
                },
            )
        }
    }
}

/**
 * 海报墙作品卡片：纯消费态设计，无勾选框与文件操作杂讯。
 */
@Composable
fun LibraryWorkCard(
    item: LibraryWorkCardItem,
    isSpoilerBlurred: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isEInk = LocalAppearance.current.isEInk
    val borderColor = MaterialTheme.colorScheme.islandBorderColor
    val cardShape = MaterialTheme.shapes.large
    val metaParts = remember(item) { formatWorkCardMetaParts(item) }

    Surface(
        shape = cardShape,
        color = if (isEInk) Color.White else MaterialTheme.colorScheme.surfaceContainerLow,
        border = borderColor?.let { BorderStroke(1.dp, it) },
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .clickable(onClick = onClick),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(2f / 3f),
            ) {
                LibraryPosterArtwork(
                    title = item.title,
                    posterUrl = item.posterUrl,
                    collageThumbnails = item.collageThumbnails,
                    isUnscrapedCollection = item.isUnscrapedCollection,
                    isSpoilerBlurred = isSpoilerBlurred,
                    shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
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
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                MetaRow(
                    parts = metaParts,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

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
            "正在扫描媒体库",
            "Scanning media library",
            "メディアライブラリをスキャン中",
            "미디어 라이브러리 스캔 중",
            "正在掃描媒體庫",
        )
    }

    Column(modifier = modifier) {
        if (total > 0) {
            val fraction = (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth().height(3.dp),
            )
        } else if (staticMode) {
            LinearProgressIndicator(
                progress = { 0.5f },
                modifier = Modifier.fillMaxWidth().height(3.dp),
            )
        } else {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(3.dp),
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
                        text = tr("取消", "Cancel", "キャンセル", "취소", "取消"),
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
