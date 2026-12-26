package dev.piko.ui.screens.library

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Animation
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Animation
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Tag
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedToggleButton
import androidx.compose.material3.OutlinedToggleButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.shared.library.LibraryScanSummary
import dev.piko.shared.library.LibrarySection
import dev.piko.shared.library.LibrarySectionFolder
import dev.piko.shared.library.LibrarySectionKind
import dev.piko.ui.components.FolderPickerDialog
import dev.piko.ui.components.MetaRow
import dev.piko.ui.components.PikoSheet
import dev.piko.ui.components.PikoTextField
import dev.piko.ui.components.TooltipIconButton
import dev.piko.ui.components.connectedToggleShapes
import dev.piko.ui.components.verticalWheelScrollsRow
import dev.piko.ui.theme.LocalAppearance
import dev.piko.ui.theme.isEInk
import dev.piko.ui.theme.islandBorderColor
import dev.piko.ui.theme.tabular

@Immutable
data class LibraryScanFeedback(
    val message: String,
    val isError: Boolean,
)

internal fun formatSectionKindLabel(kind: LibrarySectionKind): String = when (kind) {
    LibrarySectionKind.AUTO -> tr("自动", "Auto", "自動", "자동", "自動")
    LibrarySectionKind.MOVIE_TV -> tr("影视", "Movies & TV", "映画とドラマ", "영화 및 TV", "影視")
    LibrarySectionKind.ANIME -> tr("动漫", "Anime", "アニメ", "애니메이션", "動漫")
    LibrarySectionKind.CODED -> tr("编号作品", "Catalog", "品番作品", "품번 작품", "編號作品")
    LibrarySectionKind.COLLECTION -> tr("合集", "Collection", "コレクション", "컬렉션", "合集")
}

internal fun sectionKindIcon(kind: LibrarySectionKind, selected: Boolean): ImageVector = when (kind) {
    LibrarySectionKind.AUTO -> if (selected) Icons.Filled.AutoAwesome else Icons.Outlined.AutoAwesome
    LibrarySectionKind.MOVIE_TV -> if (selected) Icons.Filled.Movie else Icons.Outlined.Movie
    LibrarySectionKind.ANIME -> if (selected) Icons.Filled.Animation else Icons.Outlined.Animation
    LibrarySectionKind.CODED -> if (selected) Icons.Filled.Tag else Icons.Outlined.Tag
    LibrarySectionKind.COLLECTION -> if (selected) Icons.Filled.PhotoLibrary else Icons.Outlined.PhotoLibrary
}

