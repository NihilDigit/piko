package dev.piko.ui.screens.instant

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.piko.data.auth.ShareBrowseMode
import dev.piko.shared.i18n.tr
import dev.piko.shared.state.InstantSheetState
import dev.piko.shared.state.ShareNodeCheckState
import dev.piko.shared.state.ShareTreeBrowser
import dev.piko.shared.state.ShareTreeNode
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.adaptive.WidthClass
import dev.piko.ui.adaptive.currentWidthClass
import dev.piko.ui.components.ActionDropdownMenu
import dev.piko.ui.components.ContextMenuArea
import dev.piko.ui.components.DownloadLauncher
import dev.piko.ui.components.SheetAction
import dev.piko.ui.components.TooltipIconButton
import dev.piko.ui.components.connectedToggleShapes
import dev.piko.ui.components.rememberDownloadLauncher
import dev.piko.ui.components.zoomOnWheel
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.ui.screens.drive.DriveGridSkeleton
import dev.piko.ui.screens.drive.DriveViewMode
import dev.piko.ui.screens.drive.PosterCard
import dev.piko.ui.screens.drive.TileSize
import dev.piko.ui.screens.drive.gridCells
import dev.piko.ui.screens.drive.gridHorizontalPadding
import dev.piko.ui.screens.drive.gridItemSpacing
import dev.piko.ui.theme.isEInk
import dev.piko.ui.theme.LocalAppearance
import io.github.nihildigit.pikpak.ResolvedFile
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ShareModeSwitch() {
    val prefs = LocalPikoServices.current.preferences
    val mode by prefs.shareBrowseModeFlow.collectAsState(prefs.currentSnapshot.shareBrowseMode)
    val scope = rememberCoroutineScope()
    Row(horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
        ShareBrowseMode.entries.forEachIndexed { index, option ->
            ToggleButton(
                checked = mode == option,
                onCheckedChange = { if (mode != option) scope.launch { prefs.setShareBrowseMode(option) } },
                shapes = connectedToggleShapes(index, ShareBrowseMode.entries.size),
                contentPadding = PaddingValues(horizontal = 10.dp),
            ) {
                Text(if (option == ShareBrowseMode.TREE) tr("树形", "Tree", "ツリー", "트리", "樹狀")
                    else tr("网格", "Grid", "グリッド", "격자", "網格"))
            }
        }
    }
}

internal class ShareNavigation(browser: ShareTreeBrowser) {
    var current by mutableStateOf(browser.singleRootFolder)
        private set
    private val history = mutableStateListOf<ShareTreeNode?>()
    val canGoBack get() = history.isNotEmpty() || current != null

    fun open(node: ShareTreeNode?) {
        if (node == current) return
        history.add(current)
        current = node
    }

    fun back(browser: ShareTreeBrowser) {
        current = if (history.isEmpty()) current?.let { browser.nodeById(it.parentId) } else history.removeAt(history.lastIndex)
    }
}

