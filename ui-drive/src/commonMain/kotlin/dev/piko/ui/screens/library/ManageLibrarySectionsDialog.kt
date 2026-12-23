package dev.piko.ui.screens.library

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderCopy
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.shared.library.LibraryScanSummary
import dev.piko.shared.library.LibrarySection
import dev.piko.shared.library.LibrarySectionKind
import dev.piko.ui.components.PikoDialog
import dev.piko.ui.components.PikoDialogConfirm
import dev.piko.ui.components.TooltipIconButton
import dev.piko.ui.components.verticalWheelScrollsRow
import dev.piko.ui.theme.LocalAppearance
import dev.piko.ui.theme.isEInk
import dev.piko.ui.theme.islandBorderColor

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
 * 未配置任何媒体文件夹时的专属空态：说明媒体库仅扫描用户选定的文件夹，并提供主填充按钮入口。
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
                "未添加媒体文件夹",
                "No media folders added",
                "メディアフォルダーが未設定です",
                "미디어 폴더가 없습니다",
                "未新增媒體資料夾",
            ),
            style = MaterialTheme.typography.titleMediumEmphasized,
            color = colors.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = tr(
                "媒体库仅扫描您指定的网盘文件夹，不会自动索引整个网盘。添加影视、动漫或合集目录后即可自动整理并刮削海报。",
                "Media Library only scans folders you choose instead of indexing your entire Drive. Add movie, anime or collection folders to organize and scrape posters.",
                "メディアライブラリは指定したフォルダーのみをスキャンし、ドライブ全体は自動索引しません。映画、アニメ、コレクションのフォルダーを追加してください。",
                "미디어 라이브러리는 전체 드라이브 대신 지정한 폴더만 스캔합니다. 영화, 애니메이션 또는 컬렉션 폴더를 추가해 정리하고 포스터를 수집하세요.",
                "媒體庫僅掃描您指定的雲端資料夾，不會自動索引整個雲端硬碟。新增影視、動漫或合集目錄後即可自動整理並刮削海報。",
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
                    "添加媒体文件夹",
                    "Add media folder",
                    "メディアフォルダーを追加",
                    "미디어 폴더 추가",
                    "新增媒體資料夾",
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

/**
 * 管理媒体文件夹对话框：展示已配置分区、切换内容类型（自动、影视、动漫、编号作品、合集）、
 * 移除分区，并提供「添加文件夹」入口调起网盘目录选择器。
 * 列表区域采用固定高度，避免 Android 弹窗随条目增减跳动。
 */
@Composable
internal fun ManageLibrarySectionsDialog(
    sections: List<LibrarySection>,
    onChangeKind: (sectionId: String, kind: LibrarySectionKind) -> Unit,
    onRemoveSection: (sectionId: String) -> Unit,
    onAddFolder: () -> Unit,
    onDismiss: () -> Unit,
) {
    PikoDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Outlined.FolderCopy,
                contentDescription = null,
            )
        },
        title = {
            Text(tr("管理媒体文件夹", "Manage media folders", "メディアフォルダーを管理", "미디어 폴더 관리", "管理媒體資料夾"))
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = tr(
                        "仅扫描以下网盘文件夹，可为每个文件夹指定刮削内容类型。",
                        "Only the Drive folders below are scanned. Set a content type for each folder to guide scraping.",
                        "以下のドライブフォルダーのみをスキャンします。フォルダーごとに取得タイプを指定できます。",
                        "아래 드라이브 폴더만 스캔합니다. 폴더별로 수집 유형을 지정할 수 있습니다.",
                        "僅掃描以下雲端資料夾，可為每個資料夾指定刮削內容類型。",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(280.dp),
                ) {
                    if (sections.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = tr(
                                    "还没有添加媒体文件夹，点击下方「添加文件夹」选择网盘目录。",
                                    "No media folders configured yet. Tap \"Add folder\" below to pick a Drive folder.",
                                    "メディアフォルダーはまだありません。下の「フォルダーを追加」から選択してください。",
                                    "아직 추가된 미디어 폴더가 없습니다. 아래 '폴더 추가'를 눌러 드라이브 폴더를 선택하세요.",
                                    "還沒有新增媒體資料夾，點擊下方「新增資料夾」選擇雲端目錄。",
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(
                                items = sections,
                                key = { it.id },
                            ) { section ->
                                LibrarySectionItemCard(
                                    section = section,
                                    onChangeKind = { kind -> onChangeKind(section.id, kind) },
                                    onRemove = { onRemoveSection(section.id) },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            PikoDialogConfirm(
                label = tr("添加文件夹", "Add folder", "フォルダーを追加", "폴더 추가", "新增資料夾"),
                onClick = onAddFolder,
            )
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(tr("完成", "Done", "完了", "완료", "完成"))
            }
        },
    )
}

@Composable
private fun LibrarySectionItemCard(
    section: LibrarySection,
    onChangeKind: (LibrarySectionKind) -> Unit,
    onRemove: () -> Unit,
) {
    val isEInk = LocalAppearance.current.isEInk
    val borderColor = MaterialTheme.colorScheme.islandBorderColor
    val shape = MaterialTheme.shapes.medium
    val chipScroll = rememberScrollState()

    Surface(
        shape = shape,
        color = if (isEInk) Color.White else MaterialTheme.colorScheme.surfaceContainerLow,
        border = borderColor?.let { BorderStroke(1.dp, it) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = section.folderName,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TooltipIconButton(
                    icon = Icons.Outlined.DeleteOutline,
                    label = tr("移除文件夹", "Remove folder", "フォルダーを削除", "폴더 제거", "移除資料夾"),
                    onClick = onRemove,
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 6.dp)
                    .verticalWheelScrollsRow(chipScroll)
                    .horizontalScroll(chipScroll),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LibrarySectionKind.entries.forEach { kind ->
                    val selected = section.kind == kind
                    FilterChip(
                        selected = selected,
                        onClick = { if (!selected) onChangeKind(kind) },
                        shape = if (selected) CircleShape else RoundedCornerShape(12.dp),
                        leadingIcon = if (selected) {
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
                            Text(
                                text = formatSectionKindLabel(kind),
                                maxLines = 1,
                            )
                        },
                    )
                }
            }
        }
    }
}