internal fun formatLibraryScanSummary(summary: LibraryScanSummary): LibraryScanFeedback {
    val cleanError = summary.lastError?.trim()?.takeIf { it.isNotEmpty() }?.take(120)
    return when {
        cleanError != null || summary.failedWorks > 0 -> {
            val detail = cleanError ?: tr(
                "请检查网络连接或元数据来源配置",
                "Check your network or metadata source settings",
                "ネットワークまたはメタデータソース設定を確認してください",
                "네트워크 또는 메타데이터 소스 설정을 확인해 주세요",
                "請檢查網路連線或中繼資料來源設定",
            )
            val msg = if (summary.matchedWorks > 0) {
                tr(
                    "扫描完成，匹配 ${summary.matchedWorks} 部作品，${summary.failedWorks} 部失败：$detail",
                    "Scan finished: matched ${summary.matchedWorks}, failed ${summary.failedWorks}: $detail",
                    "スキャン完了、${summary.matchedWorks} 件一致、${summary.failedWorks} 件失敗：$detail",
                    "스캔 완료, ${summary.matchedWorks}편 일치, ${summary.failedWorks}편 실패: $detail",
                    "掃描完成，比對 ${summary.matchedWorks} 部作品，${summary.failedWorks} 部失敗：$detail",
                )
            } else {
                tr(
                    "刮削失败（${summary.failedWorks} 部）：$detail",
                    "Scrape failed (${summary.failedWorks}): $detail",
                    "取得に失敗しました（${summary.failedWorks} 件）：$detail",
                    "수집 실패 (${summary.failedWorks}편): $detail",
                    "刮削失敗（${summary.failedWorks} 部）：$detail",
                )
            }
            LibraryScanFeedback(message = msg, isError = true)
        }
        summary.skippedNoProvider > 0 -> {
            val msg = if (summary.matchedWorks > 0) {
                tr(
                    "扫描完成，匹配 ${summary.matchedWorks} 部作品，另有 ${summary.skippedNoProvider} 部未配置元数据来源（请在设置中配置 TMDB API 密钥或 MetaTube）",
                    "Scan finished: matched ${summary.matchedWorks}, skipped ${summary.skippedNoProvider} without a configured provider (set TMDB API key or MetaTube in Settings)",
                    "スキャン完了、${summary.matchedWorks} 件一致、${summary.skippedNoProvider} 件はメタデータソース未設定のためスキップ（設定で TMDB API キーや MetaTube を構成してください）",
                    "스캔 완료, ${summary.matchedWorks}편 일치, ${summary.skippedNoProvider}편은 메타데이터 소스 미설정으로 건너뜀 (설정에서 TMDB API 키 또는 MetaTube 구성)",
                    "掃描完成，比對 ${summary.matchedWorks} 部作品，另有 ${summary.skippedNoProvider} 部未設定中繼資料來源（請在設定中設定 TMDB API 金鑰或 MetaTube）",
                )
            } else {
                tr(
                    "有 ${summary.skippedNoProvider} 部作品未配置可用的元数据来源，请在设置中配置 TMDB API 密钥或 MetaTube",
                    "${summary.skippedNoProvider} works skipped because no metadata provider is configured; set TMDB API key or MetaTube in Settings",
                    "${summary.skippedNoProvider} 件の作品に対応するメタデータソースが未設定です。設定で TMDB API キーや MetaTube を構成してください",
                    "${summary.skippedNoProvider}편에 사용할 메타데이터 소스가 설정되지 않았습니다. 설정에서 TMDB API 키 또는 MetaTube를 구성해 주세요",
                    "有 ${summary.skippedNoProvider} 部作品未設定可用的中繼資料來源，請在設定中設定 TMDB API 金鑰或 MetaTube",
                )
            }
            LibraryScanFeedback(message = msg, isError = true)
        }
        summary.matchedWorks > 0 -> {
            LibraryScanFeedback(
                message = tr(
                    "扫描完成，匹配 ${summary.matchedWorks} 部作品",
                    "Scan finished, matched ${summary.matchedWorks} works",
                    "スキャン完了、${summary.matchedWorks} 件の作品が一致しました",
                    "스캔 완료, ${summary.matchedWorks}편의 작품이 일치했습니다",
                    "掃描完成，比對 ${summary.matchedWorks} 部作品",
                ),
                isError = false,
            )
        }
        summary.scannedWorks > 0 -> {
            LibraryScanFeedback(
                message = tr(
                    "扫描完成，检查 ${summary.scannedWorks} 部作品，未找到新匹配",
                    "Scan finished, checked ${summary.scannedWorks} works, no new matches",
                    "スキャン完了、${summary.scannedWorks} 件を確認しましたが新しい一致はありません",
                    "스캔 완료, ${summary.scannedWorks}편을 확인했으나 새로 일치한 항목이 없습니다",
                    "掃描完成，檢查 ${summary.scannedWorks} 部作品，找不到新比對結果",
                ),
                isError = false,
            )
        }
        else -> {
            LibraryScanFeedback(
                message = tr(
                    "扫描完成，没有需要刮削的新作品",
                    "Scan finished, no new works to scrape",
                    "スキャン完了、新しく取得する作品はありません",
                    "스캔 완료, 새로 수집할 작품이 없습니다",
                    "掃描完成，沒有需要刮削的新作品",
                ),
                isError = false,
            )
        }
    }
}

