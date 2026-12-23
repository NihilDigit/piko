package dev.piko.ui.screens.instant

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Sort
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.data.repository.isPlayableVideo
import dev.piko.shared.i18n.enCount
import dev.piko.shared.i18n.tr
import dev.piko.shared.presentation.ImportTreeSource
import dev.piko.shared.presentation.ImportTreeSourceVersion
import dev.piko.shared.presentation.importSourceForest
import dev.piko.shared.presentation.localizedName
import dev.piko.shared.state.ImportStructureMode
import dev.piko.shared.state.InstantBatchState
import dev.piko.shared.state.InstantSheetState
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.*
import dev.piko.ui.i18n.stringResource
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.ui.resources.*
import dev.piko.ui.theme.LocalAppearance
import dev.piko.ui.theme.isEInk
import dev.piko.ui.theme.islandSurface
import dev.piko.ui.theme.tabular

internal data class ImportSource(
    val key: String,
    val state: InstantSheetState,
    val onRemove: (() -> Unit)? = null,
    val enabled: Boolean = true,
)

/** Owned by the workspace context, so moving between a tab and a routed page retains the same UI state. */
class ImportWorkspaceViewState {
    /** Narrow-screen expandable save options sheet state. */
    var expanded by mutableStateOf(false)
    var started by mutableStateOf(false)
    var enteredWorkspace by mutableStateOf(false)
    var managerWidthDp by mutableStateOf<Float?>(null)
    var viewMode by mutableStateOf(ImportViewMode.FLAT)
    var sortMode by mutableStateOf(ImportSortMode.SIZE_DESC)
    var activeCategories by mutableStateOf<Set<ImportFileCategory>>(emptySet())
    var query by mutableStateOf("")
    var searchShown by mutableStateOf(false)
    var collapsedDirs by mutableStateOf<Set<String>>(emptySet())
    var excludedExpanded by mutableStateOf(false)
    internal val flatListState = LazyListState()
    internal val treeListState = LazyListState()
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ImportIconToggleButton(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    uncheckedIcon: ImageVector,
    checkedIcon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
) {
    val isEInk = LocalAppearance.current.isEInk
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
        modifier = modifier,
    ) {
        FilledTonalIconToggleButton(
            checked = checked,
            onCheckedChange = onCheckedChange,
            shapes = IconButtonDefaults.toggleableShapes(),
            colors = if (isEInk) {
                IconButtonDefaults.filledTonalIconToggleButtonColors(
                    containerColor = Color.White,
                    contentColor = Color.Black,
                    checkedContainerColor = Color.Black,
                    checkedContentColor = Color.White,
                )
            } else {
                IconButtonDefaults.filledTonalIconToggleButtonColors()
            },
            modifier = if (isEInk && !checked) Modifier.border(1.dp, Color.Black, CircleShape) else Modifier,
        ) {
            Icon(
                imageVector = if (checked) checkedIcon else uncheckedIcon,
                contentDescription = label,
            )
        }
    }
}

/**
 * M3 Expressive Supporting Pane 导入工作区：
 * - 主面板（宽屏占左侧约 65%~70%，窄屏全宽）专注纯文件管理选择（平铺列表与原始目录树）；
 * - 辅助面板（宽屏右侧，窄屏折叠为紧凑底栏 + 可展开选项区）仅承载保存目标、新建文件夹名、目录结构选项与高强调主保存按钮。
 */
@Composable
internal fun ResolvedImportWorkspace(
    sources: List<ImportSource>,
    view: ImportWorkspaceViewState,
    onDownloaded: () -> Unit,
    managementShown: Boolean,
    onManagementChange: (Boolean) -> Unit,
    onShortcut: (KeyEvent) -> Boolean,
    status: @Composable () -> Unit,
    saveOptions: @Composable ColumnScope.() -> Unit,
    saveButton: @Composable () -> Unit,
) {
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val width = with(density) { viewport.width.toDp() }
    val height = with(density) { viewport.height.toDp() }
    val isEInk = LocalAppearance.current.isEInk
    val split = width >= 840.dp || (width >= 720.dp && height < 480.dp)
    val defaultSupportingWidth = if (height < 480.dp) 310.dp else 340.dp
    val maxSupportingWidth = (width - 420.dp).coerceAtLeast(280.dp)
    val supportingWidth = (view.managerWidthDp?.dp ?: defaultSupportingWidth).coerceIn(280.dp, maxSupportingWidth)

    Box(Modifier.fillMaxSize().onSizeChanged { viewport = it }.onPreviewKeyEvent(onShortcut)) {
        if (split) {
            Row(Modifier.fillMaxSize()) {
                Surface(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.islandSurface,
                    border = if (isEInk) BorderStroke(1.dp, Color.Black) else null,
                ) {
                    ImportFileSelectionPane(
                        sources = sources,
                        view = view,
                        onDownloaded = onDownloaded,
                    )
                }
                SplitPaneDragHandle(
                    onDragDeltaPx = { deltaPx ->
                        val current = view.managerWidthDp ?: defaultSupportingWidth.value
                        val deltaDp = with(density) { deltaPx.toDp().value }
                        view.managerWidthDp = (current - deltaDp).coerceIn(280f, maxSupportingWidth.value)
                    },
                    onResetWidth = { view.managerWidthDp = null },
                )
                Surface(
                    modifier = Modifier.width(supportingWidth).fillMaxHeight(),
                    shape = MaterialTheme.shapes.large,
                    color = if (isEInk) Color.White else MaterialTheme.colorScheme.surfaceContainerLow,
                    border = if (isEInk) BorderStroke(1.dp, Color.Black) else null,
                ) {
                    Column(Modifier.fillMaxSize()) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            status()
                            saveOptions()
                        }
                        Box(Modifier.fillMaxWidth().padding(14.dp)) {
                            saveButton()
                        }
                    }
                }
            }
        } else {
            val targetName = sources.firstOrNull()?.state?.target?.localizedName
                ?: tr("正在确认保存位置", "Confirming destination", "保存先を確認中", "저장 위치 확인 중", "正在確認儲存位置")
            val chevronRotation by animateFloatAsState(
                targetValue = if (managementShown) 180f else 0f,
                animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
                label = "narrow_options_chevron",
            )
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    ImportFileSelectionPane(
                        sources = sources,
                        view = view,
                        onDownloaded = onDownloaded,
                    )
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = if (isEInk) Color.White else MaterialTheme.colorScheme.surfaceContainerLow,
                    tonalElevation = if (isEInk) 0.dp else 2.dp,
                    border = if (isEInk) BorderStroke(1.dp, Color.Black) else null,
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        status()
                        AnimatedVisibility(
                            visible = managementShown,
                            enter = expandVertically(MaterialTheme.motionScheme.fastSpatialSpec()) + fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()),
                            exit = shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec()) + fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 300.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(bottom = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                saveOptions()
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.medium)
                                .clickable { onManagementChange(!managementShown) }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Folder,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = tr("保存到 $targetName", "Save to $targetName", "$targetName に保存", "${targetName}에 저장", "儲存至 $targetName"),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = tr("保存选项", "Save options", "保存設定", "저장 옵션", "儲存選項"),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Icon(
                                imageVector = Icons.Outlined.ExpandLess,
                                contentDescription = if (managementShown) tr("收起保存选项", "Collapse save options", "保存設定を閉じる", "저장 옵션 접기", "收合儲存選項") else tr("展开保存选项", "Expand save options", "保存設定を開く", "저장 옵션 펼치기", "展開儲存選項"),
                                modifier = Modifier.size(20.dp).rotate(chevronRotation),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                        saveButton()
                    }
                }
            }
        }
    }
}

