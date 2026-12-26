package dev.piko.ui.screens.library

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.data.PikoFileSortOrder
import dev.piko.shared.i18n.tr
import dev.piko.shared.library.BindingRole as DomainBindingRole
import dev.piko.shared.library.BindingSource as DomainBindingSource
import dev.piko.shared.library.LibraryCategory as DomainLibraryCategory
import dev.piko.shared.library.LibraryProjection as DomainLibraryProjection
import dev.piko.shared.library.LibraryScanSummary
import dev.piko.shared.library.LibraryUnitDetail as DomainLibraryUnitDetail
import dev.piko.shared.library.LibraryWorkCard as DomainLibraryWorkCard
import dev.piko.shared.library.LibraryWorkDetail as DomainLibraryWorkDetail
import dev.piko.shared.library.MetadataSearchHit
import dev.piko.shared.library.MultiVersionEntry as DomainMultiVersionEntry
import dev.piko.shared.library.WorkKind
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.LocalRootSnackbar
import dev.piko.ui.components.CompactProgressIndicator
import dev.piko.ui.components.ListSpoilerBlur
import dev.piko.ui.components.MetaRow
import dev.piko.ui.components.PikoDialog
import dev.piko.ui.components.PikoDialogConfirm
import dev.piko.ui.components.PikoLoadingIndicator
import dev.piko.ui.components.SpoilerThumbnail
import dev.piko.ui.components.showBrief
import dev.piko.ui.components.toReadableSize
import dev.piko.ui.components.verticalWheelScrollsRow
import dev.piko.ui.theme.LocalAppearance
import dev.piko.ui.theme.isEInk
import dev.piko.ui.theme.islandBorderColor
import dev.piko.ui.theme.tabular
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * 媒体库端到端路由宿主：连接 [dev.piko.shared.library.LibraryCoordinator]、防窥偏好、
 * 播放器启动、网盘定位与手动重新匹配元数据对话框。
 */