/**
 * 未配置任何媒体分区时的专属空态：说明媒体库按分区隔离扫描，并提供新建分区入口。
 */
@Composable
internal fun MediaLibraryNoSectionsEmptyState(
    onAddSection: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .background(
                    color = colors.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.large,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Outlined.CreateNewFolder,
                contentDescription = null,
                modifier = Modifier.size(28.dp),
                tint = colors.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = tr(
                "未配置媒体分区",
                "No media sections yet",
                "メディアセクションが未設定です",
                "미디어 섹션이 없습니다",
                "未設定媒體分區",
            ),
            style = MaterialTheme.typography.titleMediumEmphasized,
            color = colors.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = tr(
                "媒体库按分区独立展示，仅扫描您选定的网盘文件夹。每个分区可绑定多个目录并单独配置刮削类型。",
                "Media Library keeps each section separate and only scans folders you choose. Each section can include multiple Drive folders with its own content type.",
                "メディアライブラリはセクションごとに独立表示され、指定したフォルダーのみをスキャンします。各セクションに複数フォルダーを登録できます。",
                "미디어 라이브러리는 섹션별로 독립 표시되며 지정한 폴더만 스캔합니다. 각 섹션에 여러 폴더를 묶을 수 있습니다.",
                "媒體庫按分區獨立展示，僅掃描您選定的雲端資料夾。每個分區可綁定多個目錄並單獨設定刮削類型。",
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(20.dp))
        Button(onClick = onAddSection) {
            Icon(
                imageVector = Icons.Outlined.Add,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                tr(
                    "新建媒体分区",
                    "New media section",
                    "メディアセクションを作成",
                    "새 미디어 섹션",
                    "新增媒體分區",
                ),
            )
        }
    }
}

/**
 * 扫描完成后的可关闭状态横幅：正常结果用高对比中性面，失败或缺少元数据来源用错误容器色醒目提示。
 */