@Composable
internal fun ImportStructureSelector(
    mode: ImportStructureMode,
    enabled: Boolean,
    hasSingleWrapper: Boolean,
    onModeChange: (ImportStructureMode) -> Unit,
) {
    val options = remember {
        listOf(
            ImportStructureMode.KEEP_STRUCTURE to tr("保留结构", "Keep structure", "構造を維持", "구조 유지", "保留結構"),
            ImportStructureMode.STRIP_SINGLE_WRAPPER to tr("去顶层目录", "Strip wrapper", "親階層を除去", "상위 폴더 제거", "去頂層目錄"),
            ImportStructureMode.FLATTEN to tr("拍平目录", "Flatten", "フラット化", "평면화", "拍平目錄"),
        )
    }
    val colors = MaterialTheme.colorScheme
    val isEInk = LocalAppearance.current.isEInk
    val toggleColors = OutlinedToggleButtonDefaults.colors(
        containerColor = if (isEInk) Color.White else Color.Transparent,
        contentColor = if (isEInk) Color.Black else colors.onSurfaceVariant,
        checkedContainerColor = if (isEInk) Color.Black else colors.secondaryContainer,
        checkedContentColor = if (isEInk) Color.White else colors.onSecondaryContainer,
    )
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = tr("目录结构", "Folder structure", "フォルダー構造", "폴더 구조", "目錄結構"),
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant,
        )
        @OptIn(ExperimentalMaterial3ExpressiveApi::class)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
        ) {
            options.forEachIndexed { index, (itemMode, label) ->
                val selected = itemMode == mode
                val itemEnabled = enabled && (itemMode != ImportStructureMode.STRIP_SINGLE_WRAPPER || hasSingleWrapper)
                OutlinedToggleButton(
                    checked = selected,
                    onCheckedChange = { if (!selected) onModeChange(itemMode) },
                    enabled = itemEnabled,
                    shapes = connectedToggleShapes(index, options.size),
                    colors = toggleColors,
                    border = if (isEInk) BorderStroke(1.dp, Color.Black) else OutlinedToggleButtonDefaults.border(enabled = itemEnabled, checked = selected),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 38.dp),
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun ImportFileSelectionPane(
    sources: List<ImportSource>,
    view: ImportWorkspaceViewState,
    onDownloaded: () -> Unit,
) {
    val services = LocalPikoServices.current
    val downloads = rememberDownloadLauncher()
    val platform = LocalPikoPlatform.current
    val isEInk = LocalAppearance.current.isEInk
    val isSpoilerBlurEnabled by services.preferences.spoilerBlurFlow.collectAsStateWithLifecycle(
        initialValue = services.preferences.currentSnapshot.spoilerBlurEnabled,
    )
    val sourceByKey = remember(sources) { sources.associateBy { it.key } }

    val versions = sources.map { source ->
        val resolution = source.state.resolution
        ImportTreeSourceVersion(source.key, resolution?.resource?.name ?: source.state.input, resolution?.resource?.files)
    }

    val allEntries = remember(versions, sources.map { it.state.autoExcluded }) {
        sources.flatMap { source ->
            val excludedMap = source.state.autoExcluded
            source.state.items.mapIndexed { index, item ->
                val normalized = item.file.path.replace('\\', '/').trim('/')
                val name = normalized.substringAfterLast('/')
                val dir = normalized.substringBeforeLast('/', "")
                ImportFlatEntry(
                    sourceKey = source.key,
                    index = index,
                    name = name,
                    relativeDir = dir,
                    path = normalized,
                    size = item.file.size,
                    gcid = item.file.gcid,
                    thumbnailUrl = resolvedThumbnailUrl(name, item.file.gcid, item.file.thumbnailLink),
                    isInstantReady = item.isInstantReady,
                    category = name.importFileCategory(),
                    exclusionReason = excludedMap[index],
                )
            }
        }
    }

    val categories = remember(allEntries) { presentImportCategories(allEntries) }
    val validActiveCategories = remember(view.activeCategories, categories) {
        val present = categories.mapTo(HashSet()) { it.first }
        view.activeCategories.filterTo(HashSet()) { it in present }
    }
    val visibleFlatEntries = remember(allEntries, validActiveCategories, view.query, view.sortMode) {
        filterAndSortImportEntries(allEntries, validActiveCategories, view.query, view.sortMode)
    }

    val autoExcludedEntries = remember(allEntries) { allEntries.filter { it.exclusionReason != null } }
    val selectedCount = sources.sumOf { it.state.sourceSelection.size }
    val selectedBytes = sources.sumOf { src ->
        val items = src.state.items
        src.state.sourceSelection.selectedIndicesSorted().sumOf { idx -> items.getOrNull(idx)?.file?.size ?: 0L }
    }
    val hasPendingSources = sources.any { it.state.items.isEmpty() }
    val isSingleFileFastPath = sources.size == 1 && allEntries.size == 1 && autoExcludedEntries.isEmpty() && !hasPendingSources
    val editable = sources.any { it.enabled && it.state.canEdit }

    var detailsSource by remember { mutableStateOf<ImportSource?>(null) }
    fun sourceActions(source: ImportSource): List<SheetAction> = buildList {
        add(SheetAction(Icons.Outlined.ContentCopy, tr("复制来源链接", "Copy source link", "ソースリンクをコピー", "출처 링크 복사", "複製來源連結"), { platform.copyToClipboard(tr("来源链接", "Source link", "ソースリンク", "출처 링크", "來源連結"), source.state.input) }))
        if (source.enabled && source.state.canEdit && source.state.input.isNotBlank()) {
            add(SheetAction(Icons.Outlined.Refresh, tr("重新解析链接", "Resolve link again", "リンクを再解析", "링크 다시 분석", "重新解析連結"), source.state::retryResolve))
        }
        if (source.enabled) {
            source.onRemove?.let { remove ->
                add(SheetAction(Icons.Outlined.Close, tr("移除此链接", "Remove this link", "このリンクを削除", "이 링크 삭제", "移除此連結"), remove, destructive = true))
            }
        }
    }

    fun downloadEntry(source: ImportSource, index: Int) {
        val item = source.state.items.getOrNull(index)?.takeIf { it.isInstantReady } ?: return
        downloads.downloadResolved(listOf(item.file), source.state.target?.id.orEmpty()) { notice ->
            notice?.let(services::noticeOnTransfers)
            onDownloaded()
        }
    }

    if (isSingleFileFastPath) {
        val entry = allEntries.single()
        val source = sources.single()
        val state = source.state
        val isSelected = entry.index in state.sourceSelection
        val visual = remember(entry) {
            FileVisual(
                name = entry.name,
                isFolder = false,
                thumbnail = entry.thumbnailUrl,
                isVideo = entry.name.isPlayableVideo(),
                stableId = entry.gcid,
            )
        }
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = tr("准备保存的文件", "File ready to save", "保存するファイル", "저장할 파일", "準備儲存的檔案"),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Surface(
                shape = MaterialTheme.shapes.large,
                color = if (isEInk) Color.White else MaterialTheme.colorScheme.surfaceContainerHigh,
                border = if (isEInk) BorderStroke(1.dp, Color.Black) else null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = source.enabled && state.canEdit) {
                            state.setSourceSelected(setOf(entry.index), !isSelected)
                        }
                        .padding(horizontal = 12.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    FileItemSelectionControl(
                        FileItemSelection(
                            state = if (isSelected) ToggleableState.On else ToggleableState.Off,
                            onToggle = {
                                if (source.enabled && state.canEdit) {
                                    state.setSourceSelected(setOf(entry.index), !isSelected)
                                }
                            },
                            enabled = source.enabled && state.canEdit,
                            label = tr("选择 ${entry.name}", "Select ${entry.name}", "${entry.name} を選択", "${entry.name} 선택", "選取 ${entry.name}"),
                        ),
                    )
                    FileListLeadingVisual(
                        file = visual,
                        size = 48.dp,
                        isSpoilerBlurred = isSpoilerBlurEnabled,
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = entry.name,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val meta = buildList {
                            add(entry.size.toReadableSize())
                            if (!entry.isInstantReady) add(tr("未收录，需离线下载", "Not indexed, requires cloud download", "未収録（クラウドダウンロード必要）", "미등록, 클라우드 다운로드 필요", "未收錄，需離線下載"))
                        }
                        MetaRow(
                            parts = meta,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (!entry.isInstantReady) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (state.canPreview(entry.index)) {
                        PreviewButton(
                            onClick = { state.preview(entry.index) },
                            isPreviewing = state.previewingIndex == entry.index,
                        )
                    }
                    if (entry.isInstantReady) {
                        DownloadContentButton(onClick = { downloadEntry(source, entry.index) })
                    }
                }
            }
        }
        return
    }

    val isFiltering = validActiveCategories.isNotEmpty() || view.query.isNotBlank()
    val allVisibleSelected = visibleFlatEntries.isNotEmpty() && visibleFlatEntries.all { entry ->
        val state = sourceByKey[entry.sourceKey]?.state
        state != null && entry.index in state.sourceSelection
    }

    fun toggleVisibleSelection() {
        val targetSelected = !allVisibleSelected
        for ((sourceKey, group) in visibleFlatEntries.groupBy { it.sourceKey }) {
            val src = sourceByKey[sourceKey] ?: continue
            if (src.enabled && src.state.canEdit) {
                src.state.setSourceSelected(group.mapTo(HashSet()) { it.index }, targetSelected)
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        // Primary pane header toolbar: selection count, view toggle (Flat / Tree), sort menu, search toggle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = if (allEntries.isNotEmpty()) {
                    tr(
                        "已选 $selectedCount / ${allEntries.size} 项，共 ${selectedBytes.toReadableSize()}",
                        "Selected $selectedCount / ${allEntries.size}, ${selectedBytes.toReadableSize()}",
                        "$selectedCount / ${allEntries.size} 項目を選択、合計 ${selectedBytes.toReadableSize()}",
                        "$selectedCount / ${allEntries.size}개 선택, 총 ${selectedBytes.toReadableSize()}",
                        "已選 $selectedCount / ${allEntries.size} 項，共 ${selectedBytes.toReadableSize()}",
                    )
                } else {
                    tr("文件列表", "Files", "ファイル一覧", "파일 목록", "檔案清單")
                },
                style = MaterialTheme.typography.labelLarge.tabular,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (allEntries.size > 1) {
                if (view.viewMode == ImportViewMode.FLAT) {
                    ImportSortMenuButton(
                        sortMode = view.sortMode,
                        onSortChange = { view.sortMode = it },
                    )
                }
                ImportViewModeToggle(
                    viewMode = view.viewMode,
                    onViewModeChange = { view.viewMode = it },
                )
                ImportIconToggleButton(
                    checked = view.searchShown || view.query.isNotEmpty(),
                    onCheckedChange = { next ->
                        view.searchShown = next
                        if (!next) view.query = ""
                    },
                    uncheckedIcon = Icons.Outlined.Search,
                    checkedIcon = Icons.Filled.Search,
                    label = tr("搜索文件", "Search files", "ファイルを検索", "파일 검색", "搜尋檔案"),
                )
            }
        }

        if (view.searchShown || view.query.isNotEmpty()) {
            PillSearchField(
                query = view.query,
                onQueryChange = { view.query = it },
                placeholder = tr("搜索文件名或路径", "Search file name or path", "ファイル名またはパスを検索", "파일 이름 또는 경로 검색", "搜尋檔案名稱或路徑"),
                clearLabel = tr("清空搜索", "Clear search", "検索を消去", "검색 지우기", "清除搜尋"),
                closeLabel = tr("关闭搜索", "Close search", "検索を閉じる", "검색 닫기", "關閉搜尋"),
                onClose = { view.searchShown = false },
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                autoFocus = view.searchShown && view.query.isEmpty(),
            )
        }

        // Dynamic positive M3 FilterChips + quick select/deselect for filtered set
        if (allEntries.size > 1) {
            val chipScroll = rememberScrollState()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (categories.size > 1) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(chipScroll)
                            .verticalWheelScrollsRow(chipScroll),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        categories.forEach { (category, count) ->
                            val selected = category in validActiveCategories
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    view.activeCategories = if (selected) {
                                        validActiveCategories - category
                                    } else {
                                        validActiveCategories + category
                                    }
                                },
                                label = { Text("${category.label} $count", style = MaterialTheme.typography.labelLarge.tabular) },
                                leadingIcon = if (selected) {
                                    {
                                        Icon(
                                            imageVector = Icons.Outlined.Check,
                                            contentDescription = null,
                                            modifier = Modifier.size(FilterChipDefaults.IconSize),
                                        )
                                    }
                                } else null,
                                border = if (isEInk) BorderStroke(1.dp, Color.Black) else FilterChipDefaults.filterChipBorder(enabled = true, selected = selected),
                                colors = if (isEInk) {
                                    FilterChipDefaults.filterChipColors(
                                        containerColor = Color.White,
                                        labelColor = Color.Black,
                                        selectedContainerColor = Color.Black,
                                        selectedLabelColor = Color.White,
                                        selectedLeadingIconColor = Color.White,
                                    )
                                } else {
                                    FilterChipDefaults.filterChipColors()
                                },
                            )
                        }
                    }
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (visibleFlatEntries.isNotEmpty()) {
                    TextButton(
                        onClick = ::toggleVisibleSelection,
                        enabled = editable,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = when {
                                isFiltering && allVisibleSelected -> tr("取消当前", "Deselect shown", "表示中を解除", "표시 항목 해제", "取消目前")
                                isFiltering -> tr("全选当前", "Select shown", "表示中を全選択", "표시 항목 전체 선택", "全選目前")
                                allVisibleSelected -> tr("取消全选", "Deselect all", "すべて選択解除", "모두 선택 해제", "取消全選")
                                else -> tr("全选", "Select all", "すべて選択", "모두 선택", "全選")
                            },
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }

        // Expandable transparent auto-exclusion banner
        if (autoExcludedEntries.isNotEmpty()) {
            AutoExcludedBanner(
                entries = autoExcludedEntries,
                sourceByKey = sourceByKey,
                expanded = view.excludedExpanded,
                onExpandedChange = { view.excludedExpanded = it },
                editable = editable,
            )
        }

        // Main file management list: Flat list (default) or Raw folder tree
        if (allEntries.isEmpty() && !hasPendingSources) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                PikoEmptyState(
                    title = tr("暂无可选择的文件", "No files available", "選択できるファイルがありません", "선택할 수 있는 파일이 없습니다", "沒有可選取的檔案"),
                    icon = Icons.Outlined.FolderOff,
                )
            }
        } else if (view.viewMode == ImportViewMode.FLAT) {
            if (visibleFlatEntries.isEmpty() && !hasPendingSources) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    PikoEmptyState(
                        title = tr("没有匹配的文件", "No matching files", "一致するファイルはありません", "일치하는 파일이 없습니다", "沒有符合的檔案"),
                        icon = Icons.Outlined.SearchOff,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    state = view.flatListState,
                    contentPadding = PaddingValues(bottom = 8.dp),
                ) {
                    items(visibleFlatEntries, key = { "flat:${it.sourceKey}:${it.index}" }) { entry ->
                        val source = sourceByKey[entry.sourceKey] ?: return@items
                        val state = source.state
                        val rowEditable = source.enabled && state.canEdit
                        val isSelected = entry.index in state.sourceSelection
                        val visual = remember(entry) {
                            FileVisual(
                                name = entry.name,
                                isFolder = false,
                                thumbnail = entry.thumbnailUrl,
                                isVideo = entry.name.isPlayableVideo(),
                                stableId = entry.gcid,
                            )
                        }
                        ContextMenuArea(actions = { sourceActions(source) }) {
                            ImportFlatFileRow(
                                entry = entry,
                                visual = visual,
                                selected = isSelected,
                                editable = rowEditable,
                                isSpoilerBlurred = isSpoilerBlurEnabled,
                                isPreviewing = state.previewingIndex == entry.index,
                                canPreview = state.canPreview(entry.index),
                                onToggle = { state.setSourceSelected(setOf(entry.index), !isSelected) },
                                onPreview = { state.preview(entry.index) },
                                onDownload = { downloadEntry(source, entry.index) },
                                onLongClick = { detailsSource = source },
                            )
                        }
                    }
                    pendingSourceItems(sources, view.query, ::sourceActions) { detailsSource = it }
                }
            }
        } else {
            val forest = remember(versions) {
                importSourceForest(versions.map { v -> ImportTreeSource(v.key, v.files.orEmpty().map { it.path }) })
            }
            val categoryByFile = remember(allEntries) {
                allEntries.associate { (it.sourceKey to it.index) to it.category }
            }
            val entryByFile = remember(allEntries) {
                allEntries.associateBy { it.sourceKey to it.index }
            }
            LaunchedEffect(forest) {
                if (forest.size > 200 && view.collapsedDirs.isEmpty()) {
                    view.collapsedDirs = forest.filter { it.node.isFolder && it.node.depth >= 1 }.mapTo(HashSet()) { it.key }
                }
            }
            val visibleNodes = remember(forest, view.collapsedDirs, view.query, validActiveCategories, categoryByFile) {
                val expanded = forest.filter { it.node.isFolder && it.key !in view.collapsedDirs }.mapTo(HashSet()) { it.key }
                filterImportTreeSources(forest, expanded, view.query, validActiveCategories, categoryByFile)
            }
            val hasBranches = remember(visibleNodes) { visibleNodes.any { it.node.isFolder } }

            if (visibleNodes.isEmpty() && !hasPendingSources) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    PikoEmptyState(
                        title = tr("没有匹配的文件", "No matching files", "一致するファイルはありません", "일치하는 파일이 없습니다", "沒有符合的檔案"),
                        icon = Icons.Outlined.SearchOff,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    state = view.treeListState,
                    contentPadding = PaddingValues(bottom = 8.dp),
                ) {
                    items(visibleNodes, key = { "tree:${it.key}" }) { entry ->
                        val source = sourceByKey[entry.sourceKey] ?: return@items
                        val state = source.state
                        val rowEditable = source.enabled && state.canEdit
                        val node = entry.node
                        val selectedInNode = state.sourceSelection.countIn(node.indices)
                        val checkedState = when (selectedInNode) {
                            0 -> ToggleableState.Off
                            node.indices.size -> ToggleableState.On
                            else -> ToggleableState.Indeterminate
                        }
                        val toggleExpand = {
                            view.collapsedDirs = if (entry.key in view.collapsedDirs) {
                                view.collapsedDirs - entry.key
                            } else {
                                view.collapsedDirs + entry.key
                            }
                        }
                        val fileIndex = node.fileIndex
                        val flatEntry = fileIndex?.let { entryByFile[entry.sourceKey to it] }
                        val visual = remember(node.key, node.name, node.isFolder, flatEntry) {
                            if (node.isFolder) {
                                FileVisual(node.name, isFolder = true)
                            } else {
                                FileVisual(
                                    name = node.name,
                                    isFolder = false,
                                    thumbnail = flatEntry?.thumbnailUrl,
                                    isVideo = node.name.isPlayableVideo(),
                                    stableId = flatEntry?.gcid,
                                )
                            }
                        }
                        val folderBytes = remember(node.isFolder, node.indices, state.items) {
                            if (node.isFolder) node.indices.sumOf { idx -> state.items.getOrNull(idx)?.file?.size ?: 0L } else 0L
                        }
                        ContextMenuArea(actions = { sourceActions(source) }) {
                            ImportTreeEntryRow(
                                name = node.name,
                                depth = node.depth,
                                isFolder = node.isFolder,
                                expanded = if (node.isFolder) entry.key !in view.collapsedDirs else null,
                                reserveExpandSpace = hasBranches,
                                checkedState = checkedState,
                                editable = rowEditable,
                                visual = visual,
                                isSpoilerBlurred = isSpoilerBlurEnabled,
                                metadata = if (node.isFolder) {
                                    listOf(
                                        tr("${node.indices.size} 个文件", "${enCount(node.indices.size, "file", "files")}", "${node.indices.size} ファイル", "파일 ${node.indices.size}개", "${node.indices.size} 個檔案"),
                                        folderBytes.toReadableSize(),
                                    )
                                } else {
                                    buildList {
                                        flatEntry?.let { add(it.size.toReadableSize()) }
                                        if (flatEntry != null && !flatEntry.isInstantReady) {
                                            add(tr("未收录", "Not indexed", "未収録", "미등록", "未收錄"))
                                        }
                                    }
                                },
                                metadataIsAttention = flatEntry != null && !flatEntry.isInstantReady,
                                onExpand = toggleExpand,
                                onToggleSelect = {
                                    if (rowEditable) state.setSourceSelected(node.indices, checkedState != ToggleableState.On)
                                },
                                onRowClick = {
                                    if (node.isFolder) toggleExpand()
                                    else if (rowEditable) state.setSourceSelected(node.indices, checkedState != ToggleableState.On)
                                },
                                onLongClick = { detailsSource = source },
                                trailing = if (fileIndex != null && flatEntry != null) {
                                    {
                                        if (state.canPreview(fileIndex)) {
                                            PreviewButton(
                                                onClick = { state.preview(fileIndex) },
                                                isPreviewing = state.previewingIndex == fileIndex,
                                            )
                                        }
                                        if (flatEntry.isInstantReady) {
                                            DownloadContentButton(onClick = { downloadEntry(source, fileIndex) })
                                        }
                                    }
                                } else null,
                            )
                        }
                    }
                    pendingSourceItems(sources, view.query, ::sourceActions) { detailsSource = it }
                }
            }
        }
    }

    detailsSource?.let { source ->
        ItemDetailsSheet(
            title = source.state.resolution?.resource?.name ?: tr("来源链接", "Source link", "ソースリンク", "출처 링크", "來源連結"),
            headerIcon = { Icon(Icons.Outlined.Link, null) },
            onDismiss = { detailsSource = null },
            extraLines = { Text(source.state.input, style = MaterialTheme.typography.bodySmall) },
            actions = sourceActions(source),
        )
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.pendingSourceItems(
    sources: List<ImportSource>,
    query: String,
    sourceActions: (ImportSource) -> List<SheetAction>,
    onDetails: (ImportSource) -> Unit,
) {
    val pending = sources.filter { it.state.items.isEmpty() && (query.isBlank() || it.state.input.contains(query, true)) }
    @OptIn(ExperimentalFoundationApi::class)
    items(pending, key = { "pending:${it.key}" }) { source ->
        val state = source.state
        val longClick = fileItemLongPress { onDetails(source) }
        ContextMenuArea(actions = { sourceActions(source) }) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(onClick = {}, onLongClick = longClick)
                        .heightIn(min = 56.dp)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (state.isResolving) {
                        CompactProgressIndicator(size = 20.dp)
                    } else {
                        Icon(
                            Icons.Outlined.Link,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = state.resolution?.resource?.name ?: state.input,
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = state.errorMessage ?: when {
                                state.isResolving -> tr("正在解析链接", "Resolving link", "リンクを解析中", "링크 분석 중", "正在解析連結")
                                state.needsSharePassCode -> tr("需要提取码", "Access code required", "アクセスコードが必要です", "접근 코드 필요", "需要提取碼")
                                else -> tr("整条链接离线下载", "Download entire link to cloud", "リンク全体をクラウドダウンロード", "전체 링크 클라우드 다운로드", "整條連結離線下載")
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (state.errorMessage != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        SharePassCodeInput(state)
    }
}

@Composable
private fun AutoExcludedBanner(
    entries: List<ImportFlatEntry>,
    sourceByKey: Map<String, ImportSource>,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    editable: Boolean,
) {
    val isEInk = LocalAppearance.current.isEInk
    val colors = MaterialTheme.colorScheme
    val recoveredCount = entries.count { entry ->
        val state = sourceByKey[entry.sourceKey]?.state
        state != null && entry.index in state.sourceSelection
    }
    val stillExcludedCount = entries.size - recoveredCount
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "auto_excluded_chevron",
    )

    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = MaterialTheme.shapes.medium,
        color = if (isEInk) Color.White else colors.surfaceContainerHigh,
        contentColor = if (isEInk) Color.Black else colors.onSurface,
        border = if (isEInk) BorderStroke(1.dp, Color.Black) else null,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onExpandedChange(!expanded) }
                    .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.FilterAltOff,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (isEInk) Color.Black else colors.onSurfaceVariant,
                )
                Text(
                    text = if (recoveredCount == 0) {
                        tr(
                            "已自动排除 ${entries.size} 项",
                            "Auto-excluded ${enCount(entries.size, "item", "items")}",
                            "${entries.size} 項目を自動除外",
                            "${entries.size}개 항목 자동 제외됨",
                            "已自動排除 ${entries.size} 項",
                        )
                    } else {
                        tr(
                            "已自动排除 ${entries.size} 项，已恢复 $recoveredCount 项",
                            "Auto-excluded ${entries.size}, restored $recoveredCount",
                            "${entries.size} 項目を自動除外、$recoveredCount 項目を復元",
                            "${entries.size}개 자동 제외, ${recoveredCount}개 복구됨",
                            "已自動排除 ${entries.size} 項，已恢復 $recoveredCount 項",
                        )
                    },
                    style = MaterialTheme.typography.labelLarge.tabular,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (stillExcludedCount > 0 && editable) {
                    TextButton(
                        onClick = {
                            sourceByKey.values.forEach { src ->
                                if (src.enabled && src.state.canEdit) src.state.restoreAllAutoExcluded()
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        Text(tr("全部恢复", "Restore all", "すべて復元", "모두 복구", "全部恢復"))
                    }
                }
                Icon(
                    imageVector = Icons.Outlined.ExpandMore,
                    contentDescription = if (expanded) tr("收起已排除列表", "Collapse excluded list", "除外一覧を閉じる", "제외 목록 접기", "收合已排除清單") else tr("展开已排除列表", "Expand excluded list", "除外一覧を開く", "제외 목록 펼치기", "展開已排除清單"),
                    modifier = Modifier.size(20.dp).padding(end = 4.dp).rotate(chevronRotation),
                    tint = if (isEInk) Color.Black else colors.onSurfaceVariant,
                )
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(MaterialTheme.motionScheme.fastSpatialSpec()) + fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()),
                exit = shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec()) + fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(start = 12.dp, end = 8.dp, bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    entries.forEach { entry ->
                        val source = sourceByKey[entry.sourceKey] ?: return@forEach
                        val state = source.state
                        val restored = entry.index in state.sourceSelection
                        val rowEditable = source.enabled && state.canEdit
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .clickable(enabled = rowEditable) {
                                    state.setSourceSelected(setOf(entry.index), !restored)
                                }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.name,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (restored) colors.onSurface else colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val meta = buildList {
                                    add(entry.size.toReadableSize())
                                    entry.exclusionReason?.let { add(it.label) }
                                }
                                MetaRow(
                                    parts = meta,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                            TextButton(
                                onClick = { state.setSourceSelected(setOf(entry.index), !restored) },
                                enabled = rowEditable,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                Text(
                                    text = if (restored) {
                                        tr("取消恢复", "Exclude", "除外に戻す", "다시 제외", "取消恢復")
                                    } else {
                                        tr("恢复", "Restore", "復元", "복구", "恢復")
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ImportFlatFileRow(
    entry: ImportFlatEntry,
    visual: FileVisual,
    selected: Boolean,
    editable: Boolean,
    isSpoilerBlurred: Boolean,
    isPreviewing: Boolean,
    canPreview: Boolean,
    onToggle: () -> Unit,
    onPreview: () -> Unit,
    onDownload: () -> Unit,
    onLongClick: () -> Unit,
) {
    val hover = fileItemHover()
    val colors = MaterialTheme.colorScheme
    val isEInk = LocalAppearance.current.isEInk
    val bgColor = when {
        isEInk -> Color.Transparent
        hover.mouseHovered -> colors.onSurface.copy(alpha = 0.05f)
        else -> Color.Transparent
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .then(hover.modifier),
        color = bgColor,
        contentColor = colors.onSurface,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    enabled = editable,
                    onClick = onToggle,
                    onLongClick = fileItemLongPress(onLongClick),
                )
                .heightIn(min = 52.dp)
                .padding(start = 6.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FileItemSelectionControl(
                FileItemSelection(
                    state = if (selected) ToggleableState.On else ToggleableState.Off,
                    onToggle = onToggle,
                    enabled = editable,
                    label = tr("选择 ${entry.name}", "Select ${entry.name}", "${entry.name} を選択", "${entry.name} 선택", "選取 ${entry.name}"),
                ),
            )
            FileListLeadingVisual(
                file = visual,
                size = 40.dp,
                isSpoilerBlurred = isSpoilerBlurred,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (selected) colors.onSurface else colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val metaParts = buildList {
                    add(entry.size.toReadableSize())
                    if (entry.relativeDir.isNotEmpty()) add(entry.relativeDir)
                    if (!entry.isInstantReady) add(tr("未收录", "Not indexed", "未収録", "미등록", "未收錄"))
                    if (entry.exclusionReason != null && !selected) add(tr("已自动排除", "Auto-excluded", "自動除外済み", "자동 제외됨", "已自動排除"))
                }
                MetaRow(
                    parts = metaParts,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (!entry.isInstantReady) colors.tertiary else colors.onSurfaceVariant,
                )
            }
            if (canPreview) {
                PreviewButton(onClick = onPreview, isPreviewing = isPreviewing)
            }
            if (entry.isInstantReady) {
                DownloadContentButton(onClick = onDownload)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ImportTreeEntryRow(
    name: String,
    depth: Int,
    isFolder: Boolean,
    expanded: Boolean?,
    reserveExpandSpace: Boolean,
    checkedState: ToggleableState,
    editable: Boolean,
    visual: FileVisual,
    isSpoilerBlurred: Boolean,
    metadata: List<String>,
    metadataIsAttention: Boolean,
    onExpand: () -> Unit,
    onToggleSelect: () -> Unit,
    onRowClick: () -> Unit,
    onLongClick: () -> Unit,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val hover = fileItemHover()
    val colors = MaterialTheme.colorScheme
    val isEInk = LocalAppearance.current.isEInk
    val bgColor = when {
        isEInk -> Color.Transparent
        hover.mouseHovered -> colors.onSurface.copy(alpha = 0.05f)
        else -> Color.Transparent
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .then(hover.modifier),
        color = bgColor,
        contentColor = colors.onSurface,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onRowClick,
                    onLongClick = fileItemLongPress(onLongClick),
                )
                .heightIn(min = 48.dp)
                .padding(start = 4.dp + 16.dp * depth, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (expanded != null) {
                IconButton(
                    onClick = onExpand,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = if (expanded) {
                            tr("收起 $name", "Collapse $name", "$name を折りたたむ", "$name 접기", "收合 $name")
                        } else {
                            tr("展开 $name", "Expand $name", "$name を展開", "$name 펼치기", "展開 $name")
                        },
                        modifier = Modifier.size(18.dp).rotate(if (expanded) 90f else 0f),
                    )
                }
            } else if (reserveExpandSpace) {
                Spacer(Modifier.width(36.dp))
            }
            FileItemSelectionControl(
                FileItemSelection(
                    state = checkedState,
                    onToggle = onToggleSelect,
                    enabled = editable,
                    label = tr("选择 $name", "Select $name", "$name を選択", "$name 선택", "選取 $name"),
                ),
            )
            FileListLeadingVisual(
                file = visual,
                size = 36.dp,
                isSpoilerBlurred = isSpoilerBlurred,
            )
            Spacer(Modifier.width(4.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (isFolder) FontWeight.Medium else null,
                    color = if (checkedState == ToggleableState.Off) colors.onSurfaceVariant else colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (metadata.isNotEmpty()) {
                    MetaRow(
                        parts = metadata,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (metadataIsAttention) colors.tertiary else colors.onSurfaceVariant,
                    )
                }
            }
            if (trailing != null) {
                Row(verticalAlignment = Alignment.CenterVertically, content = trailing)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ImportViewModeToggle(
    viewMode: ImportViewMode,
    onViewModeChange: (ImportViewMode) -> Unit,
) {
    val options = remember {
        listOf(
            Triple(ImportViewMode.FLAT, Icons.AutoMirrored.Outlined.ViewList, tr("平铺列表", "Flat list", "フラット表示", "평면 목록", "平鋪清單")),
            Triple(ImportViewMode.TREE, Icons.Outlined.AccountTree, tr("目录树", "Folder tree", "フォルダーツリー", "폴더 트리", "目錄樹")),
        )
    }
    val colors = MaterialTheme.colorScheme
    val isEInk = LocalAppearance.current.isEInk
    val toggleColors = OutlinedToggleButtonDefaults.colors(
        containerColor = if (isEInk) Color.White else Color.Transparent,
        contentColor = if (isEInk) Color.Black else colors.onSurfaceVariant,
        checkedContainerColor = if (isEInk) Color.Black else colors.secondaryContainer,
        checkedContentColor = if (isEInk) Color.White else colors.onSecondaryContainer,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
        options.forEachIndexed { index, (mode, icon, label) ->
            val selected = mode == viewMode
            TooltipBox(
                positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
                tooltip = { PlainTooltip { Text(label) } },
                state = rememberTooltipState(),
            ) {
                OutlinedToggleButton(
                    checked = selected,
                    onCheckedChange = { if (!selected) onViewModeChange(mode) },
                    shapes = connectedToggleShapes(index, options.size),
                    colors = toggleColors,
                    border = if (isEInk) BorderStroke(1.dp, Color.Black) else OutlinedToggleButtonDefaults.border(enabled = true, checked = selected),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    modifier = Modifier.heightIn(min = 38.dp),
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = label,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ImportSortMenuButton(
    sortMode: ImportSortMode,
    onSortChange: (ImportSortMode) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val options = ImportSortMode.entries
    Box {
        TooltipIconButton(
            icon = Icons.AutoMirrored.Outlined.Sort,
            label = tr("排序：${sortMode.label}", "Sort: ${sortMode.label}", "並び替え：${sortMode.label}", "정렬: ${sortMode.label}", "排序：${sortMode.label}"),
            onClick = { open = true },
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PikoDropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
        ) {
            options.forEachIndexed { index, option ->
                val selected = option == sortMode
                DropdownMenuItem(
                    onClick = {
                        open = false
                        onSortChange(option)
                    },
                    text = {
                        Text(
                            text = option.label,
                            color = if (selected) MaterialTheme.colorScheme.primary else Color.Unspecified,
                        )
                    },
                    shape = menuItemShape(index, options.size),
                    trailingContent = if (selected) {
                        {
                            Icon(
                                imageVector = Icons.Outlined.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    } else null,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SplitPaneDragHandle(
    onDragDeltaPx: (Float) -> Unit,
    onResetWidth: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var dragging by remember { mutableStateOf(false) }
    val latestDrag by rememberUpdatedState(onDragDeltaPx)
    val colors = MaterialTheme.colorScheme
    val isEInk = LocalAppearance.current.isEInk
    val pillColor by animateColorAsState(
        targetValue = when {
            isEInk -> Color.Black
            dragging -> colors.primary
            hovered -> colors.onSurfaceVariant
            else -> colors.outlineVariant
        },
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "split_pane_handle",
    )
    val resizeCursor = LocalHorizontalResizeCursor.current
    Box(
        modifier = Modifier
            .width(12.dp)
            .fillMaxHeight()
            .then(if (resizeCursor != null) Modifier.pointerHoverIcon(resizeCursor) else Modifier)
            .hoverable(interaction)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = {},
                onDoubleClick = onResetWidth,
            )
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { dragging = true },
                    onDragEnd = { dragging = false },
                    onDragCancel = { dragging = false },
                ) { change, dragAmount ->
                    change.consume()
                    latestDrag(dragAmount)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .width(if (dragging || hovered) 4.dp else 3.dp)
                .height(if (dragging) 48.dp else 36.dp)
                .clip(CircleShape)
                .background(pillColor),
        )
    }
}

@Composable
internal fun ImportResolutionStatus(state: InstantSheetState, notice: PanelNotice?) {
    val plan = state.savePlan
    val missing = state.sourceSelectedIndices.count { !state.items[it].isInstantReady }
    val error = state.saveBlockReason ?: state.errorMessage ?: when {
        state.willCreateFolder && state.folderNameToSave.isBlank() -> tr("保存文件夹名称不能为空", "Save folder name cannot be empty", "保存先フォルダー名を入力してください", "저장 폴더 이름을 입력해 주세요", "儲存資料夾名稱不能為空")
        state.effectiveSaveAsReference && state.missingReferenceCount > 0 && state.referenceItemsToSave.isEmpty() -> tr("所选项目均缺少引用，无法以引用保存", "Selected items lack references and cannot be saved as references", "選択した項目に参照情報がないため、参照として保存できません", "선택한 항목에 참조가 없어 참조로 저장할 수 없습니다", "所選項目均缺少引用，無法以引用儲存")
        plan?.lacksSpace == true -> tr("网盘空间不足，请减少选择或更换保存位置", "Not enough cloud space. Select fewer files or change destination", "空き容量が不足しています。選択を減らすか保存先を変更してください", "클라우드 공간이 부족합니다. 선택을 줄이거나 저장 위치를 변경하세요", "雲端硬碟空間不足，請減少選取項目或更換儲存位置")
        plan?.lacksOfflineCount == true -> tr("今日离线次数已用完", "Daily cloud download limit reached", "本日のクラウドダウンロード回数を使い切りました", "오늘의 클라우드 다운로드 횟수를 모두 사용했습니다", "今日離線次數已用完")
        else -> null
    }
    val message = error ?: notice?.text ?: when {
        state.isResolving -> tr("正在解析链接", "Resolving link", "リンクを解析中", "링크 분석 중", "正在解析連結")
        state.resolution?.resource?.truncated == true -> tr("清单不完整，自动裁剪已停用", "Incomplete file list; automatic trimming disabled", "ファイル一覧が不完全なため、自動整理を無効にしました", "파일 목록이 불완전하여 자동 정리를 껐습니다", "清單不完整，已停用自動裁剪")
        state.effectiveSaveAsReference && state.missingReferenceCount > 0 -> tr("已选文件中有 ${state.missingReferenceCount} 项缺少引用，保存时将跳过", "${state.missingReferenceCount} selected items lack references and will be skipped", "選択した ${state.missingReferenceCount} 項目に参照がなく、保存時にスキップします", "선택한 ${state.missingReferenceCount}개 항목에 참조가 없어 저장 시 건너뜁니다", "已選檔案中有 ${state.missingReferenceCount} 項缺少引用，儲存時將略過")
        missing > 0 -> tr("已选文件中有 $missing 项未收录", "$missing selected items are not indexed", "選択した $missing 項目は未収録です", "선택한 ${missing}개 항목이 미등록입니다", "已選檔案中有 $missing 項未收錄")
        else -> null
    }
    if (message != null) {
        val isError = error != null || notice?.isError == true
        val colors = MaterialTheme.colorScheme
        val isEInk = LocalAppearance.current.isEInk
        val containerColor = when {
            isEInk -> Color.White
            isError -> colors.errorContainer
            else -> colors.surfaceContainerHigh
        }
        val contentColor = when {
            isEInk -> Color.Black
            isError -> colors.onErrorContainer
            else -> colors.onSurfaceVariant
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = containerColor,
            contentColor = contentColor,
            border = if (isEInk) BorderStroke(1.dp, Color.Black) else null,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (state.isResolving && !isError) {
                    CompactProgressIndicator(size = 18.dp, color = contentColor)
                } else {
                    Icon(
                        imageVector = if (isError) Icons.Outlined.ErrorOutline else Icons.Outlined.Info,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = contentColor,
                    )
                }
                Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = contentColor)
                if (state.effectiveSaveAsReference && state.missingReferenceCount > 0 && state.referenceItemsToSave.isNotEmpty()) {
                    TextButton(onClick = state::deselectUnindexed, enabled = state.canEdit) { Text(stringResource(Res.string.text_uncheck)) }
                }
                if (state.resolution?.resource?.truncated == true) {
                    TooltipIconButton(
                        Icons.Outlined.Refresh,
                        tr("重新解析链接", "Resolve link again", "リンクを再解析", "링크 다시 분석", "重新解析連結"),
                        state::retryResolve,
                        enabled = state.canEdit,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ImportBatchStatus(batch: InstantBatchState, notice: PanelNotice?) {
    val error = batch.blockedReason ?: when {
        batch.lacksSpace -> tr("网盘空间不足：需要 ${batch.neededBytes.toReadableSize()}，剩余 ${(batch.remainingBytes ?: 0L).coerceAtLeast(0L).toReadableSize()}", "Insufficient cloud space: ${batch.neededBytes.toReadableSize()} required, ${(batch.remainingBytes ?: 0L).coerceAtLeast(0L).toReadableSize()} available", "空き容量不足：${batch.neededBytes.toReadableSize()} 必要、空き容量 ${(batch.remainingBytes ?: 0L).coerceAtLeast(0L).toReadableSize()}", "클라우드 공간 부족: ${batch.neededBytes.toReadableSize()} 필요, 남은 공간 ${(batch.remainingBytes ?: 0L).coerceAtLeast(0L).toReadableSize()}", "雲端硬碟空間不足：需要 ${batch.neededBytes.toReadableSize()}，剩餘 ${(batch.remainingBytes ?: 0L).coerceAtLeast(0L).toReadableSize()}")
        batch.lacksOfflineCount -> tr("需使用 ${batch.offlineCount} 次离线下载额度，今日剩余 ${batch.offlineLeft} 次", "Requires ${batch.offlineCount} cloud downloads; ${batch.offlineLeft} remaining today", "${batch.offlineCount} 回のクラウドダウンロード枠が必要です（本日の残り ${batch.offlineLeft} 回）", "클라우드 다운로드 할당량 ${batch.offlineCount}회 필요 (오늘 ${batch.offlineLeft}회 남음)", "需使用 ${batch.offlineCount} 次離線下載額度，今日剩餘 ${batch.offlineLeft} 次")
        else -> null
    }
    val message = error ?: notice?.text ?: when {
        batch.offlineCount > 0 -> tr("其中 ${batch.offlineCount} 项需离线下载", "${batch.offlineCount} require cloud download", "うち ${batch.offlineCount} 件はクラウドダウンロードが必要", "그중 ${batch.offlineCount}개는 클라우드 다운로드 필요", "其中 ${batch.offlineCount} 項需離線下載")
        else -> null
    }
    if (message != null) {
        val isError = error != null || notice?.isError == true
        val colors = MaterialTheme.colorScheme
        val isEInk = LocalAppearance.current.isEInk
        val containerColor = when {
            isEInk -> Color.White
            isError -> colors.errorContainer
            else -> colors.surfaceContainerHigh
        }
        val contentColor = when {
            isEInk -> Color.Black
            isError -> colors.onErrorContainer
            else -> colors.onSurfaceVariant
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = containerColor,
            contentColor = contentColor,
            border = if (isEInk) BorderStroke(1.dp, Color.Black) else null,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (isError) Icons.Outlined.ErrorOutline else Icons.Outlined.Info,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = contentColor,
                )
                Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = contentColor)
            }
        }
    }
}

@Composable
internal fun SharePassCodeInput(state: InstantSheetState) {
    if (!state.needsSharePassCode) return
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = state.sharePassCode,
            onValueChange = state::updateSharePassCode,
            modifier = Modifier.weight(1f),
            label = { Text(stringResource(Res.string.text_access_code)) },
            singleLine = true,
            enabled = state.canEdit,
        )
        TextButton(onClick = state::submitSharePassCode, enabled = state.canEdit && state.sharePassCode.isNotBlank()) {
            Text(stringResource(Res.string.text_resolve))
        }
    }
}

@Composable
private fun PillSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    clearLabel: String,
    closeLabel: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    autoFocus: Boolean = false,
) {
    val focus = remember { FocusRequester() }
    val isEInk = LocalAppearance.current.isEInk
    if (autoFocus) {
        LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    }
    TextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier
            .fillMaxWidth()
            .focusRequester(focus)
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    if (query.isNotEmpty()) onQueryChange("") else onClose()
                    true
                } else false
            }
            .then(if (isEInk) Modifier.border(1.dp, Color.Black, MaterialTheme.shapes.large) else Modifier),
        placeholder = { Text(placeholder) },
        leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
        singleLine = true,
        shape = MaterialTheme.shapes.large,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = if (isEInk) Color.White else MaterialTheme.colorScheme.surfaceContainerHighest,
            unfocusedContainerColor = if (isEInk) Color.White else MaterialTheme.colorScheme.surfaceContainerHigh,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
        ),
        trailingIcon = {
            IconButton(
                onClick = { if (query.isNotEmpty()) onQueryChange("") else onClose() },
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = if (query.isNotEmpty()) clearLabel else closeLabel,
                )
            }
        },
    )
}