@Composable
fun MediaLibraryRoute(
    onBackClick: (() -> Unit)? = null,
    onPlayVideo: (file: FileStat, playlist: List<FileStat>) -> Unit,
    onLocateInDrive: (fileId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val services = LocalPikoServices.current
    val coordinator = services.libraryCoordinator
    val rootSnackbar = LocalRootSnackbar.current
    val scope = rememberCoroutineScope()

    val projection by coordinator.projection.collectAsStateWithLifecycle()
    val sections by coordinator.sections.collectAsStateWithLifecycle()
    val isScanning by coordinator.isScanning.collectAsStateWithLifecycle()
    val scanProgress by coordinator.scanProgress.collectAsStateWithLifecycle()
    val lastScanSummary by coordinator.lastScanSummary.collectAsStateWithLifecycle()
    val isSpoilerBlurred by services.preferences.spoilerBlurFlow.collectAsStateWithLifecycle(
        initialValue = services.preferences.currentSnapshot.spoilerBlurEnabled,
    )
    val storedActiveSectionId by services.preferences.mediaLibraryActiveSectionIdFlow.collectAsStateWithLifecycle()
    val showCarousel by services.preferences.mediaLibraryShowCarouselFlow.collectAsStateWithLifecycle()
    val tmdbApiKey by services.preferences.tmdbApiKeyFlow.collectAsStateWithLifecycle(initialValue = "")
    val metaTubeUrl by services.preferences.metaTubeUrlFlow.collectAsStateWithLifecycle(initialValue = "")
    val nfoEnabled by services.preferences.nfoMetadataEnabledFlow.collectAsStateWithLifecycle(initialValue = true)
    val providerStatus = remember(tmdbApiKey, metaTubeUrl, nfoEnabled) {
        LibraryProviderStatus(
            tmdbConfigured = tmdbApiKey.isNotBlank(),
            metaTubeConfigured = metaTubeUrl.isNotBlank(),
            bangumiAvailable = true,
            nfoEnabled = nfoEnabled,
        )
    }

    var selectedWorkKey by rememberSaveable { mutableStateOf<String?>(null) }
    var rematchTargetKey by remember { mutableStateOf<String?>(null) }
    var showManageSections by remember { mutableStateOf(false) }
    var manageSectionsCreateMode by remember { mutableStateOf(false) }
    var editSectionId by remember { mutableStateOf<String?>(null) }
    var dismissedSummary by remember { mutableStateOf<LibraryScanSummary?>(null) }

    LaunchedEffect(coordinator) {
        coordinator.refreshFiles()
    }

    LaunchedEffect(isScanning) {
        if (isScanning) {
            dismissedSummary = null
        }
    }

    val activeScanFeedback = remember(lastScanSummary, dismissedSummary, sections) {
        val summary = lastScanSummary
        if (summary == null || summary == dismissedSummary || sections.isEmpty()) {
            null
        } else {
            formatLibraryScanSummary(summary)
        }
    }

    val uiWorks by remember {
        derivedStateOf { projection.works.map { it.toUiWorkCard() } }
    }
    val uiSubfoldersBySection by remember {
        derivedStateOf {
            projection.subfoldersBySection.mapValues { (_, list) ->
                list.map { sf ->
                    LibrarySubfolderItem(
                        folderId = sf.folderId,
                        name = sf.name,
                        sectionId = sf.sectionId,
                        parentFolderId = sf.parentFolderId,
                        workCount = sf.workCount,
                        coverThumbnails = sf.coverThumbnails,
                    )
                }
            }
        }
    }
    val sectionIdsByWorkKey by remember {
        derivedStateOf { projection.works.associate { it.canonicalKey to it.sectionIds } }
    }
    val uiDetailsByKey by remember {
        derivedStateOf {
            projection.detailsByKey.mapValues { (key, detail) ->
                detail.toUiWorkDetail(sectionIds = sectionIdsByWorkKey[key].orEmpty())
            }
        }
    }

    val rematchDomainDetail = rematchTargetKey?.let { projection.detailFor(it) }
    if (rematchDomainDetail != null) {
        RematchMetadataDialog(
            initialQuery = rematchDomainDetail.metadata.title,
            initialKind = rematchDomainDetail.metadata.kind.takeIf {
                it != WorkKind.COLLECTION && it != WorkKind.OTHER
            },
            isSpoilerBlurred = isSpoilerBlurred,
            onSearch = { query, kind -> coordinator.searchCandidates(query, kind) },
            onApply = { candidate ->
                val (gcids, fallbackFileIds) = collectRematchTargetIdentities(rematchDomainDetail)
                coordinator.applyManualMatch(gcids, fallbackFileIds, candidate).onSuccess { metadata ->
                    rematchTargetKey = null
                    selectedWorkKey = metadata.canonicalKey
                    scope.launch {
                        rootSnackbar.showBrief(
                            tr(
                                "已匹配为「${metadata.title}」",
                                "Matched to \"${metadata.title}\"",
                                "「${metadata.title}」に照合しました",
                                "\"${metadata.title}\"(으)로 일치됨",
                                "已比對為「${metadata.title}」",
                            ),
                        )
                    }
                }
            },
            onDismiss = { rematchTargetKey = null },
        )
    }

    if (showManageSections) {
        ManageLibrarySectionsSheet(
            sections = sections,
            startInCreateMode = manageSectionsCreateMode,
            initialEditSectionId = editSectionId,
            onCreateSection = { name, folders, kind, iconKey, accentTone ->
                scope.launch {
                    val created = coordinator.addSection(
                        name = name,
                        folders = folders,
                        kind = kind,
                        iconKey = iconKey,
                        accentTone = accentTone,
                    )
                    services.preferences.setMediaLibraryActiveSectionId(created.id)
                    coordinator.refreshFiles()
                    coordinator.scanAndScrape(sectionId = created.id)
                }
            },
            onUpdateSection = { sectionId, name, folders, kind, iconKey, accentTone ->
                scope.launch {
                    coordinator.updateSection(
                        id = sectionId,
                        name = name,
                        folders = folders,
                        kind = kind,
                        iconKey = iconKey,
                        updateIconKey = true,
                        accentTone = accentTone,
                        updateAccentTone = true,
                    )
                    coordinator.refreshFiles()
                }
            },
            onRemoveSection = { sectionId ->
                scope.launch {
                    coordinator.removeSection(sectionId)
                    if (storedActiveSectionId == sectionId) {
                        val nextId = coordinator.sections.value.firstOrNull()?.id
                        services.preferences.setMediaLibraryActiveSectionId(nextId)
                    }
                }
            },
            onDismiss = {
                showManageSections = false
                manageSectionsCreateMode = false
                editSectionId = null
            },
        )
    }

    MediaLibraryScreen(
        works = uiWorks,
        subfoldersBySection = uiSubfoldersBySection,
        detailFor = { key -> uiDetailsByKey[key] },
        isSpoilerBlurred = isSpoilerBlurred,
        sections = sections,
        onEnsureSeasonUnits = { workKey, seasonNumber ->
            scope.launch {
                coordinator.ensureSeasonUnitsLoaded(workKey, seasonNumber)
            }
        },
        activeSectionId = storedActiveSectionId,
        onSelectSection = { sectionId ->
            scope.launch {
                services.preferences.setMediaLibraryActiveSectionId(sectionId)
            }
        },
        providerStatus = providerStatus,
        showCarousel = showCarousel,
        onToggleCarousel = { show ->
            scope.launch {
                services.preferences.setMediaLibraryShowCarousel(show)
            }
        },
        scanFeedback = activeScanFeedback,
        onDismissScanFeedback = { dismissedSummary = lastScanSummary },
        isLoading = false,
        isScanning = isScanning,
        scanProgress = scanProgress,
        selectedWorkKey = selectedWorkKey,
        onSelectedWorkKeyChange = { selectedWorkKey = it },
        onBackClick = onBackClick,
        onScanActiveSection = { sectionId ->
            coordinator.refreshFiles()
            coordinator.scanAndScrape(sectionId = sectionId)
        },
        onScanAllSections = {
            coordinator.refreshFiles()
            coordinator.scanAndScrape(sectionId = null)
        },
        onCancelScan = { coordinator.cancelScan() },
        onManageSections = {
            editSectionId = null
            manageSectionsCreateMode = false
            showManageSections = true
        },
        onAddSection = {
            editSectionId = null
            manageSectionsCreateMode = true
            showManageSections = true
        },
        onEditSection = { section ->
            editSectionId = section.id
            manageSectionsCreateMode = false
            showManageSections = true
        },
        onDeleteSection = { sectionId ->
            scope.launch {
                coordinator.removeSection(sectionId)
                if (storedActiveSectionId == sectionId) {
                    val nextId = coordinator.sections.value.firstOrNull()?.id
                    services.preferences.setMediaLibraryActiveSectionId(nextId)
                }
            }
        },
        onPlayVersion = { detail, _, version ->
            val domainDetail = projection.detailFor(detail.workKey)
            val parentId = domainDetail?.primaryParentId.orEmpty()
            val cachedById = services.driveRepository
                .cachedFiles(parentId, PikoFileSortOrder.NAME_ASC)
                ?.associateBy { it.id }
                .orEmpty()
            val (chosenFile, playlist) = buildLibraryPlaybackTarget(
                detail = domainDetail,
                chosenVersion = version,
                lookupFile = { id -> cachedById[id] },
            )
            onPlayVideo(chosenFile, playlist)
        },
        onRematchMetadata = { detail ->
            rematchTargetKey = detail.workKey
        },
        onLocateInDrive = onLocateInDrive,
        modifier = modifier,
    )
}

/**
 * 重新匹配元数据对话框：支持关键词检索、类型筛选、候选海报防窥预览与手动应用。
 * 列表区域保持固定高度，遵循 Android 弹窗零跳动约束。
 */
@Composable
internal fun RematchMetadataDialog(
    initialQuery: String,
    initialKind: WorkKind?,
    isSpoilerBlurred: Boolean,
    onSearch: suspend (query: String, kind: WorkKind?) -> List<MetadataSearchHit>,
    onApply: suspend (candidate: MetadataSearchHit) -> Result<*>,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var query by remember(initialQuery) { mutableStateOf(initialQuery) }
    var selectedKind by remember(initialKind) { mutableStateOf(initialKind) }
    var searching by remember { mutableStateOf(false) }
    var applying by remember { mutableStateOf(false) }
    var hasSearched by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var candidates by remember { mutableStateOf<List<MetadataSearchHit>>(emptyList()) }
    var selectedCandidateKey by remember { mutableStateOf<String?>(null) }

    fun triggerSearch() {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || searching || applying) return
        scope.launch {
            searching = true
            errorMessage = null
            try {
                val results = onSearch(trimmed, selectedKind)
                candidates = results
                hasSearched = true
                if (results.none { it.canonicalKey == selectedCandidateKey }) {
                    selectedCandidateKey = results.firstOrNull()?.canonicalKey
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                errorMessage = e.message?.takeIf { it.isNotBlank() } ?: tr(
                    "搜索元数据失败，请检查网络或来源配置",
                    "Metadata search failed; check network or source settings",
                    "メタデータの検索に失敗しました。ネットワークやソース設定を確認してください",
                    "메타데이터 검색에 실패했습니다. 네트워크 또는 소스 설정을 확인해 주세요",
                    "搜尋中繼資料失敗，請檢查網路或來源設定",
                )
            } finally {
                searching = false
            }
        }
    }

    LaunchedEffect(initialQuery, initialKind) {
        if (initialQuery.isNotBlank()) {
            triggerSearch()
        }
    }

    val selectedCandidate = candidates.firstOrNull { it.canonicalKey == selectedCandidateKey }

    PikoDialog(
        onDismissRequest = { if (!applying) onDismiss() },
        icon = {
            Icon(
                imageVector = Icons.Outlined.AutoFixHigh,
                contentDescription = null,
            )
        },
        title = {
            Text(tr("重新匹配元数据", "Rematch metadata", "メタデータを再照合", "메타데이터 다시 일치", "重新比對中繼資料"))
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = {
                            Text(tr("作品标题或番号", "Title or code", "作品名または品番", "작품 제목 또는 품번", "作品標題或番號"))
                        },
                        singleLine = true,
                        enabled = !applying,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { triggerSearch() }),
                        shape = MaterialTheme.shapes.largeIncreased,
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalButton(
                        onClick = { triggerSearch() },
                        enabled = query.isNotBlank() && !searching && !applying,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Search,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(tr("搜索", "Search", "検索", "검색", "搜尋"))
                    }
                }

                val kindScroll = rememberScrollState()
                val kindOptions: List<Pair<WorkKind?, String>> = listOf(
                    null to tr("全部", "All", "すべて", "전체", "全部"),
                    WorkKind.MOVIE to tr("电影", "Movies", "映画", "영화", "電影"),
                    WorkKind.TV to tr("剧集", "TV", "ドラマ", "드라마", "劇集"),
                    WorkKind.ANIME to tr("动漫", "Anime", "アニメ", "애니메이션", "動漫"),
                    WorkKind.AV to tr("编号作品", "Catalog", "品番作品", "품번 작품", "編號作品"),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalWheelScrollsRow(kindScroll)
                        .horizontalScroll(kindScroll),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    kindOptions.forEach { (kind, label) ->
                        val active = selectedKind == kind
                        FilterChip(
                            selected = active,
                            onClick = {
                                if (selectedKind != kind && !applying) {
                                    selectedKind = kind
                                    if (query.isNotBlank()) triggerSearch()
                                }
                            },
                            shape = if (active) CircleShape else RoundedCornerShape(12.dp),
                            leadingIcon = if (active) {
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
                            label = { Text(label, maxLines = 1) },
                        )
                    }
                }

                // 固定高度结果区，避免 Android 对话框随内容增减跳动
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(260.dp),
                ) {
                    when {
                        searching -> {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                PikoLoadingIndicator(size = 32.dp)
                            }
                        }
                        candidates.isNotEmpty() -> {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(
                                    items = candidates,
                                    key = { it.canonicalKey },
                                ) { hit ->
                                    RematchCandidateRow(
                                        hit = hit,
                                        selected = hit.canonicalKey == selectedCandidateKey,
                                        isSpoilerBlurred = isSpoilerBlurred,
                                        enabled = !applying,
                                        onClick = { selectedCandidateKey = hit.canonicalKey },
                                    )
                                }
                            }
                        }
                        hasSearched -> {
                            Box(
                                modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = tr(
                                        "未找到匹配结果。可调整关键词，或在设置中配置 TMDB、Bangumi 或 MetaTube 来源。",
                                        "No matches found. Try another query or configure TMDB, Bangumi or MetaTube in Settings.",
                                        "一致する結果がありません。検索語を変えるか、設定で TMDB、Bangumi、MetaTube を確認してください。",
                                        "일치하는 결과가 없습니다. 검색어를 바꾸거나 설정에서 TMDB, Bangumi 또는 MetaTube를 구성해 보세요.",
                                        "找不到相符結果。可調整關鍵字，或在設定中設定 TMDB、Bangumi 或 MetaTube 來源。",
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        else -> {
                            Box(
                                modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = tr(
                                        "输入作品标题或番号并点击搜索",
                                        "Enter a title or code and tap Search",
                                        "作品名または品番を入力して検索してください",
                                        "작품 제목이나 품번을 입력하고 검색을 누르세요",
                                        "輸入作品標題或番號並點擊搜尋",
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                // 常驻状态槽，报错时仅切换颜色与内容，避免对话框高度跳变
                Text(
                    text = errorMessage ?: " ",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (errorMessage != null) MaterialTheme.colorScheme.error else Color.Transparent,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        confirmButton = {
            if (applying) {
                Box(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CompactProgressIndicator(size = 20.dp)
                }
            } else {
                PikoDialogConfirm(
                    label = tr("应用", "Apply", "適用", "적용", "套用"),
                    enabled = selectedCandidate != null && !searching,
                    onClick = {
                        val chosen = selectedCandidate ?: return@PikoDialogConfirm
                        scope.launch {
                            applying = true
                            errorMessage = null
                            try {
                                onApply(chosen).onFailure { err ->
                                    errorMessage = err.message?.takeIf { it.isNotBlank() } ?: tr(
                                        "应用匹配失败，请重试",
                                        "Failed to apply match; please try again",
                                        "照合の適用に失敗しました。再試行してください",
                                        "일치 적용에 실패했습니다. 다시 시도해 주세요",
                                        "套用比對失敗，請重試",
                                    )
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                errorMessage = e.message?.takeIf { it.isNotBlank() } ?: tr(
                                    "应用匹配失败，请重试",
                                    "Failed to apply match; please try again",
                                    "照合の適用に失敗しました。再試行してください",
                                    "일치 적용에 실패했습니다. 다시 시도해 주세요",
                                    "套用比對失敗，請重試",
                                )
                            } finally {
                                applying = false
                            }
                        }
                    },
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !applying,
            ) {
                Text(tr("取消", "Cancel", "キャンセル", "취소", "取消"))
            }
        },
    )
}

@Composable
private fun RematchCandidateRow(
    hit: MetadataSearchHit,
    selected: Boolean,
    isSpoilerBlurred: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val isEInk = LocalAppearance.current.isEInk
    val borderColor = MaterialTheme.colorScheme.islandBorderColor
    val shape = MaterialTheme.shapes.medium
    val containerColor = when {
        isEInk -> Color.White
        selected -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerLow
    }
    val stroke = when {
        selected -> BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
        borderColor != null -> BorderStroke(1.dp, borderColor)
        else -> null
    }
    val metaParts = remember(hit) {
        buildList {
            add(formatProviderDisplayName(hit.providerId))
            hit.releaseDate?.trim()?.takeIf { it.length >= 4 }?.substring(0, 4)?.let { add(it) }
            add(formatWorkKindLabel(hit.kind))
        }
    }

    Surface(
        shape = shape,
        color = containerColor,
        border = stroke,
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .width(42.dp)
                    .aspectRatio(2f / 3f)
                    .clip(RoundedCornerShape(6.dp)),
                contentAlignment = Alignment.Center,
            ) {
                val posterUrl = hit.posterUrl?.takeIf { it.isNotBlank() }
                if (posterUrl != null) {
                    SpoilerThumbnail(
                        model = posterUrl,
                        isBlurred = isSpoilerBlurred,
                        blur = ListSpoilerBlur,
                        showBlurIcon = false,
                        stableId = hit.canonicalKey,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Surface(
                        color = if (isEInk) Color.White else MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Outlined.Movie,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = hit.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (selected && !isEInk) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!hit.originalTitle.isNullOrBlank() && hit.originalTitle != hit.title) {
                    Text(
                        text = hit.originalTitle.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (selected && !isEInk) {
                            MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                MetaRow(
                    parts = metaParts,
                    style = MaterialTheme.typography.labelSmall.tabular,
                    color = if (selected && !isEInk) {
                        MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            if (selected) {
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

internal fun DomainLibraryCategory.toUiCategory(): LibraryCategory = when (this) {
    DomainLibraryCategory.ALL -> LibraryCategory.ALL
    DomainLibraryCategory.MOVIE_TV -> LibraryCategory.MOVIE_TV
    DomainLibraryCategory.ANIME -> LibraryCategory.ANIME
    DomainLibraryCategory.CODED -> LibraryCategory.CODED
    DomainLibraryCategory.COLLECTION -> LibraryCategory.COLLECTION
}

internal fun DomainBindingRole.toUiRole(): LibraryVersionRole = when (this) {
    DomainBindingRole.MAIN -> LibraryVersionRole.MAIN
    DomainBindingRole.EXTRA -> LibraryVersionRole.EXTRA
    DomainBindingRole.TRAILER -> LibraryVersionRole.TRAILER
    DomainBindingRole.SAMPLE -> LibraryVersionRole.SAMPLE
    DomainBindingRole.SUBTITLE -> LibraryVersionRole.SUBTITLE
}

internal fun DomainBindingSource.toUiOrigin(): LibraryBindingOrigin = when (this) {
    DomainBindingSource.AUTO -> LibraryBindingOrigin.AUTO
    DomainBindingSource.MANUAL -> LibraryBindingOrigin.MANUAL
}

internal fun DomainLibraryProjection.toUiCategoryCounts(): Map<LibraryCategory, Int> =
    categoryCounts.entries.associate { (category, count) -> category.toUiCategory() to count }

internal fun DomainLibraryWorkCard.toUiWorkCard(): LibraryWorkCardItem = LibraryWorkCardItem(
    workKey = canonicalKey,
    title = title,
    originalTitle = originalTitle,
    category = category.toUiCategory(),
    year = releaseYear?.toString(),
    studio = studio,
    posterUrl = posterUrl,
    backdropUrl = backdropUrl,
    collageThumbnails = collageThumbnails,
    isUnscrapedCollection = isUnscrapedCollection,
    videoCount = videoCount,
    imageCount = imageCount,
    episodeCount = unitCount,
    versionCount = if (isUnscrapedCollection) 1 else versionCount,
    watchProgress = 0f,
    primaryFileId = primaryFileId,
    stableId = canonicalKey,
    sectionIds = sectionIds,
    providerId = providerId,
    categoryFolderIdBySection = categoryFolderIdBySection,
    seriesMembers = seriesMembers.map { member ->
        LibrarySeriesMemberItem(
            workKey = member.workKey,
            title = member.title,
            year = member.releaseYear?.toString(),
            episodeCount = member.unitCount,
            thumbnailUrl = member.thumbnailUrl?.takeIf(String::isNotBlank),
        )
    },
)

internal fun DomainLibraryWorkDetail.toUiWorkDetail(
    sectionIds: Set<String> = emptySet(),
): LibraryWorkDetail {
    val uiUnits = when {
        units.isNotEmpty() -> units.map { it.toUiUnit() }
        parts.size > 1 -> parts.mapIndexed { index, part ->
            val partNumber = part.partIndex ?: (index + 1)
            val partKey = "part:$partNumber"
            LibraryWorkUnitItem(
                unitKey = partKey,
                partIndex = partNumber,
                title = "CD$partNumber",
                versions = listOf(part.toUiVersion(unitKey = partKey, isRecommended = index == 0)),
            )
        }
        else -> emptyList()
    }
    val rootVersions = mainVersions.versions.mapIndexed { index, entry ->
        entry.toUiVersion(unitKey = null, isRecommended = index == 0)
    }
    val extraVersions = extras.map { it.toUiVersion(unitKey = null, isRecommended = false) }
    val allRootVersions = if (extraVersions.isEmpty()) rootVersions else rootVersions + extraVersions
    val locateId = primaryFileId
        ?: mainVersions.versions.firstOrNull()?.fileId
        ?: units.firstOrNull()?.versions?.versions?.firstOrNull()?.fileId

    return LibraryWorkDetail(
        workKey = metadata.canonicalKey,
        title = metadata.title,
        originalTitle = metadata.originalTitle,
        overview = metadata.overview,
        category = when {
            isUnscrapedCollection -> LibraryCategory.COLLECTION
            else -> when (metadata.kind) {
                WorkKind.MOVIE, WorkKind.TV -> LibraryCategory.MOVIE_TV
                WorkKind.ANIME -> LibraryCategory.ANIME
                WorkKind.AV -> LibraryCategory.CODED
                WorkKind.COLLECTION -> LibraryCategory.COLLECTION
                WorkKind.OTHER -> LibraryCategory.ALL
            }
        },
        releaseYear = metadata.releaseYear?.toString(),
        releaseDate = metadata.releaseDate,
        studio = metadata.studio,
        series = metadata.series,
        posterUrl = metadata.posterUrl,
        backdropUrl = metadata.backdropUrl,
        collageThumbnails = collageThumbnails,
        isUnscrapedCollection = isUnscrapedCollection,
        videoCount = videoCount,
        imageCount = imageCount,
        actors = metadata.actors,
        tags = metadata.tags,
        units = uiUnits,
        versions = allRootVersions,
        locateFileId = locateId,
        sectionIds = sectionIds,
        providerId = metadata.providerId,
    )
}

private fun DomainLibraryUnitDetail.toUiUnit(): LibraryWorkUnitItem {
    val mappedVersions = versions.versions.mapIndexed { index, entry ->
        entry.toUiVersion(unitKey = unitKey, isRecommended = index == 0)
    }
    val fallbackTitle = when {
        !title.isNullOrBlank() -> title.orEmpty()
        episodeNumber != null -> tr(
            "第 $episodeNumber 集",
            "Episode $episodeNumber",
            "第 $episodeNumber 話",
            "${episodeNumber}화",
            "第 $episodeNumber 集",
        )
        else -> unitKey
    }
    return LibraryWorkUnitItem(
        unitKey = unitKey,
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber,
        title = fallbackTitle,
        overview = overview?.takeIf(String::isNotBlank),
        airDate = airDate?.takeIf(String::isNotBlank),
        thumbnailUrl = stillUrl?.takeIf(String::isNotBlank),
        versions = mappedVersions,
    )
}

private fun DomainMultiVersionEntry.toUiVersion(
    unitKey: String?,
    isRecommended: Boolean,
): LibraryWorkVersionItem = LibraryWorkVersionItem(
    versionId = buildVersionId(fileId, unitKey, partIndex),
    fileId = fileId,
    fileName = fileName,
    gcid = gcid,
    unitKey = unitKey,
    partIndex = partIndex,
    role = role.toUiRole(),
    versionAttrs = versionAttrs.sorted(),
    sizeLabel = sizeBytes.takeIf { it > 0L }?.toReadableSize(),
    origin = source.toUiOrigin(),
    watchProgress = 0f,
    isRecommended = isRecommended,
)

private fun buildVersionId(fileId: String, unitKey: String?, partIndex: Int?): String = buildString {
    append(fileId)
    if (!unitKey.isNullOrBlank()) {
        append(':')
        append(unitKey)
    }
    if (partIndex != null) {
        append(":cd")
        append(partIndex)
    }
}

/**
 * 收集作品关联文件的对齐 `(gcids, fallbackFileIds)` 列表，供 [dev.piko.shared.library.LibraryCoordinator.applyManualMatch] 使用。
 */
internal fun collectRematchTargetIdentities(
    detail: DomainLibraryWorkDetail,
): Pair<List<String>, List<String>> {
    val seenFileIds = LinkedHashSet<String>()
    val gcids = mutableListOf<String>()
    val fallbackFileIds = mutableListOf<String>()

    fun collect(entry: DomainMultiVersionEntry) {
        if (entry.fileId.isBlank() || !seenFileIds.add(entry.fileId)) return
        gcids.add(entry.gcid.orEmpty())
        fallbackFileIds.add(entry.fileId)
    }

    detail.mainVersions.versions.forEach(::collect)
    detail.units.forEach { unit ->
        unit.versions.versions.forEach(::collect)
        unit.parts.forEach(::collect)
    }
    detail.parts.forEach(::collect)
    detail.extras.forEach(::collect)
    detail.subtitles.forEach(::collect)

    if (fallbackFileIds.isEmpty() && !detail.primaryFileId.isNullOrBlank()) {
        gcids.add("")
        fallbackFileIds.add(detail.primaryFileId.orEmpty())
    }
    return gcids to fallbackFileIds
}

/**
 * 为媒体库选中的版本构建播放器目标与同作品播放列表（分集或分盘按顺序排列）。
 */
internal fun buildLibraryPlaybackTarget(
    detail: DomainLibraryWorkDetail?,
    chosenVersion: LibraryWorkVersionItem,
    lookupFile: (String) -> FileStat?,
): Pair<FileStat, List<FileStat>> {
    val allEntriesByFileId = LinkedHashMap<String, DomainMultiVersionEntry>()
    if (detail != null) {
        detail.mainVersions.versions.forEach { allEntriesByFileId.putIfAbsent(it.fileId, it) }
        detail.units.forEach { unit ->
            unit.versions.versions.forEach { allEntriesByFileId.putIfAbsent(it.fileId, it) }
            unit.parts.forEach { allEntriesByFileId.putIfAbsent(it.fileId, it) }
        }
        detail.parts.forEach { allEntriesByFileId.putIfAbsent(it.fileId, it) }
        detail.extras.forEach { allEntriesByFileId.putIfAbsent(it.fileId, it) }
    }

    fun toFileStat(entry: DomainMultiVersionEntry): FileStat =
        lookupFile(entry.fileId) ?: FileStat(
            id = entry.fileId,
            name = entry.fileName,
            parentId = entry.parentId,
            hash = entry.gcid.orEmpty(),
            size = entry.sizeBytes.toString(),
        )

    val chosenEntry = allEntriesByFileId[chosenVersion.fileId]
    val chosenFile = lookupFile(chosenVersion.fileId) ?: FileStat(
        id = chosenVersion.fileId,
        name = chosenVersion.fileName,
        parentId = chosenEntry?.parentId ?: detail?.primaryParentId.orEmpty(),
        hash = chosenVersion.gcid ?: chosenEntry?.gcid.orEmpty(),
        size = (chosenEntry?.sizeBytes ?: 0L).toString(),
    )

    val playlistEntries: List<DomainMultiVersionEntry> = when {
        detail == null -> emptyList()
        detail.units.isNotEmpty() -> detail.units.mapNotNull { unit ->
            unit.versions.versions.firstOrNull { it.fileId == chosenVersion.fileId }
                ?: unit.versions.versions.firstOrNull()
        }
        detail.parts.size > 1 -> detail.parts
        else -> detail.mainVersions.versions
    }
    val playlist = buildList {
        val seen = HashSet<String>()
        playlistEntries.forEach { entry ->
            if (seen.add(entry.fileId)) {
                add(if (entry.fileId == chosenFile.id) chosenFile else toFileStat(entry))
            }
        }
        if (seen.add(chosenFile.id)) {
            add(chosenFile)
        }
    }
    return chosenFile to playlist
}

internal fun formatProviderDisplayName(providerId: String): String = when (providerId.lowercase()) {
    "tmdb" -> "TMDB"
    "bgm", "bangumi" -> "Bangumi"
    "metatube" -> "MetaTube"
    "nfo" -> "NFO"
    else -> providerId.uppercase()
}

internal fun formatWorkKindLabel(kind: WorkKind): String = when (kind) {
    WorkKind.MOVIE -> tr("电影", "Movie", "映画", "영화", "電影")
    WorkKind.TV -> tr("剧集", "TV", "ドラマ", "드라마", "劇集")
    WorkKind.ANIME -> tr("动漫", "Anime", "アニメ", "애니메이션", "動漫")
    WorkKind.AV -> tr("编号作品", "Catalog", "品番作品", "품번 작품", "編號作品")
    WorkKind.COLLECTION -> tr("合集", "Collection", "コレクション", "컬렉션", "合集")
    WorkKind.OTHER -> tr("其他", "Other", "その他", "기타", "其他")
}