@Composable
internal fun LibraryScanFeedbackBanner(
    feedback: LibraryScanFeedback,
    onDismiss: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val isEInk = LocalAppearance.current.isEInk
    val colors = MaterialTheme.colorScheme
    val containerColor = when {
        isEInk -> Color.White
        feedback.isError -> colors.errorContainer
        else -> colors.surfaceContainerHigh
    }
    val contentColor = when {
        isEInk -> Color.Black
        feedback.isError -> colors.onErrorContainer
        else -> colors.onSurface
    }
    val border = when {
        isEInk -> BorderStroke(1.dp, Color.Black)
        else -> colors.islandBorderColor?.let { BorderStroke(1.dp, it) }
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
        contentColor = contentColor,
        border = border,
        modifier = modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = if (feedback.isError) Icons.Outlined.ErrorOutline else Icons.Outlined.CheckCircle,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = feedback.message,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (onDismiss != null) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = tr("关闭提示", "Dismiss", "閉じる", "닫기", "關閉提示"),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

private data class SectionEditorDraft(
    val editingSectionId: String?,
    val name: String,
    val nameEditedByUser: Boolean,
    val kind: LibrarySectionKind,
    val iconKey: String?,
    val accentTone: String?,
    val folders: List<LibrarySectionFolder>,
)

/**
 * M3 Expressive 媒体分区管理面板：宽窗口自动切换为侧边面板（ModalSideSheet），窄窗口为底部面板。
 * 支持多文件夹分区列表展示、新建分区、编辑已有分区（含 Expressive 色系与图标/几何拼贴自定义）与移除分区。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ManageLibrarySectionsSheet(
    sections: List<LibrarySection>,
    startInCreateMode: Boolean = false,
    initialEditSectionId: String? = null,
    onCreateSection: (
        name: String,
        folders: List<LibrarySectionFolder>,
        kind: LibrarySectionKind,
        iconKey: String?,
        accentTone: String?,
    ) -> Unit,
    onUpdateSection: (
        sectionId: String,
        name: String,
        folders: List<LibrarySectionFolder>,
        kind: LibrarySectionKind,
        iconKey: String?,
        accentTone: String?,
    ) -> Unit,
    onRemoveSection: (sectionId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var editorDraft by remember(startInCreateMode, initialEditSectionId) {
        val editTarget = initialEditSectionId?.let { id -> sections.firstOrNull { it.id == id } }
        mutableStateOf(
            when {
                editTarget != null -> SectionEditorDraft(
                    editingSectionId = editTarget.id,
                    name = editTarget.displayName,
                    nameEditedByUser = true,
                    kind = editTarget.kind,
                    iconKey = editTarget.iconKey,
                    accentTone = editTarget.accentTone,
                    folders = editTarget.resolvedFolders,
                )
                startInCreateMode -> SectionEditorDraft(
                    editingSectionId = null,
                    name = "",
                    nameEditedByUser = false,
                    kind = LibrarySectionKind.AUTO,
                    iconKey = null,
                    accentTone = null,
                    folders = emptyList(),
                )
                else -> null
            },
        )
    }
    var showFolderPicker by remember { mutableStateOf(false) }

    val sheetTitle = when {
        editorDraft == null -> tr("管理媒体分区", "Manage media sections", "メディアセクションを管理", "미디어 섹션 관리", "管理媒體分區")
        editorDraft?.editingSectionId == null -> tr("新建媒体分区", "New media section", "メディアセクションを作成", "새 미디어 섹션", "新增媒體分區")
        else -> tr("编辑媒体分区", "Edit media section", "メディアセクションを編集", "미디어 섹션 편집", "編輯媒體分區")
    }

    PikoSheet(
        onDismissRequest = onDismiss,
        sideSheetTitle = sheetTitle,
        maxHeightFraction = 0.88f,
    ) {
        val currentDraft = editorDraft
        if (!isSideSheet) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (currentDraft != null && sections.isNotEmpty()) {
                    IconButton(
                        onClick = { editorDraft = null },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = tr("返回分区列表", "Back to sections", "一覧に戻る", "섹션 목록으로", "返回分區清單"),
                        )
                    }
                }
                Text(
                    text = sheetTitle,
                    style = MaterialTheme.typography.titleLargeEmphasized,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(8.dp))
        }

        if (currentDraft == null) {
            SectionListContent(
                sections = sections,
                isSideSheet = isSideSheet,
                onEditSection = { section ->
                    editorDraft = SectionEditorDraft(
                        editingSectionId = section.id,
                        name = section.displayName,
                        nameEditedByUser = true,
                        kind = section.kind,
                        iconKey = section.iconKey,
                        accentTone = section.accentTone,
                        folders = section.resolvedFolders,
                    )
                },
                onRemoveSection = onRemoveSection,
                onCreateNew = {
                    editorDraft = SectionEditorDraft(
                        editingSectionId = null,
                        name = "",
                        nameEditedByUser = false,
                        kind = LibrarySectionKind.AUTO,
                        iconKey = null,
                        accentTone = null,
                        folders = emptyList(),
                    )
                },
                modifier = if (isSideSheet) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
            )
        } else {
            SectionEditorContent(
                draft = currentDraft,
                canGoBack = sections.isNotEmpty() && initialEditSectionId == null,
                isSideSheet = isSideSheet,
                onNameChange = { next ->
                    editorDraft = currentDraft.copy(
                        name = next,
                        nameEditedByUser = next.isNotBlank(),
                    )
                },
                onKindChange = { nextKind ->
                    editorDraft = currentDraft.copy(kind = nextKind)
                },
                onIconKeyChange = { nextIcon ->
                    editorDraft = currentDraft.copy(iconKey = nextIcon)
                },
                onAccentToneChange = { nextTone ->
                    editorDraft = currentDraft.copy(accentTone = nextTone)
                },
                onAddFolderClick = { showFolderPicker = true },
                onRemoveFolder = { folderId ->
                    val remaining = currentDraft.folders.filterNot { it.folderId == folderId }
                    val autoName = if (!currentDraft.nameEditedByUser) {
                        remaining.firstOrNull()?.folderName.orEmpty()
                    } else {
                        currentDraft.name
                    }
                    editorDraft = currentDraft.copy(folders = remaining, name = autoName)
                },
                onCancel = {
                    if (sections.isNotEmpty() && initialEditSectionId == null) {
                        editorDraft = null
                    } else {
                        onDismiss()
                    }
                },
                onSave = {
                    val resolvedName = currentDraft.name.trim()
                        .ifEmpty { currentDraft.folders.firstOrNull()?.folderName.orEmpty() }
                    val editingId = currentDraft.editingSectionId
                    if (editingId == null) {
                        onCreateSection(
                            resolvedName,
                            currentDraft.folders,
                            currentDraft.kind,
                            currentDraft.iconKey,
                            currentDraft.accentTone,
                        )
                    } else {
                        onUpdateSection(
                            editingId,
                            resolvedName,
                            currentDraft.folders,
                            currentDraft.kind,
                            currentDraft.iconKey,
                            currentDraft.accentTone,
                        )
                    }
                    if (initialEditSectionId != null || (startInCreateMode && sections.isEmpty())) {
                        onDismiss()
                    } else {
                        editorDraft = null
                    }
                },
                modifier = if (isSideSheet) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth(),
            )
        }
    }

    if (showFolderPicker) {
        val draft = editorDraft
        val existingIds = remember(draft) {
            draft?.folders?.mapTo(HashSet()) { it.folderId }.orEmpty()
        }
        FolderPickerDialog(
            title = tr("添加网盘文件夹", "Add Drive folder", "ドライブフォルダーを追加", "드라이브 폴더 추가", "新增雲端資料夾"),
            confirmLabel = tr("添加到分区", "Add to section", "セクションに追加", "섹션에 추가", "新增至分區"),
            onDismiss = { showFolderPicker = false },
            confirmBlockedReason = { current ->
                when {
                    current.id.isEmpty() -> tr(
                        "请选择具体子文件夹",
                        "Choose a specific subfolder",
                        "具体的なサブフォルダーを選択してください",
                        "구체적인 하위 폴더를 선택해 주세요",
                        "請選擇具體子資料夾",
                    )
                    current.id in existingIds -> tr(
                        "该文件夹已在当前分区中",
                        "This folder is already in this section",
                        "このフォルダーはすでに現在のセクションにあります",
                        "이 폴더는 이미 현재 섹션에 있습니다",
                        "此資料夾已在目前分區中",
                    )
                    else -> null
                }
            },
            onConfirm = { targetId, targetName ->
                showFolderPicker = false
                val current = editorDraft ?: return@FolderPickerDialog true
                val nextFolders = current.folders + LibrarySectionFolder(
                    folderId = targetId,
                    folderName = targetName,
                )
                val nextName = if (!current.nameEditedByUser && current.name.isBlank()) {
                    targetName
                } else {
                    current.name
                }
                editorDraft = current.copy(folders = nextFolders, name = nextName)
                true
            },
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SectionListContent(
    sections: List<LibrarySection>,
    isSideSheet: Boolean,
    onEditSection: (LibrarySection) -> Unit,
    onRemoveSection: (sectionId: String) -> Unit,
    onCreateNew: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isEInk = LocalAppearance.current.isEInk
    val borderColor = MaterialTheme.colorScheme.islandBorderColor

    Column(
        modifier = modifier.padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = tr(
                "各分区独立浏览，不会混排。每个分区可绑定一个或多个网盘文件夹。",
                "Each section is browsed independently and can bind one or more Drive folders.",
                "各セクションは独立して表示されます。1 つ以上のドライブフォルダーを登録できます。",
                "각 섹션은 독립적으로 표시되며 하나 이상의 드라이브 폴더를 연결할 수 있습니다.",
                "各分區獨立瀏覽，不會混排。每個分區可綁定一個或多個雲端資料夾。",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (sections.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (isSideSheet) Modifier.weight(1f) else Modifier.height(160.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = tr(
                        "还没有媒体分区，点击下方按钮新建一个分区。",
                        "No media sections configured yet. Create one below.",
                        "メディアセクションはまだありません。下のボタンから作成してください。",
                        "아직 미디어 섹션이 없습니다. 아래 버튼으로 새 섹션을 만드세요.",
                        "還沒有媒體分區，點擊下方按鈕新增一個分區。",
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (isSideSheet) Modifier.weight(1f) else Modifier.heightIn(max = 360.dp)),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                contentPadding = PaddingValues(vertical = 2.dp),
            ) {
                itemsIndexed(
                    items = sections,
                    key = { _, section -> section.id },
                ) { index, section ->
                    val shape = ListItemDefaults.segmentedShapes(index = index, count = sections.size).shape
                    val folders = section.resolvedFolders
                    val folderSummary = remember(folders) {
                        folders.joinToString(separator = "，") { it.folderName }
                    }
                    val metaParts = remember(section.kind, folders.size) {
                        listOf(
                            formatSectionKindLabel(section.kind),
                            tr(
                                "${folders.size} 个文件夹",
                                "${folders.size} folders",
                                "${folders.size} フォルダー",
                                "폴더 ${folders.size}개",
                                "${folders.size} 個資料夾",
                            ),
                        )
                    }

                    Surface(
                        shape = shape,
                        color = if (isEInk) Color.White else MaterialTheme.colorScheme.surfaceContainer,
                        border = if (isEInk) {
                            BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                        } else {
                            borderColor?.let { BorderStroke(1.dp, it) }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = if (isEInk) Color.White else MaterialTheme.colorScheme.secondaryContainer,
                                border = if (isEInk) BorderStroke(1.dp, Color.Black) else null,
                                modifier = Modifier.size(38.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = sectionKindIcon(section.kind, selected = true),
                                        contentDescription = null,
                                        tint = if (isEInk) Color.Black else MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = section.displayName,
                                    style = MaterialTheme.typography.titleMediumEmphasized,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                MetaRow(
                                    parts = metaParts,
                                    style = MaterialTheme.typography.labelSmall.tabular,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (folderSummary.isNotEmpty()) {
                                    Text(
                                        text = folderSummary,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            TooltipIconButton(
                                icon = Icons.Outlined.Edit,
                                label = tr("编辑分区", "Edit section", "セクションを編集", "섹션 편집", "編輯分區"),
                                onClick = { onEditSection(section) },
                            )
                            TooltipIconButton(
                                icon = Icons.Outlined.DeleteOutline,
                                label = tr("删除分区", "Remove section", "セクションを削除", "섹션 삭제", "刪除分區"),
                                onClick = { onRemoveSection(section.id) },
                            )
                        }
                    }
                }
            }
        }

        Button(
            onClick = onCreateNew,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 16.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Add,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(tr("新建媒体分区", "New media section", "メディアセクションを作成", "새 미디어 섹션", "新增媒體分區"))
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SectionEditorContent(
    draft: SectionEditorDraft,
    canGoBack: Boolean,
    isSideSheet: Boolean,
    onNameChange: (String) -> Unit,
    onKindChange: (LibrarySectionKind) -> Unit,
    onIconKeyChange: (String?) -> Unit,
    onAccentToneChange: (String?) -> Unit,
    onAddFolderClick: () -> Unit,
    onRemoveFolder: (folderId: String) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isEInk = LocalAppearance.current.isEInk
    val colors = MaterialTheme.colorScheme
    val borderColor = colors.islandBorderColor
    val scrollState = rememberScrollState()
    val kindScroll = rememberScrollState()
    val toneScroll = rememberScrollState()
    val iconScroll = rememberScrollState()
    val kinds = LibrarySectionKind.entries

    val toggleColors = OutlinedToggleButtonDefaults.colors(
        containerColor = if (isEInk) Color.White else Color.Transparent,
        contentColor = if (isEInk) Color.Black else colors.onSurfaceVariant,
        checkedContainerColor = if (isEInk) Color.Black else colors.secondaryContainer,
        checkedContentColor = if (isEInk) Color.White else colors.onSecondaryContainer,
    )
    val previewSection = remember(draft) {
        LibrarySection(
            id = draft.editingSectionId ?: "preview-section",
            name = draft.name.ifBlank {
                draft.folders.firstOrNull()?.folderName
                    ?: tr("新建分区", "New section", "新規セクション", "새 섹션", "新增分區")
            },
            folders = draft.folders,
            kind = draft.kind,
            iconKey = draft.iconKey,
            accentTone = draft.accentTone,
        )
    }

    Column(
        modifier = modifier.padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (isSideSheet) Modifier.weight(1f) else Modifier.heightIn(max = 440.dp))
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ExpressiveSectionTile(
                section = previewSection,
                workCount = draft.folders.size,
                onClick = {},
                modifier = Modifier.height(132.dp),
            )

            PikoTextField(
                value = draft.name,
                onValueChange = onNameChange,
                label = tr("分区名称", "Section name", "セクション名", "섹션 이름", "分區名稱"),
                placeholder = draft.folders.firstOrNull()?.folderName
                    ?: tr("默认使用首个文件夹名", "Defaults to first folder name", "最初のフォルダー名を既定値にします", "기본값은 첫 번째 폴더 이름", "預設使用首個資料夾名稱"),
            )

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = tr("内容类型", "Content type", "コンテンツ種別", "콘텐츠 유형", "內容類型"),
                    style = MaterialTheme.typography.titleSmallEmphasized,
                    color = colors.onSurface,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalWheelScrollsRow(kindScroll)
                        .horizontalScroll(kindScroll)
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    kinds.forEachIndexed { index, kind ->
                        val checked = draft.kind == kind
                        OutlinedToggleButton(
                            checked = checked,
                            onCheckedChange = { if (!checked) onKindChange(kind) },
                            shapes = connectedToggleShapes(index, kinds.size),
                            colors = toggleColors,
                            border = if (isEInk) {
                                BorderStroke(1.dp, Color.Black)
                            } else {
                                OutlinedToggleButtonDefaults.border(enabled = true, checked = checked)
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            modifier = Modifier.heightIn(min = 38.dp),
                        ) {
                            Icon(
                                imageVector = sectionKindIcon(kind, selected = checked),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = formatSectionKindLabel(kind),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = tr("色块色系", "Tile tone", "タイル配色", "타일 색상", "色塊色系"),
                    style = MaterialTheme.typography.titleSmallEmphasized,
                    color = colors.onSurface,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalWheelScrollsRow(toneScroll)
                        .horizontalScroll(toneScroll)
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionToneOptions.forEachIndexed { index, option ->
                        val checked = draft.accentTone == option.key
                        OutlinedToggleButton(
                            checked = checked,
                            onCheckedChange = { if (!checked) onAccentToneChange(option.key) },
                            shapes = connectedToggleShapes(index, SectionToneOptions.size),
                            colors = toggleColors,
                            border = if (isEInk) {
                                BorderStroke(1.dp, Color.Black)
                            } else {
                                OutlinedToggleButtonDefaults.border(enabled = true, checked = checked)
                            },
                            contentPadding = PaddingValues(horizontal = 11.dp, vertical = 0.dp),
                            modifier = Modifier.heightIn(min = 36.dp),
                        ) {
                            if (option.swatchLight != null && !isEInk) {
                                Box(
                                    modifier = Modifier
                                        .size(12.dp)
                                        .background(option.swatchLight, CircleShape),
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(
                                text = option.label(),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = tr("外观图案", "Tile artwork", "タイルデザイン", "타일 디자인", "外觀圖案"),
                    style = MaterialTheme.typography.titleSmallEmphasized,
                    color = colors.onSurface,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalWheelScrollsRow(iconScroll)
                        .horizontalScroll(iconScroll)
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionVisualOptions.forEachIndexed { index, option ->
                        val checked = draft.iconKey == option.key
                        OutlinedToggleButton(
                            checked = checked,
                            onCheckedChange = { if (!checked) onIconKeyChange(option.key) },
                            shapes = connectedToggleShapes(index, SectionVisualOptions.size),
                            colors = toggleColors,
                            border = if (isEInk) {
                                BorderStroke(1.dp, Color.Black)
                            } else {
                                OutlinedToggleButtonDefaults.border(enabled = true, checked = checked)
                            },
                            contentPadding = PaddingValues(horizontal = 11.dp, vertical = 0.dp),
                            modifier = Modifier.heightIn(min = 36.dp),
                        ) {
                            Icon(
                                imageVector = option.icon,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = option.label(),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = tr("绑定的网盘文件夹", "Bound Drive folders", "登録フォルダー", "연결된 드라이브 폴더", "綁定的雲端資料夾"),
                        style = MaterialTheme.typography.titleSmallEmphasized,
                        color = colors.onSurface,
                    )
                    FilledTonalButton(
                        onClick = onAddFolderClick,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Add,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(tr("添加文件夹", "Add folder", "フォルダーを追加", "폴더 추가", "新增資料夾"))
                    }
                }

                if (draft.folders.isEmpty()) {
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = if (isEInk) Color.White else colors.surfaceContainerLow,
                        border = if (isEInk) {
                            BorderStroke(1.dp, colors.outline)
                        } else {
                            borderColor?.let { BorderStroke(1.dp, it) }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = tr(
                                "请至少添加一个网盘文件夹，支持向同一分区添加多个目录。",
                                "Add at least one Drive folder. You can bind multiple folders to the same section.",
                                "ドライブフォルダーを 1 つ以上追加してください。同じセクションに複数追加できます。",
                                "드라이브 폴더를 하나 이상 추가하세요. 같은 섹션에 여러 폴더를 묶을 수 있습니다.",
                                "請至少新增一個雲端資料夾，支援向同一分區新增多個目錄。",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        draft.folders.forEachIndexed { index, folder ->
                            val shape = ListItemDefaults.segmentedShapes(
                                index = index,
                                count = draft.folders.size,
                            ).shape
                            Surface(
                                shape = shape,
                                color = if (isEInk) Color.White else colors.surfaceContainer,
                                border = if (isEInk) {
                                    BorderStroke(1.dp, colors.outline)
                                } else {
                                    borderColor?.let { BorderStroke(1.dp, it) }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Folder,
                                        contentDescription = null,
                                        tint = colors.primary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                    Text(
                                        text = folder.folderName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TooltipIconButton(
                                        icon = Icons.Outlined.Close,
                                        label = tr("移除此文件夹", "Remove folder", "このフォルダーを削除", "이 폴더 제거", "移除此資料夾"),
                                        onClick = { onRemoveFolder(folder.folderId) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onCancel) {
                Text(
                    if (canGoBack) {
                        tr("返回", "Back", "戻る", "뒤로", "返回")
                    } else {
                        tr("取消", "Cancel", "キャンセル", "취소", "取消")
                    },
                )
            }
            Button(
                onClick = onSave,
                enabled = draft.folders.isNotEmpty(),
            ) {
                Text(tr("保存分区", "Save section", "セクションを保存", "섹션 저장", "儲存分區"))
            }
        }
    }
}
