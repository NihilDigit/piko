package dev.piko.ui.screens.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.shared.media.player.OnlineSubtitleSearchState
import dev.piko.shared.media.subtitle.OnlineSubtitleCandidate
import dev.piko.shared.media.subtitle.OnlineSubtitleSource
import dev.piko.shared.media.subtitle.SourceSearchStatus
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.CompactProgressIndicator
import dev.piko.ui.theme.LocalStatusColors
import dev.piko.ui.theme.tabular

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun OnlineSubtitlePanel(
    videoFileId: String,
    rawFileName: String,
    gcid: String?,
    durationMillis: Long,
    onMountSubtitle: (forFileId: String, name: String, utf8Bytes: ByteArray, language: String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val service = LocalPikoServices.current.onlineSubtitles
    if (service == null) {
        Column(
            modifier = modifier.fillMaxSize().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = tr("当前环境不支持在线搜索字幕", "Online subtitle search is unavailable here", "この環境ではオンライン字幕検索を利用できません", "현재 환경에서는 온라인 자막 검색을 사용할 수 없습니다", "目前環境不支援線上搜尋字幕"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        return
    }

    val scope = rememberCoroutineScope()
    val state = remember(service, videoFileId, rawFileName) {
        OnlineSubtitleSearchState(
            service = service,
            scope = scope,
            videoFileId = videoFileId,
            rawFileName = rawFileName,
            gcid = gcid,
            durationMillis = durationMillis,
        )
    }
    LaunchedEffect(state, gcid, durationMillis) {
        state.updateVideoMetadata(gcid = gcid, durationMillis = durationMillis)
    }
    DisposableEffect(state) {
        onDispose { state.dispose() }
    }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = state.keyword,
                onValueChange = state::onKeywordChanged,
                singleLine = true,
                label = { Text(tr("番号或关键词", "Catalog code or keyword", "品番またはキーワード", "품번 또는 키워드", "番號或關鍵詞")) },
                trailingIcon = {
                    if (state.keyword.isNotEmpty()) {
                        IconButton(onClick = { state.onKeywordChanged("") }) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = tr("清空", "Clear", "クリア", "지우기", "清除"),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { state.searchNow() }),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f),
            )
            FilledTonalIconButton(
                onClick = state::searchNow,
                enabled = state.keyword.isNotBlank() || !gcid.isNullOrBlank(),
                shapes = IconButtonDefaults.shapes(),
                modifier = Modifier.size(48.dp).handCursor(),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Search,
                    contentDescription = tr("搜索", "Search", "検索", "검색", "搜尋"),
                )
            }
        }

        if (state.sourceStatuses.isNotEmpty()) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OnlineSubtitleSource.entries.forEach { source ->
                    state.sourceStatuses[source]?.let { status ->
                        SourceStatusChip(source = source, status = status)
                    }
                }
            }
        } else {
            Spacer(Modifier.height(8.dp))
        }

        if (state.isSearching) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                strokeCap = StrokeCap.Round,
            )
        }

        state.actionError?.let { error ->
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = state::clearError,
                        modifier = Modifier.size(24.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = tr("关闭提示", "Dismiss", "閉じる", "닫기", "關閉提示"),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }

        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(SEGMENT_GAP),
            modifier = Modifier.fillMaxWidth().weight(1f),
        ) {
            if (state.candidates.isEmpty() && !state.isSearching) {
                item(key = "empty") {
                    Text(
                        text = tr(
                            "未找到匹配字幕，可尝试编辑上方关键词（如只保留番号）重新搜索",
                            "No matching subtitles found. Try editing the keyword above (for example, keep only the catalog code).",
                            "一致する字幕が見つかりません。上のキーワードを編集して再検索してください。",
                            "일치하는 자막을 찾지 못했습니다. 위 키워드를 수정해 다시 검색해 보세요.",
                            "未找到符合的字幕，可嘗試編輯上方關鍵詞（如只保留番號）重新搜尋",
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 28.dp),
                    )
                }
            } else {
                itemsIndexed(state.candidates, key = { _, item -> item.id }) { index, candidate ->
                    CandidateRow(
                        candidate = candidate,
                        isDownloading = state.downloadingCandidateId == candidate.id,
                        index = index,
                        count = state.candidates.size,
                        onClick = {
                            state.selectCandidate(candidate) { forFileId, downloaded ->
                                onMountSubtitle(forFileId, downloaded.fileName, downloaded.utf8Bytes, downloaded.detectedLanguage)
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SourceStatusChip(
    source: OnlineSubtitleSource,
    status: SourceSearchStatus,
) {
    val statuses = LocalStatusColors.current
    val (label, containerColor, contentColor) = when (status) {
        SourceSearchStatus.Pending -> Triple(
            tr("${source.displayName()} 搜索中", "${source.displayName()} searching", "${source.displayName()} 検索中", "${source.displayName()} 검색 중", "${source.displayName()} 搜尋中"),
            MaterialTheme.colorScheme.surfaceContainerHigh,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
        is SourceSearchStatus.Success -> Triple(
            "${source.displayName()} ${status.count}",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
        )
        is SourceSearchStatus.Failed -> Triple(
            tr("${source.displayName()} 不可用", "${source.displayName()} unavailable", "${source.displayName()} 利用不可", "${source.displayName()} 사용 불가", "${source.displayName()} 無法使用"),
            statuses.warning.copy(alpha = 0.16f),
            statuses.warning,
        )
        SourceSearchStatus.Disabled -> Triple(
            tr("${source.displayName()} 已关闭", "${source.displayName()} off", "${source.displayName()} オフ", "${source.displayName()} 꺼짐", "${source.displayName()} 已關閉"),
            MaterialTheme.colorScheme.surfaceContainer,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(8.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (status == SourceSearchStatus.Pending) {
                CompactProgressIndicator(size = 12.dp, strokeWidth = 1.5.dp, color = contentColor)
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.tabular,
                maxLines = 1,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun CandidateRow(
    candidate: OnlineSubtitleCandidate,
    isDownloading: Boolean,
    index: Int,
    count: Int,
    onClick: () -> Unit,
) {
    val statuses = LocalStatusColors.current
    val shape = ListItemDefaults.segmentedShapes(index = index, count = count).shape
    Surface(
        onClick = onClick,
        enabled = !isDownloading,
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).handCursor(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Subtitles,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = candidate.title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    maxLines = 2,
                    overflow = TextOverflow.MiddleEllipsis,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    MetaBadge(
                        text = candidate.source.displayName(),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    candidateLanguageLabel(candidate.languageTag)?.let { langLabel ->
                        MetaBadge(
                            text = langLabel,
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                    if (candidate.isMachineTranslated) {
                        MetaBadge(
                            text = tr("机翻", "MT", "機械翻訳", "기계 번역", "機翻"),
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (candidate.matchedByGcid) {
                        MetaBadge(
                            text = tr("精确哈希", "GCID", "ハッシュ一致", "해시 일치", "精確雜湊"),
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                    if (candidate.durationMatched) {
                        MetaBadge(
                            text = tr("时长吻合", "Duration match", "再生時間一致", "재생 시간 일치", "時長吻合"),
                            containerColor = statuses.success.copy(alpha = 0.16f),
                            contentColor = statuses.success,
                        )
                    } else {
                        candidate.durationMillis?.takeIf { it > 0L }?.let { durationMs ->
                            MetaBadge(
                                text = formatSubtitleDuration(durationMs),
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    MetaBadge(
                        text = candidate.format.uppercase(),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (isDownloading) {
                CompactProgressIndicator(size = 18.dp)
            } else {
                Icon(
                    imageVector = Icons.Outlined.Download,
                    contentDescription = tr("加载字幕", "Load subtitle", "字幕を読み込む", "자막 불러오기", "載入字幕"),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun MetaBadge(
    text: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(6.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.tabular,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

private fun candidateLanguageLabel(tag: String?): String? = when (tag) {
    "zh-CN" -> tr("简体中文", "Simplified Chinese", "簡体字中国語", "중국어 간체", "簡體中文")
    "zh-TW" -> tr("繁体中文", "Traditional Chinese", "繁体字中国語", "중국어 번체", "繁體中文")
    "zh" -> tr("中文", "Chinese", "中国語", "중국어", "中文")
    "ja" -> tr("日语", "Japanese", "日本語", "일본어", "日語")
    "en" -> tr("英语", "English", "英語", "영어", "英語")
    else -> null
}

private fun formatSubtitleDuration(durationMillis: Long): String {
    val totalSeconds = (durationMillis / 1_000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        "${hours}:${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}"
    } else {
        "${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}"
    }
}