@Composable
private fun ShareBreadcrumbs(browser: ShareTreeBrowser, navigation: ShareNavigation) {
    val current = navigation.current
    val path = remember(current) { listOf(null) + current?.let { it.ancestorIds.mapNotNull(browser::nodeById) + it }.orEmpty() }
    val scroll = rememberScrollState()
    LaunchedEffect(current, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    fun up() { current?.let { navigation.open(browser.nodeById(it.parentId)) } }
    BackHandler(enabled = current != null) { up() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TooltipIconButton(Icons.AutoMirrored.Outlined.ArrowBack, tr("后退", "Back", "戻る", "뒤로", "後退"),
            onClick = { navigation.back(browser) }, enabled = navigation.canGoBack)
        TooltipIconButton(Icons.Outlined.ArrowUpward, tr("返回上级", "Up one level", "上の階層へ", "상위 폴더", "回到上層"),
            onClick = ::up, enabled = current != null)
        Surface(Modifier.weight(1f), shape = MaterialTheme.shapes.extraLarge,
            color = if (LocalAppearance.current.isEInk) Color.White else MaterialTheme.colorScheme.surfaceContainerHigh) {
            Row(Modifier.horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
                path.forEach { node ->
                    if (node != null) Icon(Icons.Outlined.ChevronRight, null, Modifier.size(18.dp))
                    TextButton(onClick = { navigation.open(node) }, enabled = node != current) {
                        Text(node?.name ?: tr("分享根目录", "Share root", "共有ルート", "공유 루트", "分享根目錄"),
                            Modifier.widthIn(max = 240.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ShareFolderGrid(
    browser: ShareTreeBrowser,
    state: InstantSheetState,
    navigation: ShareNavigation,
    onDownloaded: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val prefs = LocalPikoServices.current.preferences
    val scope = rememberCoroutineScope()
    val downloads = rememberDownloadLauncher()
    val mode = DriveViewMode.POSTER
    val sizeName by remember(prefs) { prefs.driveTileSizeFlow(mode.name) }.collectAsState(prefs.currentTileSize(mode.name))
    val size = TileSize.of(sizeName)
    val blur by prefs.spoilerBlurFlow.collectAsState(prefs.currentSnapshot.spoilerBlurEnabled)
    val spacing = gridItemSpacing(mode)
    val id = navigation.current?.id ?: ShareTreeBrowser.ROOT_ID
    val folder = browser.folderState(id)
    LaunchedEffect(browser, id) { browser.ensureFolderLoaded(id) }
    ShareBreadcrumbs(browser, navigation)
    if (!folder.loaded && folder.errorMessage == null) {
        DriveGridSkeleton(mode, size, modifier)
        return
    }
    val indices = remember(browser) { browser.info.files.mapIndexed { index, file -> file.id to index }.toMap() }
    val filter = state.isUnindexedFilterActive && !browser.isLazyMode
    val nodes = remember(folder.children, filter, indices, state.items) {
        if (filter) {
            folder.children.filter { node ->
                val item = indices[node.id]?.let { state.items.getOrNull(it) }
                item != null && !item.isInstantReady
            }
        } else {
            folder.children
        }
    }
    val showSelectionVisual = !browser.isLazyMode || browser.selectionEdited || !browser.isAllSelected
    val showMoreButton = currentWidthClass() == WidthClass.Compact
    val gridState = key(browser, id) { rememberLazyGridState() }
    val nearEnd by remember(gridState, nodes.size) { derivedStateOf {
        val last = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
        last >= 0 && last >= nodes.size - 4
    } }
    if (folder.hasMore && folder.errorMessage == null && !folder.isLoading && nearEnd) {
        LaunchedEffect(id, folder.nextPageToken) { browser.loadMore(id) }
    }
    LazyVerticalGrid(
        columns = gridCells(mode, size), state = gridState,
        modifier = modifier.fillMaxWidth().zoomOnWheel { larger ->
            scope.launch { prefs.setDriveTileSize(mode.name, size.step(larger).name) }
        },
        contentPadding = PaddingValues(horizontal = gridHorizontalPadding(mode)),
        horizontalArrangement = Arrangement.spacedBy(spacing), verticalArrangement = Arrangement.spacedBy(spacing),
    ) {
        items(nodes, key = { it.id }) { node ->
            val index = indices[node.id]
            val check = if (browser.isLazyMode) browser.checkStateOf(node)
                else if (index in state.sourceSelectedIndices) ShareNodeCheckState.ON else ShareNodeCheckState.OFF
            SharePoster(
                node = node,
                browser = browser,
                state = state,
                check = check,
                showSelectionVisual = showSelectionVisual,
                moreButton = showMoreButton,
                downloads = downloads,
                blur = blur,
                onDownloaded = onDownloaded,
                open = { navigation.open(node) },
            ) {
                if (state.canEdit) {
                    if (browser.isLazyMode) {
                        if (!showSelectionVisual) {
                            browser.setAllSelected(false)
                            browser.setNodeSelected(node, true)
                        } else {
                            browser.toggleNodeSelected(node)
                        }
                    } else if (index != null) {
                        state.setSourceSelected(setOf(index), check != ShareNodeCheckState.ON)
                    }
                }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                val error = folder.errorMessage
                when {
                    error != null -> ErrorBanner(error) { browser.retryFolder(id) }
                    folder.isLoading -> CircularProgressIndicator(Modifier.size(28.dp))
                    folder.hasMore -> TextButton(onClick = { browser.loadMore(id) }) {
                        Text(tr("加载更多", "Load more", "さらに読み込む", "더 불러오기", "載入更多"))
                    }
                    nodes.isEmpty() -> Text(tr("此文件夹为空", "This folder is empty", "空のフォルダーです", "빈 폴더입니다", "此資料夾為空"))
                }
            }
        }
    }
}

@Composable
private fun SharePoster(
    node: ShareTreeNode,
    browser: ShareTreeBrowser,
    state: InstantSheetState,
    check: ShareNodeCheckState,
    showSelectionVisual: Boolean,
    moreButton: Boolean,
    downloads: DownloadLauncher,
    blur: Boolean,
    onDownloaded: () -> Unit,
    open: () -> Unit,
    toggle: () -> Unit,
) {
    val services = LocalPikoServices.current
    val platform = LocalPikoPlatform.current
    var menu by remember { mutableStateOf(false) }
    val selected = showSelectionVisual && check == ShareNodeCheckState.ON
    val canPlay = state.canPreviewShareNode(node)
    val preview = if (node.isFolder) browser.folderPreviewOf(node.id) else null
    if (node.isFolder) LaunchedEffect(browser, node.id) { browser.prefetchFolderPreview(node.id) }
    val file = remember(node, preview) {
        if (node.stat.thumbnailLink.isBlank() && !preview?.coverUrl.isNullOrBlank()) node.stat.copy(thumbnailLink = preview.coverUrl)
        else node.stat
    }
    fun activate() {
        when {
            node.isFolder -> open()
            canPlay -> state.previewShareNode(node)
            else -> toggle()
        }
    }
    fun actions() = buildList {
        if (node.isFolder) add(SheetAction(Icons.Outlined.FolderOpen, tr("打开文件夹", "Open folder", "フォルダーを開く", "폴더 열기", "開啟資料夾"), open))
        if (canPlay) add(SheetAction(Icons.Outlined.PlayCircle, tr("预览播放", "Preview", "プレビュー再生", "미리 재생", "預覽播放"), ::activate))
        if (!node.isFolder && node.hash.isNotBlank()) {
            add(SheetAction(Icons.Outlined.Download, tr("下载到本机", "Download to device", "端末にダウンロード", "기기에 다운로드", "下載到本機"), {
                downloads.downloadResolved(listOf(ResolvedFile(node.name, node.sizeBytes, node.hash)), state.target?.id.orEmpty()) { notice ->
                    notice?.let(services::noticeOnTransfers)
                    onDownloaded()
                }
            }))
        }
        if (state.canEdit) add(SheetAction(if (selected) Icons.Outlined.CheckBox else Icons.Outlined.CheckBoxOutlineBlank,
            if (selected) tr("取消选择", "Deselect", "選択解除", "선택 해제", "取消選取") else tr("选择此项", "Select item", "選択", "선택", "選取此項"), toggle))
        val copy = tr("复制名称", "Copy name", "名前をコピー", "이름 복사", "複製名稱")
        add(SheetAction(Icons.Outlined.ContentCopy, copy, { platform.copyToClipboard(copy, node.name) }))
    }
    ContextMenuArea(actions = ::actions) {
        PosterCard(
            file = file, isSelectionMode = false, isSelected = selected, isHighlighted = false,
            isSpoilerBlurred = blur, isEmptyFolder = preview?.isEmpty == true,
            folderItemCount = preview?.itemCount, folderDurationMillis = preview?.durationMillis, folderSizeBytes = preview?.sizeBytes,
            onClick = ::activate, onLongClick = { menu = true }, onStartSelection = toggle,
            onSelectToggle = { toggle() }, moreButton = moreButton, onMoreClick = { menu = true },
            coverOverlay = {
                val partial = showSelectionVisual && check == ShareNodeCheckState.INDETERMINATE
                if (partial || node.id in browser.newIds) {
                    Surface(Modifier.align(Alignment.BottomStart).padding(4.dp), shape = MaterialTheme.shapes.small,
                        color = if (LocalAppearance.current.isEInk) Color.Black else MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = if (LocalAppearance.current.isEInk) Color.White else MaterialTheme.colorScheme.onTertiaryContainer) {
                        Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp)) {
                            if (partial) Text(tr("部分已选", "Partly selected", "一部選択", "일부 선택", "部分已選"), style = MaterialTheme.typography.labelSmall)
                            if (node.id in browser.newIds) Text(tr("新增", "New", "新規", "신규", "新增"), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                if (state.previewingShareNodeId == node.id) CircularProgressIndicator(Modifier.align(Alignment.Center).size(32.dp))
            },
        )
        if (menu) ActionDropdownMenu(true, actions()) { menu = false }
    }
}
